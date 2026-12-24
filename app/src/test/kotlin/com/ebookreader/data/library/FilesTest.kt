package com.ebookreader.data.library

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class FilesTest {

    @Test
    fun `a long name is cut by its bytes and keeps its extension`() {
        val name = "書".repeat(120) + ".epub"
        val capped = capFileName(name)
        assertTrue(capped.toByteArray().size <= 200)
        assertTrue(capped.endsWith("書.epub"))
        assertEquals("Dune.epub", capFileName("Dune.epub"))
    }

    @Test
    fun `a letter of two code units is not cut in half`() {
        val capped = capFileName("a" + "𝔘".repeat(80) + ".pdf")
        assertEquals(capped, capped.toByteArray().decodeToString())
        assertTrue(capped.endsWith(".pdf"))
    }

    @Test
    fun `reading stops at the limit`() {
        val bytes = ByteArray(200_000) { it.toByte() }
        assertArrayEquals(bytes, bytes.inputStream().readAtMost(200_000))
        assertThrows(IllegalArgumentException::class.java) { bytes.inputStream().readAtMost(199_999) }
    }
}
