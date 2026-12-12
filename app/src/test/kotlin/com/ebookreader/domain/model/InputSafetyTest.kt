package com.ebookreader.domain.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class InputSafetyTest {

    @Test
    fun `series numbers as people type them`() {
        assertEquals(3f, parseSeriesIndex(" 3 "))
        assertEquals(2.5f, parseSeriesIndex("2.5"))
        assertEquals(2.5f, parseSeriesIndex("2,5"))
        assertEquals(0f, parseSeriesIndex("0"))
    }

    @Test
    fun `numbers that break sorting and labels are refused`() {
        listOf("", "abc", "NaN", "Infinity", "-1", "1e9", "100000").forEach {
            assertNull(it, parseSeriesIndex(it))
        }
    }

    @Test
    fun `spreadsheet formulas in titles stay text`() {
        assertEquals("'=HYPERLINK(\"x\")".let { "\"" + it.replace("\"", "\"\"") + "\"" }, SessionsCsv.quote("=HYPERLINK(\"x\")"))
        assertEquals("'+1", SessionsCsv.quote("+1"))
        assertEquals("'-2", SessionsCsv.quote("-2"))
        assertEquals("'@SUM(A1)", SessionsCsv.quote("@SUM(A1)"))
        assertEquals("Plain", SessionsCsv.quote("Plain"))
    }

    @Test
    fun `search finds a phrase across a line break and ignores soft hyphens`() {
        val shy = Char(0xAD)
        val text = "It was the best\n   of times, the wor${shy}st of times"
        val hits = TextFinder.findAll(text, "best of times")
        assertEquals(1, hits.size)
        assertEquals("best\n   of times", text.substring(hits[0].first, hits[0].last + 1))
        val worst = TextFinder.findAll(text, "worst")
        assertEquals(1, worst.size)
        assertEquals("wor${shy}st", text.substring(worst[0].first, worst[0].last + 1))
    }
}
