package com.ebookreader.data.epub

/*
 * The text a reader actually sees in a chapter, without a DOM: one pass over the markup
 * that drops tags, the head, scripts, styles and comments and turns character references
 * into the characters they stand for. Used to weigh chapters, to fill the search index,
 * to search inside a book and to read it aloud, so it has to be cheap and not allocate
 * more than the text it returns.
 */

/** Elements whose content is never shown as text. */
private val HiddenElements = listOf("head", "script", "style")

/** Elements that end a run of text, so words either side do not run together. */
private val BreakingElements = setOf(
    "p", "div", "br", "li", "ul", "ol", "dd", "dt", "dl", "tr", "td", "th", "table",
    "h1", "h2", "h3", "h4", "h5", "h6", "blockquote", "section", "article", "aside",
    "header", "footer", "figure", "figcaption", "hr", "pre", "body",
)

/** The named references of HTML 4, and the letters of Central Europe from HTML 5. */
private val NamedEntities: Map<String, Int> = buildMap {
    fun run(first: Int, names: String) = names.split(' ').forEachIndexed { i, name -> put(name, first + i) }
    run(
        160,
        "nbsp iexcl cent pound curren yen brvbar sect uml copy ordf laquo not shy reg macr " +
            "deg plusmn sup2 sup3 acute micro para middot cedil sup1 ordm raquo frac14 frac12 frac34 iquest " +
            "Agrave Aacute Acirc Atilde Auml Aring AElig Ccedil Egrave Eacute Ecirc Euml Igrave Iacute Icirc Iuml " +
            "ETH Ntilde Ograve Oacute Ocirc Otilde Ouml times Oslash Ugrave Uacute Ucirc Uuml Yacute THORN szlig " +
            "agrave aacute acirc atilde auml aring aelig ccedil egrave eacute ecirc euml igrave iacute icirc iuml " +
            "eth ntilde ograve oacute ocirc otilde ouml divide oslash ugrave uacute ucirc uuml yacute thorn yuml",
    )
    run(913, "Alpha Beta Gamma Delta Epsilon Zeta Eta Theta Iota Kappa Lambda Mu Nu Xi Omicron Pi Rho")
    run(931, "Sigma Tau Upsilon Phi Chi Psi Omega")
    run(945, "alpha beta gamma delta epsilon zeta eta theta iota kappa lambda mu nu xi omicron pi rho sigmaf")
    run(963, "sigma tau upsilon phi chi psi omega")
    putAll(
        mapOf(
            "amp" to 38, "lt" to 60, "gt" to 62, "quot" to 34, "apos" to 39,
            "OElig" to 338, "oelig" to 339, "Scaron" to 352, "scaron" to 353, "Yuml" to 376, "fnof" to 402,
            "circ" to 710, "tilde" to 732, "ensp" to 8194, "emsp" to 8195, "thinsp" to 8201,
            "zwnj" to 8204, "zwj" to 8205, "lrm" to 8206, "rlm" to 8207, "ndash" to 8211, "mdash" to 8212,
            "lsquo" to 8216, "rsquo" to 8217, "sbquo" to 8218, "ldquo" to 8220, "rdquo" to 8221, "bdquo" to 8222,
            "dagger" to 8224, "Dagger" to 8225, "bull" to 8226, "hellip" to 8230, "permil" to 8240,
            "prime" to 8242, "Prime" to 8243, "lsaquo" to 8249, "rsaquo" to 8250, "oline" to 8254, "frasl" to 8260,
            "euro" to 8364, "trade" to 8482, "larr" to 8592, "uarr" to 8593, "rarr" to 8594, "darr" to 8595,
            "minus" to 8722, "infin" to 8734, "asymp" to 8776, "ne" to 8800, "le" to 8804, "ge" to 8805,
            "Abreve" to 258, "abreve" to 259, "Aogon" to 260, "aogon" to 261, "Cacute" to 262, "cacute" to 263,
            "Ccaron" to 268, "ccaron" to 269, "Dcaron" to 270, "dcaron" to 271, "Dstrok" to 272, "dstrok" to 273,
            "Eogon" to 280, "eogon" to 281, "Ecaron" to 282, "ecaron" to 283, "Lstrok" to 321, "lstrok" to 322,
            "Nacute" to 323, "nacute" to 324, "Ncaron" to 327, "ncaron" to 328, "Odblac" to 336, "odblac" to 337,
            "Rcaron" to 344, "rcaron" to 345, "Sacute" to 346, "sacute" to 347, "Scedil" to 350, "scedil" to 351,
            "Tcedil" to 354, "tcedil" to 355, "Tcaron" to 356, "tcaron" to 357, "Uring" to 366, "uring" to 367,
            "Udblac" to 368, "udblac" to 369, "Zacute" to 377, "zacute" to 378, "Zdot" to 379, "zdot" to 380,
            "Zcaron" to 381, "zcaron" to 382,
        )
    )
}

/**
 * What the references 128 to 159 mean: control characters by the letter of the standard,
 * but every browser reads them as Windows-1252, and old books write their dashes so.
 */
private val Windows1252 = intArrayOf(
    0x20AC, 0xFFFD, 0x201A, 0x0192, 0x201E, 0x2026, 0x2020, 0x2021, 0x02C6, 0x2030, 0x0160, 0x2039, 0x0152, 0xFFFD, 0x017D, 0xFFFD,
    0xFFFD, 0x2018, 0x2019, 0x201C, 0x201D, 0x2022, 0x2013, 0x2014, 0x02DC, 0x2122, 0x0161, 0x203A, 0x0153, 0xFFFD, 0x017E, 0x0178,
)

/** Takes characters one at a time without boxing them, which a (Char) -> Unit would. */
internal fun interface CharSink {
    fun accept(c: Char)
}

/**
 * Feeds the visible characters of [html] to [sink], in order. Block-level tags become a
 * single '\n' so paragraphs stay apart; a line break in the markup becomes a space and other
 * whitespace is passed through as it is.
 */
internal fun scanVisibleText(html: String, sink: CharSink) {
    var i = 0
    val end = html.length
    while (i < end) {
        val c = html[i]
        when {
            html.startsWith("<!--", i) -> i = html.indexOf("-->", i + 4).let { if (it < 0) end else it + 3 }
            // Only a letter, "/", "!" or "?" after it makes a tag; "a < b" and "<3" are text.
            c == '<' && !html.startsTag(i) -> { sink.accept(c); i++ }
            c == '<' -> {
                val close = html.indexOf('>', i + 1)
                // XHTML may close such an element in its own tag: there is nothing to skip then.
                val hidden = if (close > 0 && html[close - 1] == '/') null
                else HiddenElements.firstOrNull { html.opensElement(i, it) }
                if (close < 0) {
                    i = end
                } else {
                    if (html.isBreakingTag(i)) sink.accept('\n')
                    i = close + 1
                }
                if (hidden != null && i < end) {
                    val closing = html.indexOf("</$hidden", i, ignoreCase = true)
                    i = if (closing < 0) end else html.indexOf('>', closing).let { if (it < 0) end else it + 1 }
                }
            }
            c == '&' -> {
                val after = html.entityEnd(i)
                val code = if (after == null) -1 else html.decodeEntity(i + 1, after - 1)
                if (after == null || code < 0) {
                    // Not a reference, or one nobody knows: shown as it is written.
                    sink.accept('&'); i++
                } else {
                    if (code <= 0xFFFF) sink.accept(code.toChar())
                    else {
                        sink.accept(Character.highSurrogate(code))
                        sink.accept(Character.lowSurrogate(code))
                    }
                    i = after
                }
            }
            // A line break in the markup is only a space: books wrap their source at 80
            // columns, mid-paragraph. Only block tags make the '\n' that ends a paragraph.
            c == '\n' || c == '\r' -> { sink.accept(' '); i++ }
            else -> { sink.accept(c); i++ }
        }
    }
}

/**
 * Roughly how many characters a reader sees in [html]; whitespace does not count. Only
 * used to weigh chapters against each other, so rough is enough.
 */
internal fun visibleTextLength(html: String): Int {
    var count = 0
    scanVisibleText(html) { c -> if (!c.isWhitespace()) count++ }
    return count
}

/**
 * The visible text of [html] with runs of whitespace collapsed: spaces within a
 * paragraph, a single '\n' between paragraphs.
 */
internal fun visibleText(html: String): String {
    val out = StringBuilder(html.length / 2)
    var pendingSpace = false
    var pendingBreak = false
    scanVisibleText(html) { c ->
        when {
            c == '\n' -> pendingBreak = true
            c.isWhitespace() -> pendingSpace = true
            c == '\u00AD' -> Unit
            else -> {
                if (out.isNotEmpty()) {
                    if (pendingBreak) out.append('\n') else if (pendingSpace) out.append(' ')
                }
                pendingSpace = false
                pendingBreak = false
                out.append(c)
            }
        }
    }
    return out.toString()
}

/** Whether a start tag for [name] (and not, say, <header> for "head") begins at [at]. */
private fun String.opensElement(at: Int, name: String): Boolean {
    val after = at + 1 + name.length
    return regionMatches(at + 1, name, 0, name.length, ignoreCase = true) &&
        (after >= length || !this[after].isLetterOrDigit())
}

/**
 * Whether the tag starting at [at] (start or end tag) is one of [BreakingElements],
 * checked in place: this runs for every tag of every chapter when a book opens.
 */
private fun String.isBreakingTag(at: Int): Boolean {
    var k = at + 1
    if (k < length && this[k] == '/') k++
    val start = k
    while (k < length && this[k].isLetterOrDigit()) k++
    val nameLength = k - start
    return nameLength > 0 && BreakingElements.any {
        it.length == nameLength && regionMatches(start, it, 0, nameLength, ignoreCase = true)
    }
}

/** Whether the '<' at [at] opens a tag, a comment or a declaration, as an HTML parser sees it. */
private fun String.startsTag(at: Int): Boolean {
    val next = if (at + 1 < length) this[at + 1] else return false
    return next in 'a'..'z' || next in 'A'..'Z' || next == '/' || next == '!' || next == '?'
}

/** The longest reference taken for one, "&" and ";" aside. */
private const val MAX_ENTITY_LENGTH = 11

/** Just past the ";" of a character reference starting at [at], or null if there is none. */
private fun String.entityEnd(at: Int): Int? {
    // Looks only as far as a reference can reach: a book full of bare "&" with no ";" after
    // them would otherwise be searched to its end for each one.
    for (k in at + 1..minOf(at + 1 + MAX_ENTITY_LENGTH, length - 1)) {
        val c = this[k]
        if (c == ';') return if (k >= at + 2) k + 1 else null
        if (!c.isLetterOrDigit() && c != '#') return null
    }
    return null
}

/**
 * The code point for the reference body between [from] and [to] (exclusive), "#8212" or
 * "mdash"; -1 for a name nobody knows. A number that is no character is U+FFFD.
 */
private fun String.decodeEntity(from: Int, to: Int): Int {
    if (this[from] != '#') return NamedEntities[substring(from, to)] ?: -1
    val hex = from + 1 < to && (this[from + 1] == 'x' || this[from + 1] == 'X')
    val digits = substring(if (hex) from + 2 else from + 1, to)
    if (digits.isEmpty()) return -1
    val code = digits.toIntOrNull(if (hex) 16 else 10) ?: return 0xFFFD
    return when {
        code in 0x80..0x9F -> Windows1252[code - 0x80]
        code <= 0 || code > 0x10FFFF || code in 0xD800..0xDFFF -> 0xFFFD
        else -> code
    }
}
