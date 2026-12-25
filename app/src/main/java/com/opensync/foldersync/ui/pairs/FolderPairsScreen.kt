package com.opensync.foldersync.ui.pairs

import android.os.Environment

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
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import com.opensync.foldersync.Graph
import com.opensync.foldersync.R
import com.opensync.foldersync.data.FolderPair
import com.opensync.foldersync.data.Account
import com.opensync.foldersync.data.ScheduleMode
import com.opensync.foldersync.data.SyncDirection
import com.opensync.foldersync.data.SyncMode
import com.opensync.foldersync.sync.ActiveSync
import com.opensync.foldersync.sync.SyncProgressBus
import com.opensync.foldersync.ui.PermissionUtil
import com.opensync.foldersync.ui.components.StoragePermissionBanner
import com.opensync.foldersync.ui.formatTimestamp
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

class FolderPairsViewModel : ViewModel() {
    private val db = Graph.database

    val pairs = db.folderPairDao().observeAll()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    /** Live progress for currently running backups, keyed by pair id. */
    val activeSyncs = SyncProgressBus.active
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyMap())

    /** Observes account IDs so removed remote targets can be reported on their pair cards. */
    val accounts = db.accountDao().observeAll()
        .map { accounts -> accounts.associateBy { it.id } }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

    /** Synchronizes now with its remote or local counterpart. */
    fun syncNow(id: Long) = Graph.syncManager.enqueueOneTime(id)

    /** Cancels the pending sync and clears its staged state. */
    fun cancelSync(pairId: Long) = viewModelScope.launch {
        Graph.syncManager.cancelSync(pairId)
        // Cancelling clears any recurring schedule too; restore it for scheduled pairs.
        db.folderPairDao().getById(pairId)?.let { Graph.syncManager.schedulePair(it) }
    }

    /** Updates enabled in the current state. */
    fun setEnabled(pair: FolderPair, enabled: Boolean) = viewModelScope.launch {
        val updated = pair.copy(enabled = enabled)
        db.folderPairDao().update(updated)
        Graph.syncManager.schedulePair(updated)
    }
}

/** Renders the folder pairs screen UI from its current state and forwards user actions to the relevant callbacks. */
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
                        FolderPairCard(
                            pair = pair,
                            active = activeSyncs[pair.id],
                            accounts = accounts,
                            hasAllFilesAccess = hasAllFilesAccess,
                            externalStorageRoot = externalStorageRoot,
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
            title = { Text(stringResource(R.string.status_explanations)) },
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
            confirmButton = {
                Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                    OutlinedButton(onClick = { showExplanations.value = false }) {
                        Text(stringResource(R.string.close))
                    }
                }
            }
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
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun FolderPairCard(
    pair: FolderPair,
    active: ActiveSync?,
    accounts: Map<Long, Account>?,
    hasAllFilesAccess: Boolean,
    externalStorageRoot: String,
    onClick: () -> Unit,
    onSync: () -> Unit,
    onCancel: () -> Unit,
    onToggle: (Boolean) -> Unit
) {
    Card(onClick = onClick, modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    pair.name.ifBlank { stringResource(R.string.unnamed) },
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
                stringResource(R.string.delete_orphans_state,
                    stringResource(if (deleteOrphansEnabled(pair)) R.string.on else R.string.off)),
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
                SyncConditions(
                    pair = pair,
                    accounts = accounts,
                    hasAllFilesAccess = hasAllFilesAccess,
                    externalStorageRoot = externalStorageRoot
                )
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(
                        "${formatTimestamp(pair.lastSyncTime)}  •  ${pair.lastStatus.ifBlank { stringResource(R.string.status_not_synced) }}",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedButton(onClick = onSync, modifier = Modifier.align(Alignment.CenterHorizontally)) {
                        Icon(Icons.Filled.PlayArrow, contentDescription = stringResource(R.string.sync_now))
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
                FolderPairSyncConditions.Condition.UNMETERED_NETWORK_REQUIRED -> R.string.sync_condition_unmetered_required
                FolderPairSyncConditions.Condition.CHARGING_REQUIRED -> R.string.sync_condition_charging_required
                FolderPairSyncConditions.Condition.NO_SCHEDULED_DAYS -> R.string.sync_condition_no_scheduled_days
                FolderPairSyncConditions.Condition.SCHEDULED_RUN -> R.string.sync_condition_scheduled
            }
            Text("• ${stringResource(message)}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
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
                Text(stringResource(R.string.sync_completed_files, active.done), style = MaterialTheme.typography.labelSmall)
                Text(
                    stringResource(R.string.sync_remaining_files, (active.total - active.done).coerceAtLeast(0)),
                    style = MaterialTheme.typography.labelSmall
                )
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
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.Center
            ) {
                OutlinedButton(onClick = onCancel) { Text(stringResource(R.string.sync_cancel)) }
            }
        }
    }
}

/** Renders the mode label UI from its current state and forwards user actions to the relevant callbacks. */
@Composable
private fun modeLabel(pair: FolderPair): String? = when (pair.syncMode) {
    SyncMode.BACKUP -> stringResource(R.string.backup)
    SyncMode.TWO_WAY -> stringResource(R.string.sync_two_way)
    SyncMode.LEGACY -> null
}

/** Deletes orphans enabled from the selected storage. */
private fun deleteOrphansEnabled(pair: FolderPair): Boolean =
    pair.syncMode != SyncMode.BACKUP && pair.deleteOrphans

/** Provides the direction arrow result required by the folder pairs screen component. */
private fun directionArrow(pair: FolderPair): String = when (pair.syncMode) {
    SyncMode.BACKUP -> "↑"
    SyncMode.TWO_WAY -> "↔"
    SyncMode.LEGACY -> when (pair.direction) {
        SyncDirection.TO_REMOTE -> "→"
        SyncDirection.FROM_REMOTE -> "←"
        SyncDirection.TWO_WAY -> "↔"
    }
}

/** Renders the remote label UI from its current state and forwards user actions to the relevant callbacks. */
@Composable
private fun remoteLabel(pair: FolderPair): String {
    val targetRes = if (pair.remoteAccountId == null) R.string.local_target else R.string.remote_target
    return stringResource(targetRes, pair.remoteFolder.ifBlank { "/" })
}

/** Renders the schedule label UI from its current state and forwards user actions to the relevant callbacks. */
@Composable
private fun scheduleLabel(pair: FolderPair): String = when (pair.scheduleMode) {
    ScheduleMode.MANUAL -> stringResource(R.string.manual)
    ScheduleMode.INTERVAL ->
        if (pair.scheduleMinutes > 0) stringResource(R.string.every_minutes, pair.scheduleMinutes)
        else stringResource(R.string.manual)
    ScheduleMode.DAILY -> stringResource(R.string.daily_at,
        "%02d:%02d".format(pair.dailyHour, pair.dailyMinute), daysSuffix(pair.daysOfWeek)
    )
}

/** Provides the days suffix result required by the folder pairs screen component. */
@Composable
private fun daysSuffix(mask: Int): String {
    if (mask == 0 || mask == 0b1111111) return ""
    val letters = listOf(
        stringResource(R.string.day_sunday_short),
        stringResource(R.string.day_monday_short),
        stringResource(R.string.day_tuesday_short),
        stringResource(R.string.day_wednesday_short),
        stringResource(R.string.day_thursday_short),
        stringResource(R.string.day_friday_short),
        stringResource(R.string.day_saturday_short)
    )
    val on = letters.filterIndexed { i, _ -> (mask shr i) and 1 == 1 }
    if (on.isEmpty()) return ""
    return " (${on.joinToString(", ")})"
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
