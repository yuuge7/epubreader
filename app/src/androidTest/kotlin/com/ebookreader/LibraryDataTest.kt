package com.ebookreader

import android.content.Context
import android.content.ContextWrapper
import android.net.Uri
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.ebookreader.data.backup.LibraryBackupManager
import com.ebookreader.data.backup.StatsBackupCodec
import com.ebookreader.data.backup.StatsBackupManager
import com.ebookreader.data.epub.ChapterLayoutMigrator
import com.ebookreader.data.epub.EpubParser
import com.ebookreader.data.library.BookImporter
import com.ebookreader.data.library.CoverMaker
import com.ebookreader.data.library.FormatConverters
import com.ebookreader.data.library.SourceKind
import com.ebookreader.data.local.AppDatabase
import com.ebookreader.data.local.entity.ReadingSessionEntity
import com.ebookreader.data.repository.BookRepositoryImpl
import com.ebookreader.data.repository.BookTextSearchImpl
import com.ebookreader.data.repository.ProgressResets
import com.ebookreader.domain.model.Book
import com.ebookreader.domain.model.ReadingStatus
import com.ebookreader.domain.model.StatsImportMode
import com.ebookreader.domain.model.withOthersFrom
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * What must never be lost: books, places, history. Run against a real database and real
 * files, each "device" in a folder of its own, apart from the library of the installed app.
 */
@RunWith(AndroidJUnit4::class)
class LibraryDataTest {

    private val app = InstrumentationRegistry.getInstrumentation().targetContext
    private val devices = mutableListOf<Device>()
    private val shared = File(app.cacheDir, "data-test-shared-${System.nanoTime()}").also { it.mkdirs() }

    private inner class Device(name: String) {
        val root = File(app.cacheDir, "data-test-$name-${System.nanoTime()}").also { it.mkdirs() }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        private val prefix = root.name
        val context: Context = object : ContextWrapper(app) {
            override fun getFilesDir() = File(root, "files").also { it.mkdirs() }
            override fun getCacheDir() = File(root, "cache").also { it.mkdirs() }
            override fun getSharedPreferences(name: String, mode: Int) = super.getSharedPreferences("$prefix-$name", mode)
            override fun getApplicationContext(): Context = this
        }
        val db = Room.inMemoryDatabaseBuilder(app, AppDatabase::class.java).build()
        val parser = EpubParser(context.cacheDir)
        val resets = ProgressResets(context)
        val covers = CoverMaker(context)
        val layouts = ChapterLayoutMigrator(db, db.bookDao(), db.bookmarkDao(), db.highlightDao(), db.bookTextDao(), parser)
        val search = BookTextSearchImpl(db, db.bookDao(), db.bookTextDao(), parser, layouts)
        val books = BookRepositoryImpl(db, db.bookDao(), db.bookmarkDao(), db.readingSessionDao(), db.bookTextDao(), parser, resets, context)
        val importer = BookImporter(context, books, parser, covers, FormatConverters(covers), search, scope)
        val stats = StatsBackupManager(db, db.bookDao(), db.readingSessionDao(), db.highlightDao(), layouts, resets)
        val library = LibraryBackupManager(
            context, db.bookDao(), db.bookmarkDao(), db.collectionDao(), stats,
            PreferenceDataStoreFactory.create(scope = scope) { File(root, "settings.preferences_pb") },
            layouts, search, parser, scope,
        )

        init { devices += this }

        suspend fun add(file: File, name: String = file.name): BookImporter.Result = importer.import(file, name, SourceKind.EPUB)
        suspend fun book(id: Long): Book = books.getBookById(id)!!
        suspend fun sittings() = db.readingSessionDao().getAllSessionsOnce()
        suspend fun read(book: Book, from: Long, to: Long) =
            db.readingSessionDao().insertSession(sitting(book, from, to)).also { db.bookDao().addReadingSeconds(book.id, (to - from) * 60) }
    }

    private fun sitting(book: Book, from: Long, to: Long) = ReadingSessionEntity(
        bookId = book.id, bookTitle = book.title, durationSeconds = (to - from) * 60, startedAt = from * 60_000, timestamp = to * 60_000,
    )

    /** One sync of [device] with the file, as FolderSync does it. */
    private suspend fun sync(device: Device, file: String?): String {
        val remote = file?.let { StatsBackupCodec.decode(it, allowEmpty = true) }
        remote?.let { device.stats.import(it, StatsImportMode.MERGE, restoreProgress = true) }
        val export = device.stats.export()
        return StatsBackupCodec.encode(remote?.let(export::withOthersFrom) ?: export)
    }

    @After
    fun close() {
        devices.forEach { d ->
            // Indexing goes on in the background, and would write into the folder being removed.
            runBlocking { d.scope.coroutineContext.job.cancelAndJoin() }
            d.db.close()
            d.root.deleteRecursively()
        }
        shared.deleteRecursively()
        File(app.dataDir, "shared_prefs").listFiles { f -> f.name.startsWith("data-test-") }
            ?.forEach { app.deleteSharedPreferences(it.name.removeSuffix(".xml")) }
    }

    @Test
    fun a_book_whose_file_has_gone_is_given_it_back_with_its_place() = runBlocking {
        val d = Device("a")
        val file = epub("dune.epub", "Dune")
        val first = (d.add(file) as BookImporter.Result.Imported).book
        d.books.updateReadingProgress(first.id, 1, 2, 0.5f, 0.75f, "Two")
        assertTrue(d.add(file) is BookImporter.Result.AlreadyImported)

        File(first.filePath).delete()
        val again = d.add(file)
        assertTrue(again.toString(), again is BookImporter.Result.Restored)
        val book = d.book(first.id)
        assertTrue(File(book.filePath).isFile)
        assertEquals(1, book.currentPage)
        assertEquals(1, d.db.bookDao().getAllBooksOnce().size)
    }

    @Test
    fun different_books_of_one_name_imported_together_are_both_kept() = runBlocking {
        val d = Device("a")
        val files = (1..6).map { epub("$it.epub", "Book $it") }
        val results = files.map { f -> async(Dispatchers.IO) { d.add(f, "book.epub") } }.awaitAll()
        assertTrue(results.toString(), results.all { it is BookImporter.Result.Imported })
        val all = d.db.bookDao().getAllBooksOnce()
        assertEquals(6, all.map { it.filePath }.toSet().size)
        all.forEach { assertEquals(it.title, d.parser.readMetadata(it.filePath, withCover = false)?.title) }
    }

    @Test
    fun two_devices_agree_after_a_rename_a_longer_sitting_and_a_book_marked_unread() = runBlocking {
        val a = Device("a")
        val b = Device("b")
        val file = epub("dune.epub", "Dune")
        val onA = (a.add(file) as BookImporter.Result.Imported).book
        val onB = (b.add(file) as BookImporter.Result.Imported).book
        a.read(onA, 0, 10)
        var cloud = sync(b, sync(a, null))
        assertEquals(600L, b.book(onB.id).totalReadingSeconds)

        // The same sitting goes on, on A.
        val row = a.sittings().single()
        a.db.readingSessionDao().extendSession(row.id, 30 * 60, 30 * 60_000)
        a.db.bookDao().addReadingSeconds(onA.id, 20 * 60)
        cloud = sync(b, sync(a, cloud))
        assertEquals(1800L, b.sittings().single().durationSeconds)
        assertEquals(1800L, b.book(onB.id).totalReadingSeconds)

        // Renamed on B: its history stays one history.
        b.books.updateBook(b.book(onB.id).copy(title = "Dune, Book One", author = "F. Herbert"))
        cloud = sync(b, cloud)
        cloud = sync(a, cloud)
        cloud = sync(b, cloud)
        assertEquals(1, a.sittings().size)
        assertEquals(1, b.sittings().size)
        assertEquals(1800L, b.book(onB.id).totalReadingSeconds)

        // Marked unread on A after B read it: a sync does not bring the old place back.
        b.books.updateBook(b.book(onB.id).copy(title = "Dune", author = onA.author))
        b.books.updateReadingProgress(onB.id, 1, 2, 0.5f, 0.75f, "Two")
        cloud = sync(b, cloud)
        cloud = sync(a, cloud)
        assertEquals(1, a.book(onA.id).currentPage)
        a.books.resetReadingProgress(onA.id)
        sync(a, cloud)
        assertEquals(ReadingStatus.NOT_STARTED, a.book(onA.id).readingStatus)
    }

    @Test
    fun a_library_restore_returns_lost_files_and_follows_a_rename() = runBlocking {
        val d = Device("a")
        val lost = (d.add(epub("lost.epub", "Lost")) as BookImporter.Result.Imported).book
        val renamed = (d.add(epub("old.epub", "Old Name")) as BookImporter.Result.Imported).book
        d.read(renamed, 0, 10)
        val zip = Uri.fromFile(File(shared, "library.zip"))
        d.library.export(zip, includeBooks = true)

        File(lost.filePath).delete()
        d.books.updateBook(renamed.copy(title = "New Name", author = "Someone Else", totalReadingSeconds = 600))
        val outcome = d.library.import(zip)
        assertEquals(outcome.toString(), 1, outcome.booksAdded)
        assertEquals(outcome.toString(), 0, outcome.sessionsAdded)
        assertTrue(File(d.book(lost.id).filePath).isFile)
        assertEquals(2, d.db.bookDao().getAllBooksOnce().size)
        assertEquals(1, d.sittings().size)
        assertEquals(600L, d.book(renamed.id).totalReadingSeconds)
    }

    @Test
    fun searching_takes_operators_as_words_and_a_library_of_thousands() = runBlocking {
        val d = Device("a")
        val book = (d.add(epub("dune.epub", "Dune")) as BookImporter.Result.Imported).book
        d.search.indexBook(book.id)
        for (query in listOf("NOT", "words AND", "NEAR", "page OR", "\"", "after*")) d.search.search(query, 50)
        assertTrue(d.search.search("Words AND page", 50).isEmpty())
        assertTrue(d.search.search("words upon", 50).isNotEmpty())
        assertEquals(1, d.books.getBooksByIds((1L..3000L).toList()).size)
        d.books.updateFavorite((1L..3000L).toList(), true)
        assertTrue(d.book(book.id).isFavorite)
        assertEquals(0, d.books.searchBooks("%").first().size)
        assertNotEquals(0, d.books.searchBooks("DÜNE").first().size)
    }

    private fun epub(name: String, title: String): File {
        val container = """<?xml version="1.0"?><container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container"><rootfiles><rootfile full-path="content.opf" media-type="application/oebps-package+xml"/></rootfiles></container>"""
        val opf = """<?xml version="1.0" encoding="utf-8"?><package xmlns="http://www.idpf.org/2007/opf" version="2.0"><metadata xmlns:dc="http://purl.org/dc/elements/1.1/"><dc:title>$title</dc:title><dc:creator>Test Writer</dc:creator></metadata><manifest><item id="c1" href="one.xhtml" media-type="application/xhtml+xml"/><item id="c2" href="two.xhtml" media-type="application/xhtml+xml"/></manifest><spine><itemref idref="c1"/><itemref idref="c2"/></spine></package>"""
        fun chapter(n: String) = """<html xmlns="http://www.w3.org/1999/xhtml"><head><title>$n</title></head><body><h1>$title $n</h1>${"<p>Words upon words, page after page.</p>".repeat(20)}</body></html>"""
        return File(shared, name).also { file ->
            ZipOutputStream(file.outputStream()).use { zip ->
                mapOf(
                    "mimetype" to "application/epub+zip", "META-INF/container.xml" to container,
                    "content.opf" to opf, "one.xhtml" to chapter("One"), "two.xhtml" to chapter("Two"),
                ).forEach { (path, content) ->
                    zip.putNextEntry(ZipEntry(path))
                    zip.write(content.toByteArray())
                    zip.closeEntry()
                }
            }
        }
    }
}
