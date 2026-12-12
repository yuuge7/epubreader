package com.ebookreader.data.convert

import org.junit.Assert.assertEquals
import org.junit.Test

class ComicEntryNamesTest {

    @Test
    fun `rar names become safe zip names`() {
        assertEquals("ch1/p01.jpg", ComicArchives.safeEntryName("ch1\\p01.jpg"))
        assertEquals("evil.jpg", ComicArchives.safeEntryName("../../evil.jpg"))
        assertEquals("a/b.jpg", ComicArchives.safeEntryName("/a/./b.jpg"))
        assertEquals("page", ComicArchives.safeEntryName(".."))
    }

    @Test
    fun `a name the zip already holds gets a number`() {
        assertEquals("p1.jpg", ComicArchives.uniqueEntryName("p1.jpg", emptySet()))
        assertEquals("p1 (2).jpg", ComicArchives.uniqueEntryName("p1.jpg", setOf("p1.jpg")))
        assertEquals("P1 (3).JPG", ComicArchives.uniqueEntryName("P1.JPG", setOf("p1.jpg", "p1 (2).jpg")))
        assertEquals("dir.v2/page (2)", ComicArchives.uniqueEntryName("dir.v2/page", setOf("dir.v2/page")))
    }
}
