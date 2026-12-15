package io.github.akrishna87.mybooks

import io.github.akrishna87.mybooks.catalog.Book
import io.github.akrishna87.mybooks.catalog.Kind
import io.github.akrishna87.mybooks.catalog.Query
import io.github.akrishna87.mybooks.catalog.ResultPage
import io.github.akrishna87.mybooks.catalog.Source
import io.github.akrishna87.mybooks.catalog.StandardEbooks
import io.github.akrishna87.mybooks.catalog.Wikisource
import io.github.akrishna87.mybooks.catalog.mergeEbooks
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Parses answers shaped like en.wikisource.org's API (generator=search, prop=revisions, formatversion=2). */
class WikisourceTest {
    private fun page(index: Int, title: String, wikitext: String) =
        """{"pageid":$index,"ns":0,"title":"$title","index":$index,"revisions":[{"slots":{"main":{"contentmodel":"wikitext","content":"$wikitext"}}}]}"""

    private val json = """
        {"batchcomplete":true,"continue":{"gsroffset":20,"continue":"gsroffset||"},"query":{"pages":[
          ${page(3, "The Raven", "{{header\\n | title = The Raven\\n | author = Edgar Allan Poe\\n | year = 1845\\n}}\\nOnce upon a midnight dreary")},
          ${page(1, "Pride and Prejudice (1817)", "{{header\\n | title = Pride and Prejudice\\n | author = Jane Austen\\n | year = 1817\\n}}")},
          ${page(2, "Pride and Prejudice (1817)/Chapter 5", "{{header\\n | author = Jane Austen\\n}}")},
          ${page(4, "Völsunga Saga", "{{header\\n | author = [[Author:William Morris|William Morris]]\\n}}\\nmentions pride and prejudice")}
        ]}}
    """.trimIndent()

    @Test
    fun searchResults() {
        val page = Wikisource.parseSearch(json, Query("pride prejudice"))
        assertTrue(page.hasMore)
        // Only the work whose title or author has every word: not the chapter, not books that just mention them.
        assertEquals(listOf("wikisource:Pride_and_Prejudice_(1817)"), page.books.map { it.id })
        val b = page.books[0]
        assertEquals(Source.WIKISOURCE, b.source)
        assertEquals(Kind.EBOOK, b.kind)
        assertEquals("Pride and Prejudice", b.title)
        assertEquals("Jane Austen", b.author)
        assertEquals("https://ws-export.wmcloud.org/?format=epub-3&lang=en&page=Pride_and_Prejudice_%281817%29", b.fileUrl)
        assertEquals("https://en.wikisource.org/wiki/Pride_and_Prejudice_%281817%29", b.pageUrl)
        assertTrue(b.description.contains("1817"))
    }

    @Test
    fun authorsFromLinksAndOrderOfSearch() {
        val all = Wikisource.parseSearch(json, Query("poe"))
        assertEquals(listOf("The Raven"), all.books.map { it.title })
        assertEquals("Edgar Allan Poe", all.books[0].author)
        assertEquals("William Morris", Wikisource.parseSearch(json, Query("morris")).books.single().author)
        // A subject search keeps everything (in search order), chapters aside.
        assertEquals(listOf("Pride and Prejudice", "The Raven", "Völsunga Saga"), Wikisource.parseSearch(json, Query("novels", isSubject = true)).books.map { it.title })
    }

    @Test
    fun searchOnlyWorksReadyForExport() {
        val url = Wikisource.searchUrl(Query("pride & prejudice!"), 2)
        assertTrue(url, url.contains("gsrsearch=pride+prejudice+incategory%3AReady_for_export"))
        assertTrue(url.contains("gsroffset=20"))
        assertTrue(url.contains("prop=revisions"))
    }

    @Test
    fun threeLibrariesMergeBestFirst() {
        fun b(id: String, src: Source, title: String, author: String) = Book(id, Kind.EBOOK, src, title, author, null)
        val se = ResultPage(listOf(b("standardebooks:jane-austen/pride-and-prejudice", Source.STANDARD_EBOOKS, "Pride and Prejudice", "Jane Austen")), false)
        val pg = ResultPage(listOf(b("gutenberg:1342", Source.GUTENBERG, "Pride and Prejudice", "Jane Austen"), b("gutenberg:158", Source.GUTENBERG, "Emma", "Jane Austen")), true)
        val ws = Wikisource.parseSearch(json, Query("a", isSubject = true)) // all three works
        val merged = mergeEbooks(listOf(se, pg, ws))
        assertEquals(
            listOf("standardebooks:jane-austen/pride-and-prejudice", "gutenberg:158", "wikisource:The_Raven", "wikisource:Völsunga_Saga"),
            merged.books.map { it.id },
        )
        // A library that hasn't answered yet (or failed) is just left out.
        assertEquals(3, mergeEbooks(listOf(null, null, ws)).books.size)
    }

    @Test
    fun standardEbooksDownloadPage() {
        val html = """<meta http-equiv="refresh" content="0; url=/ebooks/jane-austen/pride-and-prejudice/downloads/jane-austen_pride-and-prejudice.epub?download-token=1797297404.43bb9b&amp;x=1" />"""
        assertEquals(
            "https://standardebooks.org/ebooks/jane-austen/pride-and-prejudice/downloads/jane-austen_pride-and-prejudice.epub?download-token=1797297404.43bb9b&x=1",
            StandardEbooks.fileFromDownloadPage(html),
        )
        assertEquals(null, StandardEbooks.fileFromDownloadPage("<html>no refresh</html>"))
    }
}
