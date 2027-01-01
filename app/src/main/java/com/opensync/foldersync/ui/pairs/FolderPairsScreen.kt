package com.opensync.foldersync.ui.pairs

import android.os.Environment

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import com.opensync.foldersync.ui.common.verticalScrollbar
import com.opensync.foldersync.ui.common.DialogCloseButton
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Menu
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
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import com.opensync.foldersync.Graph
import com.opensync.foldersync.R
import com.opensync.foldersync.data.FolderPair
import com.opensync.foldersync.data.SyncLog
import com.opensync.foldersync.data.Account
import com.opensync.foldersync.data.SyncDirection
import com.opensync.foldersync.data.SyncMode
import com.opensync.foldersync.sync.ActiveSync
import com.opensync.foldersync.sync.SyncProgressBus
import com.opensync.foldersync.sync.formatTransferredSize
import com.opensync.foldersync.sync.liveSyncLogEntryText
import com.opensync.foldersync.ui.PermissionUtil
import com.opensync.foldersync.ui.components.StoragePermissionBanner
import com.opensync.foldersync.ui.folderPairScheduleLabel
import com.opensync.foldersync.ui.formatTimestamp
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

class FolderPairsViewModel : ViewModel() {
    private val db = Graph.database
    private val pairLogs = mutableMapOf<Long, StateFlow<List<SyncLog>>>()

    val pairs = db.folderPairDao().observeAll()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    /** Live progress for currently running backups, keyed by pair id. */
    val activeSyncs = SyncProgressBus.active
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyMap())

    /** Observes account IDs so removed remote targets can be reported on their pair cards. */
    val accounts = db.accountDao().observeAll()
        .map { accounts -> accounts.associateBy { it.id } }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

    /** Observes completed log records for a folder pair. */
    fun logsForPair(pairId: Long): StateFlow<List<SyncLog>> = pairLogs.getOrPut(pairId) {
        db.syncLogDao().observeForPair(pairId)
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())
    }

    /** Synchronizes now with its remote or local counterpart. */
    fun syncNow(pair: FolderPair) = Graph.syncManager.enqueueOneTime(pair)

    /** Cancels the pending sync and clears its staged state. */
    fun cancelSync(pairId: Long) = viewModelScope.launch {
        Graph.syncManager.cancelSync(pairId)
    }

    /** Updates enabled in the current state. */
    fun setEnabled(pair: FolderPair, enabled: Boolean) = viewModelScope.launch {
        val updated = pair.copy(enabled = enabled)
        db.folderPairDao().update(updated)
        Graph.syncManager.schedulePair(updated)
    }
}

internal fun failedSyncLogsForPair(syncLogs: List<SyncLog>): List<SyncLog> =
    syncLogs.filterNot { it.success }

/** Renders the folder pairs screen UI from its current state and forwards user actions to the relevant callbacks. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun FolderPairsScreen(
    openDrawer: () -> Unit,
    onAdd: () -> Unit,
    onEdit: (Long) -> Unit,
    onOpenSyncLog: (Long, Long) -> Unit,
    vm: FolderPairsViewModel = viewModel()
) {
    val pairs by vm.pairs.collectAsState()
    val activeSyncs by vm.activeSyncs.collectAsState()
    val accounts by vm.accounts.collectAsState()
    val showExplanations = remember { mutableStateOf(false) }
    val hasAllFilesAccess = PermissionUtil.hasAllFilesAccess()
    val externalStorageRoot = Environment.getExternalStorageDirectory().absolutePath

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.folder_pairs_title)) },
                navigationIcon = {
                    IconButton(onClick = openDrawer) { Icon(Icons.Filled.Menu, contentDescription = stringResource(R.string.menu)) }
                }
            )
        },
        floatingActionButton = {
            FloatingActionButton(onClick = onAdd) {
                Icon(Icons.Filled.Add, contentDescription = stringResource(R.string.add_folder_pair))
            }
        }
    ) { inner ->
        Column(Modifier.padding(inner).fillMaxSize()) {
            OutlinedButton(
                onClick = { showExplanations.value = true },
                modifier = Modifier.align(Alignment.CenterHorizontally).padding(horizontal = 16.dp)
            ) {
                Text(stringResource(R.string.explanations))
            }
            StoragePermissionBanner(Modifier.padding(horizontal = 16.dp, vertical = 8.dp))
            if (pairs.isEmpty()) {
                EmptyMessage(
                    Modifier.weight(1f),
                    stringResource(R.string.empty_folder_pairs)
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
                        val syncLogs by vm.logsForPair(pair.id).collectAsState()
                        FolderPairCard(
                            pair = pair,
                            syncLogs = syncLogs,
                            active = activeSyncs[pair.id],
                            accounts = accounts,
                            hasAllFilesAccess = hasAllFilesAccess,
                            externalStorageRoot = externalStorageRoot,
                            onClick = { onEdit(pair.id) },
                            onSync = { vm.syncNow(pair) },
                            onCancel = { vm.cancelSync(pair.id) },
                            onToggle = { vm.setEnabled(pair, it) },
                            onOpenSyncLog = { logId -> onOpenSyncLog(pair.id, logId) }
                        )
                    }
                }
            }
        }
    }

    if (showExplanations.value) {
        AlertDialog(
            onDismissRequest = { showExplanations.value = false },
            title = {
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        stringResource(R.string.status_explanations),
                        modifier = Modifier.weight(1f)
                    )
                    DialogCloseButton(onClick = { showExplanations.value = false })
                }
            },
            text = {
                Column(
                    Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    StatusExplanation(R.string.status_starting, R.string.status_starting_explanation)
                    StatusExplanation(R.string.status_scanning, R.string.status_scanning_explanation)
                    StatusExplanation(R.string.status_upload_file, R.string.status_upload_explanation)
                    StatusExplanation(R.string.status_download_file, R.string.status_download_explanation)
                    StatusExplanation(R.string.status_delete_orphans, R.string.status_delete_orphans_explanation)
                    StatusExplanation(R.string.status_current_file_percent, R.string.status_current_file_explanation)
                    StatusExplanation(R.string.status_file_count, R.string.status_file_count_explanation)
                    StatusExplanation(R.string.status_summary_example, R.string.status_summary_explanation)
                    StatusExplanation(R.string.status_error_example, R.string.status_error_explanation)
                    StatusExplanation(R.string.status_not_synced, R.string.status_not_synced_explanation)
                    StatusExplanation(R.string.status_folder_pair_name, R.string.status_folder_pair_name_explanation)
                }
            },
            confirmButton = {}
        )
    }
}

/** Renders the status explanation UI from its current state and forwards user actions to the relevant callbacks. */
@Composable
private fun StatusExplanation(labelRes: Int, descriptionRes: Int) {
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(stringResource(labelRes), style = MaterialTheme.typography.titleSmall)
        Text(stringResource(descriptionRes), style = MaterialTheme.typography.bodyMedium)
    }
}

/** Renders the folder pair card UI from its current state and forwards user actions to the relevant callbacks. */
@Composable
private fun FolderPairCard(
    pair: FolderPair,
    syncLogs: List<SyncLog>,
    active: ActiveSync?,
    accounts: Map<Long, Account>?,
    hasAllFilesAccess: Boolean,
    externalStorageRoot: String,
    onClick: () -> Unit,
    onSync: () -> Unit,
    onCancel: () -> Unit,
    onToggle: (Boolean) -> Unit,
    onOpenSyncLog: (Long) -> Unit
) {
    val latestLog = syncLogs.firstOrNull { it.endTime == pair.lastSyncTime }
    val lastRunStatus = when {
        latestLog?.success == true -> stringResource(R.string.sync_log_state_succeeded)
        latestLog != null -> latestLog.message.ifBlank {
            pair.lastStatus.ifBlank { stringResource(R.string.sync_log_state_failed) }
        }
        pair.lastStatus.isNotBlank() -> pair.lastStatus
        else -> null
    }
    val lastRunTimestamp = pair.lastSyncTime.takeIf { it > 0 }?.let(::formatTimestamp)
    val lastRunLabel = if (lastRunTimestamp == null) {
        stringResource(R.string.status_not_synced)
    } else {
        lastRunStatus?.let { stringResource(R.string.last_sync_with_status, lastRunTimestamp, it) }
            ?: lastRunTimestamp
    }
    val failedSyncLogs = failedSyncLogsForPair(syncLogs)
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                OutlinedButton(onClick = onClick, modifier = Modifier.weight(1f)) {
                    Text(
                        pair.name.ifBlank { stringResource(R.string.unnamed) },
                        style = MaterialTheme.typography.titleMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                Switch(checked = pair.enabled, onCheckedChange = onToggle)
            }
            pair.configuredLocalFolders.forEach { folder ->
                ScrollableFolderPath(folder)
            }
            Text(
                listOfNotNull(
                    modeLabel(pair),
                    "${directionArrow(pair)} ${remoteLabel(pair, accounts)}",
                    pair.lastSyncTime.takeIf { it > 0 }?.let {
                        stringResource(R.string.sync_checked_files, pair.lastCheckedFiles)
                    }
                )
                    .joinToString("  "),
                style = MaterialTheme.typography.bodySmall
            )
            Text(
                stringResource(R.string.delete_orphans_state,
                    stringResource(if (deleteOrphansEnabled(pair)) R.string.on else R.string.off)),
                style = MaterialTheme.typography.bodySmall
            )
            Text(
                "⏱  ${folderPairScheduleLabel(pair)}",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )

            if (active != null) {
                ActiveSyncSection(active = active, onCancel = onCancel)
            } else {
                SyncConditions(
                    pair = pair,
                    accounts = accounts,
                    hasAllFilesAccess = hasAllFilesAccess,
                    externalStorageRoot = externalStorageRoot
                )
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(
                        lastRunLabel,
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.fillMaxWidth(),
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                    OutlinedButton(onClick = onSync, modifier = Modifier.align(Alignment.CenterHorizontally)) {
                        Text(stringResource(R.string.start_immediately))
                    }
                }
            }
            if (failedSyncLogs.isNotEmpty()) {
                Text(
                    stringResource(R.string.last_syncs),
                    style = MaterialTheme.typography.titleSmall,
                    modifier = Modifier.padding(top = 8.dp)
                )
                failedSyncLogs.forEach { log ->
                    androidx.compose.material3.TextButton(
                        onClick = { onOpenSyncLog(log.id) },
                        modifier = Modifier.align(Alignment.Start),
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)
                    ) {
                        Text(formatTimestamp(log.endTime))
                    }
                }
            }
        }
    }
}

/** Shows the configured prerequisites and missing setup that explain why this pair may not run. */
@Composable
private fun SyncConditions(
    pair: FolderPair,
    accounts: Map<Long, Account>?,
    hasAllFilesAccess: Boolean,
    externalStorageRoot: String
) {
    val conditions = FolderPairSyncConditions.evaluate(
        pair = pair,
        accounts = accounts,
        hasAllFilesAccess = hasAllFilesAccess,
        externalStorageRoot = externalStorageRoot
    )
    Column(Modifier.fillMaxWidth().padding(top = 4.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(stringResource(R.string.sync_conditions_title), style = MaterialTheme.typography.labelMedium)
        conditions.forEach { condition ->
            val message = when (condition) {
                FolderPairSyncConditions.Condition.AUTOMATIC_SYNC_DISABLED -> R.string.sync_condition_disabled
                FolderPairSyncConditions.Condition.MANUAL_ONLY -> R.string.sync_condition_manual
                FolderPairSyncConditions.Condition.LOCAL_FOLDER_MISSING -> R.string.sync_condition_local_folder_missing
                FolderPairSyncConditions.Condition.REMOTE_ACCOUNT_MISSING -> R.string.sync_condition_remote_account_missing
                FolderPairSyncConditions.Condition.SHARED_STORAGE_PERMISSION_MISSING -> R.string.sync_condition_storage_permission
                FolderPairSyncConditions.Condition.INVALID_INTERVAL -> R.string.sync_condition_invalid_interval
                FolderPairSyncConditions.Condition.NETWORK_REQUIRED -> R.string.sync_condition_network_required
                FolderPairSyncConditions.Condition.LAN_WIFI_REQUIRED -> R.string.sync_condition_lan_wifi_required
                FolderPairSyncConditions.Condition.CHARGING_REQUIRED -> R.string.sync_condition_charging_required
                FolderPairSyncConditions.Condition.DEVICE_IDLE_REQUIRED -> R.string.sync_condition_device_idle_required
                FolderPairSyncConditions.Condition.NO_SCHEDULED_DAYS -> R.string.sync_condition_no_scheduled_days
                FolderPairSyncConditions.Condition.SCHEDULED_RUN -> R.string.sync_condition_scheduled
            }
            val conditionText = stringResource(message)
            Text("• $conditionText", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

/** Live progress row shown on a pair card while it is syncing: bar, current file, and cancel. */
@Composable
private fun ActiveSyncSection(active: ActiveSync, onCancel: () -> Unit) {
    Column(Modifier.padding(top = 4.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        if (active.isScheduled) {
            Text(
                stringResource(R.string.scheduled_run),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.primary
            )
        }
        if (active.indeterminate) {
            LinearProgressIndicator(Modifier.fillMaxWidth())
        } else {
            LinearProgressIndicator(progress = { active.fraction }, modifier = Modifier.fillMaxWidth())
        }
        Column {
            if (active.indeterminate) {
                Text(
                    active.message.ifBlank { stringResource(R.string.syncing_ellipsis) },
                    style = MaterialTheme.typography.labelMedium
                )
                Text(
                    stringResource(R.string.status_scanning),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            } else {
                Text(stringResource(R.string.sync_total_files, active.total), style = MaterialTheme.typography.labelSmall)
                Text(
                    stringResource(R.string.sync_transferred_size, formatTransferredSize(active.transferredBytes)),
                    style = MaterialTheme.typography.labelSmall
                )
                Text(
                    stringResource(R.string.sync_remaining_files, (active.total - active.done).coerceAtLeast(0)),
                    style = MaterialTheme.typography.labelSmall
                )
                active.destinationDirectory?.let { destinationDirectory ->
                    Text(
                        destinationDirectory,
                        modifier = Modifier.fillMaxWidth(),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.End,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                if (active.filePercent != null && active.message.isNotBlank()) {
                    Text(active.message, style = MaterialTheme.typography.labelMedium)
                }
                active.filePercent?.let { percent ->
                    Text(
                        stringResource(R.string.current_file_percent, percent),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
            if (!active.isScheduled && active.logEntries.isNotEmpty()) {
                Text(
                    stringResource(R.string.sync_current_log_entries),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                active.logEntries.takeLast(3).forEach { entry ->
                    Text(
                        liveSyncLogEntryText(entry),
                        modifier = Modifier.fillMaxWidth(),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.Center
            ) {
                OutlinedButton(onClick = onCancel) { Text(stringResource(R.string.sync_cancel)) }
            }
        }
    }
}

/** Shows one configured source path on a single, right-aligned line, initially scrolled to its end. */
@Composable
private fun ScrollableFolderPath(folder: String) {
    BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
        val scrollState = rememberScrollState()
        LaunchedEffect(folder, scrollState.maxValue) {
            scrollState.scrollTo(scrollState.maxValue)
        }
        Text(
            folder,
            modifier = Modifier.fillMaxWidth().horizontalScroll(scrollState).widthIn(min = maxWidth),
            style = MaterialTheme.typography.bodySmall,
            textAlign = TextAlign.End,
            maxLines = 1,
            softWrap = false
        )
    }
}

/** Renders the mode label UI from its current state and forwards user actions to the relevant callbacks. */
@Composable
private fun modeLabel(pair: FolderPair): String? = when (pair.syncMode) {
    SyncMode.BACKUP -> stringResource(R.string.backup)
    SyncMode.RESTORE -> stringResource(R.string.restore_mode)
    SyncMode.TWO_WAY -> stringResource(R.string.sync_two_way)
    SyncMode.LEGACY -> null
}

/** Deletes orphans enabled from the selected storage. */
private fun deleteOrphansEnabled(pair: FolderPair): Boolean =
    pair.syncMode != SyncMode.BACKUP && pair.syncMode != SyncMode.RESTORE && pair.deleteOrphans

/** Provides the direction arrow result required by the folder pairs screen component. */
private fun directionArrow(pair: FolderPair): String = when (pair.syncMode) {
    SyncMode.BACKUP -> "↑"
    SyncMode.RESTORE -> "←"
    SyncMode.TWO_WAY -> "↔"
    SyncMode.LEGACY -> when (pair.direction) {
        SyncDirection.TO_REMOTE -> "→"
        SyncDirection.FROM_REMOTE -> "←"
        SyncDirection.TWO_WAY -> "↔"
    }
}

/** Renders the remote label UI from its current state and forwards user actions to the relevant callbacks. */
@Composable
private fun remoteLabel(pair: FolderPair, accounts: Map<Long, Account>?): String {
    val folder = pair.remoteFolder.ifBlank { "/" }
    if (pair.remoteAccountId == null) return stringResource(R.string.local_target, folder)
    val accountName = accounts?.get(pair.remoteAccountId)?.name?.takeIf { it.isNotBlank() }
        ?: return stringResource(R.string.remote_target, folder)
    return stringResource(R.string.remote_target_account, accountName, folder)
}

/** Renders the empty message UI from its current state and forwards user actions to the relevant callbacks. */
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
