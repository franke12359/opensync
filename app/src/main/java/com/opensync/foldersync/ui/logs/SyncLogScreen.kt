package com.opensync.foldersync.ui.logs

import android.content.ClipData
import android.content.ClipboardManager
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import com.opensync.foldersync.ui.common.verticalScrollbar
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.DeleteSweep
import androidx.compose.material.icons.filled.Error
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import com.opensync.foldersync.backup.BackupEmailConfig
import com.opensync.foldersync.backup.BackupEmailSender
import com.opensync.foldersync.Graph
import com.opensync.foldersync.R
import com.opensync.foldersync.data.SyncLog
import com.opensync.foldersync.data.SYNC_LOG_STATE_INTERRUPTED
import com.opensync.foldersync.data.SYNC_LOG_STATE_RUNNING
import com.opensync.foldersync.data.SYNC_TRIGGER_MANUAL
import com.opensync.foldersync.data.SYNC_TRIGGER_SCHEDULED
import com.opensync.foldersync.sync.formatTransferredSize
import com.opensync.foldersync.ui.common.LogViewerDialog
import com.opensync.foldersync.ui.formatTimestamp
import com.opensync.foldersync.update.AppPrefs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class SyncLogViewModel : ViewModel() {
    private val db = Graph.database
    private val pairLogs = mutableMapOf<Long, kotlinx.coroutines.flow.StateFlow<List<SyncLog>>>()
    val logs = db.syncLogDao().observeRecent(200)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    /** Observes all completed log records for a selected folder pair. */
    fun logsForPair(pairId: Long) = pairLogs.getOrPut(pairId) {
        db.syncLogDao().observeForPair(pairId)
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())
    }

    init {
        viewModelScope.launch {
            AppPrefs(Graph.appContext).syncLogRetention.cutoff(System.currentTimeMillis())?.let {
                db.syncLogDao().deleteExpiredBefore(it)
            }
        }
    }

    /** Clears the value from the current state. */
    fun clear() = viewModelScope.launch { db.syncLogDao().clear() }

    /** Deletes one completed entry while preserving active and resumable backups. */
    fun delete(logId: Long) = viewModelScope.launch { db.syncLogDao().deleteCompletedById(logId) }
}

/** Renders the sync log screen UI from its current state and forwards user actions to the relevant callbacks. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SyncLogScreen(
    openDrawer: () -> Unit,
    pairId: Long? = null,
    targetLogId: Long? = null,
    vm: SyncLogViewModel = viewModel()
) {
    val logsFlow = remember(pairId) { pairId?.let(vm::logsForPair) ?: vm.logs }
    val logs by logsFlow.collectAsState()
    val context = LocalContext.current
    val emailScope = rememberCoroutineScope()
    var selectedLog by remember { mutableStateOf<SyncLog?>(null) }
    var detailStatus by remember(selectedLog?.id) { mutableStateOf<String?>(null) }
    var detailSending by remember(selectedLog?.id) { mutableStateOf(false) }
    val listState = rememberLazyListState()

    LaunchedEffect(targetLogId, logs) {
        val targetIndex = targetLogId?.let { id -> logs.indexOfFirst { it.id == id } } ?: -1
        if (targetIndex >= 0) listState.scrollToItem(targetIndex)
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.sync_log_title)) },
                navigationIcon = {
                    IconButton(onClick = openDrawer) { Icon(Icons.Filled.Menu, contentDescription = stringResource(R.string.menu)) }
                },
                actions = {
                    IconButton(onClick = { vm.clear() }) {
                        Icon(Icons.Filled.DeleteSweep, contentDescription = stringResource(R.string.clear_log))
                    }
                }
            )
        }
    ) { inner ->
        if (logs.isEmpty()) {
            Box(Modifier.padding(inner).fillMaxSize(), contentAlignment = Alignment.Center) {
                Text(
                    stringResource(R.string.no_sync_runs),
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        } else {
            LazyColumn(
                modifier = Modifier.padding(inner).verticalScrollbar(listState),
                state = listState,
                contentPadding = PaddingValues(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                items(logs, key = { it.id }) { log ->
                    LogCard(
                        log = log,
                        onShowDetails = { selectedLog = log },
                        onDelete = { vm.delete(log.id) }
                    )
                }
            }
        }
    }

    selectedLog?.let { log ->
        val detailText = syncLogDetailsText(log)
        LogViewerDialog(
            title = stringResource(R.string.sync_log_detail_title, log.pairName.ifBlank { stringResource(R.string.folder_pair_fallback) }),
            text = detailText,
            emptyText = stringResource(R.string.sync_log_detail_empty),
            copyLabel = stringResource(R.string.diagnostic_log_copy),
            emailLabel = stringResource(R.string.diagnostic_log_email),
            status = detailStatus,
            sending = detailSending,
            onDismiss = { selectedLog = null },
            onCopy = {
                val clipboard = context.getSystemService(android.content.Context.CLIPBOARD_SERVICE) as ClipboardManager
                clipboard.setPrimaryClip(ClipData.newPlainText(log.pairName, detailText))
                detailStatus = context.getString(R.string.sync_log_copied)
            },
            onEmail = {
                if (!detailSending) {
                    detailSending = true
                    detailStatus = null
                    val pairName = log.pairName.ifBlank { context.getString(R.string.folder_pair_fallback) }
                    val subject = context.getString(R.string.sync_log_email_subject, pairName)
                    emailScope.launch {
                        try {
                            withContext(Dispatchers.IO) {
                                val prefs = AppPrefs(context)
                                val config = BackupEmailConfig(
                                    enabled = true,
                                    recipient = prefs.backupEmailRecipient,
                                    host = prefs.backupSmtpHost,
                                    port = prefs.backupSmtpPort.toIntOrNull() ?: 0,
                                    username = prefs.backupSmtpUsername,
                                    password = prefs.backupSmtpPassword,
                                    sender = prefs.backupSmtpSender,
                                    implicitTls = prefs.backupSmtpImplicitTls
                                )
                                BackupEmailSender.send(config, subject, detailText)
                            }
                            detailStatus = context.getString(R.string.sync_log_email_sent)
                        } catch (error: CancellationException) {
                            throw error
                        } catch (error: Exception) {
                            detailStatus = context.getString(
                                R.string.sync_log_email_failed,
                                error.message ?: error.javaClass.simpleName
                            )
                        } finally {
                            detailSending = false
                        }
                    }
                }
            }
        )
    }
}

/** Renders the log card UI from its current state and forwards user actions to the relevant callbacks. */
@Composable
private fun LogCard(log: SyncLog, onShowDetails: () -> Unit, onDelete: () -> Unit) {
    Card(Modifier.fillMaxWidth()) {
        Box(Modifier.fillMaxWidth().padding(16.dp)) {
            Row(
                Modifier.fillMaxWidth().padding(end = 48.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(
                    imageVector = if (log.success) Icons.Filled.CheckCircle else Icons.Filled.Error,
                    contentDescription = null,
                    tint = if (log.success) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.error,
                    modifier = Modifier.padding(end = 12.dp)
                )
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(log.pairName.ifBlank { stringResource(R.string.folder_pair_fallback) }, style = MaterialTheme.typography.titleSmall)
                    val statusTime = log.endTime.takeIf { it > 0 } ?: log.startTime
                    Text(
                        formatTimestamp(statusTime),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Text(
                        log.message,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    androidx.compose.material3.OutlinedButton(onClick = onShowDetails) {
                        Text(stringResource(R.string.sync_log_show_details))
                    }
                }
            }
            if (log.state != SYNC_LOG_STATE_RUNNING && log.state != SYNC_LOG_STATE_INTERRUPTED) {
                IconButton(onClick = onDelete, modifier = Modifier.align(Alignment.TopEnd)) {
                    Icon(
                        imageVector = Icons.Filled.Delete,
                        contentDescription = stringResource(R.string.delete_sync_log_entry)
                    )
                }
            }
        }
    }
}

@Composable
private fun syncLogDetailsText(log: SyncLog): String {
    val status = when (log.state) {
        "RUNNING" -> stringResource(R.string.running)
        "INTERRUPTED" -> stringResource(R.string.interrupted)
        else -> stringResource(if (log.success) R.string.sync_log_state_succeeded else R.string.sync_log_state_failed)
    }
    val trigger = when (log.syncTrigger) {
        SYNC_TRIGGER_MANUAL -> stringResource(R.string.sync_trigger_manual)
        SYNC_TRIGGER_SCHEDULED -> stringResource(R.string.sync_trigger_scheduled)
        else -> stringResource(R.string.sync_trigger_unknown)
    }
    return buildString {
        appendLine(stringResource(R.string.sync_log_detail_started, formatTimestamp(log.startTime)))
        if (log.endTime > 0) appendLine(stringResource(R.string.sync_log_detail_finished, formatTimestamp(log.endTime)))
        appendLine(stringResource(R.string.sync_log_detail_status, status))
        appendLine(stringResource(R.string.sync_log_detail_trigger, trigger))
        appendLine()
        appendLine(stringResource(R.string.sync_log_detail_summary, log.message))
        appendLine(
            stringResource(
                R.string.sync_log_detail_stats,
                log.filesCopied,
                log.filesDeleted,
                log.conflicts,
                log.filesChecked,
                formatTransferredSize(log.bytesTransferred)
            )
        )
        appendLine()
        appendLine(stringResource(R.string.sync_log_detail_entries))
        append(log.details.ifBlank { stringResource(R.string.sync_log_detail_empty) })
    }
}
