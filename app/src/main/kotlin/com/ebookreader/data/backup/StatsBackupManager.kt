package com.ebookreader.data.backup

import androidx.room.withTransaction
import com.ebookreader.BuildConfig
import com.ebookreader.data.epub.ChapterLayoutMigrator
import com.ebookreader.data.local.AppDatabase
import com.ebookreader.domain.model.ChapterLayout
import com.ebookreader.data.local.dao.BookDao
import com.ebookreader.data.local.dao.HighlightDao
import com.ebookreader.data.local.entity.HighlightEntity
import com.ebookreader.domain.model.HighlightColor
import com.ebookreader.domain.model.HighlightSnapshot
import com.ebookreader.data.local.dao.ReadingSessionDao
import com.ebookreader.data.local.entity.BookEntity
import com.ebookreader.data.local.entity.ReadingSessionEntity
import com.ebookreader.data.repository.ProgressResets
import com.ebookreader.domain.model.BookStatsSnapshot
import com.ebookreader.domain.model.ReadingStatus
import com.ebookreader.domain.model.SessionSnapshot
import com.ebookreader.domain.model.StatsBackup
import com.ebookreader.domain.model.StatsImportMode
import com.ebookreader.domain.model.StatsImportResult
import com.ebookreader.domain.model.bookMatchKey
import java.util.Date
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Builds and applies stats backups.
 *
 * Books are matched across devices by title + author ([bookMatchKey]); row ids are local
 * and worthless in a file. Sessions whose book is not in the library still get imported —
 * the sessions table has no foreign key precisely so history outlives the book — and are
 * filed under a stable synthetic id so the leaderboards still group them by title.
 */
@Singleton
class StatsBackupManager @Inject constructor(
    private val database: AppDatabase,
    private val bookDao: BookDao,
    private val sessionDao: ReadingSessionDao,
    private val highlightDao: HighlightDao,
    private val layouts: ChapterLayoutMigrator,
    private val resets: ProgressResets,
) {

    suspend fun export(): StatsBackup {
        // Positions leave in the current numbering, whatever state the library is in.
        layouts.migrateAll()
        val books = bookDao.getAllBooksOnce()
        val booksById = books.associateBy { it.id }
        val sessions = sessionDao.getAllSessionsOnce()

        return StatsBackup(
            exportedAt = Date().time,
            appVersion = BuildConfig.VERSION_NAME,
            books = books.map { it.toSnapshot() },
            sessions = sessions.map { session ->
                val book = booksById[session.bookId]
                SessionSnapshot(
                    // Pre-v4 rows have a blank snapshotted title; fall back to the live book.
                    bookTitle = session.bookTitle.ifBlank { book?.title ?: UNKNOWN_TITLE },
                    bookAuthor = book?.author.orEmpty(),
                    durationSeconds = session.durationSeconds,
                    startedAt = session.startedAt,
                    timestamp = session.timestamp,
                    bookFormat = book?.format,
                )
            },
            highlights = highlightDao.getAllOnce().mapNotNull { h ->
                val book = booksById[h.bookId] ?: return@mapNotNull null
                HighlightSnapshot(
                    bookTitle = book.title,
                    bookAuthor = book.author,
                    chapterIndex = h.chapterIndex,
                    startOffset = h.startOffset,
                    endOffset = h.endOffset,
                    text = h.text,
                    note = h.note,
                    color = h.toDomain().color.name,
                    createdAt = h.createdAt,
                    chapterLayout = book.chapterLayout,
                )
            },
        )
    }

    /**
     * @param restoreProgress also puts each matched book back where the backup left it —
     *   but only when the backup is the more recent of the two, so a merge can never
     *   rewind progress made on this device.
     */
    suspend fun import(
        backup: StatsBackup,
        mode: StatsImportMode,
        restoreProgress: Boolean
    ): StatsImportResult {
        // A file from before chapters followed the spine numbers them the old way. The
        // books here are brought to the current numbering first, and the file's numbers
        // are carried over to it, book by book.
        layouts.migrateAll()
        val legacy = HashMap<Long, IntArray?>()
        suspend fun mapLegacy(localId: Long, index: Int): Int {
            // getOrPut would read a book with no map again for every snapshot.
            if (localId !in legacy) legacy[localId] = layouts.legacyMap(localId)
            val map = legacy[localId] ?: return index
            return if (map.isEmpty()) index else map[index.coerceIn(0, map.size - 1)]
        }
        val matcher = BookMatcher(bookDao.getAllBooksOnce(), emptyList())
        val mappedBooks = backup.books.map { snapshot ->
            val local = matcher.exact(snapshot.title, snapshot.author, snapshot.format)
            if (snapshot.chapterLayout != null || local == null || local.format != "EPUB") snapshot
            else snapshot.copy(currentPage = mapLegacy(local.id, snapshot.currentPage), chapterLayout = ChapterLayout.CURRENT)
        }
        val mappedHighlights = backup.highlights.map { h ->
            val local = matcher.exact(h.bookTitle, h.bookAuthor, "EPUB")
            if (h.chapterLayout != null || local == null) h
            else h.copy(chapterIndex = mapLegacy(local.id, h.chapterIndex), chapterLayout = ChapterLayout.CURRENT)
        }
        return applyImport(backup.copy(books = mappedBooks, highlights = mappedHighlights), mode, restoreProgress)
    }

    private suspend fun applyImport(
        backup: StatsBackup,
        mode: StatsImportMode,
        restoreProgress: Boolean
    ): StatsImportResult = database.withTransaction {
        val localBooks = bookDao.getAllBooksOnce()
        val liveTitles = localBooks.associate { it.id to it.title }
        // Pre-v4 rows have no title of their own.
        val history = sessionDao.getAllSessionsOnce()
            .map { if (it.bookTitle.isBlank()) it.copy(bookTitle = liveTitles[it.bookId].orEmpty()) else it }
        val matcher = BookMatcher(localBooks, history)

        // Resolve every incoming session to a book id before anything is written, so
        // duplicate detection and the per-book totals below agree on the same ids.
        val resolved = backup.sessions.zip(matcher.resolve(backup.sessions)) { session, bookId ->
            ReadingSessionEntity(
                bookId = bookId,
                bookTitle = session.bookTitle.ifBlank { UNKNOWN_TITLE },
                durationSeconds = session.durationSeconds,
                startedAt = session.startedAt,
                timestamp = session.timestamp
            )
        }

        val merge = when (mode) {
            StatsImportMode.REPLACE -> {
                sessionDao.deleteAllSessions()
                // Two exports of the same history can still overlap inside one file.
                mergeSessions(resolved, emptyList())
            }

            StatsImportMode.MERGE -> mergeSessions(resolved, history)
        }
        if (merge.added.isNotEmpty()) sessionDao.insertSessions(merge.added)
        merge.extended.forEach { sessionDao.extendSession(it.session.id, it.session.durationSeconds, it.session.timestamp) }
        val taken = merge.added.size + merge.extended.size

        // Two copies of a book look the same in the file; the one read last speaks for them.
        val snapshots = backup.books.sortedBy { it.lastRead ?: 0L }
            .associateBy { bookMatchKey(it.title, it.author) to it.format }.values
        val matched = snapshots.mapNotNull { snapshot ->
            matcher.exact(snapshot.title, snapshot.author, snapshot.format)?.let { it to snapshot }
        }

        val newSeconds = merge.secondsByBook()
        when (mode) {
            // The backup is the whole truth: a book it never heard of has no time on it.
            StatsImportMode.REPLACE -> {
                val fromFile = matched.associate { (book, snapshot) -> book.id to snapshot.totalReadingSeconds }
                localBooks.forEach { book ->
                    bookDao.setReadingSeconds(book.id, (fromFile[book.id] ?: newSeconds[book.id] ?: 0L).coerceAtLeast(0L))
                }
            }

            // Only the time that was actually new may move a running total.
            StatsImportMode.MERGE -> newSeconds.forEach { (bookId, seconds) ->
                if (bookId > 0) bookDao.addReadingSeconds(bookId, seconds)
            }
        }

        if (restoreProgress) {
            matched.forEach { (local, snapshot) ->
                if (mode == StatsImportMode.REPLACE || snapshot.isNewerThan(local)) {
                    bookDao.restoreProgress(
                        bookId = local.id,
                        page = snapshot.currentPage.coerceAtLeast(0),
                        scrollFraction = snapshot.scrollFraction.coerceIn(0f, 1f),
                        progress = snapshot.progress.coerceIn(0f, 1f),
                        status = snapshot.safeStatus(),
                        lastRead = snapshot.lastRead,
                        isFavorite = snapshot.isFavorite,
                        positionLabel = snapshot.positionLabel,
                    )
                }
            }
        }

        StatsImportResult(
            sessionsImported = taken,
            sessionsSkipped = resolved.size - taken,
            booksMatched = matched.size,
            booksUnmatched = snapshots.size - matched.size,
            highlightsImported = importHighlights(backup.highlights, localBooks, matcher),
        )
    }

    /**
     * Adds the highlights of books in this library that it does not have yet: the same
     * book, chapter and span is the same highlight. A highlight here is never changed or
     * removed by an import; the device it was made on is where it is edited.
     */
    private suspend fun importHighlights(incoming: List<HighlightSnapshot>, localBooks: List<BookEntity>, matcher: BookMatcher): Int {
        if (incoming.isEmpty()) return 0
        // By title and author, as the file has it: with two copies of a book here, one
        // copy's highlights came back from the sync file as new ones for the other.
        val keys = localBooks.associate { it.id to bookMatchKey(it.title, it.author) }
        val existing = highlightDao.getAllOnce().mapTo(HashSet()) { Triple(keys[it.bookId], it.chapterIndex, it.startOffset to it.endOffset) }
        var added = 0
        incoming.forEach { h ->
            val bookId = matcher.exact(h.bookTitle, h.bookAuthor, "EPUB")?.id ?: return@forEach
            if (existing.add(Triple(keys[bookId], h.chapterIndex, h.startOffset to h.endOffset))) {
                highlightDao.insert(
                    HighlightEntity(
                        bookId = bookId,
                        chapterIndex = h.chapterIndex,
                        startOffset = h.startOffset,
                        endOffset = h.endOffset,
                        text = h.text,
                        note = h.note,
                        color = (HighlightColor.entries.firstOrNull { it.name == h.color } ?: HighlightColor.YELLOW).ordinal,
                        createdAt = h.createdAt.takeIf { it > 0 } ?: Date().time,
                    )
                )
                added++
            }
        }
        return added
    }

    private fun BookEntity.toSnapshot() = BookStatsSnapshot(
        title = title,
        author = author,
        format = format,
        totalPages = totalPages,
        currentPage = currentPage,
        scrollFraction = scrollFraction,
        progress = progress,
        readingStatus = readingStatus,
        isFavorite = isFavorite,
        dateAdded = dateAdded,
        lastRead = lastRead,
        totalReadingSeconds = totalReadingSeconds,
        positionLabel = positionLabel,
        chapterLayout = chapterLayout,
    )

    private fun BookStatsSnapshot.isNewerThan(local: BookEntity): Boolean {
        val theirs = lastRead ?: return false
        // Marked unread here since: a place from before that must not come back.
        val ours = local.lastRead ?: resets.at(local.id) ?: return true
        return theirs > ours
    }

    private fun BookStatsSnapshot.safeStatus(): String =
        ReadingStatus.entries.firstOrNull { it.name == readingStatus }?.name
            ?: ReadingStatus.READING.name

    private companion object {
        const val UNKNOWN_TITLE = "Unknown Book"
    }
}
