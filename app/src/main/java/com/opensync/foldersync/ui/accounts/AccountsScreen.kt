package com.opensync.foldersync.ui.accounts

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import com.opensync.foldersync.ui.common.verticalScrollbar
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import com.opensync.foldersync.Graph
import com.opensync.foldersync.R
import com.opensync.foldersync.data.Account
import com.opensync.foldersync.data.AccountType
import com.opensync.foldersync.ui.accountTypeLabel
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.stateIn

class AccountsViewModel : ViewModel() {
    private val db = Graph.database
    val accounts = db.accountDao().observeAll()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())
}

/** Renders the accounts screen UI from its current state and forwards user actions to the relevant callbacks. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AccountsScreen(
    openDrawer: () -> Unit,
    onAdd: () -> Unit,
    onEdit: (Long) -> Unit,
    vm: AccountsViewModel = viewModel()
) {
    val accounts by vm.accounts.collectAsState()

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.accounts_title)) },
                navigationIcon = {
                    IconButton(onClick = openDrawer) { Icon(Icons.Filled.Menu, contentDescription = stringResource(R.string.menu)) }
                }
            )
        },
        floatingActionButton = {
            FloatingActionButton(onClick = onAdd) {
                Icon(Icons.Filled.Add, contentDescription = stringResource(R.string.add_account))
            }
        }
    ) { inner ->
        if (accounts.isEmpty()) {
            Box(Modifier.padding(inner).fillMaxSize(), contentAlignment = Alignment.Center) {
                Text(
                    stringResource(R.string.empty_accounts),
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
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                items(accounts, key = { it.id }) { account ->
                    AccountCard(account, onClick = { onEdit(account.id) })
                }
            }
        }
    }
}

/** A non-sensitive one-line summary for the accounts list (never shows secrets/keys). */
@Composable
private fun accountSubtitle(account: Account): String = when (account.type) {
    AccountType.LOCAL -> account.basePath.ifBlank { "/" }
    // host holds the client secret for Google Drive — never show it here.
    AccountType.GOOGLE_DRIVE -> stringResource(R.string.drive_location, account.basePath.ifBlank { "My Drive" })
    AccountType.DROPBOX -> stringResource(R.string.dropbox_location, account.basePath.ifBlank { stringResource(R.string.app_folder) })
    AccountType.ONEDRIVE -> stringResource(R.string.onedrive_location, account.basePath.ifBlank { stringResource(R.string.root) })
    // username is the access key ID (not the secret); show the endpoint + bucket instead.
    AccountType.S3 -> "${account.host.ifBlank { stringResource(R.string.unknown_value) }} · ${account.basePath.ifBlank { stringResource(R.string.bucket) }}"
    else -> stringResource(R.string.account_username_host,
        account.username.ifBlank { "—" }, account.host.ifBlank { stringResource(R.string.unknown_value) })
}

/** Renders the account card UI from its current state and forwards user actions to the relevant callbacks. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun AccountCard(account: Account, onClick: () -> Unit) {
    Card(onClick = onClick, modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(account.name.ifBlank { stringResource(R.string.unnamed_pair) }, style = MaterialTheme.typography.titleMedium)
            Text(accountTypeLabel(account.type), style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.primary)
            Text(
                accountSubtitle(account),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}
