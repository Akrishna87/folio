package io.github.akrishna87.mybooks

import io.github.akrishna87.mybooks.catalog.Kind
import io.github.akrishna87.mybooks.catalog.LibriVox
import io.github.akrishna87.mybooks.catalog.Query
import io.github.akrishna87.mybooks.catalog.Source
import io.github.akrishna87.mybooks.catalog.creatorName
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Project Gutenberg's computer-read audiobooks, found through the Internet Archive like LibriVox's. */
class GutenbergAudioTest {
    @Test
    fun authorsWithDatesReadNaturally() {
        assertEquals("Wilkie Collins", creatorName("Collins, Wilkie, 1824-1889"))
        assertEquals("Jane Austen", creatorName("Austen, Jane, 1775-1817"))
        assertEquals("Agatha Christie", creatorName("Christie, Agatha, 1890-1976"))
        assertEquals("Homer", creatorName("Homer, -750?"))
        assertEquals("Jane Austen", creatorName("Jane Austen")) // LibriVox's way stays as it is
        // Several people already listed name-first aren't flipped.
        assertEquals("Jane Austen, Mark Twain, Charles Dickens", creatorName("Jane Austen, Mark Twain, Charles Dickens"))
    }

    @Test
    fun searchesTheGutenbergCollection() {
        val url = LibriVox.searchUrl(Query("pride"), 1, "gutenberg-audiobooks")
        assertTrue(url, url.contains("collection%3A%28gutenberg-audiobooks%29"))
        assertTrue(LibriVox.searchUrl(Query("pride"), 1).contains("collection%3A%28librivoxaudio%29"))
    }

    @Test
    fun resultsAreMarkedAsComputerRead() {
        val json = """
            {"response":{"numFound":4840,"start":0,"docs":[
              {"identifier":"synapseml_gutenberg_pride_and_prejudice_by_jane_austen","title":"Pride and Prejudice",
               "creator":"Austen, Jane, 1775-1817","downloads":4142,"language":"English"}
            ]}}
        """.trimIndent()
        val page = LibriVox.parseSearch(json, 1, Source.GUTENBERG_AUDIO)
        assertTrue(page.hasMore)
        val b = page.books.single()
        assertEquals("gutenbergaudio:synapseml_gutenberg_pride_and_prejudice_by_jane_austen", b.id)
        assertEquals("synapseml_gutenberg_pride_and_prejudice_by_jane_austen", b.sourceId)
        assertEquals(Kind.AUDIOBOOK, b.kind)
        assertEquals(Source.GUTENBERG_AUDIO, b.source)
        assertEquals("Jane Austen", b.author)
        assertTrue(b.rights.contains("computer voice"))
        assertEquals("https://archive.org/services/img/synapseml_gutenberg_pride_and_prejudice_by_jane_austen", b.coverUrl)
    }
}
