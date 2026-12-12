package com.ebookreader.data.convert

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** Hostile or mislabelled input to the text converters: refused or rendered harmlessly. */
class TextSafetyTest {

    @Before
    fun base64() {
        Fb2Converter.decodeBase64 = { java.util.Base64.getMimeDecoder().decode(it) }
    }

    @Test(expected = IllegalArgumentException::class)
    fun `a binary file renamed txt is refused`() {
        TxtConverter.convert(byteArrayOf(0x50, 0x4B, 0x03, 0x04, 0, 0, 0x08, 0), "x")
    }

    @Test(expected = IllegalArgumentException::class)
    fun `text full of control characters is refused`() {
        requireText(ByteArray(200) { if (it % 10 == 0) 0x01 else 'a'.code.toByte() })
    }

    @Test
    fun `ordinary and UTF-16 text pass`() {
        requireText("Tabs\tand\r\nnewlines and form feeds\u000C are text.".toByteArray())
        requireText(byteArrayOf(0xFF.toByte(), 0xFE.toByte(), 'h'.code.toByte(), 0, 'i'.code.toByte(), 0))
        requireText(ByteArray(0))
    }

    @Test
    fun `deeply nested markdown quotes do not overflow the stack`() {
        val md = "# Deep\n\n" + ">".repeat(20_000) + " bottom\n"
        val book = MarkdownConverter.convert(md.toByteArray(), "x")
        val body = book.chapters.joinToString { it.body }
        assertTrue(body.contains("bottom"))
        assertTrue(body.split("<blockquote>").size - 1 <= 16)
    }

    @Test
    fun `script links in markdown become plain text`() {
        val html = MarkdownConverter.inline("[click](javascript:alert`1`) [data](DATA:text/html,x) [ok](https://example.org) [mail](mailto:a@b.c) [rel](notes.html)")
        assertFalse(html, html.contains("javascript:", ignoreCase = true))
        assertFalse(html, html.contains("data:", ignoreCase = true))
        assertTrue(html, html.contains("<a href=\"https://example.org\">ok</a>"))
        assertTrue(html, html.contains("<a href=\"mailto:a@b.c\">mail</a>"))
        assertTrue(html, html.contains("<a href=\"notes.html\">rel</a>"))
        assertTrue(html, html.startsWith("click "))
    }

    @Test
    fun `an fb2 title with inline markup is read whole`() {
        val fb2 = """<?xml version="1.0" encoding="utf-8"?>
            <FictionBook xmlns="http://www.gribuser.ru/xml/fictionbook/2.0">
              <description><title-info>
                <author><first-name>Anna <emphasis>A.</emphasis></first-name><last-name>Writer</last-name></author>
                <book-title>The <emphasis>Marked</emphasis> Title</book-title>
              </title-info></description>
              <body><section><title><p>One</p></title><p>Text.</p></section></body>
            </FictionBook>""".trimIndent()
        val book = Fb2Converter.convert(fb2.toByteArray(), "fallback")
        assertEquals("The Marked Title", book.title)
        assertEquals("Anna A. Writer", book.author)
        assertEquals("One", book.chapters.single().title)
    }

    @Test(timeout = 5_000)
    fun `a truncated fb2 ends instead of looping`() {
        val fb2 = """<?xml version="1.0" encoding="utf-8"?>
            <FictionBook xmlns="http://www.gribuser.ru/xml/fictionbook/2.0">
              <description><title-info><book-title>Cut""".trimIndent()
        runCatching { Fb2Converter.convert(fb2.toByteArray(), "fallback") }
    }
}
