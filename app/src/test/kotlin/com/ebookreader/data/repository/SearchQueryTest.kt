package com.ebookreader.data.repository

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SearchQueryTest {

    @Test
    fun `operators typed in capitals are words`() {
        assertEquals("cats and dogs*", ftsMatchQuery("cats AND dogs"))
        assertEquals("not*", ftsMatchQuery("NOT"))
        assertEquals("near or far*", ftsMatchQuery("NEAR OR FAR"))
        assertNull(ftsMatchQuery("\" * -"))
    }

    @Test
    fun `the library search knows letter case and accents beyond English, and no wildcards`() {
        assertTrue(matchesSearch("ВОЙНА", "Война и мир", "Толстой"))
        assertTrue(matchesSearch("bronte", "Jane Eyre", "Charlotte Brontë"))
        assertTrue(matchesSearch("100%", "100% Wool", ""))
        assertFalse(matchesSearch("%", "Dune", "Herbert"))
        assertFalse(matchesSearch("_", "Dune", "Herbert"))
    }
}
