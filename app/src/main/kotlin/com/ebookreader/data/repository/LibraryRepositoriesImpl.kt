package com.ebookreader.data.repository

import androidx.room.withTransaction
import com.ebookreader.data.epub.ChapterLayoutMigrator
import com.ebookreader.data.local.AppDatabase
import com.ebookreader.data.epub.EpubParser
import com.ebookreader.data.epub.visibleText
import com.ebookreader.data.local.dao.BookDao
import com.ebookreader.data.local.dao.BookTextDao
import com.ebookreader.data.local.dao.CollectionDao
import com.ebookreader.data.local.dao.HighlightDao
import com.ebookreader.data.local.entity.BookCollectionEntity
import com.ebookreader.data.local.entity.BookTextEntity
import com.ebookreader.data.local.entity.toColumn
import com.ebookreader.data.local.entity.CollectionEntity
import com.ebookreader.data.local.entity.HighlightEntity
import com.ebookreader.domain.model.BookCollection
import com.ebookreader.domain.model.BookFormat
import com.ebookreader.domain.model.Highlight
import com.ebookreader.domain.model.TextSearchHit
import com.ebookreader.domain.repository.BookTextSearch
import com.ebookreader.domain.repository.CollectionRepository
import com.ebookreader.domain.repository.HighlightRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.text.Normalizer
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class HighlightRepositoryImpl @Inject constructor(
    private val dao: HighlightDao,
) : HighlightRepository {
    override fun getHighlights(bookId: Long): Flow<List<Highlight>> =
        dao.getForBook(bookId).map { list -> list.map { it.toDomain() } }

    override suspend fun addHighlight(highlight: Highlight): Long =
        dao.insert(HighlightEntity.fromDomain(highlight))

    override suspend fun updateHighlight(highlight: Highlight) =
        dao.update(HighlightEntity.fromDomain(highlight))

    override suspend fun deleteHighlight(highlight: Highlight) =
        dao.delete(HighlightEntity.fromDomain(highlight))
}

@Singleton
class CollectionRepositoryImpl @Inject constructor(
    private val dao: CollectionDao,
) : CollectionRepository {
    override fun getCollections(): Flow<List<BookCollection>> =
        dao.getCollections().map { list -> list.map { BookCollection(it.id, it.name, it.bookCount) } }

    override suspend fun createCollection(name: String): Long {
        val clean = name.trim()
        require(clean.isNotEmpty()) { "A collection needs a name" }
        return dao.findByName(clean)?.id ?: dao.insert(CollectionEntity(name = clean))
    }

    override suspend fun renameCollection(id: Long, name: String) {
        val clean = name.trim()
        require(clean.isNotEmpty()) { "A collection needs a name" }
        // Names are unique: renaming onto another shelf's name would break the index.
        dao.findByName(clean)?.let { other ->
            require(other.id == id) { "There is already a collection called “$clean”" }
            return
        }
        dao.rename(id, clean)
    }

    override suspend fun deleteCollection(id: Long) = dao.delete(id)

    override suspend fun addBooks(collectionId: Long, bookIds: List<Long>) =
        dao.addBooks(bookIds.map { BookCollectionEntity(it, collectionId) })

    override suspend fun removeBooks(collectionId: Long, bookIds: List<Long>) {
        bookIds.chunked(MAX_QUERY_IDS).forEach { dao.removeBooks(collectionId, it) }
    }
}

/**
 * The full-text index, in an FTS4 table, one row per chapter file. A file the spine lists
 * twice is indexed once, under its first chapter.
 */
@Singleton
class BookTextSearchImpl @Inject constructor(
    private val database: AppDatabase,
    private val bookDao: BookDao,
    private val textDao: BookTextDao,
    private val epubParser: EpubParser,
    private val layouts: ChapterLayoutMigrator,
) : BookTextSearch {

    /** One book at a time: indexing reads the whole book. */
    private val indexing = Mutex()

    override suspend fun indexBook(bookId: Long) {
        // Rows are stored by chapter number, so the numbering must be the current one.
        layouts.ensureCurrent(bookId)
        indexing.withLock { index(bookId) }
    }

    private suspend fun index(bookId: Long) {
        val book = bookDao.getBookById(bookId)?.toDomain() ?: return
        if (book.format != BookFormat.EPUB) {
            bookDao.setTextIndexed(bookId, true)
            return
        }
        // Its file has gone. Left unindexed: the file may be imported again.
        if (!withContext(Dispatchers.IO) { File(book.filePath).isFile }) return
        val parsed = withContext(Dispatchers.IO) {
            runCatching {
                val result = epubParser.parseAndExtract(book.filePath)
                val rows = ArrayList<BookTextEntity>()
                // One pass over the files: the index's text and the chapters' weights.
                val weights = result.readChapters { index, html ->
                    val text = visibleText(html)
                    if (text.isNotBlank()) rows += BookTextEntity(bookId = bookId, chapterIndex = index, content = text)
                }
                rows to weights
            }.getOrNull()
        }
        // One transaction: killed half-way, the book is either indexed or not, never
        // indexed twice nor marked indexed with its rows gone.
        val stillThere = database.withTransaction {
            // Removed while it was being read: its text must not come back without it.
            val current = bookDao.getBookById(bookId) ?: return@withTransaction false
            // bookId is not an indexed column of the FTS table, so this delete reads the
            // whole index: only worth it for a book that is in there.
            if (current.textIndexed) textDao.deleteForBook(bookId)
            parsed?.let { (rows, weights) ->
                if (rows.isNotEmpty()) textDao.insertAll(rows)
                // Measured here too, so "time left" is known before the book is first opened.
                bookDao.updateTextMetrics(bookId, weights.sum(), weights.toColumn())
            }
            // A book that cannot be parsed is marked too, or it would be retried on every launch.
            bookDao.setTextIndexed(bookId, true)
            true
        }
        if (!stillThere) withContext(Dispatchers.IO) { runCatching { epubParser.clearCache(book.filePath) } }
    }

    override suspend fun indexPending() {
        bookDao.getBooksNeedingTextIndex().forEach { indexBook(it.id) }
    }

    override suspend fun search(query: String, limit: Int): List<TextSearchHit> {
        val match = ftsMatchQuery(query) ?: return emptyList()
        return runCatching {
            textDao.search(
                match,
                TextSearchHit.SNIPPET_OPEN.toString(),
                TextSearchHit.SNIPPET_CLOSE.toString(),
                limit,
            )
        }.getOrDefault(emptyList()).map { TextSearchHit(it.bookId, it.chapterIndex, it.snippet) }
    }
}

/**
 * A user's words as an FTS4 query that cannot fail to parse: every word is matched as a
 * term, the last as a prefix so results come while typing. Operators and quotes in the
 * input are dropped rather than interpreted: AND, OR, NOT and NEAR are operators only in
 * capitals, and the index does not mind the case. Null when nothing searchable is left.
 */
internal fun ftsMatchQuery(input: String): String? {
    val words = input.split(Regex("""[^\p{L}\p{N}]+""")).filter { it.isNotEmpty() }
    if (words.isEmpty()) return null
    return words.map { it.lowercase(Locale.ROOT) }
        .mapIndexed { i, w -> if (i == words.lastIndex) "$w*" else w }.joinToString(" ")
}

/** SQLite before 3.32 (Android 11 and older) takes 999 values in one query. */
internal const val MAX_QUERY_IDS = 900

/** Whether [query] is somewhere in one of [fields], letter case and accents aside. */
internal fun matchesSearch(query: String, vararg fields: String): Boolean {
    val wanted = query.searchable().trim()
    return wanted.isNotEmpty() && fields.any { wanted in it.searchable() }
}

private val Accents = Regex("""\p{Mn}+""")

private fun String.searchable(): String =
    Normalizer.normalize(this, Normalizer.Form.NFD).replace(Accents, "").lowercase(Locale.ROOT)
