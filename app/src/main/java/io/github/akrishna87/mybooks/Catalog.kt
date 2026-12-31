package io.github.akrishna87.mybooks

import io.github.akrishna87.mybooks.catalog.AudioDetails
import io.github.akrishna87.mybooks.catalog.Book
import io.github.akrishna87.mybooks.catalog.Gutenberg
import io.github.akrishna87.mybooks.catalog.Kind
import io.github.akrishna87.mybooks.catalog.LibriVox
import io.github.akrishna87.mybooks.catalog.Query
import io.github.akrishna87.mybooks.catalog.ResultPage
import io.github.akrishna87.mybooks.catalog.Source
import io.github.akrishna87.mybooks.catalog.StandardEbooks
import io.github.akrishna87.mybooks.catalog.Wikisource
import io.github.akrishna87.mybooks.catalog.mergeEbooks
import io.github.akrishna87.mybooks.catalog.sameBook
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject

/** Searches the free catalogs. Everything here runs off the main thread. */
object Catalog {
    /**
     * How long to wait for Gutendex before also asking Project Gutenberg's own catalog. Gutendex
     * is often very slow, or accepts the connection and never answers; Gutenberg's OPDS feed
     * usually answers in well under a second.
     */
    private const val GUTENDEX_PATIENCE_MS = 3_500L
    /** After Gutendex fails or is slow, go straight to Gutenberg's own catalog for this long. */
    private const val GUTENDEX_RETRY_AFTER_MS = 30 * 60_000L

    /** When Gutendex last failed or was too slow. Kept across launches (see [init]). */
    @Volatile private var gutendexFailedAt = 0L
    private var prefs: android.content.SharedPreferences? = null

    /**
     * Requests whose answer may arrive after nobody is waiting for it any more. Blocking reads
     * can't be cancelled, so they run here instead of holding up the caller.
     */
    private val background = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    fun init(context: android.content.Context) {
        val p = context.getSharedPreferences("catalog", android.content.Context.MODE_PRIVATE)
        prefs = p
        gutendexFailedAt = p.getLong("gutendex_failed_at", 0L)
    }

    private fun gutendexDown() = System.currentTimeMillis() - gutendexFailedAt < GUTENDEX_RETRY_AFTER_MS

    private fun gutendexFailed() {
        gutendexFailedAt = System.currentTimeMillis()
        prefs?.edit()?.putLong("gutendex_failed_at", gutendexFailedAt)?.apply()
    }

    /**
     * Asks Gutendex, but if it hasn't answered within [GUTENDEX_PATIENCE_MS] asks Gutenberg's
     * own catalog too and takes whichever answers first. While Gutendex is known to be down,
     * goes straight to the fallback.
     */
    private suspend fun <T> gutenberg(primary: () -> T, fallback: () -> T): T {
        if (gutendexDown()) return fallback()
        val first = background.async { runCatching(primary).onFailure { gutendexFailed() } }
        val quick = withTimeoutOrNull(GUTENDEX_PATIENCE_MS) { first.await() }
        if (quick != null) return quick.getOrElse { fallback() }
        gutendexFailed() // too slow to wait for next time
        val second = background.async { runCatching(fallback) }
        val winner = select {
            first.onAwait { it }
            second.onAwait { it }
        }
        if (winner.isSuccess) return winner.getOrThrow()
        // The first to answer failed: wait for the other one.
        val both = listOf(first.await(), second.await())
        return (both.firstOrNull { it.isSuccess } ?: winner).getOrThrow()
    }

    /** Project Gutenberg's audiobooks (read by a computer voice) on the Internet Archive. */
    private const val GUTENBERG_AUDIO = "gutenberg-audiobooks"

    /**
     * Asks LibriVox and Project Gutenberg's audiobook collection at once: LibriVox's recordings
     * (read by people) first, then Gutenberg's computer-read ones. One failing doesn't hide the other.
     */
    private suspend fun audioFromBoth(librivox: suspend () -> ResultPage, gutenberg: suspend () -> ResultPage): ResultPage = coroutineScope {
        val a = async { runCatching { librivox() } }
        val b = async { runCatching { gutenberg() } }
        val lv = a.await()
        val pg = b.await()
        if (lv.isFailure && pg.isFailure) throw lv.exceptionOrNull()!!
        val first = lv.getOrNull()
        val second = pg.getOrNull()
        ResultPage(first?.books.orEmpty() + second?.books.orEmpty(), hasMore = first?.hasMore == true || second?.hasMore == true)
    }

    // ----- Recent searches -----
    //
    // Going back to a search you just made (or paging back and forth) shouldn't ask the libraries
    // again. Results are kept for a while in memory; nothing is written to disk.

    private const val CACHE_MS = 10 * 60_000L
    private const val CACHE_SIZE = 60
    private val cache = object : LinkedHashMap<String, Pair<Long, ResultPage>>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Pair<Long, ResultPage>>) = size > CACHE_SIZE
    }

    private suspend fun cached(key: String, fetch: suspend () -> ResultPage): ResultPage {
        synchronized(cache) {
            cache[key]?.let { (at, page) -> if (System.currentTimeMillis() - at < CACHE_MS) return page }
        }
        val page = fetch()
        synchronized(cache) { cache[key] = System.currentTimeMillis() to page }
        return page
    }

    suspend fun search(kind: Kind, query: Query, page: Int): ResultPage = withContext(Dispatchers.IO) {
        when (kind) {
            Kind.AUDIOBOOK -> audioFromBoth(
                librivox = { cached("librivox|$query|$page") { LibriVox.parseSearch(Http.get(LibriVox.searchUrl(query, page)), page) } },
                gutenberg = {
                    cached("pgaudio|$query|$page") {
                        LibriVox.parseSearch(Http.get(LibriVox.searchUrl(query, page, GUTENBERG_AUDIO)), page, Source.GUTENBERG_AUDIO)
                    }
                },
            )
            Kind.EBOOK -> coroutineScope {
                val all = ebookSearches(query, page).map { async { runCatching { it() } } }.map { it.await() }
                if (all.all { it.isFailure }) throw all.first().exceptionOrNull()!!
                mergeEbooks(all.map { it.getOrNull() })
            }
        }
    }

    /**
     * One search per ebook library, in order of preference (see [mergeEbooks]): Standard Ebooks,
     * Project Gutenberg, Wikisource. The app runs them at once and shows each library's books as
     * soon as they arrive, rather than waiting for the slowest.
     */
    fun ebookSearches(query: Query, page: Int): List<suspend () -> ResultPage> = listOf(
        suspend {
            // Standard Ebooks searches titles and authors, not subjects.
            if (query.isSubject) ResultPage(emptyList(), false)
            else withContext(Dispatchers.IO) { cached("se|$query|$page") { StandardEbooks.parseList(Http.get(StandardEbooks.searchUrl(query, page))) } }
        },
        suspend {
            withContext(Dispatchers.IO) {
                cached("pg|$query|$page") {
                    gutenberg(
                        { Gutenberg.parseGutendex(Http.get(Gutenberg.searchUrl(query, page), 12_000)) },
                        { Gutenberg.parseOpds(Http.get(Gutenberg.opdsSearchUrl(query, page))) },
                    )
                }
            }
        },
        suspend {
            withContext(Dispatchers.IO) { cached("ws|$query|$page") { Wikisource.parseSearch(Http.get(Wikisource.searchUrl(query, page), 12_000), query) } }
        },
    )

    suspend fun popular(kind: Kind): List<Book> = withContext(Dispatchers.IO) {
        when (kind) {
            // LibriVox's most listened-to, then a few of Project Gutenberg's computer-read ones.
            Kind.AUDIOBOOK -> audioFromBoth(
                librivox = { LibriVox.parseSearch(Http.get(LibriVox.popularUrl(1)), 1) },
                gutenberg = { LibriVox.parseSearch(Http.get(LibriVox.popularUrl(1, GUTENBERG_AUDIO)), 1, Source.GUTENBERG_AUDIO).let { it.copy(books = it.books.take(8)) } },
            ).books
            Kind.EBOOK -> bothEbookSources(
                standard = { StandardEbooks.parseList(Http.get(StandardEbooks.popularUrl(1))) },
                gutenberg = {
                    gutenberg(
                        { Gutenberg.parseGutendex(Http.get(Gutenberg.popularUrl(1), 12_000)) },
                        { Gutenberg.parseOpds(Http.get(Gutenberg.opdsPopularUrl(1))) },
                    )
                },
            ).books
        }
    }

    /**
     * Asks Standard Ebooks and Project Gutenberg at once. Standard Ebooks' editions (proofread and
     * typeset) come first; a book Gutenberg also has is shown once, in its Standard Ebooks edition.
     * One source being down doesn't stop the other's books showing.
     */
    private suspend fun bothEbookSources(standard: () -> ResultPage, gutenberg: suspend () -> ResultPage): ResultPage = coroutineScope {
        val se = async { runCatching(standard) }
        val pg = async { runCatching { gutenberg() } }
        val a = se.await()
        val b = pg.await()
        if (a.isFailure && b.isFailure) throw b.exceptionOrNull()!!
        mergeEbooks(a.getOrNull(), b.getOrNull())
    }

    suspend fun audioDetails(book: Book): AudioDetails = withContext(Dispatchers.IO) {
        LibriVox.parseMetadata(book.sourceId, Http.get(LibriVox.metadataUrl(book.sourceId)))
    }

    fun textOnlyEpub(url: String): String? = Gutenberg.textOnlyEpub(url)

    /**
     * Where to download [book]'s EPUB from right now. Standard Ebooks hands out a one-time link on
     * a "Your download has started" page; everything else downloads from its file address.
     */
    fun ebookFileUrl(book: Book, url: String): String =
        if (book.source == Source.STANDARD_EBOOKS) StandardEbooks.fileFromDownloadPage(Http.get(url, 20_000)) ?: url else url

    /** Project Gutenberg's edition of [book], if it has one. */
    suspend fun gutenbergEdition(book: Book): Book? = withContext(Dispatchers.IO) {
        val query = Query("${book.title} ${book.author}")
        gutenberg(
            { Gutenberg.parseGutendex(Http.get(Gutenberg.searchUrl(query, 1), 12_000)) },
            { Gutenberg.parseOpds(Http.get(Gutenberg.opdsSearchUrl(query, 1))) },
        ).books.firstOrNull { sameBook(it, book) }
    }

    /** Fills in what a search result is missing (its summary). */
    suspend fun ebookDetails(book: Book): Book? = withContext(Dispatchers.IO) {
        try {
            when (book.source) {
                Source.STANDARD_EBOOKS -> book.copy(description = StandardEbooks.parseDescription(Http.get(StandardEbooks.pageUrl(book.sourceId), 15_000)))
                // Only a summary, so don't wait long for it, nor ask while Gutendex is down.
                else -> if (gutendexDown()) null else try {
                    Gutenberg.parseGutendexBook(JSONObject(Http.get(Gutenberg.bookUrl(book.sourceId), 8_000)))
                } catch (e: Exception) {
                    gutendexFailed()
                    null
                }
            }
        } catch (e: Exception) {
            null
        }
    }
}
