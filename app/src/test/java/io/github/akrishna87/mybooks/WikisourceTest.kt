package io.github.akrishna87.mybooks

import io.github.akrishna87.mybooks.catalog.Book
import io.github.akrishna87.mybooks.catalog.Kind
import io.github.akrishna87.mybooks.catalog.Query
import io.github.akrishna87.mybooks.catalog.ResultPage
import io.github.akrishna87.mybooks.catalog.Source
import io.github.akrishna87.mybooks.catalog.Wikisource
import io.github.akrishna87.mybooks.catalog.mergeEbooks
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Parses answers shaped like en.wikisource.org's search API (formatversion=2). */
class WikisourceTest {
    private val json = """
        {"batchcomplete":true,"continue":{"sroffset":20,"continue":"-||"},
         "query":{"searchinfo":{"totalhits":42},"search":[
          {"ns":0,"title":"Pride and Prejudice (1817)","pageid":942,
           "snippet":"<span class=\"searchmatch\">Pride</span> and Prejudice (1817) by Jane Austen 942Pride and Prejudice1817Jane Austen ​ PRIDE AND PREJUDICE"},
          {"ns":0,"title":"Great Expectations (1861)/Chapter 5","pageid":8991,"snippet":"Great Expectations (1861) by Charles Dickens Chapter 5"},
          {"ns":0,"title":"The Raven","pageid":77,"snippet":"The Raven by Edgar Allan Poe 1845 Once upon a midnight dreary"}
         ]}}
    """.trimIndent()

    @Test
    fun searchResults() {
        val page = Wikisource.parseSearch(json)
        assertTrue(page.hasMore)
        assertEquals(2, page.books.size) // the chapter page is left out
        val b = page.books[0]
        assertEquals("wikisource:Pride_and_Prejudice_(1817)", b.id)
        assertEquals(Source.WIKISOURCE, b.source)
        assertEquals(Kind.EBOOK, b.kind)
        assertEquals("Pride and Prejudice", b.title)
        assertEquals("Jane Austen", b.author)
        assertEquals("https://ws-export.wmcloud.org/?format=epub-3&lang=en&page=Pride_and_Prejudice_%281817%29", b.fileUrl)
        assertEquals("https://en.wikisource.org/wiki/Pride_and_Prejudice_%281817%29", b.pageUrl)
        assertTrue(b.description.contains("1817"))
        assertEquals("Edgar Allan Poe", page.books[1].author)
    }

    @Test
    fun searchOnlyWorksReadyForExport() {
        val url = Wikisource.searchUrl(Query("pride & prejudice!"), 2)
        assertTrue(url, url.contains("srsearch=pride+prejudice+incategory%3AReady_for_export"))
        assertTrue(url.contains("sroffset=20"))
        assertTrue(url.contains("srnamespace=0"))
    }

    @Test
    fun threeLibrariesMergeBestFirst() {
        fun b(id: String, src: Source, title: String, author: String) = Book(id, Kind.EBOOK, src, title, author, null)
        val se = ResultPage(listOf(b("standardebooks:jane-austen/pride-and-prejudice", Source.STANDARD_EBOOKS, "Pride and Prejudice", "Jane Austen")), false)
        val pg = ResultPage(listOf(b("gutenberg:1342", Source.GUTENBERG, "Pride and Prejudice", "Jane Austen"), b("gutenberg:158", Source.GUTENBERG, "Emma", "Jane Austen")), true)
        val ws = Wikisource.parseSearch(json) // Pride and Prejudice (1817) and The Raven
        val merged = mergeEbooks(listOf(se, pg, ws))
        assertEquals(listOf("standardebooks:jane-austen/pride-and-prejudice", "gutenberg:158", "wikisource:The_Raven"), merged.books.map { it.id })
        // A library that hasn't answered yet (or failed) is just left out.
        assertEquals(listOf("wikisource:Pride_and_Prejudice_(1817)", "wikisource:The_Raven"), mergeEbooks(listOf(null, null, ws)).books.map { it.id })
    }
}
