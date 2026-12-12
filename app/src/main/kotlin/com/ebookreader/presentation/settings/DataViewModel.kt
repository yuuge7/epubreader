package com.ebookreader.presentation.settings

import android.content.Context
import android.net.Uri
import android.text.format.Formatter
import androidx.lifecycle.ViewModel
import com.ebookreader.data.backup.LibraryBackupManager
import com.ebookreader.data.library.StorageInfo
import com.ebookreader.data.library.StorageUse
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import com.ebookreader.di.ApplicationScope
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import javax.inject.Inject
import javax.inject.Singleton

data class DataState(
    val storage: StorageUse? = null,
    val busy: Boolean = false,
    /** 0..1 while a backup or restore runs. */
    val progress: Float? = null,
    val message: String? = null,
)

/**
 * The Data page's work: the full backup, restore, and the storage the app uses.
 *
 * A singleton running in the application's scope, so that a backup or restore goes on to
 * the end when the reader leaves the page. In the page's own scope, Back cancelled a
 * restore half-way and left the backup file half-written. Coming back to the page shows
 * the work still running, and its result once done.
 */
@Singleton
class DataOperations @Inject constructor(
    private val backup: LibraryBackupManager,
    private val storage: StorageInfo,
    @param:ApplicationContext private val context: Context,
    @param:ApplicationScope private val appScope: CoroutineScope,
) {
    private val _state = MutableStateFlow(DataState())
    val state: StateFlow<DataState> = _state.asStateFlow()

    fun measure() {
        appScope.launch { _state.update { it.copy(storage = storage.measure()) } }
    }

    fun clearCache() {
        if (!begin()) return
        appScope.launch {
            val freed = storage.clearCache()
            _state.update {
                it.copy(busy = false, progress = null, message = "Cleared " + Formatter.formatShortFileSize(context, freed))
            }
            measure()
        }
    }

    fun backUp(target: Uri, includeBooks: Boolean) = run("Backup saved") {
        backup.export(target, includeBooks) { p -> _state.update { it.copy(progress = p) } }
    }

    fun restore(source: Uri) = run(null) {
        backup.import(source) { p -> _state.update { it.copy(progress = p) } }.message
    }

    /** Marks the page busy; false if something is running already. */
    private fun begin(): Boolean {
        var started = false
        _state.update { if (it.busy) it else it.copy(busy = true, progress = 0f).also { started = true } }
        return started
    }

    private fun run(done: String?, work: suspend () -> Any?) {
        if (!begin()) return
        appScope.launch {
            val message = try {
                val result = work()
                done ?: result as? String ?: "Done"
            } catch (e: LibraryBackupManager.InvalidBackupException) {
                e.message
            } catch (e: Exception) {
                "Failed: ${e.message ?: "unknown error"}"
            }
            _state.update { it.copy(busy = false, progress = null, message = message) }
            measure()
        }
    }

    fun consumeMessage() = _state.update { it.copy(message = null) }
}

/** Settings' Data page. */
@HiltViewModel
class DataViewModel @Inject constructor(
    private val operations: DataOperations,
) : ViewModel() {

    val state: StateFlow<DataState> = operations.state

    init {
        operations.measure()
    }

    fun clearCache() = operations.clearCache()
    fun backUp(target: Uri, includeBooks: Boolean) = operations.backUp(target, includeBooks)
    fun restore(source: Uri) = operations.restore(source)
    fun consumeMessage() = operations.consumeMessage()
}
