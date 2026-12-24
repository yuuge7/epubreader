package com.ebookreader.presentation.catalog

import android.content.Context
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.ebookreader.data.library.BookImporter
import com.ebookreader.data.opds.CatalogException
import com.ebookreader.data.opds.OpdsClient
import com.ebookreader.data.opds.OpdsEntry
import com.ebookreader.data.opds.OpdsLink
import com.ebookreader.data.opds.OpdsParser
import com.ebookreader.di.ApplicationScope
import com.ebookreader.domain.model.Book
import com.ebookreader.domain.model.OpdsCatalog
import com.ebookreader.domain.repository.SettingsRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.io.File
import javax.inject.Inject

/** One page of a catalogue, as the reader walked to it. */
data class CatalogPage(
    /** Which visit this is: the same address opened twice is two pages. */
    val id: Long,
    val url: String,
    val title: String,
    val entries: List<OpdsEntry> = emptyList(),
    val next: String? = null,
    val searchTemplate: String? = null,
    val isLoading: Boolean = true,
    val isLoadingMore: Boolean = false,
    /** The next page could not be loaded; the foot of the list offers to try again. */
    val loadMoreFailed: Boolean = false,
    val error: String? = null,
)

sealed interface DownloadState {
    data class Running(val progress: Float?) : DownloadState
    data class Done(val book: Book) : DownloadState
}

data class CatalogUiState(
    /** Pages opened so far, the current one last. Empty shows the list of catalogues. */
    val pages: List<CatalogPage> = emptyList(),
    /** By the address of the file being downloaded. */
    val downloads: Map<String, DownloadState> = emptyMap(),
    val message: String? = null,
    val isAddingCatalog: Boolean = false,
) {
    val current: CatalogPage? get() = pages.lastOrNull()
}

/**
 * Browsing an online catalogue: a stack of pages from the catalogue's start page down to
 * a book, searching where the catalogue allows it, and downloads straight into the library.
 */
@HiltViewModel
class CatalogViewModel @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val client: OpdsClient,
    private val importer: BookImporter,
    private val settingsRepository: SettingsRepository,
    @param:ApplicationScope private val appScope: CoroutineScope,
    private val savedState: SavedStateHandle,
) : ViewModel() {

    private val _uiState = MutableStateFlow(CatalogUiState())
    val uiState: StateFlow<CatalogUiState> = _uiState.asStateFlow()

    // One entry per address: a catalogue saved twice (or one that repeats a built-in one,
    // as older versions allowed) would otherwise break the list, which keys on the address.
    val catalogs: StateFlow<List<OpdsCatalog>> = settingsRepository.getSettings()
        .map { s -> (BuiltInCatalogs + s.catalogs).distinctBy { catalogKey(it.url) } }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), BuiltInCatalogs)

    /** Loading the open page, or more of it; only ever one at a time. */
    private var loadJob: Job? = null
    private var nextPageId = 0L

    init {
        // The pages walked to, back after the process was ended in the background. Only the
        // page on top is loaded now; the others load when Back reaches them.
        val urls = savedState.get<ArrayList<String>>(KEY_URLS).orEmpty()
        val titles = savedState.get<ArrayList<String>>(KEY_TITLES).orEmpty()
        if (urls.isNotEmpty() && urls.size == titles.size) {
            _uiState.update { s -> s.copy(pages = urls.indices.map { i -> CatalogPage(nextPageId++, urls[i], titles[i]) }) }
            _uiState.value.current?.let(::load)
        }
    }

    private fun saveStack(pages: List<CatalogPage>) {
        savedState[KEY_URLS] = ArrayList(pages.map { it.url })
        savedState[KEY_TITLES] = ArrayList(pages.map { it.title })
    }

    fun openCatalog(catalog: OpdsCatalog) = push(catalog.url, catalog.title)

    fun openEntry(entry: OpdsEntry) {
        entry.navigation?.let { push(it.href, entry.title) }
    }

    fun openLink(link: OpdsLink) = push(link.href, link.title?.trimEnd('…', '.') ?: "Catalogue")

    fun search(query: String) {
        val template = _uiState.value.current?.searchTemplate ?: return
        if (query.isBlank()) return
        push(OpdsParser.searchUrl(template, query), "“${query.trim()}”")
    }

    /** One page back; false when already at the list of catalogues. */
    fun back(): Boolean {
        if (_uiState.value.pages.isEmpty()) return false
        loadJob?.cancel()
        _uiState.update { it.copy(pages = it.pages.dropLast(1)) }
        saveStack(_uiState.value.pages)
        // A page whose load was cut short by opening another one (or that came back after
        // the process ended) is loaded now that it shows again.
        _uiState.value.current?.takeIf { it.isLoading || it.isLoadingMore }?.let { page ->
            updatePage(page.id) { it.copy(isLoadingMore = false) }
            if (page.isLoading) load(page)
        }
        return true
    }

    fun retry() {
        val page = _uiState.value.current ?: return
        updatePage(page.id) { it.copy(isLoading = true, error = null) }
        load(page)
    }

    private fun push(url: String, title: String) {
        val inherited = _uiState.value.current?.searchTemplate
        val page = CatalogPage(nextPageId++, url, title, searchTemplate = inherited)
        _uiState.update { it.copy(pages = it.pages + page) }
        saveStack(_uiState.value.pages)
        load(page)
    }

    private fun load(page: CatalogPage) {
        val id = page.id
        loadJob?.cancel()
        loadJob = viewModelScope.launch {
            val result = runCatching { client.feed(page.url) }
            val feed = result.getOrElse { e ->
                if (e is CancellationException) throw e
                updatePage(id) { it.copy(isLoading = false, error = e.message ?: "This page could not be loaded") }
                return@launch
            }
            updatePage(id) {
                it.copy(
                    title = feed.title.ifBlank { it.title },
                    // The list keys on the entry id: a feed that repeats one must not break it.
                    entries = feed.entries.distinctBy { e -> e.id },
                    next = feed.next,
                    isLoading = false,
                    error = null,
                )
            }
            saveStack(_uiState.value.pages)
            // The search address can take one more request to find; the page shows first.
            // Its own job: opening a book's page meanwhile must not leave this one without.
            viewModelScope.launch {
                client.searchTemplate(feed)?.let { template -> updatePage(id) { it.copy(searchTemplate = template) } }
            }
        }
    }

    fun loadMore() {
        val page = _uiState.value.current ?: return
        val next = page.next ?: return
        if (page.isLoadingMore || page.isLoading) return
        updatePage(page.id) { it.copy(isLoadingMore = true, loadMoreFailed = false) }
        loadJob = viewModelScope.launch {
            try {
                val feed = runCatching { client.feed(next) }.getOrElse { e ->
                    if (e is CancellationException) throw e
                    updatePage(page.id) { it.copy(loadMoreFailed = true) }
                    _uiState.update { it.copy(message = e.message) }
                    return@launch
                }
                updatePage(page.id) { p ->
                    val seen = p.entries.mapTo(HashSet()) { it.id }
                    val fresh = feed.entries.distinctBy { it.id }.filter { it.id !in seen }
                    // A page with nothing new on it is the end: some catalogues answer past
                    // their last page with the same one again, for ever.
                    p.copy(entries = p.entries + fresh, next = feed.next.takeIf { fresh.isNotEmpty() })
                }
            } finally {
                // Also when the load is cancelled by opening another page: coming Back must
                // be able to ask again.
                updatePage(page.id) { it.copy(isLoadingMore = false) }
            }
        }
    }

    /** Changes page [id] if it is still open; a page the reader has left stays gone. */
    private fun updatePage(id: Long, transform: (CatalogPage) -> CatalogPage) = _uiState.update { state ->
        state.copy(pages = state.pages.map { p -> if (p.id == id) transform(p) else p })
    }

    // ── Downloads ────────────────────────────────────────────────────────────

    /**
     * Downloads [link] and adds it to the library. Runs on the app's scope, so a download
     * the reader leaves the catalogue during still lands.
     */
    fun download(entry: OpdsEntry, link: OpdsLink) {
        val key = link.href
        if (_uiState.value.downloads[key] is DownloadState.Running) return
        setDownload(key, DownloadState.Running(null))
        appScope.launch {
            val dir = File(context.cacheDir, "downloads").apply { mkdirs() }
            val downloaded = runCatching {
                client.download(link, entry.title, dir) { p -> setDownload(key, DownloadState.Running(p)) }
            }.getOrElse { e ->
                setDownload(key, null)
                _uiState.update { it.copy(message = e.message ?: "The download failed") }
                return@launch
            }
            val result = try {
                importer.import(downloaded.file, downloaded.fileName, downloaded.kind)
            } finally {
                downloaded.file.delete()
            }
            setDownload(key, result.book?.let(DownloadState::Done))
            _uiState.update { it.copy(message = result.message) }
        }
    }

    private fun setDownload(key: String, state: DownloadState?) = _uiState.update {
        it.copy(downloads = if (state == null) it.downloads - key else it.downloads + (key to state))
    }

    fun consumeMessage() = _uiState.update { it.copy(message = null) }

    // ── Catalogues the reader adds ───────────────────────────────────────────

    /** Checks that [url] is a catalogue, then keeps it under its own title. */
    fun addCatalog(url: String) {
        val address = normalizeCatalogUrl(url) ?: run {
            _uiState.update { it.copy(message = "That is not a web address") }
            return
        }
        catalogs.value.firstOrNull { catalogKey(it.url) == catalogKey(address) }?.let { known ->
            _uiState.update { it.copy(message = "“${known.title}” is already in the list") }
            return
        }
        _uiState.update { it.copy(isAddingCatalog = true) }
        viewModelScope.launch {
            val feed = runCatching { client.feed(address) }.getOrElse { e ->
                if (e is CancellationException) throw e
                _uiState.update { it.copy(isAddingCatalog = false, message = e.message) }
                return@launch
            }
            val title = feed.title.ifBlank { address.substringAfter("://").substringBefore('/') }
            settingsRepository.editSettings { s ->
                val known = (BuiltInCatalogs + s.catalogs).any { catalogKey(it.url) == catalogKey(address) }
                if (known) s else s.copy(catalogs = s.catalogs + OpdsCatalog(title, address))
            }
            _uiState.update { it.copy(isAddingCatalog = false, message = "Added “$title”") }
        }
    }

    fun removeCatalog(catalog: OpdsCatalog) {
        viewModelScope.launch {
            settingsRepository.editSettings { s -> s.copy(catalogs = s.catalogs - catalog) }
        }
    }

    fun isBuiltIn(catalog: OpdsCatalog) = catalog in BuiltInCatalogs

    companion object {
        val BuiltInCatalogs = listOf(
            OpdsCatalog("Project Gutenberg", "https://www.gutenberg.org/ebooks.opds/"),
        )

        private const val KEY_URLS = "catalog_page_urls"
        private const val KEY_TITLES = "catalog_page_titles"

        /**
         * [input] as an http(s) address with a host, "https://" assumed when no scheme is
         * typed; null for anything else (ftp:, file:, a bare word with no dot).
         */
        internal fun normalizeCatalogUrl(input: String): String? {
            val text = input.trim()
            if (text.isEmpty() || text.any { it.isWhitespace() }) return null
            val withScheme = if ("://" in text) text else "https://$text"
            val uri = runCatching { java.net.URI(withScheme) }.getOrNull() ?: return null
            val scheme = uri.scheme?.lowercase()
            if (scheme != "http" && scheme != "https") return null
            val host = uri.host?.takeIf { it.isNotBlank() && '.' in it } ?: return null
            return withScheme.replaceFirst(uri.scheme, scheme).replaceFirst(uri.host, host.lowercase())
        }

        /** Two addresses that name the same catalogue: scheme, host case and a final slash aside. */
        internal fun catalogKey(url: String): String =
            url.trim().substringAfter("://").trimEnd('/').let { rest ->
                val host = rest.substringBefore('/')
                host.lowercase() + rest.removePrefix(host)
            }
    }
}
