package io.github.akrishna87.mybooks.catalog

import org.json.JSONObject

/**
 * English Wikisource: public-domain texts transcribed and proofread by volunteers. Only works its
 * editors have marked "Ready for export" are searched (whole, formatted works, not fragments or
 * lists of editions), and each is downloaded as an EPUB made by Wikisource's own export tool.
 */
object Wikisource {
    private const val API = "https://en.wikisource.org/w/api.php"
    private const val EXPORT = "https://ws-export.wmcloud.org/"
    const val PAGE_SIZE = 20

    /** Keeps the words of a search, dropping characters that mean something to the search engine. */
    private fun words(text: String) = text.replace(Regex("[^\\p{L}\\p{N}' ]+"), " ").trim().replace(Regex("\\s+"), " ")

    fun searchUrl(query: Query, page: Int): String {
        val search = "${words(query.text)} incategory:Ready_for_export"
        return "$API?action=query&list=search&format=json&formatversion=2&srnamespace=0&srprop=snippet" +
            "&srlimit=$PAGE_SIZE&sroffset=${(page - 1) * PAGE_SIZE}&srsearch=${urlEncode(search)}"
    }

    /** "Pride and Prejudice (1817)" → its page name in URLs, "Pride_and_Prejudice_(1817)". */
    private fun pageName(title: String) = title.replace(' ', '_')

    fun epubUrl(title: String) = "$EXPORT?format=epub-3&lang=en&page=${urlEncode(pageName(title))}"
    fun pageUrl(title: String) = "https://en.wikisource.org/wiki/${encodePath(pageName(title))}"

    /** "Pride and Prejudice (1817)" → "Pride and Prejudice"; the year becomes part of the description. */
    private val YEAR = Regex("\\s*\\((\\d{3,4})\\)\\s*$")

    /** The search snippet starts with the page header: "Pride and Prejudice (1817) by Jane Austen …". */
    private val BY = Regex("^.*?\\bby\\s+(.+?)(?:\\s+\\d|\\s{2}|$)")

    fun parseSearch(json: String): ResultPage {
        val root = JSONObject(json)
        val results = root.optJSONObject("query")?.optJSONArray("search")
        val books = ArrayList<Book>()
        if (results != null) {
            for (i in 0 until results.length()) {
                val r = results.getJSONObject(i)
                val title = r.optString("title")
                if (title.isEmpty() || '/' in title) continue // a chapter, not a whole work
                val snippet = decodeEntities(r.optString("snippet").replace(Regex("<[^>]*>"), "")).replace(' ', ' ')
                val author = BY.find(snippet)?.groupValues?.get(1)?.trim()?.trimEnd('.', ',').orEmpty()
                val year = YEAR.find(title)?.groupValues?.get(1)
                books += Book(
                    id = "wikisource:${pageName(title)}",
                    kind = Kind.EBOOK,
                    source = Source.WIKISOURCE,
                    title = title.replace(YEAR, "").trim(),
                    author = author.ifEmpty { "Unknown author" },
                    coverUrl = null,
                    description = if (year != null) "The $year edition, transcribed and proofread by Wikisource volunteers." else "",
                    language = "English",
                    fileUrl = epubUrl(title),
                    pageUrl = pageUrl(title),
                )
            }
        }
        return ResultPage(books, hasMore = root.has("continue"))
    }
}
