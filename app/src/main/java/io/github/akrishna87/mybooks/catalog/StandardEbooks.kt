package io.github.akrishna87.mybooks.catalog

/**
 * Standard Ebooks: public-domain books carefully proofread and typeset by volunteers, released
 * free (CC0). Their catalog feeds are for supporters, so this reads the public search pages,
 * which mark each book up with schema.org properties.
 */
object StandardEbooks {
    private const val SITE = "https://standardebooks.org"
    const val PAGE_SIZE = 24

    fun searchUrl(query: Query, page: Int): String =
        "$SITE/ebooks?query=${urlEncode(query.text.trim())}&page=$page&per-page=$PAGE_SIZE"

    fun popularUrl(page: Int): String = "$SITE/ebooks?sort=popularity&page=$page&per-page=$PAGE_SIZE"

    fun pageUrl(path: String) = "$SITE/ebooks/$path"

    /** "jane-austen/pride-and-prejudice" → its EPUB, "…/downloads/jane-austen_pride-and-prejudice.epub". */
    fun epubUrl(path: String) = "$SITE/ebooks/$path/downloads/${path.replace('/', '_')}.epub?source=download"

    private val ITEM = Regex("<li typeof=\"schema:Book\" about=\"/ebooks/([^\"]+)\">(.*?)</li>", RegexOption.DOT_MATCHES_ALL)
    private val NAME = Regex("<span property=\"schema:name\">([^<]*)</span>")
    private val AUTHOR = Regex("property=\"schema:author\".*?<span property=\"schema:name\">([^<]*)</span>", RegexOption.DOT_MATCHES_ALL)
    private val IMAGE = Regex("<img src=\"([^\"]+)\"")

    /** A page of search results or the popular list. */
    fun parseList(html: String): ResultPage {
        val books = ITEM.findAll(html).map { m ->
            val path = m.groupValues[1]
            val body = m.groupValues[2]
            val title = NAME.find(body)?.groupValues?.get(1)?.let(::decodeEntities).orEmpty()
            val authors = AUTHOR.findAll(body).map { decodeEntities(it.groupValues[1]) }.toList()
            val cover = IMAGE.find(body)?.groupValues?.get(1)?.let { if (it.startsWith("/")) SITE + it else it }
            Book(
                id = "standardebooks:$path",
                kind = Kind.EBOOK,
                source = Source.STANDARD_EBOOKS,
                title = title.ifEmpty { "Untitled" },
                author = authors.joinToString(", ").ifEmpty { "Unknown author" },
                coverUrl = cover,
                language = "English",
                fileUrl = epubUrl(path),
                pageUrl = pageUrl(path),
            )
        }.toList()
        return ResultPage(books, hasMore = books.size >= PAGE_SIZE)
    }

    private val REFRESH = Regex("<meta[^>]*http-equiv=\"refresh\"[^>]*content=\"\\d+;\\s*url=([^\"]+)\"", RegexOption.IGNORE_CASE)

    /**
     * A download link now answers with a "Your download has started" page, which sends the
     * browser on to the file with a one-time token. The file's address from that page, or null.
     */
    fun fileFromDownloadPage(html: String): String? =
        REFRESH.find(html)?.groupValues?.get(1)?.let { decodeEntities(it) }?.let { if (it.startsWith("/")) SITE + it else it }

    private val DESCRIPTION = Regex("<meta content=\"([^\"]*)\" name=\"description\"")
    private val PREFIX = Regex("^Free epub ebook download of the Standard Ebooks edition of [^:]*:\\s*")

    /** The one-line summary on a book's page. */
    fun parseDescription(html: String): String =
        DESCRIPTION.find(html)?.groupValues?.get(1)?.let { decodeEntities(it).replace(PREFIX, "").trim() }.orEmpty()
}

/**
 * "The Count of Monte Cristo" and "Count of Monte Cristo, The" match; so do "Jane Austen" and
 * "Austen, Jane", and "Pride and Prejudice (1817)" and "Pride and Prejudice".
 */
private fun matchKey(b: Book): String {
    fun norm(s: String) = s.lowercase().replace(Regex("[^\\p{L}\\p{N} ]"), " ").split(Regex("\\s+")).filter { it.isNotEmpty() && it !in setOf("the", "a", "an") }.sorted().joinToString(" ")
    val title = b.title.substringBefore(';').substringBefore(':').replace(Regex("\\([^)]*\\)"), "")
    return norm(title) + "|" + norm(b.author.substringBefore(',').substringBefore(" and "))
}

/** Whether two libraries' entries are the same book by the same author. */
fun sameBook(a: Book, b: Book) = matchKey(a) == matchKey(b)

/**
 * Several libraries' results as one list, best editions first: [pages] are in order of
 * preference (Standard Ebooks, then Project Gutenberg, then Wikisource), and a book an earlier
 * library already gave is left out of the later ones. A library that failed or hasn't answered
 * yet is null.
 */
fun mergeEbooks(pages: List<ResultPage?>): ResultPage {
    val seen = HashSet<String>()
    val books = ArrayList<Book>()
    for (page in pages) {
        val fresh = page?.books.orEmpty().filter { matchKey(it) !in seen }
        books += fresh
        page?.books?.forEach { seen += matchKey(it) }
    }
    return ResultPage(books, hasMore = pages.any { it?.hasMore == true })
}

fun mergeEbooks(standard: ResultPage?, gutenberg: ResultPage?): ResultPage = mergeEbooks(listOf(standard, gutenberg))
