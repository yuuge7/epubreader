package com.ebookreader.data.epub

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class InsertIntoHeadTest {

    private val tag = "<meta name=\"x\">"

    @Test
    fun `plain head gets the markup right after it`() {
        assertEquals(
            "<html><head>\n$tag<title>t</title></head></html>",
            insertIntoHead("<html><head><title>t</title></head></html>", tag)
        )
    }

    @Test
    fun `head with attributes is still the head`() {
        val out = insertIntoHead("<html><head profile=\"p\"><title>t</title></head></html>", tag)
        assertEquals("<html><head profile=\"p\">\n$tag<title>t</title></head></html>", out)
    }

    @Test
    fun `tag case does not matter`() {
        assertTrue(insertIntoHead("<HTML><HEAD></HEAD></HTML>", tag).startsWith("<HTML><HEAD>\n$tag"))
    }

    @Test
    fun `a header element is not mistaken for the head`() {
        val html = "<body><header>h</header></body>"
        assertEquals("<html><head>$tag</head><body>$html</body></html>", insertIntoHead(html, tag))
    }

    @Test
    fun `only the first head is touched`() {
        val out = insertIntoHead("<head></head><head></head>", tag)
        assertEquals("<head>\n$tag</head><head></head>", out)
    }

    @Test
    fun `a head written inside a comment is not the head`() {
        // The CSP bypass: the policy went into the comment and the book's scripts ran.
        val html = "<html><!-- <head> --><head><title>t</title></head><body/></html>"
        assertEquals("<html><!-- <head> --><head>\n$tag<title>t</title></head><body/></html>", insertIntoHead(html, tag))
    }

    @Test
    fun `heads in cdata, scripts and titles are skipped as well`() {
        val html = "<html><![CDATA[<head>]]><script>'<head>'</script><head></head></html>"
        assertTrue(insertIntoHead(html, tag).endsWith("<head>\n$tag</head></html>"))
    }

    @Test
    fun `an unclosed comment hides everything after it`() {
        val html = "<!-- <head></head>"
        assertEquals("<html><head>$tag</head><body>$html</body></html>", insertIntoHead(html, tag))
    }

    @Test
    fun `the end of the head is not taken from a comment inside it`() {
        val html = "<head><!-- </head> --><style/></head><body/>"
        assertEquals("<head><!-- </head> --><style/>$tag\n</head><body/>", insertAtEndOfHead(html, tag))
    }

    @Test
    fun `self-closed scripts and styles hide nothing`() {
        val html = "<head><script src=\"a.js\"/><style /></head><body><title>x</title></body>"
        assertEquals("<head><script src=\"a.js\"/><style />$tag\n</head><body><title>x</title></body>", insertAtEndOfHead(html, tag))
    }
}
