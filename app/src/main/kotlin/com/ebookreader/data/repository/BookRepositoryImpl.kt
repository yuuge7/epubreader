package com.ebookreader.data.repository

import android.content.Context
import androidx.room.withTransaction
import com.ebookreader.data.local.AppDatabase
import com.ebookreader.data.epub.EpubParser
import com.ebookreader.data.local.dao.BookDao
import com.ebookreader.data.local.dao.BookTextDao
import com.ebookreader.data.local.dao.BookmarkDao
import com.ebookreader.data.local.dao.ReadingSessionDao
import com.ebookreader.data.local.entity.BookEntity
import com.ebookreader.data.local.entity.BookmarkEntity
import com.ebookreader.data.local.entity.ReadingSettingsCodec
import com.ebookreader.data.local.entity.ReadingSessionEntity
import com.ebookreader.data.local.entity.toColumn
import com.ebookreader.domain.model.*
import com.ebookreader.domain.repository.BookRepository
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Date
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class BookRepositoryImpl @Inject constructor(
    private val database: AppDatabase,
    private val bookDao: BookDao,
    private val bookmarkDao: BookmarkDao,
    private val readingSessionDao: ReadingSessionDao,
    private val bookTextDao: BookTextDao,
    private val epubParser: EpubParser,
    private val resets: ProgressResets,
    @param:ApplicationContext private val context: Context
) : BookRepository {

    /** Sorted here rather than in SQL: the keys include derived ones, like progress. */
    override fun getAllBooks(sortOption: SortOption, descending: Boolean): Flow<List<Book>> =
        bookDao.getAllBooks().map { entities -> entities.map { it.toDomain() }.sortedBy(sortOption, descending) }

    override fun getFilteredBooks(filter: FilterOption, sort: SortOption, descending: Boolean): Flow<List<Book>> {
        val books = when (filter) {
            FilterOption.ALL -> bookDao.getAllBooks()
            FilterOption.PDF -> bookDao.getBooksByFormat(BookFormat.PDF.name)
            FilterOption.EPUB -> bookDao.getBooksByFormat(BookFormat.EPUB.name)
            FilterOption.COMIC -> bookDao.getBooksByFormat(BookFormat.COMIC.name)
            FilterOption.FAVORITES -> bookDao.getFavoriteBooks()
            FilterOption.READING -> bookDao.getBooksByStatus(ReadingStatus.READING.name)
            FilterOption.FINISHED -> bookDao.getBooksByStatus(ReadingStatus.FINISHED.name)
        }
        return books.map { entities -> entities.map { it.toDomain() }.sortedBy(sort, descending) }
    }

    /** Here and not in SQL, whose LIKE knows the letter case of English only. */
    override fun searchBooks(query: String): Flow<List<Book>> =
        bookDao.getAllBooks().map { entities ->
            entities.filter { matchesSearch(query, it.title, it.author) }.map { it.toDomain() }
        }

    override fun getFavoriteBooks(): Flow<List<Book>> =
        bookDao.getFavoriteBooks().map { it.map { entity -> entity.toDomain() } }

    override fun getRecentBooks(): Flow<List<Book>> =
        bookDao.getRecentBooks().map { it.map { entity -> entity.toDomain() } }

    override fun getBooksInCollection(collectionId: Long): Flow<List<Book>> =
        bookDao.getBooksInCollection(collectionId).map { it.map { entity -> entity.toDomain() } }

    override suspend fun getBooksInSeries(series: String): List<Book> =
        bookDao.getBooksInSeries(series).map { it.toDomain() }

    override suspend fun getBooksByIds(ids: List<Long>): List<Book> =
        ids.chunked(MAX_QUERY_IDS).flatMap { bookDao.getBooksByIds(it) }.map { it.toDomain() }

    override suspend fun updateTextMetrics(bookId: Long, textLength: Int, chapterWeights: List<Int>) =
        bookDao.updateTextMetrics(bookId, textLength, chapterWeights.toColumn())

    override suspend fun updateSeries(bookId: Long, series: String?, seriesIndex: Float?) =
        bookDao.updateSeries(bookId, series?.trim()?.ifBlank { null }, seriesIndex)

    override suspend fun updateFavorite(bookIds: List<Long>, isFavorite: Boolean) {
        database.withTransaction { bookIds.chunked(MAX_QUERY_IDS).forEach { bookDao.updateFavorite(it, isFavorite) } }
    }

    override suspend fun getBookById(id: Long): Book? =
        bookDao.getBookById(id)?.toDomain()

    override suspend fun getBookByFilePath(filePath: String): Book? =
        bookDao.getBookByFilePath(filePath)?.toDomain()

    override suspend fun getBookByContentHash(hash: String): Book? =
        bookDao.getBookByContentHash(hash)?.toDomain()

    override fun observeBook(id: Long): Flow<Book?> = bookDao.observeBook(id).map { it?.toDomain() }

    override fun getFinishedBooks(): Flow<List<Book>> =
        bookDao.getFinishedBooks().map { it.map { entity -> entity.toDomain() } }

    override suspend fun getRecentlyRead(limit: Int): List<Book> =
        bookDao.getRecentlyRead(limit).map { it.toDomain() }

    override suspend fun updateTitleAndAuthor(bookId: Long, title: String, author: String) =
        bookDao.updateTitleAndAuthor(bookId, title, author)

    override suspend fun updateCover(bookId: Long, coverPath: String?) {
        val old = bookDao.getBookById(bookId)?.coverPath
        bookDao.updateCover(bookId, coverPath)
        if (old != null && old != coverPath) withContext(Dispatchers.IO) { deleteIfOwned(old) }
    }

    override suspend fun updateReadingSettings(bookId: Long, settings: BookReadingSettings?) =
        bookDao.updateReadingSettings(bookId, ReadingSettingsCodec.encode(settings))

    override suspend fun updateFile(bookId: Long, filePath: String, fileSize: Long, contentHash: String?) =
        bookDao.updateFile(bookId, filePath, fileSize, contentHash)

    override suspend fun insertBook(book: Book): Long =
        bookDao.insertBook(BookEntity.fromDomain(book))

    override suspend fun updateBook(book: Book) =
        bookDao.updateBook(BookEntity.fromDomain(book))

    /**
     * Removes the book and everything the app created for it.
     *
     * Bookmarks go with it through the foreign key; reading sessions deliberately do not,
     * so the history a book produced survives its removal. The files are not covered by
     * either rule and used to be left behind forever: the copy made at import, the
     * extracted cover, and the EPUB extraction cache.
     */
    // To the end once begun: closing the screen halfway used to leave the files behind.
    override suspend fun deleteBook(book: Book): Unit = withContext(NonCancellable) {
        bookDao.deleteBook(BookEntity.fromDomain(book))
        // The search index is a virtual table, which takes no foreign keys.
        bookTextDao.deleteForBook(book.id)
        withContext(Dispatchers.IO) {
            // Only ever delete inside the app's own storage. If a future version starts
            // referencing books where the user keeps them, this must not reach out and
            // delete the original.
            deleteIfOwned(book.filePath)
            book.coverPath?.let(::deleteIfOwned)
            runCatching { epubParser.clearCache(book.filePath) }
            Unit
        }
    }

    /** Deletes [path] only when it lives under the app's private files directory. */
    private fun deleteIfOwned(path: String) {
        runCatching {
            val target = File(path).canonicalFile
            val owned = context.filesDir.canonicalFile.toPath()
            if (target.toPath().startsWith(owned)) target.delete()
        }
    }

    override suspend fun updateReadingProgress(
        bookId: Long,
        page: Int,
        totalPages: Int,
        scrollFraction: Float,
        progress: Float,
        positionLabel: String?,
        reachedPage: Int,
    ) {
        bookDao.updateReadingPosition(
            bookId = bookId,
            page = page.coerceAtLeast(0),
            scrollFraction = scrollFraction.coerceIn(0f, 1f),
            progress = progress.coerceIn(0f, 1f),
            positionLabel = positionLabel,
            reachedPage = reachedPage,
            lastPageIndex = (totalPages - 1).coerceAtLeast(0),
            timestamp = Date().time
        )
        if (totalPages > 0) {
            bookDao.updateTotalPages(bookId, totalPages)
        }
    }

    override suspend fun markBookFinished(bookId: Long, totalPages: Int) {
        val lastPage = (totalPages - 1).coerceAtLeast(0)
        bookDao.markFinished(bookId, lastPage, Date().time)
        if (totalPages > 0) {
            bookDao.updateTotalPages(bookId, totalPages)
        }
    }

    override suspend fun resetReadingProgress(bookId: Long) {
        bookDao.resetProgress(bookId)
        resets.mark(bookId)
    }

    override suspend fun updateFavorite(bookId: Long, isFavorite: Boolean) =
        bookDao.updateFavorite(bookId, isFavorite)

    override fun getBookmarksForBook(bookId: Long): Flow<List<Bookmark>> =
        bookmarkDao.getBookmarksForBook(bookId).map { it.map { entity -> entity.toDomain() } }

    override suspend fun addBookmark(bookmark: Bookmark): Long =
        bookmarkDao.insertBookmark(BookmarkEntity.fromDomain(bookmark))

    override suspend fun deleteBookmark(bookmark: Bookmark) =
        bookmarkDao.deleteBookmark(BookmarkEntity.fromDomain(bookmark))

    override suspend fun isPageBookmarked(bookId: Long, page: Int): Boolean =
        bookmarkDao.isPageBookmarked(bookId, page) > 0

    override suspend fun getBookmarkByPage(bookId: Long, page: Int): Bookmark? =
        bookmarkDao.getBookmarkByPage(bookId, page)?.toDomain()

    override suspend fun updateBookmark(bookmark: Bookmark) =
        bookmarkDao.updateBookmark(BookmarkEntity.fromDomain(bookmark))

    /**
     * Records a stretch of reading time.
     *
     * The reader flushes often — every `ON_PAUSE`, and once a minute while it is open —
     * because that is what makes an unexpected kill lose nothing. Writing a row per flush
     * is what turned one evening into a list of fragments, so a stretch that continues the
     * sitting already in progress extends that row instead of starting another. See
     * [ReadingSessionPolicy].
     */
    override suspend fun addReadingSeconds(bookId: Long, seconds: Long) {
        if (seconds <= 0) return
        // One transaction: the book's total and its sittings move together, and two
        // flushes at once cannot both extend the sitting from the same old length.
        database.withTransaction { recordReadingSeconds(bookId, seconds) }
    }

    private suspend fun recordReadingSeconds(bookId: Long, seconds: Long) {
        val now = System.currentTimeMillis()
        val open = readingSessionDao.getLatestSessionForBook(bookId)

        if (open != null &&
            ReadingSessionPolicy.continuesSitting(open.startedAt, open.timestamp, now)
        ) {
            bookDao.addReadingSeconds(bookId, seconds)
            readingSessionDao.extendSession(
                id = open.id,
                durationSeconds = open.durationSeconds + seconds,
                endedAt = now
            )
            return
        }

        // Nothing to attach to. A stretch this short on its own is someone opening a book
        // and backing straight out, which should leave no trace at all — including in the
        // book's running total, so the total and the history cannot disagree.
        if (seconds < ReadingSessionPolicy.MIN_SESSION_SECONDS) return

        bookDao.addReadingSeconds(bookId, seconds)
        readingSessionDao.insertSession(
            ReadingSessionEntity(
                bookId = bookId,
                // Snapshot the title so the session survives the book being removed.
                bookTitle = bookDao.getBookById(bookId)?.title ?: "Unknown Book",
                durationSeconds = seconds,
                startedAt = now - seconds * 1000L,
                timestamp = now
            )
        )
    }

    override fun getAllReadingSessions(): Flow<List<ReadingSession>> =
        readingSessionDao.getAllSessions().map { sessions ->
            sessions.map { entity ->
                ReadingSession(
                    id = entity.id,
                    bookId = entity.bookId,
                    bookTitle = entity.bookTitle.ifBlank { "Unknown Book" },
                    durationSeconds = entity.durationSeconds,
                    // Rows written before startedAt existed were backfilled by the v4 -> v5
                    // migration; a zero here would only survive a hand-edited database.
                    startedAt = Date(
                        entity.startedAt.takeIf { it > 0L }
                            ?: (entity.timestamp - entity.durationSeconds * 1000L)
                    ),
                    endedAt = Date(entity.timestamp)
                )
            }
        }
}
