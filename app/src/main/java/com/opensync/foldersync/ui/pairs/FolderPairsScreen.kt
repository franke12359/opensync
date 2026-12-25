package com.opensync.foldersync.ui.pairs

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import com.opensync.foldersync.ui.common.verticalScrollbar
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.Card
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import com.opensync.foldersync.Graph
import com.opensync.foldersync.data.FolderPair
import com.opensync.foldersync.data.ScheduleMode
import com.opensync.foldersync.data.SyncDirection
import com.opensync.foldersync.data.SyncMode
import com.opensync.foldersync.sync.ActiveSync
import com.opensync.foldersync.sync.SyncProgressBus
import com.opensync.foldersync.ui.components.StoragePermissionBanner
import com.opensync.foldersync.ui.formatTimestamp
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

class FolderPairsViewModel : ViewModel() {
    private val db = Graph.database

    val pairs = db.folderPairDao().observeAll()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    /** Live progress for currently running backups, keyed by pair id. */
    val activeSyncs = SyncProgressBus.active
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyMap())

    fun syncNow(id: Long) = Graph.syncManager.enqueueOneTime(id)

    fun cancelSync(pairId: Long) = viewModelScope.launch {
        Graph.syncManager.cancelSync(pairId)
        // Cancelling clears any recurring schedule too; restore it for scheduled pairs.
        db.folderPairDao().getById(pairId)?.let { Graph.syncManager.schedulePair(it) }
    }

    fun setEnabled(pair: FolderPair, enabled: Boolean) = viewModelScope.launch {
        val updated = pair.copy(enabled = enabled)
        db.folderPairDao().update(updated)
        Graph.syncManager.schedulePair(updated)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun FolderPairsScreen(
    openDrawer: () -> Unit,
    onAdd: () -> Unit,
    onEdit: (Long) -> Unit,
    vm: FolderPairsViewModel = viewModel()
) {
    val pairs by vm.pairs.collectAsState()
    val activeSyncs by vm.activeSyncs.collectAsState()
    val showExplanations = remember { mutableStateOf(false) }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Folder pairs") },
                navigationIcon = {
                    IconButton(onClick = openDrawer) { Icon(Icons.Filled.Menu, contentDescription = "Menu") }
                }
            )
        },
        floatingActionButton = {
            FloatingActionButton(onClick = onAdd) {
                Icon(Icons.Filled.Add, contentDescription = "Add folder pair")
            }
        }
    ) { inner ->
        Column(Modifier.padding(inner).fillMaxSize()) {
            OutlinedButton(
                onClick = { showExplanations.value = true },
                modifier = Modifier.align(Alignment.End).padding(horizontal = 16.dp)
            ) {
                Text("Explanations")
            }
            StoragePermissionBanner(Modifier.padding(horizontal = 16.dp, vertical = 8.dp))
            if (pairs.isEmpty()) {
                EmptyMessage(
                    Modifier.weight(1f),
                    "No folder pairs yet.\nTap + to create your first sync."
                )
            } else {
                val listState = rememberLazyListState()
                LazyColumn(
                    modifier = Modifier.weight(1f).verticalScrollbar(listState),
                    state = listState,
                    contentPadding = PaddingValues(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    items(pairs, key = { it.id }) { pair ->
                        FolderPairCard(
                            pair = pair,
                            active = activeSyncs[pair.id],
                            onClick = { onEdit(pair.id) },
                            onSync = { vm.syncNow(pair.id) },
                            onCancel = { vm.cancelSync(pair.id) },
                            onToggle = { vm.setEnabled(pair, it) }
                        )
                    }
                }
            }
        }
    }

    if (showExplanations.value) {
        AlertDialog(
            onDismissRequest = { showExplanations.value = false },
            title = { Text("Status explanations") },
            text = {
                Column(
                    Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    StatusExplanation("Starting…", "The sync has started and is connecting to the selected folders.")
                    StatusExplanation("Scanning…", "OpenSync is listing both folders and comparing their files. The number of files to process is not known yet.")
                    StatusExplanation("↑ filename", "The file is being copied from the phone's local folder to the remote folder, for example during a backup.")
                    StatusExplanation("↓ filename", "The file is being copied from the remote folder to the phone's local folder.")
                    StatusExplanation("Delete orphans: On / Off", "Shows whether missing files are deleted at the destination. In Backup mode, deletion is always off so files removed from the phone remain on the remote target.")
                    StatusExplanation("xx% current file", "Approximate progress for the file shown above. It covers transfer and integrity verification; it is separate from the overall progress bar.")
                    StatusExplanation("n / total files", "The current position in the files being processed. This is an overall count, not the percentage of the current file.")
                    StatusExplanation("Copied…, deleted…, conflict(s)", "Summary of the completed sync. In Backup mode, files deleted on the phone are not deleted from the remote folder.")
                    StatusExplanation("Error: …", "The sync could not complete. The text after the prefix gives the reported reason; check the folder access, connection, or account settings.")
                    StatusExplanation("Not synced", "No completed sync status has been recorded for this folder pair yet.")
                    StatusExplanation("Folder pair name", "Tap a folder pair name to open that pair's settings page.")
                }
            },
            confirmButton = {
                TextButton(onClick = { showExplanations.value = false }) {
                    Text("Close")
                }
            }
        )
    }
}

@Composable
private fun StatusExplanation(label: String, description: String) {
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(label, style = MaterialTheme.typography.titleSmall)
        Text(description, style = MaterialTheme.typography.bodyMedium)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun FolderPairCard(
    pair: FolderPair,
    active: ActiveSync?,
    onClick: () -> Unit,
    onSync: () -> Unit,
    onCancel: () -> Unit,
    onToggle: (Boolean) -> Unit
) {
    Card(onClick = onClick, modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    pair.name.ifBlank { "(unnamed)" },
                    style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.weight(1f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Switch(checked = pair.enabled, onCheckedChange = onToggle)
            }
            Text(
                pair.localFolder,
                style = MaterialTheme.typography.bodySmall,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                listOfNotNull(modeLabel(pair), "${directionArrow(pair)} ${remoteLabel(pair)}")
                    .joinToString("  "),
                style = MaterialTheme.typography.bodySmall
            )
            Text(
                "Delete orphans: ${if (deleteOrphansEnabled(pair)) "On" else "Off"}",
                style = MaterialTheme.typography.bodySmall
            )
            Text(
                "⏱  ${scheduleLabel(pair)}",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )

            if (active != null) {
                ActiveSyncSection(active = active, onCancel = onCancel)
            } else {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        "${formatTimestamp(pair.lastSyncTime)}  •  ${pair.lastStatus.ifBlank { "Not synced" }}",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.weight(1f)
                    )
                    IconButton(onClick = onSync) {
                        Icon(Icons.Filled.PlayArrow, contentDescription = "Sync now")
                    }
                }
            }
        }
    }
}

/** Live progress row shown on a pair card while it is syncing: bar, current file, and cancel. */
@Composable
private fun ActiveSyncSection(active: ActiveSync, onCancel: () -> Unit) {
    Column(Modifier.padding(top = 4.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        if (active.indeterminate) {
            LinearProgressIndicator(Modifier.fillMaxWidth())
        } else {
            LinearProgressIndicator(progress = { active.fraction }, modifier = Modifier.fillMaxWidth())
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(
                    active.message.ifBlank { "Syncing…" },
                    style = MaterialTheme.typography.labelMedium
                )
                val counts = if (active.total > 0) "${active.done} / ${active.total} files" else "Scanning…"
                Text(
                    listOfNotNull(active.filePercent?.let { "$it% current file" }, counts)
                        .joinToString(" · "),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            TextButton(onClick = onCancel) { Text("Cancel") }
        }
    }
}

private fun modeLabel(pair: FolderPair): String? = when (pair.syncMode) {
    SyncMode.BACKUP -> "Backup"
    SyncMode.TWO_WAY -> "Two-way sync"
    SyncMode.LEGACY -> null
}

private fun deleteOrphansEnabled(pair: FolderPair): Boolean =
    pair.syncMode != SyncMode.BACKUP && pair.deleteOrphans

private fun directionArrow(pair: FolderPair): String = when (pair.syncMode) {
    SyncMode.BACKUP -> "↑"
    SyncMode.TWO_WAY -> "↔"
    SyncMode.LEGACY -> when (pair.direction) {
        SyncDirection.TO_REMOTE -> "→"
        SyncDirection.FROM_REMOTE -> "←"
        SyncDirection.TWO_WAY -> "↔"
    }
}

private fun remoteLabel(pair: FolderPair): String {
    val target = if (pair.remoteAccountId == null) "Local" else "Remote"
    return "$target: ${pair.remoteFolder.ifBlank { "/" }}"
}

private fun scheduleLabel(pair: FolderPair): String = when (pair.scheduleMode) {
    ScheduleMode.MANUAL -> "Manual"
    ScheduleMode.INTERVAL ->
        if (pair.scheduleMinutes > 0) "Every ${pair.scheduleMinutes} min" else "Manual"
    ScheduleMode.DAILY -> "Daily at %02d:%02d%s".format(
        pair.dailyHour, pair.dailyMinute, daysSuffix(pair.daysOfWeek)
    )
}

private fun daysSuffix(mask: Int): String {
    if (mask == 0 || mask == 0b1111111) return ""
    val letters = listOf("Su", "Mo", "Tu", "We", "Th", "Fr", "Sa")
    val on = letters.filterIndexed { i, _ -> (mask shr i) and 1 == 1 }
    return " (${on.joinToString(",")})"
}

@Composable
private fun EmptyMessage(modifier: Modifier = Modifier, text: String) {
    Box(modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Text(
            text,
            style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}
