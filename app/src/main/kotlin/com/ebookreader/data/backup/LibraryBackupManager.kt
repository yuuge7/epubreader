package com.ebookreader.data.backup

import android.content.Context
import android.net.Uri
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.doublePreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import com.ebookreader.BuildConfig
import com.ebookreader.data.convert.ComicArchives
import com.ebookreader.data.epub.ChapterLayoutMigrator
import com.ebookreader.data.epub.EpubParser
import com.ebookreader.data.library.capFileName
import com.ebookreader.data.library.hex
import com.ebookreader.data.local.dao.BookDao
import com.ebookreader.data.local.dao.BookmarkDao
import com.ebookreader.data.local.dao.CollectionDao
import com.ebookreader.data.local.entity.BookCollectionEntity
import com.ebookreader.data.local.entity.BookEntity
import com.ebookreader.data.local.entity.BookmarkEntity
import com.ebookreader.data.local.entity.CollectionEntity
import com.ebookreader.data.repository.settingTypes
import com.ebookreader.di.ApplicationScope
import com.ebookreader.domain.model.ChapterLayout
import com.ebookreader.domain.model.StatsImportMode
import com.ebookreader.domain.model.bookMatchKey
import com.ebookreader.domain.model.withBooksRenamed
import com.ebookreader.domain.repository.BookTextSearch
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.util.Date
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The whole library in one file, to move to a new phone or keep somewhere safe: the books
 * themselves and their covers, where each one was left, bookmarks, highlights and notes,
 * collections, the reading history and the app's settings.
 *
 * A zip: `library.json` (books, bookmarks, collections, settings), `stats.json` (the same
 * file a stats export writes: history, places, highlights), then each book's file and cover.
 *
 * Restoring adds to what is there rather than replacing it. A book the device already has
 * (the same file, or the same title and author) is not copied again; its place is taken
 * from the backup only when the backup read it more recently.
 */
@Singleton
class LibraryBackupManager @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val bookDao: BookDao,
    private val bookmarkDao: BookmarkDao,
    private val collectionDao: CollectionDao,
    private val statsBackupManager: StatsBackupManager,
    private val dataStore: DataStore<Preferences>,
    private val layouts: ChapterLayoutMigrator,
    private val textSearch: BookTextSearch,
    private val epubParser: EpubParser,
    @param:ApplicationScope private val appScope: CoroutineScope,
) {
    data class Outcome(
        val booksAdded: Int,
        val booksMatched: Int,
        val bookmarksAdded: Int,
        val sessionsAdded: Int,
        /** Book files in the backup that could not be read, and were left out. */
        val booksSkipped: Int = 0,
        /** The backup's reading history was damaged and was left out. */
        val historyUnreadable: Boolean = false,
    ) {
        val message: String
            get() = buildList {
                add(if (booksAdded == 1) "1 book restored" else "$booksAdded books restored")
                if (booksMatched > 0) add("$booksMatched already here")
                if (booksSkipped > 0) add(if (booksSkipped == 1) "1 could not be read" else "$booksSkipped could not be read")
                if (bookmarksAdded > 0) add("$bookmarksAdded bookmarks")
                if (sessionsAdded > 0) add("$sessionsAdded sittings")
                if (historyUnreadable) add("the reading history in it could not be read")
            }.joinToString(", ")
    }

    class InvalidBackupException(message: String) : Exception(message)

    /**
     * Writes the backup to [target]. [includeBooks] false leaves the book files out, for a
     * small file that restores everything onto a device that already has the books.
     *
     * @param onProgress 0..1, by books written.
     */
    suspend fun export(target: Uri, includeBooks: Boolean, onProgress: (Float) -> Unit = {}) = withContext(Dispatchers.IO) {
        layouts.migrateAll()
        val books = bookDao.getAllBooksOnce()
        val out = context.contentResolver.openOutputStream(target, "wt")
            ?: throw IllegalStateException("Could not open the selected file for writing.")
        ZipOutputStream(out.buffered()).use { zip ->
            zip.putJson(LIBRARY_ENTRY, libraryJson(books, includeBooks))
            zip.putNextEntry(ZipEntry(STATS_ENTRY))
            zip.write(StatsBackupCodec.encode(statsBackupManager.export()).toByteArray())
            zip.closeEntry()
            books.forEachIndexed { i, book ->
                currentCoroutineContext().ensureActive()
                if (includeBooks) File(book.filePath).takeIf { it.isFile }?.let { zip.putFile(bookEntry(i, it.name), it) }
                book.coverPath?.let(::File)?.takeIf { it.isFile }?.let { zip.putFile(coverEntry(i, it.extension), it) }
                onProgress((i + 1f) / books.size.coerceAtLeast(1))
            }
        }
    }

    private suspend fun libraryJson(books: List<BookEntity>, includeBooks: Boolean): JSONObject {
        val indexById = books.withIndex().associate { (i, b) -> b.id to i }
        val root = JSONObject()
            .put("schema", SCHEMA)
            .put("version", VERSION)
            .put("exportedAt", Date().time)
            .put("appVersion", BuildConfig.VERSION_NAME)
            .put("includesBooks", includeBooks)
        root.put("books", JSONArray().apply {
            books.forEach { b ->
                put(
                    JSONObject()
                        .put("title", b.title)
                        .put("author", b.author)
                        .put("format", b.format)
                        .put("sourceFormat", b.sourceFormat)
                        .put("fileName", File(b.filePath).name)
                        .put("contentHash", b.contentHash)
                        .put("totalPages", b.totalPages)
                        .put("series", b.series)
                        .put("seriesIndex", b.seriesIndex?.takeIf { it.isFinite() }?.toDouble())
                        .put("description", b.description)
                        .put("readingSettings", b.readingSettings)
                        .put("dateAdded", b.dateAdded)
                        .put("finishedAt", b.finishedAt)
                        .put("chapterLayout", b.chapterLayout)
                        .put("hasCover", b.coverPath != null)
                        // Its file was gone when the backup was made: a restore counts it as
                        // left out instead of dropping it without a word.
                        .put("fileMissing", includeBooks && !File(b.filePath).isFile)
                )
            }
        })
        root.put("bookmarks", JSONArray().apply {
            bookmarkDao.getAllOnce().forEach { m ->
                val book = indexById[m.bookId] ?: return@forEach
                put(
                    JSONObject()
                        .put("book", book)
                        .put("page", m.page)
                        .put("chapterTitle", m.chapterTitle)
                        .put("note", m.note)
                        .put("dateCreated", m.dateCreated)
                        .put("scrollFraction", (m.scrollFraction.takeIf { it.isFinite() } ?: 0f).toDouble())
                        .put("textOffset", m.textOffset)
                        .put("excerpt", m.excerpt)
                )
            }
        })
        val links = collectionDao.getLinksOnce().groupBy({ it.collectionId }, { it.bookId })
        root.put("collections", JSONArray().apply {
            collectionDao.getAllOnce().forEach { c ->
                put(
                    JSONObject()
                        .put("name", c.name)
                        .put("createdAt", c.createdAt)
                        .put("books", JSONArray(links[c.id].orEmpty().mapNotNull { indexById[it] }))
                )
            }
        })
        root.put("settings", settingsJson(dataStore.data.first()))
        return root
    }

    /** Restores [source], adding to the library on this device. */
    suspend fun import(source: Uri, onProgress: (Float) -> Unit = {}): Outcome = withContext(Dispatchers.IO) {
        layouts.migrateAll()
        val input = context.contentResolver.openInputStream(source)
            ?: throw IllegalStateException("Could not open the selected file.")
        ZipInputStream(input.buffered()).use { zip -> restore(zip, onProgress) }
    }

    /**
     * Restores everything or nothing: should any step fail (a damaged entry, a full disk, a
     * cancel), the books and files this restore added are taken out again, rather than
     * left as half a library with the rest silently skipped.
     */
    private suspend fun restore(zip: ZipInputStream, onProgress: (Float) -> Unit): Outcome {
        val written = ArrayList<File>()
        val inserted = ArrayList<Long>()
        val revived = ArrayList<BookEntity>()
        try {
            return restoreInto(zip, onProgress, written, inserted, revived)
        } catch (e: Throwable) {
            withContext(NonCancellable) {
                inserted.forEach { id ->
                    runCatching { bookDao.getBookById(id)?.let { bookDao.deleteBook(it) } }
                }
                revived.forEach { b ->
                    runCatching {
                        bookDao.updateFile(b.id, b.filePath, b.fileSize, b.contentHash)
                        bookDao.updateCover(b.id, b.coverPath)
                    }
                }
                written.forEach { it.delete() }
            }
            throw e
        }
    }

    private suspend fun restoreInto(
        zip: ZipInputStream,
        onProgress: (Float) -> Unit,
        written: MutableList<File>,
        inserted: MutableList<Long>,
        revived: MutableList<BookEntity>,
    ): Outcome {
        var skipped = 0
        var library: JSONObject? = null
        var stats: String? = null
        /** Backup index -> the book's id here, once known. */
        val localIds = HashMap<Int, Long>()
        /** Backup indices of books this restore added, which take their cover from the file. */
        val added = HashSet<Int>()
        var matched = 0
        var books: List<JSONObject> = emptyList()

        val existing = bookDao.getAllBooksOnce()
        val byHash = existing.filter { it.contentHash != null }.associateBy { it.contentHash!! }
        val byKey = existing.associateBy { bookMatchKey(it.title, it.author) to it.format }
        val takenPaths = existing.mapTo(HashSet()) { it.filePath }
        /** Backup index -> a book here whose file has gone: the backup's takes its place. */
        val fileless = HashMap<Int, BookEntity>()

        fun localMatch(b: JSONObject): BookEntity? = b.optStringOrNull("contentHash")?.let(byHash::get)
            ?: byKey[bookMatchKey(b.optString("title"), b.optString("author")) to b.optString("format", "EPUB")]

        while (true) {
            currentCoroutineContext().ensureActive()
            val entry = zip.nextEntry ?: break
            val name = entry.name
            when {
                name == LIBRARY_ENTRY -> {
                    val root = runCatching { JSONObject(zip.readBytes().decodeToString()) }.getOrNull()
                    if (root?.optString("schema") != SCHEMA) throw InvalidBackupException("This file is not an EBook Reader library backup.")
                    if (root.optInt("version") > VERSION) throw InvalidBackupException("This backup was made by a newer version of the app.")
                    library = root
                    books = root.optJSONArray("books").objects()
                    books.forEachIndexed { i, b ->
                        localMatch(b)?.let {
                            localIds[i] = it.id
                            matched++
                            if (!File(it.filePath).isFile) fileless[i] = it
                        }
                    }
                }
                name == STATS_ENTRY -> stats = zip.readBytes().decodeToString()
                name.startsWith("books/") -> {
                    val index = name.removePrefix("books/").substringBefore('/').toIntOrNull()
                    val meta = index?.let { books.getOrNull(it) }
                    val without = index?.let(fileless::remove)
                    if (meta != null && without != null) {
                        // Damaged in the backup too: the book stays as it was, without a file.
                        copyBook(zip, name.substringAfterLast('/'), without.format, takenPaths, written)?.let { (file, hash) ->
                            revived += without
                            // Another copy of it in the backup must not take its place again.
                            fileless.values.removeAll { it.id == without.id }
                            bookDao.updateFile(
                                without.id, file.absolutePath, file.length(),
                                without.contentHash ?: meta.optStringOrNull("contentHash") ?: hash,
                            )
                            runCatching { epubParser.clearCache(without.filePath) }
                            // Its places here, before the backup's bookmarks join them: those
                            // are in the current numbering and must not be moved again.
                            layouts.ensureCurrent(without.id)
                            if (without.coverPath?.let { File(it).isFile } != true) added += index
                            matched--
                        }
                    } else if (index != null && meta != null && index !in localIds) {
                        val id = insertBook(meta, zip, name.substringAfterLast('/'), takenPaths, written)
                        if (id == null) skipped++
                        else {
                            inserted += id
                            localIds[index] = id
                            added += index
                        }
                    }
                    onProgress(localIds.size.toFloat() / books.size.coerceAtLeast(1))
                }
                name.startsWith("covers/") -> {
                    val index = name.removePrefix("covers/").substringBefore('.').toIntOrNull()
                    val bookId = index?.let { localIds[it] }
                    // A book that was already here keeps its own cover, if it has one.
                    if (bookId != null && index in added) {
                        val dest = File(coversDir(), "restored_${bookId}_${System.currentTimeMillis()}.${coverExtension(name)}")
                        written += dest
                        dest.outputStream().use { zip.copyTo(it) }
                        bookDao.updateCover(bookId, dest.absolutePath)
                    }
                }
            }
            zip.closeEntry()
        }
        val root = library ?: throw InvalidBackupException("This file is not an EBook Reader library backup.")
        skipped += books.withIndex().count { (i, b) -> b.optBoolean("fileMissing") && i !in localIds }

        val names = HashMap<Pair<String, String?>, Pair<String, String>?>()
        books.forEachIndexed { i, b ->
            // Matched by its file, and named otherwise here: its history goes by the name
            // it has here, or it would be taken for that of a book not in the library.
            val here = localIds[i]?.let { bookDao.getBookById(it) } ?: return@forEachIndexed
            val key = bookMatchKey(b.optString("title"), b.optString("author"))
            if (key == bookMatchKey(here.title, here.author)) return@forEachIndexed
            names[key to b.optString("format", "EPUB")] = here.title to here.author
            names[key to null] = here.title to here.author
        }
        // Decoded before anything else is written, so a damaged history is reported rather
        // than quietly giving "0 sittings" as if there were none.
        val history = stats?.let { runCatching { StatsBackupCodec.decode(it, allowEmpty = true) }.getOrNull() }
            ?.withBooksRenamed { title, author, format -> names[bookMatchKey(title, author) to format] }
        val bookmarksAdded = restoreBookmarks(root, localIds)
        restoreCollections(root, localIds)
        root.optJSONObject("settings")?.let { restoreSettings(it) }
        // Last: it commits in a transaction of its own, which the rollback above cannot take
        // back, so nothing may fail after it.
        val sessions = history?.let {
            statsBackupManager.import(it, StatsImportMode.MERGE, restoreProgress = true).sessionsImported
        } ?: 0
        appScope.launch { textSearch.indexPending() }
        return Outcome(inserted.size + revived.size, matched, bookmarksAdded, sessions, skipped, historyUnreadable = stats != null && history == null)
    }

    /** Copies a book file out of the backup and adds it to the library; its id, or null. */
    private suspend fun insertBook(
        meta: JSONObject,
        zip: ZipInputStream,
        fileName: String,
        takenPaths: Set<String>,
        written: MutableList<File>,
    ): Long? {
        val format = meta.optString("format", "EPUB")
        val (dest, hash) = copyBook(zip, fileName, format, takenPaths, written) ?: return null
        val entity = BookEntity(
            title = meta.optString("title"),
            author = meta.optString("author"),
            filePath = dest.absolutePath,
            format = format,
            totalPages = meta.optInt("totalPages", 0),
            fileSize = dest.length(),
            series = meta.optStringOrNull("series"),
            seriesIndex = if (meta.isNull("seriesIndex")) null else meta.optDouble("seriesIndex").toFloat().takeIf { it.isFinite() },
            sourceFormat = meta.optStringOrNull("sourceFormat"),
            description = meta.optStringOrNull("description"),
            readingSettings = meta.optStringOrNull("readingSettings"),
            dateAdded = meta.optLong("dateAdded", Date().time),
            finishedAt = if (meta.isNull("finishedAt")) null else meta.optLong("finishedAt"),
            chapterLayout = meta.optInt("chapterLayout", ChapterLayout.CURRENT),
            // The hash of the file as first imported: for a converted book that is the
            // original (a .mobi, say), which a later import of it is matched against.
            contentHash = meta.optStringOrNull("contentHash") ?: hash,
        )
        return bookDao.insertBook(entity)
    }

    /**
     * Copies a book file out of the backup; the file and its hash, or null when it is not
     * one the readers can open (import would have turned it away too).
     */
    private fun copyBook(
        zip: ZipInputStream,
        fileName: String,
        format: String,
        takenPaths: Set<String>,
        written: MutableList<File>,
    ): Pair<File, String>? {
        val dest = uniqueFile(File(context.filesDir, "books").also { it.mkdirs() }, fileName, takenPaths)
        written += dest
        val digest = MessageDigest.getInstance("SHA-256")
        dest.outputStream().use { out ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val read = zip.read(buffer)
                if (read < 0) break
                out.write(buffer, 0, read)
                digest.update(buffer, 0, read)
            }
        }
        if (!isReadableBook(dest, format)) {
            dest.delete()
            return null
        }
        return dest to digest.hex()
    }

    private suspend fun restoreBookmarks(root: JSONObject, localIds: Map<Int, Long>): Int {
        val have = bookmarkDao.getAllOnce().mapTo(HashSet()) { Triple(it.bookId, it.page, it.textOffset to it.scrollFraction) }
        var added = 0
        root.optJSONArray("bookmarks").objects().forEach { m ->
            val bookId = localIds[m.optInt("book", -1)] ?: return@forEach
            val page = m.optInt("page")
            val offset = m.optInt("textOffset", -1)
            val fraction = m.optDouble("scrollFraction", 0.0).toFloat().takeIf { it.isFinite() } ?: 0f
            if (!have.add(Triple(bookId, page, offset to fraction))) return@forEach
            bookmarkDao.insertBookmark(
                BookmarkEntity(
                    bookId = bookId,
                    page = page,
                    chapterTitle = m.optStringOrNull("chapterTitle"),
                    note = m.optString("note"),
                    dateCreated = m.optLong("dateCreated", Date().time),
                    scrollFraction = fraction,
                    textOffset = offset,
                    excerpt = m.optString("excerpt"),
                )
            )
            added++
        }
        return added
    }

    private suspend fun restoreCollections(root: JSONObject, localIds: Map<Int, Long>) {
        root.optJSONArray("collections").objects().forEach { c ->
            val name = c.optString("name").trim().ifEmpty { return@forEach }
            val id = collectionDao.findByName(name)?.id
                ?: collectionDao.insert(CollectionEntity(name = name, createdAt = c.optLong("createdAt", Date().time)))
            val members = c.optJSONArray("books")?.let { arr -> (0 until arr.length()).mapNotNull { localIds[arr.optInt(it, -1)] } }.orEmpty()
            if (members.isNotEmpty()) collectionDao.addBooks(members.map { BookCollectionEntity(it, id) })
        }
    }

    // ── Settings ─────────────────────────────────────────────────────────────

    /** Every setting with its type, so it can be put back under the same key. */
    private fun settingsJson(prefs: Preferences): JSONObject {
        val out = JSONObject()
        prefs.asMap().forEach { (key, value) ->
            if (key.name in DeviceOnlySettings) return@forEach
            val typed = when (value) {
                is Boolean -> JSONObject().put("t", "b").put("v", value)
                is Int -> JSONObject().put("t", "i").put("v", value)
                is Long -> JSONObject().put("t", "l").put("v", value)
                is Float -> JSONObject().put("t", "f").put("v", value.toDouble())
                is Double -> JSONObject().put("t", "d").put("v", value)
                is String -> JSONObject().put("t", "s").put("v", value)
                is Set<*> -> JSONObject().put("t", "ss").put("v", JSONArray(value.map { it.toString() }))
                else -> null
            }
            typed?.let { out.put(key.name, it) }
        }
        return out
    }

    private suspend fun restoreSettings(json: JSONObject) {
        val restorable = restorableSettings(json, settingTypes())
        if (restorable.isEmpty()) return
        dataStore.edit { prefs ->
            restorable.forEach { (name, o) -> prefs.putTyped(name, o) }
        }
    }

    private fun MutablePreferences.putTyped(name: String, o: JSONObject) {
        when (o.optString("t")) {
            "b" -> this[booleanPreferencesKey(name)] = o.optBoolean("v")
            "i" -> this[intPreferencesKey(name)] = o.optInt("v")
            "l" -> this[longPreferencesKey(name)] = o.optLong("v")
            "f" -> this[floatPreferencesKey(name)] = o.optDouble("v").toFloat()
            "d" -> this[doublePreferencesKey(name)] = o.optDouble("v")
            "s" -> this[stringPreferencesKey(name)] = o.optString("v")
            "ss" -> this[stringSetPreferencesKey(name)] = o.optJSONArray("v")?.let { a -> (0 until a.length()).map { a.optString(it) }.toSet() }.orEmpty()
        }
    }

    // ── Files ────────────────────────────────────────────────────────────────

    /** Whether [file] opens in the reader for [format]: the same bar import sets. */
    private fun isReadableBook(file: File, format: String): Boolean = runCatching {
        when (format) {
            "EPUB" -> epubParser.readMetadata(file.absolutePath, withCover = false) != null
            "PDF" -> file.inputStream().use { input ->
                val head = ByteArray(1024)
                val read = input.read(head).coerceAtLeast(0)
                String(head, 0, read, Charsets.ISO_8859_1).contains("%PDF-")
            }
            "COMIC" -> ZipFile(file).use { ComicArchives.pages(it).isNotEmpty() }
            else -> false
        }
    }.getOrDefault(false)

    private fun coversDir() = File(context.filesDir, "covers").also { it.mkdirs() }

    /** A new empty file in [dir]. Not one of [taken], kept by books whose own files have gone. */
    private fun uniqueFile(dir: File, name: String, taken: Set<String>): File {
        val clean = capFileName(name.replace(Regex("""[/\\]"""), "_").ifBlank { "book" })
        val base = clean.substringBeforeLast('.', clean)
        val ext = clean.substringAfterLast('.', "")
        var n = 1
        while (true) {
            val candidate = File(dir, if (n == 1) clean else if (ext.isEmpty()) "$base ($n)" else "$base ($n).$ext")
            // Making it claims the name, against a book being imported at the same time.
            if (candidate.absolutePath !in taken && candidate.createNewFile()) return candidate
            n++
        }
    }

    private fun ZipOutputStream.putJson(name: String, json: JSONObject) {
        putNextEntry(ZipEntry(name))
        write(json.toString().toByteArray())
        closeEntry()
    }

    private fun ZipOutputStream.putFile(name: String, file: File) {
        putNextEntry(ZipEntry(name))
        file.inputStream().use { it.copyTo(this) }
        closeEntry()
    }

    private fun bookEntry(index: Int, fileName: String) = "books/$index/$fileName"
    private fun coverEntry(index: Int, ext: String) = "covers/$index.${ext.ifBlank { "jpg" }}"

    companion object {
        const val SCHEMA = "ebookreader.library"
        const val VERSION = 1
        const val MIME_TYPE = "application/zip"
        private const val LIBRARY_ENTRY = "library.json"
        private const val STATS_ENTRY = "stats.json"
        /** Settings that belong to this device: a folder grant does not travel. */
        internal val DeviceOnlySettings = setOf("sync_folder", "onboarding_completed")
    }
}

/**
 * The settings in a backup that this version can take: keys it knows, each with the type
 * it stores that key as. Anything else (an unknown key, a value of another type, a
 * device-only setting) is left out, since a wrongly typed value would otherwise sit in
 * the store and break every read of it.
 */
internal fun restorableSettings(json: JSONObject, known: Map<String, Any>): Map<String, JSONObject> {
    val out = LinkedHashMap<String, JSONObject>()
    json.keys().forEach { name ->
        if (name in LibraryBackupManager.DeviceOnlySettings) return@forEach
        val o = json.optJSONObject(name) ?: return@forEach
        val expected = when (known[name] ?: return@forEach) {
            is Boolean -> "b"
            is Int -> "i"
            is Long -> "l"
            is Float -> "f"
            is Double -> "d"
            is String -> "s"
            is Set<*> -> "ss"
            else -> return@forEach
        }
        if (o.optString("t") != expected || !o.has("v")) return@forEach
        val v = o.get("v")
        val valid = when (expected) {
            "b" -> v is Boolean
            "s" -> v is String
            "ss" -> v is JSONArray
            else -> v is Number
        }
        if (valid) out[name] = o
    }
    return out
}

/**
 * The extension a restored cover is saved under: the entry's own when it is a plain
 * one, else jpg. An entry name is whatever the zip says, and "covers/0.x/../../a" must
 * not end up as a path.
 */
internal fun coverExtension(entryName: String): String =
    entryName.substringAfterLast('/').substringAfterLast('.', "").lowercase()
        .takeIf { it.matches(Regex("[a-z0-9]{1,5}")) } ?: "jpg"

private fun JSONArray?.objects(): List<JSONObject> =
    if (this == null) emptyList() else (0 until length()).mapNotNull { optJSONObject(it) }

private fun JSONObject.optStringOrNull(name: String): String? =
    if (isNull(name)) null else optString(name).takeIf { it.isNotEmpty() }
