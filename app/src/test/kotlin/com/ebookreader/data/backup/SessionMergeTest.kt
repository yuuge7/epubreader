package com.ebookreader.data.backup

import com.ebookreader.data.local.entity.BookEntity
import com.ebookreader.data.local.entity.ReadingSessionEntity
import com.ebookreader.domain.model.BookStatsSnapshot
import com.ebookreader.domain.model.HighlightSnapshot
import com.ebookreader.domain.model.SessionSnapshot
import com.ebookreader.domain.model.StatsBackup
import com.ebookreader.domain.model.withBooksRenamed
import com.ebookreader.domain.model.withOthersFrom
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SessionMergeTest {

    private val minute = 60_000L

    private fun row(id: Long, bookId: Long, title: String, from: Long, to: Long) = ReadingSessionEntity(
        id = id, bookId = bookId, bookTitle = title,
        durationSeconds = (to - from) * 60, startedAt = from * minute, timestamp = to * minute,
    )

    private fun sitting(title: String, author: String, from: Long, to: Long, format: String? = null) = SessionSnapshot(
        bookTitle = title, bookAuthor = author, durationSeconds = (to - from) * 60,
        startedAt = from * minute, timestamp = to * minute, bookFormat = format,
    )

    private fun book(id: Long, title: String, author: String, format: String = "EPUB") =
        BookEntity(id = id, title = title, author = author, filePath = "/$id", format = format)

    private fun snapshot(title: String, author: String, format: String = "EPUB", page: Int = 0) = BookStatsSnapshot(
        title = title, author = author, format = format, totalPages = 10, currentPage = page, scrollFraction = 0f,
        progress = 0f, readingStatus = "READING", isFavorite = false, dateAdded = 0, lastRead = null, totalReadingSeconds = 0,
    )

    private fun backup(
        books: List<BookStatsSnapshot> = emptyList(),
        sessions: List<SessionSnapshot> = emptyList(),
        highlights: List<HighlightSnapshot> = emptyList(),
    ) = StatsBackup(0, "1", books, sessions, highlights)

    @Test
    fun `a sitting that went on elsewhere is lengthened, by the new time only`() {
        val merge = mergeSessions(listOf(row(0, 1, "Dune", 0, 30)), listOf(row(7, 1, "Dune", 0, 10)))
        assertTrue(merge.added.isEmpty())
        val longer = merge.extended.single()
        assertEquals(7L, longer.session.id)
        assertEquals(30 * minute, longer.session.timestamp)
        assertEquals(mapOf(1L to 20L * 60), merge.secondsByBook())
    }

    @Test
    fun `an earlier version of a sitting and one already here change nothing`() {
        val here = listOf(row(7, 1, "Dune", 0, 30))
        val merge = mergeSessions(listOf(row(0, 1, "Dune", 0, 10), row(0, 1, "Dune", 0, 30), row(0, 1, "Dune", 5, 20)), here)
        assertTrue(merge.added.isEmpty())
        assertTrue(merge.extended.isEmpty())
    }

    @Test
    fun `of two exports of one sitting in a file, the longer is kept`() {
        val merge = mergeSessions(listOf(row(0, 1, "Dune", 0, 10), row(0, 1, "Dune", 0, 30)), emptyList())
        assertEquals(30 * minute, merge.added.single().timestamp)
    }

    @Test
    fun `a sitting inside the stretch another one is lengthened by is not counted again`() {
        val merge = mergeSessions(listOf(row(0, 1, "Dune", 0, 30), row(0, 1, "Dune", 15, 25)), listOf(row(7, 1, "Dune", 0, 10)))
        assertTrue(merge.added.isEmpty())
        assertEquals(mapOf(1L to 20L * 60), merge.secondsByBook())
    }

    @Test
    fun `a renamed book does not get its history twice`() {
        // Called "Dune" when it was read, and since then renamed on this device.
        val books = listOf(book(1, "Dune Messiah", "Frank Herbert"))
        val here = listOf(row(7, 1, "Dune", 0, 10))
        val incoming = listOf(sitting("Dune", "F. Herbert", 0, 10), sitting("Dune", "F. Herbert", 100, 110))
        val ids = BookMatcher(books, here).resolve(incoming)
        // The sitting both devices have says which book it is; the new one goes with it.
        assertEquals(listOf(1L, 1L), ids)
        val merge = mergeSessions(incoming.zip(ids) { s, id -> row(0, id, s.bookTitle, s.startedAt / minute, s.timestamp / minute) }, here)
        assertEquals(100 * minute, merge.added.single().startedAt)
    }

    @Test
    fun `a book of the same title by someone else stays apart`() {
        val books = listOf(book(1, "Selected Poems", "Auden"))
        val here = listOf(row(7, 1, "Selected Poems", 0, 10))
        val id = BookMatcher(books, here).resolve(listOf(sitting("Selected Poems", "Larkin", 500, 510))).single()
        assertTrue(id < 0)
    }

    @Test
    fun `an epub and a pdf of one book are told apart`() {
        val books = listOf(book(1, "Dune", "Herbert", "EPUB"), book(2, "Dune", "Herbert", "PDF"))
        val matcher = BookMatcher(books, emptyList())
        assertEquals(1L, matcher.exact("dune ", "HERBERT", "EPUB")?.id)
        assertEquals(2L, matcher.exact("Dune", "Herbert", "PDF")?.id)
        assertNull(BookMatcher(books.take(1), emptyList()).exact("Dune", "Herbert", "PDF"))
        assertEquals(listOf(2L, 1L), matcher.resolve(listOf(sitting("Dune", "Herbert", 0, 1, "PDF"), sitting("Dune", "Herbert", 9, 10))))
    }

    @Test
    fun `the sync file keeps the author and the other format this device does not know`() {
        val remote = backup(
            books = listOf(snapshot("Dune", "Herbert", "PDF", page = 5), snapshot("Emma", "Austen")),
            sessions = listOf(sitting("Emma", "Austen", 0, 10, "EPUB")),
            highlights = listOf(HighlightSnapshot("Dune", "Herbert", 1, 2, 3, "x", "", "YELLOW", 1)),
        )
        val local = backup(books = listOf(snapshot("Dune", "Herbert", "PDF", page = 7)), sessions = listOf(sitting("Emma", "", 0, 10)))
        val merged = local.withOthersFrom(remote)
        assertEquals(listOf(7, 0), merged.books.map { it.currentPage })
        assertEquals(remote.sessions, merged.sessions)
        // The PDF here has no highlights to put in place of the other device's.
        assertEquals(remote.highlights, merged.highlights)
    }

    @Test
    fun `a renamed book's history follows it in a restore`() {
        val renamed = backup(
            books = listOf(snapshot("Dune", "Herbert"), snapshot("Emma", "Austen")),
            sessions = listOf(sitting("Dune", "Herbert", 0, 10)),
        ).withBooksRenamed { title, _, _ -> if (title == "Dune") "Arrakis" to "F. Herbert" else null }
        assertEquals(listOf("Arrakis", "Emma"), renamed.books.map { it.title })
        assertEquals("F. Herbert", renamed.sessions.single().bookAuthor)
    }

    @Test
    fun `a number that is no number does not stop the file being written`() {
        val odd = backup(books = listOf(snapshot("Dune", "Herbert").copy(progress = Float.NaN, scrollFraction = Float.POSITIVE_INFINITY)))
        val book = StatsBackupCodec.decode(StatsBackupCodec.encode(odd)).books.single()
        assertEquals(0f, book.progress, 0f)
        assertEquals(0f, book.scrollFraction, 0f)
    }
}
