package com.opensync.foldersync.ui.explorer

import android.content.Intent
import android.webkit.MimeTypeMap
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import com.opensync.foldersync.gallery.isImageName
import com.opensync.foldersync.gallery.isVideoName
import com.opensync.foldersync.ui.common.DetailsInfo
import com.opensync.foldersync.ui.common.FileDetailsDialog
import com.opensync.foldersync.ui.common.fileTypeLabel
import com.opensync.foldersync.ui.common.verticalScrollbar
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.ContentCut
import androidx.compose.material.icons.filled.CreateNewFolder
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Movie
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.SelectAll
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.automirrored.filled.Sort
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import androidx.lifecycle.viewmodel.compose.viewModel
import coil.compose.AsyncImage
import com.opensync.foldersync.data.Account
import com.opensync.foldersync.R
import com.opensync.foldersync.files.DEFAULT_LOCAL_DIR
import com.opensync.foldersync.files.ExplorerLocation
import com.opensync.foldersync.files.OpenedFile
import com.opensync.foldersync.files.SortBy
import com.opensync.foldersync.provider.RemoteFile
import com.opensync.foldersync.share.ShareUtil
import com.opensync.foldersync.ui.components.StoragePermissionBanner
import com.opensync.foldersync.ui.accountTypeLabel
import com.opensync.foldersync.ui.sortByLabel
import com.opensync.foldersync.ui.formatBytes
import java.io.File
import java.text.DateFormat
import java.util.Date

/** Renders the explorer screen UI from its current state and forwards user actions to the relevant callbacks. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ExplorerScreen(
    openDrawer: () -> Unit,
    onOpenPdf: (String) -> Unit = {},
    vm: ExplorerViewModel = viewModel()
) {
    val state by vm.state.collectAsState()
    val accounts by vm.accounts.collectAsState()
    val context = LocalContext.current
    val snackbar = remember { SnackbarHostState() }

    // Restore the scroll position from the (navigation-surviving) ViewModel; save it on the way out.
    val listState = rememberLazyListState(vm.listIndex, vm.listOffset)
    DisposableEffect(Unit) {
        onDispose {
            vm.listIndex = listState.firstVisibleItemIndex
            vm.listOffset = listState.firstVisibleItemScrollOffset
        }
    }

    var showNewFolder by remember { mutableStateOf(false) }
    var renameTarget by remember { mutableStateOf<RemoteFile?>(null) }
    var detailsTarget by remember { mutableStateOf<RemoteFile?>(null) }
    var showDeleteConfirm by remember { mutableStateOf(false) }
    var showVaultConfirm by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        vm.openFile.collect { opened -> openFile(context, opened, onOpenPdf) }
    }
    LaunchedEffect(Unit) {
        vm.shareRequests.collect { bundle -> ShareUtil.share(context, bundle) }
    }
    LaunchedEffect(state.error) {
        state.error?.let {
            snackbar.showSnackbar(it)
            vm.dismissError()
        }
    }
    LaunchedEffect(showDeleteConfirm, state.selection) {
        if (showDeleteConfirm) vm.loadDeleteDirectoryFileCounts()
    }

    BackHandler(enabled = state.inSelectionMode || state.canGoUp) {
        if (state.inSelectionMode) vm.clearSelection() else vm.up()
    }

    Scaffold(
        snackbarHost = { SnackbarHost(snackbar) },
        topBar = {
            if (state.inSelectionMode) {
                SelectionBar(
                    count = state.selection.size,
                    onClose = vm::clearSelection,
                    onShare = vm::shareSelected,
                    onCopy = vm::copySelected,
                    onCut = vm::cutSelected,
                    onDelete = { showDeleteConfirm = true },
                    onRename = { renameTarget = state.singleSelected() },
                    onDetails = { detailsTarget = state.singleSelected() },
                    onMoveToVault = { showVaultConfirm = true },
                    onSelectAll = vm::selectAll,
                    canRename = state.selection.size == 1
                )
            } else {
                ExplorerTopBar(
                    state = state,
                    accounts = accounts,
                    openDrawer = openDrawer,
                    onPickLocation = vm::openLocation,
                    onSort = vm::setSort,
                    onToggleHidden = vm::toggleHidden,
                    onSelectAll = vm::selectAll,
                    onRefresh = vm::refresh
                )
            }
        },
        floatingActionButton = {
            if (!state.inSelectionMode) {
                FloatingActionButton(onClick = { showNewFolder = true }) {
                    Icon(Icons.Filled.CreateNewFolder, contentDescription = stringResource(R.string.new_folder_accessibility))
                }
            }
        }
    ) { inner ->
        Column(Modifier.padding(inner).fillMaxSize()) {
            if (state.loading) LinearProgressIndicator(Modifier.fillMaxWidth())
            StoragePermissionBanner(Modifier.padding(horizontal = 12.dp, vertical = 6.dp))
            Breadcrumb(
                relDir = state.relDir,
                rootLabel = state.locationLabel,
                minimumNavigablePath = if (state.location == ExplorerLocation.LocalRoot) DEFAULT_LOCAL_DIR else "",
                onNavigate = vm::navigate
            )

            if (state.hasClipboard) {
                ActionBar(
                    text = stringResource(R.string.clipboard_ready),
                    confirmLabel = stringResource(R.string.paste_here),
                    onConfirm = vm::paste,
                    onCancel = vm::clearClipboard
                )
            }
            if (state.pendingShareCount > 0) {
                ActionBar(
                    text = stringResource(R.string.save_shared_files, state.pendingShareCount),
                    confirmLabel = stringResource(R.string.save),
                    onConfirm = vm::saveShared,
                    onCancel = vm::cancelShare
                )
            }

            state.busyMessage?.let { msg ->
                Row(
                    Modifier.fillMaxWidth().padding(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                    Text(msg, style = MaterialTheme.typography.bodyMedium)
                }
            }

            PullToRefreshBox(
                isRefreshing = state.loading,
                onRefresh = vm::refresh,
                modifier = Modifier.weight(1f).fillMaxWidth()
            ) {
                LazyColumn(Modifier.fillMaxSize().verticalScrollbar(listState), state = listState) {
                    if (state.entries.isEmpty() && !state.loading) {
                        item {
                            Box(Modifier.fillParentMaxSize(), contentAlignment = Alignment.Center) {
                                Text(stringResource(R.string.empty_folder), color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                    }
                    items(state.entries, key = { it.relPath }) { item ->
                        ExplorerRow(
                            item = item,
                            directoryFileCount = state.directoryFileCounts[item.relPath],
                            directoryCountLoading = state.directoryCountsLoading,
                            selected = item.relPath in state.selection,
                            isLocal = state.location == ExplorerLocation.LocalRoot,
                            selectionMode = state.inSelectionMode,
                            onClick = { if (state.inSelectionMode) vm.toggleSelect(item) else vm.open(item) },
                            onLongClick = { vm.toggleSelect(item) }
                        )
                    }
                }
            }
        }
    }

    if (showNewFolder) {
        TextInputDialog(
            title = stringResource(R.string.new_folder),
            initial = "",
            confirmLabel = stringResource(R.string.create),
            onDismiss = { showNewFolder = false },
            onConfirm = { name -> vm.newFolder(name); showNewFolder = false }
        )
    }
    renameTarget?.let { target ->
        TextInputDialog(
            title = stringResource(R.string.rename),
            initial = target.name,
            confirmLabel = stringResource(R.string.rename),
            onDismiss = { renameTarget = null },
            onConfirm = { name -> vm.rename(target, name); renameTarget = null }
        )
    }
    detailsTarget?.let { target ->
        val localPath = vm.localAbsolutePath(target)
        FileDetailsDialog(
            info = DetailsInfo(
                name = target.name,
                isDirectory = target.isDirectory,
                typeLabel = fileTypeLabel(target.name, target.isDirectory),
                location = "${state.locationLabel}/${target.relPath.substringBeforeLast('/', "")}".trimEnd('/'),
                size = target.size,
                modified = target.modifiedTime,
                localPath = localPath,
                isImage = !target.isDirectory && isImageName(target.name),
                isVideo = !target.isDirectory && isVideoName(target.name)
            ),
            onDismiss = { detailsTarget = null }
        )
    }
    if (showDeleteConfirm) {
        val selectedEntries = state.entries.filter { it.relPath in state.selection }
        AlertDialog(
            onDismissRequest = { showDeleteConfirm = false },
            title = { Text(stringResource(R.string.delete_items_confirm, state.selection.size)) },
            text = {
                Column(
                    Modifier.heightIn(max = 280.dp).verticalScroll(rememberScrollState())
                ) {
                    Text(stringResource(R.string.delete_items_list_label))
                    selectedEntries.forEach { item ->
                        if (item.isDirectory) {
                            val count = state.deleteDirectoryFileCounts[item.relPath]
                            Text(
                                when {
                                    state.deleteCountsLoading -> stringResource(R.string.delete_directory_files_loading, item.name)
                                    count != null -> stringResource(R.string.delete_directory_files_count, item.name, count)
                                    else -> item.name + "/"
                                }
                            )
                        } else {
                            Text(item.name)
                        }
                    }
                    state.deleteCountsError?.let { error ->
                        Text(error, color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(top = 8.dp))
                        TextButton(onClick = vm::loadDeleteDirectoryFileCounts) {
                            Text(stringResource(R.string.retry))
                        }
                    }
                    Text(stringResource(R.string.cannot_undo), modifier = Modifier.padding(top = 8.dp))
                }
            },
            confirmButton = {
                TextButton(
                    onClick = { showDeleteConfirm = false; vm.deleteSelected() },
                    enabled = !state.deleteCountsLoading && state.deleteCountsError == null
                ) { Text(stringResource(R.string.delete)) }
            },
            dismissButton = { TextButton(onClick = { showDeleteConfirm = false }) { Text(stringResource(R.string.cancel)) } }
        )
    }
    if (showVaultConfirm) {
        AlertDialog(
            onDismissRequest = { showVaultConfirm = false },
            title = { Text(stringResource(R.string.move_to_vault_confirm)) },
            text = { Text(stringResource(R.string.vault_move_confirmation, state.selection.size)) },
            confirmButton = {
                TextButton(onClick = { showVaultConfirm = false; vm.moveSelectedToVault() }) { Text(stringResource(R.string.move)) }
            },
            dismissButton = { TextButton(onClick = { showVaultConfirm = false }) { Text(stringResource(R.string.cancel)) } }
        )
    }
}

/** Returns the selected media item when exactly one item is selected. */
private fun ExplorerUiState.singleSelected(): RemoteFile? =
    entries.firstOrNull { it.relPath in selection }

/** Renders the explorer top bar UI from its current state and forwards user actions to the relevant callbacks. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ExplorerTopBar(
    state: ExplorerUiState,
    accounts: List<Account>,
    openDrawer: () -> Unit,
    onPickLocation: (ExplorerLocation, String) -> Unit,
    onSort: (SortBy) -> Unit,
    onToggleHidden: () -> Unit,
    onSelectAll: () -> Unit,
    onRefresh: () -> Unit
) {
    var sortOpen by remember { mutableStateOf(false) }
    var overflowOpen by remember { mutableStateOf(false) }

    TopAppBar(
        navigationIcon = {
            IconButton(onClick = openDrawer) { Icon(Icons.Filled.Menu, contentDescription = stringResource(R.string.menu)) }
        },
        title = {
            LocationSelector(
                label = state.locationLabel,
                accounts = accounts,
                onPick = onPickLocation
            )
        },
        actions = {
            Box {
                IconButton(onClick = { sortOpen = true }) {
                    Icon(Icons.AutoMirrored.Filled.Sort, contentDescription = stringResource(R.string.sort))
                }
                DropdownMenu(expanded = sortOpen, onDismissRequest = { sortOpen = false }) {
                    SortBy.entries.forEach { s ->
                        val marker = if (state.sortBy == s) (if (state.ascending) " ↑" else " ↓") else ""
                        DropdownMenuItem(text = { Text(sortByLabel(s) + marker) }, onClick = { onSort(s); sortOpen = false })
                    }
                }
            }
            Box {
                IconButton(onClick = { overflowOpen = true }) {
                    Icon(Icons.Filled.SelectAll, contentDescription = stringResource(R.string.more))
                }
                DropdownMenu(expanded = overflowOpen, onDismissRequest = { overflowOpen = false }) {
                    DropdownMenuItem(text = { Text(stringResource(R.string.select_all)) }, onClick = { onSelectAll(); overflowOpen = false })
                    DropdownMenuItem(
                        text = { Text(stringResource(if (state.showHidden) R.string.hide_hidden_files else R.string.show_hidden_files)) },
                        onClick = { onToggleHidden(); overflowOpen = false }
                    )
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.refresh)) },
                        leadingIcon = { Icon(Icons.Filled.Refresh, contentDescription = null) },
                        onClick = { onRefresh(); overflowOpen = false }
                    )
                }
            }
        }
    )
}

/** Renders the selection bar UI from its current state and forwards user actions to the relevant callbacks. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SelectionBar(
    count: Int,
    onClose: () -> Unit,
    onShare: () -> Unit,
    onCopy: () -> Unit,
    onCut: () -> Unit,
    onDelete: () -> Unit,
    onRename: () -> Unit,
    onDetails: () -> Unit,
    onMoveToVault: () -> Unit,
    onSelectAll: () -> Unit,
    canRename: Boolean
) {
    TopAppBar(
        navigationIcon = {
            IconButton(onClick = onClose) { Icon(Icons.Filled.Close, contentDescription = stringResource(R.string.close_selection)) }
        },
        title = { Text(stringResource(R.string.selected_count, count)) },
        actions = {
            // Keep the primary actions as icons; overflow the rest so nothing gets clipped off-screen.
            IconButton(onClick = onShare) { Icon(Icons.Filled.Share, contentDescription = stringResource(R.string.share)) }
            IconButton(onClick = onCopy) { Icon(Icons.Filled.ContentCopy, contentDescription = stringResource(R.string.copy)) }
            IconButton(onClick = onCut) { Icon(Icons.Filled.ContentCut, contentDescription = stringResource(R.string.cut)) }
            IconButton(onClick = onDelete) { Icon(Icons.Filled.Delete, contentDescription = stringResource(R.string.delete)) }
            Box {
                var overflow by remember { mutableStateOf(false) }
                IconButton(onClick = { overflow = true }) {
                    Icon(Icons.Filled.MoreVert, contentDescription = stringResource(R.string.more))
                }
                DropdownMenu(expanded = overflow, onDismissRequest = { overflow = false }) {
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.move_to_vault)) },
                        leadingIcon = { Icon(Icons.Filled.Lock, contentDescription = null) },
                        onClick = { overflow = false; onMoveToVault() }
                    )
                    if (canRename) {
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.details)) },
                            onClick = { overflow = false; onDetails() }
                        )
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.rename)) },
                            onClick = { overflow = false; onRename() }
                        )
                    }
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.select_all)) },
                        onClick = { overflow = false; onSelectAll() }
                    )
                }
            }
        }
    )
}

/** Renders the location selector UI from its current state and forwards user actions to the relevant callbacks. */
@Composable
private fun LocationSelector(
    label: String,
    accounts: List<Account>,
    onPick: (ExplorerLocation, String) -> Unit
) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        Row(
            modifier = Modifier.clip(RoundedCornerShape(8.dp)).clickable { expanded = true },
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(label, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleLarge)
            Icon(Icons.Filled.ArrowDropDown, contentDescription = stringResource(R.string.change_location))
        }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            DropdownMenuItem(
                text = { Text(stringResource(R.string.internal_storage)) },
                onClick = { onPick(ExplorerLocation.LocalRoot, "Internal storage"); expanded = false }
            )
            accounts.forEach { acc ->
                DropdownMenuItem(
                    text = { Text("${acc.name} (${accountTypeLabel(acc.type)})") },
                    onClick = { onPick(ExplorerLocation.Remote(acc.id), acc.name); expanded = false }
                )
            }
        }
    }
}

/** Renders the breadcrumb UI from its current state and forwards user actions to the relevant callbacks. */
@Composable
private fun Breadcrumb(
    relDir: String,
    rootLabel: String,
    minimumNavigablePath: String,
    onNavigate: (String) -> Unit
) {
    val segments = relDir.split('/').filter { it.isNotEmpty() }
    val scrollState = rememberScrollState()
    LaunchedEffect(relDir, rootLabel) {
        withFrameNanos { }
        scrollState.scrollTo(scrollState.maxValue)
    }
    Row(
        Modifier.fillMaxWidth().horizontalScroll(scrollState).padding(horizontal = 12.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        TextButton(onClick = { onNavigate("") }, enabled = minimumNavigablePath.isEmpty()) { Text(rootLabel) }
        segments.forEachIndexed { index, seg ->
            Text("/", color = MaterialTheme.colorScheme.onSurfaceVariant)
            val path = segments.take(index + 1).joinToString("/")
            val canNavigate = minimumNavigablePath.isEmpty() ||
                path == minimumNavigablePath || path.startsWith("$minimumNavigablePath/")
            TextButton(onClick = { onNavigate(path) }, enabled = canNavigate) { Text(seg) }
        }
    }
}

/** Renders the action bar UI from its current state and forwards user actions to the relevant callbacks. */
@Composable
private fun ActionBar(text: String, confirmLabel: String, onConfirm: () -> Unit, onCancel: () -> Unit) {
    Surface(color = MaterialTheme.colorScheme.secondaryContainer) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text(text, Modifier.weight(1f), color = MaterialTheme.colorScheme.onSecondaryContainer)
            OutlinedButton(onClick = onCancel) { Text(stringResource(R.string.cancel)) }
            TextButton(onClick = onConfirm) { Text(confirmLabel) }
        }
    }
}

/** Renders the explorer row UI from its current state and forwards user actions to the relevant callbacks. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ExplorerRow(
    item: RemoteFile,
    directoryFileCount: Long?,
    directoryCountLoading: Boolean,
    selected: Boolean,
    isLocal: Boolean,
    selectionMode: Boolean,
    onClick: () -> Unit,
    onLongClick: () -> Unit
) {
    val bg = if (selected) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surface
    Surface(color = bg) {
        Row(
            Modifier
                .fillMaxWidth()
                .combinedClickable(onClick = onClick, onLongClick = onLongClick)
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            val model = if (isLocal && !item.isDirectory && isImage(item.name)) File("/", item.relPath) else null
            if (model != null) {
                AsyncImage(
                    model = model,
                    contentDescription = null,
                    modifier = Modifier.size(40.dp).clip(RoundedCornerShape(6.dp))
                )
            } else {
                Icon(
                    imageVector = iconFor(item),
                    contentDescription = null,
                    tint = if (item.isDirectory) MaterialTheme.colorScheme.primary
                    else MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(40.dp).padding(4.dp)
                )
            }
            Column(Modifier.weight(1f)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        item.name,
                        modifier = Modifier.weight(1f),
                        style = MaterialTheme.typography.bodyLarge,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    if (item.isDirectory) {
                        Text(
                            text = when {
                                directoryFileCount != null -> stringResource(R.string.directory_files_count, directoryFileCount)
                                directoryCountLoading -> stringResource(R.string.directory_files_count_loading)
                                else -> stringResource(R.string.directory_files_count_unavailable)
                            },
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
                if (!item.isDirectory) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(formatBytes(item.size), style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                        if (item.modifiedTime > 0L) {
                            Text(formatDate(item.modifiedTime), style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
            }
            if (selectionMode) {
                Checkbox(checked = selected, onCheckedChange = { onClick() })
            }
        }
    }
}

/** Renders the text input dialog UI from its current state and forwards user actions to the relevant callbacks. */
@Composable
private fun TextInputDialog(
    title: String,
    initial: String,
    confirmLabel: String,
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit
) {
    var text by remember { mutableStateOf(initial) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            OutlinedTextField(
                value = text,
                onValueChange = { text = it },
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )
        },
        confirmButton = {
            TextButton(onClick = { if (text.isNotBlank()) onConfirm(text.trim()) }, enabled = text.isNotBlank()) {
                Text(confirmLabel)
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) } }
    )
}

// --- helpers ---

private fun isImage(name: String): Boolean {
    val n = name.lowercase()
    return listOf(".jpg", ".jpeg", ".png", ".gif", ".webp", ".bmp", ".heic", ".heif").any { n.endsWith(it) }
}

private fun formatDate(millis: Long): String =
    DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(millis))

/** Reports whether video holds in the current context. */
private fun isVideo(name: String): Boolean {
    val n = name.lowercase()
    return listOf(".mp4", ".mkv", ".webm", ".avi", ".mov", ".3gp", ".m4v").any { n.endsWith(it) }
}

/** Reports whether audio holds in the current context. */
private fun isAudio(name: String): Boolean {
    val n = name.lowercase()
    return listOf(".mp3", ".flac", ".wav", ".ogg", ".m4a", ".aac").any { n.endsWith(it) }
}

/** Provides the icon for result required by the explorer screen component. */
private fun iconFor(item: RemoteFile) = when {
    item.isDirectory -> Icons.Filled.Folder
    isImage(item.name) -> Icons.Filled.Image
    isVideo(item.name) -> Icons.Filled.Movie
    isAudio(item.name) -> Icons.Filled.MusicNote
    else -> Icons.Filled.Description
}

private val OPEN_IMAGE_EXTS =
    setOf("jpg", "jpeg", "png", "gif", "webp", "bmp", "heic", "heif", "avif", "dng")
private val OPEN_VIDEO_EXTS =
    setOf("mp4", "mkv", "webm", "avi", "mov", "3gp", "m4v", "ts", "flv", "wmv", "mpeg", "mpg")
private val OPEN_TEXT_EXTS =
    setOf("txt", "md", "markdown", "log", "json", "xml", "csv", "yml", "yaml", "ini", "conf", "properties")

/**
 * Opens a file tapped in OpenSync's own explorer. Types OpenSync handles (images, video, PDF, text)
 * go straight to the built-in viewers — no "Open with" chooser, ever. Anything else is handed to the
 * system with a plain ACTION_VIEW so Android's normal default applies (and remembers an "Always" pick).
 */
private fun openFile(context: android.content.Context, opened: OpenedFile, onOpenPdf: (String) -> Unit) {
    val file = opened.file
    val ext = file.extension.lowercase()
    when {
        ext == "pdf" -> onOpenPdf(file.absolutePath)
        ext in OPEN_IMAGE_EXTS || ext in OPEN_VIDEO_EXTS ->
            launchInternal(context, file, com.opensync.foldersync.MediaViewActivity::class.java, "media_path") {
                if (opened.accountId != null && opened.relPath != null) {
                    putExtra("media_remote_account_id", opened.accountId)
                    putExtra("media_remote_rel_path", opened.relPath)
                    putExtra("media_source_name", file.name)
                }
                opened.downloadMarker?.let {
                    putExtra("media_download_marker", it.absolutePath)
                    putExtra("media_expected_size", opened.expectedSize)
                }
            }
        ext in OPEN_TEXT_EXTS ->
            // A remote file is only a cache copy here; tell the editor where saves have to go back to.
            launchInternal(context, file, com.opensync.foldersync.TextEditorActivity::class.java, "note_path") {
                if (opened.accountId != null && opened.relPath != null) {
                    putExtra("remote_account_id", opened.accountId)
                    putExtra("remote_rel_path", opened.relPath)
                }
            }
        else -> openWithSystem(context, file)
    }
}

/** Launch one of OpenSync's own activities by file path (no chooser, no file:// exposure). */
private fun launchInternal(
    context: android.content.Context, file: File, cls: Class<*>, pathExtra: String,
    extras: Intent.() -> Unit = {}
) {
    try {
        context.startActivity(Intent(context, cls).putExtra(pathExtra, file.absolutePath).apply(extras))
    } catch (e: Exception) {
        Toast.makeText(context, context.getString(R.string.could_not_open_file), Toast.LENGTH_SHORT).show()
    }
}

/** Opens with system in the current workflow. */
private fun openWithSystem(context: android.content.Context, file: File) {
    try {
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
        val mime = MimeTypeMap.getSingleton()
            .getMimeTypeFromExtension(file.extension.lowercase()) ?: "*/*"
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, mime)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        // No createChooser(): a plain ACTION_VIEW lets Android use (and remember) the user's default.
        context.startActivity(intent)
    } catch (e: Exception) {
        Toast.makeText(context, context.getString(R.string.no_app_open_file), Toast.LENGTH_SHORT).show()
    }
}
