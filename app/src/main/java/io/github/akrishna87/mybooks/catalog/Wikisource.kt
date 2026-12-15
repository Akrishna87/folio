package io.github.akrishna87.mybooks.catalog

import org.json.JSONObject

/**
 * English Wikisource: public-domain texts transcribed and proofread by volunteers. Only works its
 * editors have marked "Ready for export" (whole, formatted works, not fragments or lists of
 * editions) are searched, and each is downloaded as an EPUB made by Wikisource's own export tool.
 */
object Wikisource {
    private const val API = "https://en.wikisource.org/w/api.php"
    private const val EXPORT = "https://ws-export.wmcloud.org/"
    const val PAGE_SIZE = 20

    /** The words of a search, without characters that mean something to the search engine. */
    fun words(text: String): List<String> =
        text.replace(Regex("[^\\p{L}\\p{N}' ]+"), " ").trim().split(Regex("\\s+")).filter { it.isNotEmpty() }

    /**
     * Searches the works ready for export and, in the same request, fetches each one's wikitext:
     * its header names the author and year, which the search results themselves don't give.
     */
    fun searchUrl(query: Query, page: Int): String {
        val search = "${words(query.text).joinToString(" ")} incategory:Ready_for_export"
        return "$API?action=query&format=json&formatversion=2&generator=search&gsrnamespace=0" +
            "&gsrlimit=$PAGE_SIZE&gsroffset=${(page - 1) * PAGE_SIZE}&gsrsearch=${urlEncode(search)}" +
            "&prop=revisions&rvprop=content&rvslots=main"
    }

    /** "Pride and Prejudice (1817)" → its page name in URLs, "Pride_and_Prejudice_(1817)". */
    private fun pageName(title: String) = title.replace(' ', '_')

    fun epubUrl(title: String) = "$EXPORT?format=epub-3&lang=en&page=${urlEncode(pageName(title))}"
    fun pageUrl(title: String) = "https://en.wikisource.org/wiki/${encodePath(pageName(title))}"

    /** "Pride and Prejudice (1817)" → "Pride and Prejudice". */
    private val YEAR_IN_TITLE = Regex("\\s*\\(([^)]*)\\)\\s*$")

    /** A field of the page's {{header}}: "| author = Jane Austen". */
    private fun headerField(wikitext: String, name: String): String {
        val m = Regex("\\|\\s*$name\\s*=\\s*((?:\\[\\[[^\\]]*]]|[^|\\n}])*)", RegexOption.IGNORE_CASE).find(wikitext) ?: return ""
        return m.groupValues[1]
            .replace(Regex("\\[\\[(?:[^|\\]]*\\|)?([^\\]]*)]]"), "$1") // [[Author:Jane Austen|Jane Austen]] → Jane Austen
            .replace(Regex("\\{\\{[^}]*}}|<[^>]*>"), "")
            .trim()
    }

    /**
     * The search results that are really about what was asked: every word of [query] appears in
     * the title or author. (Wikisource also matches words anywhere in a book's text, so a search
     * for "dickens" would otherwise bring up books that only mention him.)
     */
    fun parseSearch(json: String, query: Query): ResultPage {
        val root = JSONObject(json)
        val pages = root.optJSONObject("query")?.optJSONArray("pages")
        // Short words ("of", "a") are left out of the check unless they're all there is.
        val all = words(query.text).map { it.lowercase() }
        val wanted = all.filter { it.length >= 3 }.ifEmpty { all }
        val found = ArrayList<Pair<Int, Book>>()
        if (pages != null) {
            for (i in 0 until pages.length()) {
                val p = pages.getJSONObject(i)
                val title = p.optString("title")
                if (title.isEmpty() || '/' in title) continue // a chapter, not a whole work
                val wikitext = p.optJSONArray("revisions")?.optJSONObject(0)?.optJSONObject("slots")?.optJSONObject("main")
                    ?.optString("content").orEmpty()
                val author = (headerField(wikitext, "override_author").ifEmpty { headerField(wikitext, "author") })
                    .removePrefix("Author:").trim()
                val year = headerField(wikitext, "year").ifEmpty { YEAR_IN_TITLE.find(title)?.groupValues?.get(1).orEmpty() }
                    .takeIf { it.matches(Regex("\\d{3,4}")) }
                val shownTitle = title.replace(YEAR_IN_TITLE, "").trim()
                val haystack = "$shownTitle $author".lowercase()
                if (!query.isSubject && wanted.any { it !in haystack }) continue
                found += p.optInt("index", i) to Book(
                    id = "wikisource:${pageName(title)}",
                    kind = Kind.EBOOK,
                    source = Source.WIKISOURCE,
                    title = shownTitle,
                    author = author.ifEmpty { "Unknown author" },
                    coverUrl = null,
                    description = if (year != null) "The $year edition, transcribed and proofread by Wikisource volunteers."
                    else "Transcribed and proofread by Wikisource volunteers.",
                    language = "English",
                    fileUrl = epubUrl(title),
                    pageUrl = pageUrl(title),
                )
            }
        }
        // A generator gives pages in no particular order; "index" is their place in the search.
        return ResultPage(found.sortedBy { it.first }.map { it.second }, hasMore = root.has("continue"))
    }
}
