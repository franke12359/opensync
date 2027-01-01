package com.opensync.foldersync.ui.accounts

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import com.opensync.foldersync.ui.common.verticalScrollbar
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import android.content.Intent
import android.net.Uri
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import com.opensync.foldersync.Graph
import com.opensync.foldersync.R
import com.opensync.foldersync.crypto.CryptoManager
import com.opensync.foldersync.data.Account
import com.opensync.foldersync.data.AccountType
import com.opensync.foldersync.provider.DropboxAuth
import com.opensync.foldersync.provider.GoogleDriveAuth
import com.opensync.foldersync.provider.OneDriveAuth
import com.opensync.foldersync.provider.ProviderFactory
import com.opensync.foldersync.provider.RemoteFile
import com.opensync.foldersync.ui.components.DropdownField
import com.opensync.foldersync.ui.accountTypeLabel
import com.opensync.foldersync.ui.accountTypeLabelRes
import com.opensync.foldersync.util.PathUtil
import com.opensync.foldersync.vpn.WireGuardTunnelSession
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

sealed interface TestState {
    data object Idle : TestState
    data object Testing : TestState
    data object Success : TestState
    data class Failure(val message: String) : TestState
}

sealed interface AccountRootBrowseState {
    data object Idle : AccountRootBrowseState
    data class Loading(val path: String) : AccountRootBrowseState
    data class Loaded(val path: String, val folders: List<RemoteFile>) : AccountRootBrowseState
    data class Failure(val path: String, val message: String) : AccountRootBrowseState
}

class AccountEditViewModel : ViewModel() {
    private val db = Graph.database

    private val _account = MutableStateFlow(Account(name = "", type = AccountType.SFTP))
    val account = _account.asStateFlow()

    private val _password = MutableStateFlow("")
    val password = _password.asStateFlow()

    private val _test = MutableStateFlow<TestState>(TestState.Idle)
    val test = _test.asStateFlow()

    private val _rootBrowse = MutableStateFlow<AccountRootBrowseState>(AccountRootBrowseState.Idle)
    val rootBrowse = _rootBrowse.asStateFlow()

    private var loaded = false

    /** Loads data into the current state. */
    fun load(id: Long) {
        if (loaded) return
        loaded = true
        if (id > 0) viewModelScope.launch {
            db.accountDao().getById(id)?.let {
                _account.value = it
                _password.value = CryptoManager.decrypt(it.passwordEnc)
            }
        }
    }

    /** Updates the value and publishes the resulting state. */
    fun update(transform: (Account) -> Account) {
        _account.value = transform(_account.value)
        _test.value = TestState.Idle
    }

    /** Updates password in the current state. */
    fun setPassword(p: String) {
        _password.value = p
        _test.value = TestState.Idle
    }

    /** Lists folders from the server root using the unsaved account credentials. */
    fun browseServerRoot(path: String) = viewModelScope.launch {
        val normalizedPath = PathUtil.normalize(path).trim('/')
        _rootBrowse.value = AccountRootBrowseState.Loading(normalizedPath)
        _rootBrowse.value = withContext(Dispatchers.IO) {
            try {
                val accountForBrowse = _account.value.copy(
                    basePath = "/",
                    passwordEnc = CryptoManager.encrypt(_password.value)
                )
                val vpn = if (accountForBrowse.useVpn) {
                    WireGuardTunnelSession.start(Graph.appContext, accountForBrowse.wireGuardTunnelName)
                } else null
                try {
                    val folders = ProviderFactory.forAccount(accountForBrowse, "").use { provider ->
                        provider.connect()
                        provider.listDir(normalizedPath).filter { it.isDirectory }.sortedBy { it.name.lowercase() }
                    }
                    AccountRootBrowseState.Loaded(normalizedPath, folders)
                } finally { vpn?.close() }
            } catch (e: Exception) {
                AccountRootBrowseState.Failure(normalizedPath, e.message ?: e.javaClass.simpleName)
            }
        }
    }

    /** Fill in a default account name if the user hasn't set one (so the account can be saved). */
    fun ensureName(default: String) {
        if (_account.value.name.isBlank()) _account.value = _account.value.copy(name = default)
    }

    /** Provides the test connection result required by the account edit screen component. */
    fun testConnection() = viewModelScope.launch {
        _test.value = TestState.Testing
        val accountName = _account.value.name
        val error = withContext(Dispatchers.IO) {
            try {
                val acc = _account.value.copy(
                    passwordEnc = CryptoManager.encrypt(_password.value)
                )
                val vpn = if (acc.useVpn) WireGuardTunnelSession.start(Graph.appContext, acc.wireGuardTunnelName) else null
                try {
                    ProviderFactory.forAccount(acc, "", onActivityLog = { message ->
                        Graph.diagnosticLog.append("Account connection test '${acc.name}': $message")
                    }).use { provider ->
                        provider.connect()
                        if (acc.type == AccountType.SMB) provider.listDir("")
                    }
                } finally { vpn?.close() }
                null
            } catch (e: Exception) {
                val message = e.message ?: e.javaClass.simpleName
                Graph.diagnosticLog.append("Account connection test '$accountName' failed: $message")
                message
            }
        }
        _test.value = if (error == null) TestState.Success else TestState.Failure(error)
    }

    /** Persists the value for later use. */
    fun save(onDone: () -> Unit) = viewModelScope.launch {
        val acc = _account.value.copy(
            passwordEnc = CryptoManager.encrypt(_password.value)
        )
        if (acc.id == 0L) {
            val id = db.accountDao().insert(acc)
            com.opensync.foldersync.ui.AccountPickResult.lastCreatedId.value = id
        } else {
            db.accountDao().update(acc)
        }
        onDone()
    }

    /** Deletes the item from the selected storage. */
    fun delete(onDone: () -> Unit) = viewModelScope.launch {
        val acc = _account.value
        if (acc.id != 0L) db.accountDao().delete(acc)
        onDone()
    }
}

/** Renders the account edit screen UI from its current state and forwards user actions to the relevant callbacks. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AccountEditScreen(
    accountId: Long,
    onBack: () -> Unit,
    vm: AccountEditViewModel = viewModel()
) {
    LaunchedEffect(accountId) { vm.load(accountId) }
    val account by vm.account.collectAsState()
    val password by vm.password.collectAsState()
    val testState by vm.test.collectAsState()
    val rootBrowse by vm.rootBrowse.collectAsState()
    var showPassword by remember { mutableStateOf(false) }
    var showRootPicker by remember { mutableStateOf(false) }
    val context = LocalContext.current

    val type = account.type
    val isRemote = type != AccountType.LOCAL

    // Pick up the refresh token once the OAuth redirect completes (and ensure the account has a
    // name so it can actually be saved and reused later).
    val dbxToken by DropboxAuth.refreshToken.collectAsState()
    LaunchedEffect(dbxToken) {
        if (type == AccountType.DROPBOX) dbxToken?.let {
            vm.setPassword(it); vm.ensureName("Dropbox"); DropboxAuth.refreshToken.value = null
        }
    }
    val odToken by OneDriveAuth.refreshToken.collectAsState()
    LaunchedEffect(odToken) {
        if (type == AccountType.ONEDRIVE) odToken?.let {
            vm.setPassword(it); vm.ensureName("OneDrive"); OneDriveAuth.refreshToken.value = null
        }
    }
    val gdToken by GoogleDriveAuth.refreshToken.collectAsState()
    LaunchedEffect(gdToken) {
        if (type == AccountType.GOOGLE_DRIVE) gdToken?.let {
            vm.setPassword(it); vm.ensureName("Google Drive"); GoogleDriveAuth.refreshToken.value = null
        }
    }
    // Surface OAuth sign-in errors so failures aren't silent.
    val dbxErr by DropboxAuth.error.collectAsState()
    LaunchedEffect(dbxErr) { dbxErr?.let { android.widget.Toast.makeText(context, it, android.widget.Toast.LENGTH_LONG).show(); DropboxAuth.error.value = null } }
    val odErr by OneDriveAuth.error.collectAsState()
    LaunchedEffect(odErr) { odErr?.let { android.widget.Toast.makeText(context, it, android.widget.Toast.LENGTH_LONG).show(); OneDriveAuth.error.value = null } }
    val gdErr by GoogleDriveAuth.error.collectAsState()
    LaunchedEffect(gdErr) { gdErr?.let { android.widget.Toast.makeText(context, it, android.widget.Toast.LENGTH_LONG).show(); GoogleDriveAuth.error.value = null } }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(if (account.id == 0L) R.string.new_account else R.string.edit_account)) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.back))
                    }
                },
                actions = {
                    TextButton(
                        onClick = { vm.save(onBack) },
                        enabled = account.name.isNotBlank()
                    ) { Text(stringResource(R.string.save)) }
                }
            )
        }
    ) { inner ->
        val scrollState = rememberScrollState()
        Column(
            Modifier
                .padding(inner)
                .verticalScrollbar(scrollState)
                .padding(16.dp)
                .verticalScroll(scrollState),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            OutlinedTextField(
                value = account.name,
                onValueChange = { v -> vm.update { it.copy(name = v) } },
                label = { Text(stringResource(R.string.name)) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )

            DropdownField(
                label = stringResource(R.string.type),
                options = AccountType.entries,
                selected = type,
                optionLabel = { accountTypeLabel(it) },
                onSelected = { t ->
                    vm.update { acc ->
                        acc.copy(
                            type = t,
                            useTls = if (t == AccountType.S3) true else acc.useTls,
                            name = acc.name.ifBlank { defaultAccountName(t) }
                        )
                    }
                }
            )

            if (type == AccountType.DROPBOX || type == AccountType.ONEDRIVE) {
                val isDropbox = type == AccountType.DROPBOX
                OAuthSection(
                    instructions = if (isDropbox)
                        stringResource(R.string.create_dropbox_app, DropboxAuth.REDIRECT)
                    else
                        stringResource(R.string.register_onedrive_app, OneDriveAuth.REDIRECT),
                    keyLabel = stringResource(if (isDropbox) R.string.dropbox_app_key else R.string.application_client_id),
                    providerName = if (isDropbox) "Dropbox" else "OneDrive",
                    appKey = account.username,
                    connected = password.isNotBlank(),
                    onAppKey = { v -> vm.update { it.copy(username = v) } },
                    onConnect = {
                        val url = if (isDropbox) DropboxAuth.begin(account.username.trim())
                        else OneDriveAuth.begin(account.username.trim())
                        runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }
                    }
                )
            } else if (type == AccountType.GOOGLE_DRIVE) {
                GoogleDriveSection(
                    clientId = account.username,
                    clientSecret = account.host,
                    connected = password.isNotBlank(),
                    onClientId = { v -> vm.update { it.copy(username = v) } },
                    onClientSecret = { v -> vm.update { it.copy(host = v) } },
                    onConnect = { GoogleDriveAuth.startLogin(context, account.username.trim(), account.host.trim()) }
                )
            } else if (isRemote) {
                OutlinedTextField(
                    value = account.host,
                    onValueChange = { v -> vm.update { it.copy(host = v) } },
                    label = {
                        Text(
                            when (type) {
                                AccountType.WEBDAV -> stringResource(R.string.server_url_hint)
                                AccountType.SMB -> stringResource(R.string.server_ip_hostname)
                                AccountType.S3 -> stringResource(R.string.endpoint_hint)
                                else -> stringResource(R.string.host)
                            }
                        )
                    },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                if (type == AccountType.SMB || type == AccountType.S3) {
                    OutlinedTextField(
                        value = account.domain,
                        onValueChange = { v -> vm.update { it.copy(domain = v) } },
                        label = {
                            Text(
                                if (type == AccountType.S3) stringResource(R.string.region_hint)
                                else stringResource(R.string.windows_domain_hint)
                            )
                        },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
                OutlinedTextField(
                    value = if (account.port == 0) "" else account.port.toString(),
                    onValueChange = { v -> vm.update { it.copy(port = v.filter(Char::isDigit).toIntOrNull() ?: 0) } },
                    label = { Text(stringResource(R.string.port_default_hint, account.defaultPort())) },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = account.username,
                    onValueChange = { v -> vm.update { it.copy(username = v) } },
                    label = { Text(stringResource(if (type == AccountType.S3) R.string.access_key_id else R.string.username)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                if (type == AccountType.SFTP) {
                    OutlinedTextField(
                        value = account.sshHostKeyFingerprint,
                        onValueChange = { v -> vm.update { it.copy(sshHostKeyFingerprint = v) } },
                        label = { Text(stringResource(R.string.ssh_host_fingerprint)) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Text(
                        stringResource(R.string.ssh_fingerprint_help),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                OutlinedTextField(
                    value = password,
                    onValueChange = { vm.setPassword(it) },
                    label = { Text(stringResource(if (type == AccountType.S3) R.string.secret_access_key else R.string.password)) },
                    singleLine = true,
                    visualTransformation = if (showPassword) VisualTransformation.None else PasswordVisualTransformation(),
                    trailingIcon = {
                        TextButton(onClick = { showPassword = !showPassword }) {
                            Text(stringResource(if (showPassword) R.string.hide else R.string.show))
                        }
                    },
                    modifier = Modifier.fillMaxWidth()
                )
            }

            OutlinedTextField(
                value = account.basePath,
                onValueChange = { v -> vm.update { it.copy(basePath = v) } },
                label = {
                    Text(
                        when (type) {
                            AccountType.LOCAL -> stringResource(R.string.base_folder_absolute)
                            AccountType.SMB -> stringResource(R.string.smb_path_hint)
                            AccountType.S3 -> stringResource(R.string.bucket_name)
                            AccountType.DROPBOX -> stringResource(R.string.dropbox_base_folder)
                            AccountType.ONEDRIVE -> stringResource(R.string.onedrive_base_folder)
                            AccountType.GOOGLE_DRIVE -> stringResource(R.string.drive_base_folder)
                            else -> stringResource(R.string.base_path_server)
                        }
                    )
                },
                singleLine = true,
                trailingIcon = if (type == AccountType.SMB || type == AccountType.FTP || type == AccountType.FTPS) {
                    {
                        IconButton(onClick = {
                            showRootPicker = true
                            vm.browseServerRoot(account.basePath.trim('/'))
                        }) {
                            Icon(Icons.Filled.Folder, contentDescription = stringResource(R.string.browse))
                        }
                    }
                } else null,
                modifier = Modifier.fillMaxWidth()
            )
            if (type == AccountType.SMB) {
                Text(
                    stringResource(R.string.smb_root_folder_help),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            if (type == AccountType.FTP || type == AccountType.FTPS) {
                SwitchRow(stringResource(R.string.passive_mode), account.passiveMode) { b -> vm.update { it.copy(passiveMode = b) } }
            }
            if (type == AccountType.WEBDAV || type == AccountType.S3) {
                SwitchRow(stringResource(R.string.use_https), account.useTls) { b -> vm.update { it.copy(useTls = b) } }
            }
            if (type == AccountType.FTPS || type == AccountType.WEBDAV || type == AccountType.S3) {
                SwitchRow(stringResource(R.string.accept_self_signed), account.allowSelfSigned) { b ->
                    vm.update { it.copy(allowSelfSigned = b) }
                }
            }

            if (isRemote) {
                SwitchRow(stringResource(R.string.use_vpn), account.useVpn) { enabled ->
                    vm.update { it.copy(useVpn = enabled) }
                }
                if (account.useVpn) {
                    OutlinedTextField(
                        value = account.wireGuardTunnelName,
                        onValueChange = { value -> vm.update { it.copy(wireGuardTunnelName = value) } },
                        label = { Text(stringResource(R.string.wireguard_tunnel_name)) },
                        supportingText = { Text(stringResource(R.string.wireguard_tunnel_name_help)) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
                Button(
                    onClick = { vm.testConnection() },
                    enabled = testState != TestState.Testing,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    if (testState == TestState.Testing) {
                        CircularProgressIndicator(
                            modifier = Modifier.padding(end = 8.dp),
                            strokeWidth = 2.dp,
                            color = MaterialTheme.colorScheme.onPrimary
                        )
                    }
                    Text(stringResource(R.string.test_connection))
                }
                when (val s = testState) {
                    is TestState.Success -> Text(
                        stringResource(R.string.connection_successful),
                        color = MaterialTheme.colorScheme.tertiary
                    )
                    is TestState.Failure -> Text(
                        "✗ ${s.message}",
                        color = MaterialTheme.colorScheme.error
                    )
                    else -> {}
                }
            }

            if (account.id != 0L) {
                OutlinedButton(
                    onClick = { vm.delete(onBack) },
                    modifier = Modifier.fillMaxWidth(),
                    colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error)
                ) { Text(stringResource(R.string.delete_account)) }
            }
        }
    }

    if (showRootPicker) {
        AccountRootPickerDialog(
            state = rootBrowse,
            isSmb = type == AccountType.SMB,
            onNavigate = { path -> vm.browseServerRoot(path) },
            onDismiss = { showRootPicker = false },
            onSelect = { path ->
                vm.update { it.copy(basePath = "/$path") }
                showRootPicker = false
            }
        )
    }
}

/** Lets the user choose a remote folder as the account's base path. */
@Composable
private fun AccountRootPickerDialog(
    state: AccountRootBrowseState,
    isSmb: Boolean,
    onNavigate: (String) -> Unit,
    onDismiss: () -> Unit,
    onSelect: (String) -> Unit
) {
    val path = when (state) {
        is AccountRootBrowseState.Loading -> state.path
        is AccountRootBrowseState.Loaded -> state.path
        is AccountRootBrowseState.Failure -> state.path
        AccountRootBrowseState.Idle -> ""
    }
    val folders = (state as? AccountRootBrowseState.Loaded)?.folders.orEmpty()
    val loading = state is AccountRootBrowseState.Loading
    val error = (state as? AccountRootBrowseState.Failure)?.message

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                stringResource(if (isSmb) R.string.smb_select_root else R.string.ftp_select_root),
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                style = MaterialTheme.typography.titleSmall
            )
        },
        text = {
            Column {
                Text(
                    if (path.isEmpty()) {
                        stringResource(if (isSmb) R.string.smb_server_shares else R.string.ftp_server_root)
                    } else {
                        "/$path"
                    }
                )
                val pickerState = rememberLazyListState()
                LazyColumn(Modifier.height(320.dp).verticalScrollbar(pickerState), state = pickerState) {
                    if (path.isNotEmpty()) {
                        item {
                            Row(
                                Modifier
                                    .fillMaxWidth()
                                    .clickable { onNavigate(path.substringBeforeLast('/', "")) }
                                    .padding(vertical = 12.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Icon(Icons.Filled.Folder, contentDescription = null)
                                Text(stringResource(R.string.go_up), modifier = Modifier.padding(start = 8.dp))
                            }
                        }
                    }
                    items(folders, key = { it.relPath }) { folder ->
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .clickable { onNavigate(folder.relPath) }
                                .padding(vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(Icons.Filled.Folder, contentDescription = null)
                            Text(folder.name, modifier = Modifier.padding(start = 8.dp))
                        }
                    }
                    if (loading) {
                        item {
                            Row(
                                Modifier.fillMaxWidth().padding(16.dp),
                                horizontalArrangement = Arrangement.Center
                            ) { CircularProgressIndicator() }
                        }
                    }
                    error?.let { message ->
                        item {
                            Column(Modifier.padding(12.dp)) {
                                Text(message, color = MaterialTheme.colorScheme.error)
                                TextButton(onClick = { onNavigate(path) }) {
                                    Text(stringResource(R.string.try_again))
                                }
                            }
                        }
                    }
                    if (!loading && error == null && folders.isEmpty()) {
                        item {
                            Text(
                                stringResource(if (path.isEmpty() && isSmb) R.string.no_shares_folders else R.string.no_subfolders),
                                Modifier.padding(vertical = 12.dp)
                            )
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = { onSelect(path) },
                enabled = state is AccountRootBrowseState.Loaded && (!isSmb || path.isNotEmpty())
            ) { Text(stringResource(R.string.select_this_folder)) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) }
        }
    )
}

/** Renders the oauth section UI from its current state and forwards user actions to the relevant callbacks. */
@Composable
private fun OAuthSection(
    instructions: String,
    keyLabel: String,
    providerName: String,
    appKey: String,
    connected: Boolean,
    onAppKey: (String) -> Unit,
    onConnect: () -> Unit
) {
    Text(
        instructions,
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant
    )
    OutlinedTextField(
        value = appKey,
        onValueChange = onAppKey,
        label = { Text(keyLabel) },
        singleLine = true,
        modifier = Modifier.fillMaxWidth()
    )
    Button(
        onClick = onConnect,
        enabled = appKey.isNotBlank(),
        modifier = Modifier.fillMaxWidth()
    ) { Text(stringResource(if (connected) R.string.reconnect_provider else R.string.connect_provider, providerName)) }
    Text(
        stringResource(if (connected) R.string.connected else R.string.not_connected),
        color = if (connected) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.onSurfaceVariant,
        style = MaterialTheme.typography.bodyMedium
    )
}

/** Provides the default account name result required by the account edit screen component. */
private fun defaultAccountName(t: AccountType): String = when (t) {
    AccountType.LOCAL -> ""
    else -> Graph.appContext.getString(accountTypeLabelRes(t))
}

/** Renders the google drive section UI from its current state and forwards user actions to the relevant callbacks. */
@Composable
private fun GoogleDriveSection(
    clientId: String,
    clientSecret: String,
    connected: Boolean,
    onClientId: (String) -> Unit,
    onClientSecret: (String) -> Unit,
    onConnect: () -> Unit
) {
    Text(
        stringResource(R.string.google_drive_setup),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant
    )
    OutlinedTextField(
        value = clientId,
        onValueChange = onClientId,
        label = { Text(stringResource(R.string.client_id)) },
        singleLine = true,
        modifier = Modifier.fillMaxWidth()
    )
    OutlinedTextField(
        value = clientSecret,
        onValueChange = onClientSecret,
        label = { Text(stringResource(R.string.client_secret)) },
        singleLine = true,
        modifier = Modifier.fillMaxWidth()
    )
    Button(
        onClick = onConnect,
        enabled = clientId.isNotBlank() && clientSecret.isNotBlank(),
        modifier = Modifier.fillMaxWidth()
    ) { Text(stringResource(if (connected) R.string.reconnect_google_drive else R.string.connect_google_drive)) }
    Text(
        stringResource(if (connected) R.string.connected else R.string.not_connected),
        color = if (connected) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.onSurfaceVariant,
        style = MaterialTheme.typography.bodyMedium
    )
}

/** Renders the switch row UI from its current state and forwards user actions to the relevant callbacks. */
@Composable
private fun SwitchRow(label: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    androidx.compose.foundation.layout.Row(
        Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Text(label, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
        Switch(checked = checked, onCheckedChange = onChange)
    }
}
