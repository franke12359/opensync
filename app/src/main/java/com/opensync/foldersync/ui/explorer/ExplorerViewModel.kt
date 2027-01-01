package com.opensync.foldersync.ui.explorer

import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.opensync.foldersync.Graph
import com.opensync.foldersync.R
import com.opensync.foldersync.files.Clipboard
import com.opensync.foldersync.files.DEFAULT_LOCAL_DIR
import com.opensync.foldersync.files.ExplorerLocation
import com.opensync.foldersync.files.ExplorerRepository
import com.opensync.foldersync.gallery.isVideoName
import com.opensync.foldersync.files.OpenedFile
import com.opensync.foldersync.files.ShareInbox
import com.opensync.foldersync.files.SharedClipboard
import com.opensync.foldersync.files.ShareRequest
import com.opensync.foldersync.files.SharedItem
import com.opensync.foldersync.files.SortBy
import com.opensync.foldersync.provider.RemoteFile
import com.opensync.foldersync.share.ShareBundle
import com.opensync.foldersync.share.ShareUtil
import com.opensync.foldersync.update.AppPrefs
import com.opensync.foldersync.vault.VaultManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

data class ExplorerUiState(
    val location: ExplorerLocation = ExplorerLocation.LocalRoot,
    val locationLabel: String = Graph.appContext.getString(R.string.internal_storage),
    val relDir: String = DEFAULT_LOCAL_DIR,
    val entries: List<RemoteFile> = emptyList(),
    val selection: Set<String> = emptySet(),
    val loading: Boolean = false,
    val error: String? = null,
    val sortBy: SortBy = SortBy.NAME,
    val ascending: Boolean = true,
    val showHidden: Boolean = false,
    val hasClipboard: Boolean = false,
    val pendingShareCount: Int = 0,
    val busyMessage: String? = null,
    val directoryFileCounts: Map<String, Long> = emptyMap(),
    val directoryCountsLoading: Boolean = false,
    val deleteDirectoryFileCounts: Map<String, Long> = emptyMap(),
    val deleteCountsLoading: Boolean = false,
    val deleteCountsError: String? = null
) {
    val inSelectionMode: Boolean get() = selection.isNotEmpty()
    val canGoUp: Boolean get() = relDir.isNotEmpty()
}

class ExplorerViewModel : ViewModel() {

    private val repo = ExplorerRepository(Graph.appContext)
    private val db = Graph.database
    private val prefs = AppPrefs(Graph.appContext)

    val accounts = db.accountDao().observeAll()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    private val _state = MutableStateFlow(ExplorerUiState(showHidden = prefs.showHiddenFiles))
    val state = _state.asStateFlow()

    private var raw: List<RemoteFile> = emptyList()
    private var pendingShares: List<SharedItem> = emptyList()
    private var navigationRequest = 0L
    private var directoryCountJob: Job? = null

    /** Remembered list scroll position, so opening a file and coming back keeps your place. */
    var listIndex = 0
    var listOffset = 0

    private val _openFile = Channel<OpenedFile>(Channel.BUFFERED)
    val openFile = _openFile.receiveAsFlow()

    /** Emitted once the selected files are on disk and ready for the system share sheet. */
    private val _share = Channel<ShareBundle>(Channel.BUFFERED)
    val shareRequests = _share.receiveAsFlow()

    init {
        navigate(DEFAULT_LOCAL_DIR)
        // Reflect the shared clipboard (copies made here or in the Gallery) in the paste bar.
        viewModelScope.launch {
            SharedClipboard.flow.collect { c -> _state.update { it.copy(hasClipboard = c != null) } }
        }
        viewModelScope.launch {
            ShareInbox.request.collect { req ->
                when (req) {
                    is ShareRequest.Open -> {
                        ShareInbox.clear()
                        openLocalPath(req.absolutePath)
                    }
                    is ShareRequest.Save -> {
                        pendingShares = req.items
                        _state.update { it.copy(pendingShareCount = req.items.size) }
                    }
                    null -> {}
                }
            }
        }
    }

    /** Opens local path in the current workflow. */
    private fun openLocalPath(absolutePath: String) {
        viewModelScope.launch {
            repo.setLocation(ExplorerLocation.LocalRoot)
            _state.update {
                it.copy(location = ExplorerLocation.LocalRoot,
                    locationLabel = Graph.appContext.getString(R.string.internal_storage), selection = emptySet())
            }
            navigate(absolutePath.trim('/'))
        }
    }

    /** Persists shared for later use. */
    fun saveShared() {
        val items = pendingShares
        if (items.isEmpty()) return
        viewModelScope.launch {
            _state.update { it.copy(busyMessage = Graph.appContext.getString(R.string.save_files_progress, items.size)) }
            try {
                val resolver = Graph.appContext.contentResolver
                for (item in items) {
                    val tmp = File.createTempFile("share", ".bin", Graph.appContext.cacheDir)
                    resolver.openInputStream(item.uri)?.use { input ->
                        tmp.outputStream().use { input.copyTo(it) }
                    }
                    repo.importFile(_state.value.relDir, item.name, tmp)
                    tmp.delete()
                }
                pendingShares = emptyList()
                ShareInbox.clear()
                _state.update { it.copy(busyMessage = null, pendingShareCount = 0) }
                refresh()
            } catch (e: Exception) {
                _state.update { it.copy(busyMessage = null, error = e.message ?: Graph.appContext.getString(R.string.save_failed)) }
            }
        }
    }

    /** Cancels the pending share and clears its staged state. */
    fun cancelShare() {
        pendingShares = emptyList()
        ShareInbox.clear()
        _state.update { it.copy(pendingShareCount = 0) }
    }

    /** Opens location in the current workflow. */
    fun openLocation(location: ExplorerLocation, label: String) {
        viewModelScope.launch {
            repo.setLocation(location)
            val startDir = if (location == ExplorerLocation.LocalRoot) DEFAULT_LOCAL_DIR else ""
            _state.update { it.copy(location = location, locationLabel = label, selection = emptySet()) }
            navigate(startDir)
        }
    }

    /** Navigates to the requested location within the current screen. */
    fun navigate(relDir: String) {
        val request = ++navigationRequest
        directoryCountJob?.cancel()
        viewModelScope.launch {
            _state.update {
                it.copy(
                    loading = true,
                    error = null,
                    relDir = relDir,
                    selection = emptySet(),
                    directoryFileCounts = emptyMap(),
                    directoryCountsLoading = false
                )
            }
            try {
                val listedEntries = repo.list(relDir)
                if (request != navigationRequest) return@launch
                raw = listedEntries
                val directories = raw.filter(RemoteFile::isDirectory)
                _state.update {
                    it.copy(
                        entries = display(it),
                        loading = false,
                        directoryCountsLoading = directories.isNotEmpty()
                    )
                }
                if (directories.isNotEmpty()) {
                    directoryCountJob = viewModelScope.launch {
                        val counts = mutableMapOf<String, Long>()
                        for (directory in directories) {
                            try {
                                counts[directory.relPath] = repo.countFilesRecursively(directory)
                            } catch (e: CancellationException) {
                                throw e
                            } catch (_: Exception) {
                                // Keep an unavailable count distinguishable from a still-loading one in the UI.
                            }
                            if (request != navigationRequest) return@launch
                            _state.update { state ->
                                if (request == navigationRequest) {
                                    state.copy(directoryFileCounts = counts.toMap())
                                } else {
                                    state
                                }
                            }
                        }
                        _state.update { state ->
                            if (request == navigationRequest) state.copy(directoryCountsLoading = false) else state
                        }
                    }
                }
            } catch (e: Exception) {
                if (request != navigationRequest) return@launch
                raw = emptyList()
                _state.update {
                    it.copy(entries = emptyList(), loading = false,
                        error = e.message ?: Graph.appContext.getString(R.string.cannot_open_folder),
                        directoryFileCounts = emptyMap(),
                        directoryCountsLoading = false)
                }
            }
        }
    }

    /** Reloads the current view from its backing data source. */
    fun refresh() = navigate(_state.value.relDir)

    /** Absolute on-device path for [item], or null when browsing a remote account. */
    fun localAbsolutePath(item: RemoteFile): String? =
        if (_state.value.location == ExplorerLocation.LocalRoot) "/" + item.relPath else null

    /** Navigates to the parent directory without leaving the selected root. */
    fun up() {
        val cur = _state.value.relDir
        if (cur.isEmpty()) return
        navigate(cur.trim('/').substringBeforeLast('/', ""))
    }

    /** Opens the requested item in the current workflow. */
    fun open(item: RemoteFile) {
        if (item.isDirectory) {
            navigate(item.relPath)
        } else {
            viewModelScope.launch {
                try {
                    val remote = _state.value.location as? ExplorerLocation.Remote
                    if (remote != null && (
                            isVideoName(item.name) ||
                                item.name.substringAfterLast('.', "").lowercase() in setOf("ts", "flv", "wmv", "mpeg", "mpg")
                            )
                    ) {
                        val cache = repo.preparePlayback(item)
                        _openFile.send(
                            OpenedFile(cache.file, remote.accountId, item.relPath, cache.downloadMarker, cache.expectedSize)
                        )
                        try {
                            repo.downloadPlayback(item, cache)
                        } catch (e: Exception) {
                            cache.file.delete()
                            throw e
                        } finally {
                            cache.downloadMarker.delete()
                        }
                    } else {
                        val file = repo.materialize(item)
                        _openFile.send(OpenedFile(file, remote?.accountId, remote?.let { item.relPath }))
                    }
                } catch (e: Exception) {
                    _state.update { it.copy(error = e.message ?: Graph.appContext.getString(R.string.cannot_open_file)) }
                }
            }
        }
    }

    /** Toggles whether select is enabled and updates dependent state. */
    fun toggleSelect(item: RemoteFile) = _state.update {
        val s = it.selection.toMutableSet()
        if (!s.add(item.relPath)) s.remove(item.relPath)
        it.copy(selection = s)
    }

    /** Clears the selected items from the current view state. */
    fun clearSelection() = _state.update { it.copy(selection = emptySet()) }

    /** Selects all items currently available in the active view. */
    fun selectAll() = _state.update { it.copy(selection = it.entries.map { e -> e.relPath }.toSet()) }

    /** Updates sort in the current state. */
    fun setSort(sortBy: SortBy) = _state.update {
        val ascending = if (it.sortBy == sortBy) !it.ascending else true
        val next = it.copy(sortBy = sortBy, ascending = ascending)
        next.copy(entries = display(next))
    }

    /** Toggles whether hidden is enabled and updates dependent state. */
    fun toggleHidden() {
        val showHidden = !_state.value.showHidden
        prefs.showHiddenFiles = showHidden
        _state.update {
            val next = it.copy(showHidden = showHidden)
            next.copy(entries = display(next))
        }
    }

    /** Creates a folder in the current context. */
    fun newFolder(name: String) = viewModelScope.launch {
        try {
            repo.createFolder(_state.value.relDir, name)
            refresh()
        } catch (e: Exception) {
            _state.update { it.copy(error = e.message ?: Graph.appContext.getString(R.string.cannot_create_folder)) }
        }
    }

    /** Renames the selected item after validating the destination name. */
    fun rename(item: RemoteFile, newName: String) = viewModelScope.launch {
        try {
            repo.rename(item, newName)
            clearSelection()
            refresh()
        } catch (e: Exception) {
            _state.update { it.copy(error = e.message ?: Graph.appContext.getString(R.string.cannot_rename)) }
        }
    }

    /** Deletes selected from the selected storage. */
    fun deleteSelected() {
        val items = selectedItems()
        if (items.isEmpty()) return
        viewModelScope.launch {
            _state.update { it.copy(busyMessage = Graph.appContext.getString(R.string.deleting_ellipsis)) }
            try {
                repo.delete(items)
                clearSelection()
                _state.update { it.copy(busyMessage = null) }
                refresh()
            } catch (e: Exception) {
                _state.update { it.copy(busyMessage = null, error = e.message ?: Graph.appContext.getString(R.string.cannot_delete)) }
            }
        }
    }

    /** Loads recursive file counts for the selected directories before deletion confirmation. */
    fun loadDeleteDirectoryFileCounts() {
        val directories = selectedItems().filter(RemoteFile::isDirectory)
        _state.update {
            it.copy(
                deleteDirectoryFileCounts = emptyMap(),
                deleteCountsLoading = directories.isNotEmpty(),
                deleteCountsError = null
            )
        }
        if (directories.isEmpty()) return
        viewModelScope.launch {
            try {
                val counts = directories.associate { item -> item.relPath to repo.countFilesRecursively(item) }
                _state.update { it.copy(deleteDirectoryFileCounts = counts, deleteCountsLoading = false) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _state.update {
                    it.copy(
                        deleteCountsLoading = false,
                        deleteCountsError = e.message ?: Graph.appContext.getString(R.string.cannot_list_folder)
                    )
                }
            }
        }
    }

    /** Encrypt the selected files into the vault and remove the originals from here. */
    fun moveSelectedToVault() {
        val items = selectedItems().filter { !it.isDirectory }
        if (items.isEmpty()) return
        val local = _state.value.location == ExplorerLocation.LocalRoot
        viewModelScope.launch {
            when {
                !VaultManager.exists() ->
                    _state.update { it.copy(error = Graph.appContext.getString(R.string.create_vault_first)) }
                !VaultManager.isUnlocked ->
                    _state.update { it.copy(error = Graph.appContext.getString(R.string.unlock_vault_first)) }
                else -> {
                    _state.update { it.copy(busyMessage = Graph.appContext.getString(R.string.moving_to_vault_ellipsis)) }
                    val err = withContext(Dispatchers.IO) {
                        runCatching {
                            for (item in items) {
                                // materialize() returns the real local file, or a downloaded temp for
                                // remote — importFile encrypts it and deletes that source.
                                val file = repo.materialize(item)
                                VaultManager.importFile(Uri.fromFile(file))
                                if (!local) repo.delete(listOf(item)) // also drop the remote original
                            }
                        }.exceptionOrNull()?.message
                    }
                    clearSelection()
                    _state.update { it.copy(busyMessage = null, error = err) }
                    refresh()
                }
            }
        }
    }

    /**
     * Send the selected files to the phone's share sheet. Remote files are downloaded to the cache
     * first (that is what [ExplorerRepository.materialize] does), since other apps can only read a
     * real local file through our FileProvider.
     */
    fun shareSelected() {
        val items = selectedItems().filter { !it.isDirectory }
        if (items.isEmpty()) {
            _state.update { it.copy(error = Graph.appContext.getString(R.string.only_files_share)) }
            return
        }
        viewModelScope.launch {
            _state.update { it.copy(busyMessage = Graph.appContext.getString(R.string.preparing_to_share_ellipsis)) }
            try {
                val files = withContext(Dispatchers.IO) { items.map { repo.materialize(it) } }
                _state.update { it.copy(busyMessage = null, selection = emptySet()) }
                _share.send(ShareUtil.bundleOfFiles(Graph.appContext, files))
            } catch (e: Exception) {
                _state.update { it.copy(busyMessage = null, error = e.message ?: Graph.appContext.getString(R.string.prepare_files_failed)) }
            }
        }
    }

    /** Copies selected to the requested destination. */
    fun copySelected() {
        SharedClipboard.clip = Clipboard(_state.value.location, selectedItems(), move = false)
        _state.update { it.copy(selection = emptySet()) }
    }

    /** Provides the cut selected result required by the explorer view model component. */
    fun cutSelected() {
        SharedClipboard.clip = Clipboard(_state.value.location, selectedItems(), move = true)
        _state.update { it.copy(selection = emptySet()) }
    }

    /** Clears clipboard from the current state. */
    fun clearClipboard() {
        SharedClipboard.clip = null
    }

    /** Pastes the clipboard items into the current destination. */
    fun paste() {
        val clip = SharedClipboard.clip ?: return
        viewModelScope.launch {
            _state.update { it.copy(busyMessage = Graph.appContext.getString(R.string.preparing_ellipsis)) }
            try {
                repo.paste(
                    clip = clip,
                    destDir = _state.value.relDir,
                    onProgress = { name -> _state.update { it.copy(busyMessage = "Copying $name") } },
                    isCancelled = { false }
                )
                if (clip.move) SharedClipboard.clip = null
                _state.update { it.copy(busyMessage = null) }
                refresh()
            } catch (e: Exception) {
                _state.update { it.copy(busyMessage = null, error = e.message ?: "Paste failed") }
            }
        }
    }

    /** Dismisses error and clears it from the view state. */
    fun dismissError() = _state.update { it.copy(error = null) }

    /** Provides the selected items result required by the explorer view model component. */
    private fun selectedItems(): List<RemoteFile> =
        _state.value.entries.filter { it.relPath in _state.value.selection }

    /** Displays the content using the current UI state. */
    private fun display(st: ExplorerUiState): List<RemoteFile> {
        val filtered = if (st.showHidden) raw else raw.filter { !it.name.startsWith(".") }
        val comparator = Comparator<RemoteFile> { a, b ->
            if (a.isDirectory != b.isDirectory) return@Comparator if (a.isDirectory) -1 else 1
            val k = when (st.sortBy) {
                SortBy.NAME -> a.name.compareTo(b.name, ignoreCase = true)
                SortBy.SIZE -> a.size.compareTo(b.size)
                SortBy.DATE -> a.modifiedTime.compareTo(b.modifiedTime)
                SortBy.TYPE -> ext(a.name).compareTo(ext(b.name), ignoreCase = true)
            }
            if (st.ascending) k else -k
        }
        return filtered.sortedWith(comparator)
    }

    /** Provides the ext result required by the explorer view model component. */
    private fun ext(name: String) = name.substringAfterLast('.', "")

    /** Cancels outstanding ViewModel work and releases resources when Android clears this instance. */
    override fun onCleared() {
        repo.release()
    }
}
