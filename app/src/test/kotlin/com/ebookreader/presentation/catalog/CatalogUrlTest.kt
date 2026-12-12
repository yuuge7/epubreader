package com.ebookreader.presentation.catalog

import com.ebookreader.presentation.catalog.CatalogViewModel.Companion.catalogKey
import com.ebookreader.presentation.catalog.CatalogViewModel.Companion.normalizeCatalogUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CatalogUrlTest {

    @Test
    fun `a bare host gets https`() {
        assertEquals("https://m.gutenberg.org/ebooks.opds/", normalizeCatalogUrl("  m.gutenberg.org/ebooks.opds/ "))
    }

    @Test
    fun `scheme and host are lower-cased, the path is kept`() {
        assertEquals("http://example.org/OPDS", normalizeCatalogUrl("HTTP://Example.ORG/OPDS"))
    }

    @Test
    fun `anything but http(s) with a real host is refused`() {
        assertNull(normalizeCatalogUrl(""))
        assertNull(normalizeCatalogUrl("catalog"))
        assertNull(normalizeCatalogUrl("ftp://example.org/feed"))
        assertNull(normalizeCatalogUrl("file:///sdcard/feed.xml"))
        assertNull(normalizeCatalogUrl("javascript:alert(1)"))
        assertNull(normalizeCatalogUrl("https://exa mple.org"))
    }

    @Test
    fun `the same catalogue under another spelling has the same key`() {
        val key = catalogKey("https://standardebooks.org/feeds/opds")
        assertEquals(key, catalogKey("http://StandardEbooks.org/feeds/opds/"))
        assertEquals(key, catalogKey(" https://standardebooks.org/feeds/opds "))
    }

    @Test
    fun `a different path is a different catalogue`() {
        assertEquals(false, catalogKey("https://a.org/x") == catalogKey("https://a.org/y"))
    }
}
