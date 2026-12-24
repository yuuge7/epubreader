package com.ebookreader.data.sync

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.content.edit
import androidx.core.net.toUri
import androidx.documentfile.provider.DocumentFile
import com.ebookreader.data.backup.StatsBackupCodec
import com.ebookreader.data.backup.StatsBackupManager
import com.ebookreader.di.ApplicationScope
import com.ebookreader.domain.model.SessionSnapshot
import com.ebookreader.domain.model.StatsBackup
import com.ebookreader.domain.model.StatsImportMode
import com.ebookreader.domain.model.withOthersFrom
import com.ebookreader.domain.repository.SettingsRepository
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Keeps reading history, progress and highlights in step between devices through a
 * folder the reader owns: one their phones already sync (Syncthing, or a cloud drive's
 * folder). No account and no server; the app reads and writes one file there.
 *
 * A sync merges the folder's file into this device (new sittings and highlights added,
 * a book's place taken from whichever device read it last) and writes the merged result
 * back, keeping what the file holds about books this device does not have. The books
 * themselves are not copied; they are matched by title and author.
 *
 * It runs every time the app is opened and left, so it does as little as it can: the
 * file is found once and remembered, and written only when the merge changed it.
 */
@Singleton
class FolderSync @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val backupManager: StatsBackupManager,
    private val settingsRepository: SettingsRepository,
    @param:ApplicationScope private val appScope: CoroutineScope,
) {
    sealed interface Result {
        data class Synced(val sessionsAdded: Int, val highlightsAdded: Int) : Result
        data object NoFolder : Result
        data class Failed(val message: String) : Result
    }

    private val running = Mutex()

    // Kept apart from the app's settings: every change there redraws the open screens.
    private val prefs = context.getSharedPreferences("folder_sync", Context.MODE_PRIVATE)
    private val _lastSyncAt = MutableStateFlow(prefs.getLong(KEY_LAST_SYNC, 0L).takeIf { it > 0 })
    /** When a sync last finished, or null. */
    val lastSyncAt: StateFlow<Long?> = _lastSyncAt.asStateFlow()

    /** Keeps access to [tree] across restarts, and makes it the sync folder. */
    suspend fun setFolder(tree: Uri) {
        runCatching { context.contentResolver.takePersistableUriPermission(tree, ACCESS) }
        forget()
        settingsRepository.editSettings { it.copy(syncFolder = tree.toString()) }
    }

    suspend fun clearFolder() {
        settingsRepository.getSettings().first().syncFolder?.let { uri ->
            runCatching { context.contentResolver.releasePersistableUriPermission(uri.toUri(), ACCESS) }
        }
        forget()
        settingsRepository.editSettings { it.copy(syncFolder = null) }
    }

    /** The folder's name as its app shows it, for the settings row. */
    fun folderName(uri: String): String? =
        runCatching { DocumentFile.fromTreeUri(context, uri.toUri())?.name }.getOrNull()

    /** A sync in the background, when there is a folder: on opening and leaving the app. */
    fun syncInBackground() {
        appScope.launch { syncNow() }
    }

    suspend fun syncNow(): Result = running.withLock {
        withContext(Dispatchers.IO) {
            val folder = settingsRepository.getSettings().first().syncFolder ?: return@withContext Result.NoFolder
            try {
                val file = syncFile(folder)
                    ?: return@withContext Result.Failed("The sync folder can't be reached. Choose it again.")
                val tree = DocumentFile.fromTreeUri(context, folder.toUri())
                // A write cut short leaves its complete copy beside the file: that one is
                // what the last sync meant to write.
                val pending = tree?.findFile(PENDING_NAME)
                val unfinished = pending?.let { runCatching { readSyncFile(it) }.getOrNull() }
                val remote = if (unfinished == null) readSyncFile(file)
                else runCatching { readSyncFile(file) }.getOrNull()
                // Both, when both can be read: another device may have written since.
                val sources = listOfNotNull(remote, unfinished).sortedByDescending { it.exportedAt }
                val imported = sources.map { backupManager.import(it, StatsImportMode.MERGE, restoreProgress = true) }
                val merged = sources.fold(backupManager.export()) { all, source -> all.withOthersFrom(source) }
                if (remote == null || !sameContent(merged, remote) || pending != null) {
                    val bytes = StatsBackupCodec.encode(merged).toByteArray()
                    // The whole new file goes beside the old one first, so a write that is
                    // cut short (the app killed, the disk full) leaves one complete copy;
                    // the next sync takes it from there.
                    val side = pending ?: tree?.createFile(StatsBackupCodec.MIME_TYPE, PENDING_NAME)
                    side?.let { write(it, bytes) }
                    // "wt" truncates: a shorter file must not keep the tail of the longer one.
                    if (!write(file, bytes)) return@withContext Result.Failed("The sync file could not be written.")
                    side?.delete()
                }
                val now = System.currentTimeMillis()
                prefs.edit { putLong(KEY_LAST_SYNC, now) }
                _lastSyncAt.value = now
                Result.Synced(imported.sumOf { it.sessionsImported }, imported.sumOf { it.highlightsImported })
            } catch (e: StatsBackupCodec.InvalidBackupException) {
                Result.Failed("The sync file in that folder is damaged: ${e.message}")
            } catch (e: Exception) {
                Result.Failed(e.message ?: "Sync failed")
            }
        }
    }

    /** The sync file, found (or made) once and then remembered; null if the folder is gone. */
    private fun syncFile(folder: String): DocumentFile? {
        prefs.getString(KEY_FILE, null)?.let { known ->
            DocumentFile.fromSingleUri(context, known.toUri())?.takeIf { it.exists() }?.let { return it }
        }
        val tree = DocumentFile.fromTreeUri(context, folder.toUri())?.takeIf { it.canWrite() } ?: return null
        val file = tree.findFile(FILE_NAME) ?: tree.createFile(StatsBackupCodec.MIME_TYPE, FILE_NAME) ?: return null
        prefs.edit { putString(KEY_FILE, file.uri.toString()) }
        return file
    }

    /** Whether writing [merged] would change nothing that [remote] holds; order aside. */
    private fun sameContent(merged: StatsBackup, remote: StatsBackup): Boolean =
        merged.books.toSet() == remote.books.toSet() &&
            merged.sessions.withoutFormats() == remote.sessions.withoutFormats() &&
            merged.highlights.toSet() == remote.highlights.toSet()

    /**
     * A device with the EPUB and one with the PDF of a book would each put its own format on
     * the same sittings, and write the file again at every sync, for ever.
     */
    private fun List<SessionSnapshot>.withoutFormats() = mapTo(HashSet()) { it.copy(bookFormat = null) }

    private fun readSyncFile(doc: DocumentFile): StatsBackup? =
        context.contentResolver.openInputStream(doc.uri)
            ?.use { it.readBytes().decodeToString() }
            ?.takeIf { it.isNotBlank() }
            ?.let { StatsBackupCodec.decode(it, allowEmpty = true) }

    private fun write(doc: DocumentFile, bytes: ByteArray): Boolean =
        context.contentResolver.openOutputStream(doc.uri, "wt")?.use { it.write(bytes); true } ?: false

    private fun forget() {
        prefs.edit { remove(KEY_FILE).remove(KEY_LAST_SYNC) }
        _lastSyncAt.value = null
    }

    companion object {
        /** The name sync tools and the reader see in the folder. */
        const val FILE_NAME = "ebook-reader-sync.json"
        /** The next version of [FILE_NAME] while it is being written. */
        private const val PENDING_NAME = "ebook-reader-sync.pending.json"
        private const val KEY_FILE = "file"
        private const val KEY_LAST_SYNC = "last_sync_at"
        private const val ACCESS = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
    }
}
