package com.ebookreader.data.library

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import androidx.documentfile.provider.DocumentFile
import com.ebookreader.data.epub.EpubParser
import com.ebookreader.di.ApplicationScope
import com.ebookreader.domain.model.Book
import com.ebookreader.domain.model.BookFormat
import com.ebookreader.domain.model.ChapterLayout
import com.ebookreader.domain.model.FileNameMetadata
import com.ebookreader.domain.repository.BookRepository
import com.ebookreader.domain.repository.BookTextSearch
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest
import javax.inject.Inject
import javax.inject.Singleton

/** The kinds of file the library takes, as found by extension and then by MIME type. */
enum class SourceKind(val extensions: List<String>, val mimeTypes: List<String>) {
    EPUB(listOf("epub"), listOf("application/epub+zip")),
    PDF(listOf("pdf"), listOf("application/pdf")),
    CBZ(listOf("cbz"), listOf("application/vnd.comicbook+zip", "application/x-cbz")),
    CBR(listOf("cbr"), listOf("application/vnd.comicbook-rar", "application/x-cbr")),
    TXT(listOf("txt"), listOf("text/plain")),
    MARKDOWN(listOf("md", "markdown"), listOf("text/markdown", "text/x-markdown")),
    FB2(listOf("fb2"), listOf("application/x-fictionbook+xml", "application/x-fictionbook")),
    FB2_ZIP(listOf("fb2.zip", "fbz"), emptyList()),
    MOBI(listOf("mobi", "prc"), listOf("application/x-mobipocket-ebook")),
    AZW3(listOf("azw3", "azw", "kf8"), listOf("application/vnd.amazon.mobi8-ebook", "application/vnd.amazon.ebook"));

    companion object {
        /** Every MIME type the import picker should offer. */
        val pickerMimeTypes: Array<String> =
            (entries.flatMap { it.mimeTypes } + "application/octet-stream" + "application/zip").distinct().toTypedArray()

        fun detect(fileName: String, mimeType: String?): SourceKind? {
            val lower = fileName.lowercase()
            // Longest extension first, so "x.fb2.zip" is FB2_ZIP and not a plain zip.
            entries.flatMap { kind -> kind.extensions.map { it to kind } }
                .sortedByDescending { it.first.length }
                .firstOrNull { (ext, _) -> lower.endsWith(".$ext") }
                ?.let { return it.second }
            val mime = mimeType?.lowercase()?.substringBefore(';')?.trim() ?: return null
            return entries.firstOrNull { mime in it.mimeTypes }
        }
    }
}

/**
 * A file ready for the library and what was found in it: a converted book, or one the
 * readers open as it is.
 */
data class ConvertedBook(
    val file: File,
    val format: BookFormat,
    val title: String?,
    val author: String?,
    val coverPath: String? = null,
    val series: String? = null,
    val seriesIndex: Float? = null,
    /** Pages, where the format has them before it is opened (comics). */
    val totalPages: Int = 0,
    val description: String? = null,
)

/**
 * Brings a file into the library: copies it into the app's own storage, converts it if
 * it is in a format the readers do not open directly, reads its title, author, cover and
 * series, and adds it to the search index in the background.
 */
@Singleton
class BookImporter @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val bookRepository: BookRepository,
    private val epubParser: EpubParser,
    private val coverMaker: CoverMaker,
    private val converters: FormatConverters,
    private val textSearch: BookTextSearch,
    @param:ApplicationScope private val appScope: CoroutineScope,
) {
    sealed interface Result {
        /** The book as it is in the library afterwards, new or already there; null on failure. */
        val book: Book? get() = null
        /** What happened, in words for the reader. */
        val message: String

        data class Imported(override val book: Book) : Result {
            override val message get() = "Added “${book.title}”"
        }
        /** The file of a book whose own had gone; its place, marks and history were kept. */
        data class Restored(override val book: Book) : Result {
            override val message get() = "“${book.title}” has its file again"
        }
        data class AlreadyImported(override val book: Book) : Result {
            override val message get() = "Already in your library"
        }
        data class Unsupported(val fileName: String) : Result {
            override val message get() = "$fileName is not a format this app reads"
        }
        data class Failed(override val message: String) : Result
    }

    /** One at a time from the point where names are taken and doubles looked for. */
    private val placing = Mutex()

    private val booksDir: File get() = File(context.filesDir, "books").also { it.mkdirs() }

    private companion object {
        /** Folders inside the picked one that are looked into: a library, not a whole drive. */
        const val MAX_FOLDER_DEPTH = 4
    }

    /** Imports from a content or file URI, as given by the picker or another app. */
    suspend fun import(uri: Uri, onProgress: (Float) -> Unit = {}): Result = withContext(Dispatchers.IO) {
        val resolver = context.contentResolver
        val fileName = displayName(uri)
        val kind = SourceKind.detect(fileName, runCatching { resolver.getType(uri) }.getOrNull())
            ?: return@withContext Result.Unsupported(fileName)
        val totalBytes = runCatching {
            resolver.openAssetFileDescriptor(uri, "r")?.use { it.length }
        }.getOrNull()?.takeIf { it > 0 } ?: -1L
        // A provider refuses with an exception, not a null: a grant that has expired, a
        // file that went away.
        val input = try {
            resolver.openInputStream(uri)
        } catch (e: Exception) {
            null
        } ?: return@withContext Result.Failed("Could not read $fileName")
        input.use { importStream(it, fileName, kind, totalBytes, onProgress) }
    }

    /** What a folder import brought in. */
    data class FolderOutcome(val imported: Int, val alreadyThere: Int, val failed: Int, val found: Int) {
        val message: String
            get() = when {
                found == 0 -> "No books in that folder"
                else -> buildList {
                    add(if (imported == 1) "1 book added" else "$imported books added")
                    if (alreadyThere > 0) add("$alreadyThere already in your library")
                    if (failed > 0) add("$failed could not be read")
                }.joinToString(", ")
            }
    }

    /**
     * Imports every file in [tree] (a folder picked with the system's folder picker) that is
     * in a format the library takes, in subfolders too, a few levels down.
     *
     * @param onProgress files done, files found, and how far into the current one.
     */
    suspend fun importFolder(tree: Uri, onProgress: (done: Int, total: Int, file: Float) -> Unit): FolderOutcome {
        val files = withContext(Dispatchers.IO) {
            val root = DocumentFile.fromTreeUri(context, tree) ?: return@withContext emptyList()
            val found = mutableListOf<DocumentFile>()
            fun walk(dir: DocumentFile, depth: Int) {
                dir.listFiles().sortedBy { it.name?.lowercase() }.forEach { f ->
                    when {
                        f.isDirectory && depth < MAX_FOLDER_DEPTH -> walk(f, depth + 1)
                        f.isFile && SourceKind.detect(f.name.orEmpty(), f.type) != null -> found += f
                    }
                }
            }
            runCatching { walk(root, 0) }
            found
        }
        var imported = 0
        var already = 0
        var failed = 0
        files.forEachIndexed { i, file ->
            onProgress(i, files.size, 0f)
            when (import(file.uri) { p -> onProgress(i, files.size, p) }) {
                is Result.Imported, is Result.Restored -> imported++
                is Result.AlreadyImported -> already++
                else -> failed++
            }
        }
        return FolderOutcome(imported, already, failed, files.size)
    }

    /** Imports a file already on the device, a catalogue download for example. */
    suspend fun import(file: File, fileName: String, kind: SourceKind): Result = withContext(Dispatchers.IO) {
        val input = try {
            file.inputStream()
        } catch (e: IOException) {
            return@withContext Result.Failed("Could not read $fileName")
        }
        input.use { importStream(it, fileName, kind, file.length(), {}) }
    }

    private suspend fun importStream(
        input: InputStream,
        rawName: String,
        kind: SourceKind,
        totalBytes: Long,
        onProgress: (Float) -> Unit,
    ): Result {
        val fileName = rawName.replace(Regex("""[/\\]"""), "_")
        // A name of its own: two imports can begin within the same tick of the clock.
        val staging = try {
            File.createTempFile("import_", null, context.cacheDir)
        } catch (e: IOException) {
            return Result.Failed("There is no room to import $fileName")
        }
        try {
            val digest = MessageDigest.getInstance("SHA-256")
            copyWithProgress(input, staging, totalBytes, onProgress, digest)
            val hash = digest.hex()
            return placing.withLock { place(staging, hash, fileName, kind) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return Result.Failed(e.message ?: "Could not import $fileName")
        } catch (e: OutOfMemoryError) {
            // A file built to blow up when unpacked (or simply too big) fails this import,
            // not the app.
            return Result.Failed("$fileName is too large to open")
        } catch (e: StackOverflowError) {
            return Result.Failed("$fileName is nested too deeply to read")
        } finally {
            staging.delete()
        }
    }

    /** Gives the copied file its place in the library: a new book, or one that is there already. */
    private suspend fun place(staging: File, hash: String, fileName: String, kind: SourceKind): Result {
        val direct = kind == SourceKind.EPUB || kind == SourceKind.PDF || kind == SourceKind.CBZ
        // Only the stored file's name is cut short: the title may have to come from the whole.
        val storedName = capFileName(fileName)
        val finalName = if (direct) storedName else converters.outputName(storedName, kind)
        // The same file under another name, or from another folder, is the same book. Books
        // from before hashes were kept are told by their name, and then by what is in them.
        val known = bookRepository.getBookByContentHash(hash)
            ?: bookRepository.getBookByFilePath(File(booksDir, finalName).absolutePath)
                ?.takeIf { it.contentHash == null && it.sourceFormat == (if (direct) null else kind.label) }
                ?.takeIf { b ->
                    val file = File(b.filePath)
                    // With its file gone, a book kept as it came is still known by its size:
                    // another book of the same name must not take its place.
                    if (!file.isFile) !direct || b.fileSize <= 0L || b.fileSize == staging.length()
                    else direct && file.length() == staging.length() && file.sha256() == hash
                }
        if (known != null && File(known.filePath).isFile) return Result.AlreadyImported(known)

        val dest = freeDestination(finalName)
        var placed = false
        try {
            val found = if (direct) {
                if (!staging.renameTo(dest)) staging.copyTo(dest, overwrite = true)
                describe(dest, kind)
            } else converters.convert(kind, staging, fileName, dest)
            val result = if (known != null) giveBack(known, found, hash) else add(found, hash, fileName, kind, direct)
            placed = true
            return result
        } finally {
            if (!placed) dest.delete()
        }
    }

    /**
     * A book whose file had gone gets it back. Everything else about it stays as it was:
     * removing it to import it anew would take the place, bookmarks and highlights with it.
     */
    private suspend fun giveBack(book: Book, found: ConvertedBook, hash: String): Result {
        bookRepository.updateFile(book.id, found.file.absolutePath, found.file.length(), hash)
        runCatching { epubParser.clearCache(book.filePath) }
        val hasCover = book.coverPath?.let { File(it).isFile } == true
        if (!hasCover) bookRepository.updateCover(book.id, found.coverPath)
        else if (found.coverPath != book.coverPath) found.coverPath?.let { File(it).delete() }
        if (book.format == BookFormat.EPUB) appScope.launch { textSearch.indexBook(book.id) }
        return Result.Restored(bookRepository.getBookById(book.id) ?: book)
    }

    private suspend fun add(found: ConvertedBook, hash: String, fileName: String, kind: SourceKind, direct: Boolean): Result {
        val baseName = fileName.substringBeforeLast(".")
        // A file without a title or author of its own may still say them in its name.
        val fromName = FileNameMetadata.parse(fileName)
        // Converters fall back to the file name for a book without a title; a book that
        // comes as it is says its title itself, even when the file is named after it.
        val ownTitle = found.title?.takeIf {
            it.isNotBlank() && (direct || (it != baseName && it != FileNameMetadata.stem(fileName)))
        }
        val ownAuthor = found.author?.takeIf {
            it.isNotBlank() && !it.equals("Unknown Author", ignoreCase = true) && !it.equals("Unknown", ignoreCase = true)
        }
        val nameSeries = fromName?.series?.takeIf { ownTitle == null && found.series == null }
        val book = Book(
            title = ownTitle ?: fromName?.title ?: baseName,
            author = ownAuthor ?: fromName?.author ?: "Unknown Author",
            filePath = found.file.absolutePath,
            format = found.format,
            coverPath = found.coverPath,
            totalPages = found.totalPages,
            fileSize = found.file.length(),
            series = found.series ?: nameSeries,
            seriesIndex = found.seriesIndex ?: fromName?.seriesIndex?.takeIf { nameSeries != null },
            sourceFormat = if (direct) null else kind.label,
            // Empty rather than null: looked for, and there was none.
            description = found.description.orEmpty(),
            contentHash = hash,
            chapterLayout = ChapterLayout.CURRENT,
        )
        val id = bookRepository.insertBook(book)
        if (book.format == BookFormat.EPUB) appScope.launch { textSearch.indexBook(id) }
        return Result.Imported(book.copy(id = id))
    }

    /** Title, author, cover and series of a file the readers open as it is. */
    private fun describe(file: File, kind: SourceKind): ConvertedBook = when (kind) {
        SourceKind.EPUB -> {
            val meta = epubParser.readMetadata(file.absolutePath)
                ?: throw IllegalArgumentException("This EPUB could not be read")
            ConvertedBook(
                file = file,
                format = BookFormat.EPUB,
                title = meta.title.takeIf { it != "Unknown Title" },
                author = meta.author,
                coverPath = meta.coverImage?.let { coverMaker.imageCover(it, file.name) },
                series = meta.series,
                seriesIndex = meta.seriesIndex,
                description = meta.description,
            )
        }
        SourceKind.PDF -> ConvertedBook(file, BookFormat.PDF, title = null, author = null, coverPath = coverMaker.pdfCover(file))
        SourceKind.CBZ -> converters.describeComic(file)
        else -> error("Not a direct format: $kind")
    }

    private fun displayName(uri: Uri): String {
        runCatching {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0)?.let { return it }
            }
        }
        return uri.lastPathSegment?.substringAfterLast('/') ?: "Unknown"
    }

    /**
     * [fileName] in the books folder, or "name (2)" and so on. Two unrelated books can share
     * a file name, and a name is taken as long as a book is kept under it, even one whose
     * file has gone. The file is made at once, empty, which claims the name against a backup
     * being restored at the same time.
     */
    private suspend fun freeDestination(fileName: String): File {
        val base = fileName.substringBeforeLast(".", fileName)
        val ext = fileName.substringAfterLast(".", "")
        var index = 1
        while (true) {
            val name = if (index == 1) fileName else if (ext.isEmpty()) "$base ($index)" else "$base ($index).$ext"
            val candidate = File(booksDir, name)
            if (bookRepository.getBookByFilePath(candidate.absolutePath) == null && candidate.createNewFile()) return candidate
            index++
        }
    }
}

/** The badge label for a converted book's original format. */
val SourceKind.label: String
    get() = when (this) {
        SourceKind.MARKDOWN -> "MD"
        SourceKind.FB2_ZIP -> "FB2"
        else -> name
    }
