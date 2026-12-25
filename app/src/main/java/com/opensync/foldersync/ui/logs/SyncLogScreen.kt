package com.opensync.foldersync.ui.logs

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import com.opensync.foldersync.ui.common.verticalScrollbar
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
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
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import com.opensync.foldersync.Graph
import com.opensync.foldersync.R
import com.opensync.foldersync.data.SyncLog
import com.opensync.foldersync.ui.formatBytes
import com.opensync.foldersync.ui.formatTimestamp
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

class SyncLogViewModel : ViewModel() {
    private val db = Graph.database
    val logs = db.syncLogDao().observeRecent(200)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    /** Clears the value from the current state. */
    fun clear() = viewModelScope.launch { db.syncLogDao().clear() }
}

/** Renders the sync log screen UI from its current state and forwards user actions to the relevant callbacks. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SyncLogScreen(
    openDrawer: () -> Unit,
    vm: SyncLogViewModel = viewModel()
) {
    val logs by vm.logs.collectAsState()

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
            val listState = rememberLazyListState()
            LazyColumn(
                modifier = Modifier.padding(inner).verticalScrollbar(listState),
                state = listState,
                contentPadding = PaddingValues(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                items(logs, key = { it.id }) { log -> LogCard(log) }
            }
        }
    }
}

/** Renders the log card UI from its current state and forwards user actions to the relevant callbacks. */
@Composable
private fun LogCard(log: SyncLog) {
    var showDetails by remember(log.id) { mutableStateOf(false) }
    Card(Modifier.fillMaxWidth()) {
        Row(Modifier.padding(16.dp)) {
            Icon(
                imageVector = if (log.success) Icons.Filled.CheckCircle else Icons.Filled.Error,
                contentDescription = null,
                tint = if (log.success) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.error,
                modifier = Modifier.padding(end = 12.dp)
            )
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(log.pairName.ifBlank { stringResource(R.string.folder_pair_fallback) }, style = MaterialTheme.typography.titleSmall)
                Text(formatTimestamp(log.startTime), style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text(log.message, style = MaterialTheme.typography.bodyMedium)
                if (log.state == "RUNNING" || log.state == "INTERRUPTED") {
                    Text(stringResource(if (log.state == "RUNNING") R.string.running else R.string.interrupted),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.tertiary)
                }
                if (log.success) {
                    Text(
                        stringResource(R.string.copied_deleted_bytes,
                            log.filesCopied, log.filesDeleted, formatBytes(log.bytesTransferred)),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                if (log.details.isNotBlank()) {
                    TextButton(onClick = { showDetails = !showDetails }) {
                        Text(stringResource(if (showDetails) R.string.hide_detailed_protocol else R.string.show_detailed_protocol))
                    }
                    if (showDetails) {
                        Text(
                            log.details,
                            modifier = Modifier.heightIn(max = 320.dp).verticalScroll(rememberScrollState()),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
        }
    }
}
