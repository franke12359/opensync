package com.opensync.foldersync.ui.settings

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.clickable
import com.opensync.foldersync.ui.common.verticalScrollbar
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Menu
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.TextButton
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.content.ContextCompat
import androidx.core.os.LocaleListCompat
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import com.opensync.foldersync.Graph
import com.opensync.foldersync.R
import com.opensync.foldersync.backup.SettingsBackup
import com.opensync.foldersync.ui.PermissionUtil
import com.opensync.foldersync.update.AppPrefs
import com.opensync.foldersync.update.AppUpdater
import com.opensync.foldersync.update.UpdateChecker
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class UpdateSource(val owner: String, val repo: String)

data class BackupMailSettings(
    val enabled: Boolean,
    val recipient: String,
    val host: String,
    val port: String,
    val username: String,
    val sender: String,
    val implicitTls: Boolean,
    val hasPassword: Boolean
)

private enum class SettingsInfoDialog(val titleRes: Int, val messageRes: Int) {
    COPYRIGHT(R.string.copyright_dialog_title, R.string.copyright_dialog_text),
    PRIVACY(R.string.privacy_dialog_title, R.string.privacy_dialog_text)
}

/** One supported app locale; an empty [tag] restores the system language. */
private data class AppLanguageOption(val tag: String, val labelRes: Int)

private val appLanguageOptions = listOf(
    AppLanguageOption("", R.string.language_system),
    AppLanguageOption("en", R.string.language_english),
    AppLanguageOption("de", R.string.language_german),
    AppLanguageOption("da", R.string.language_danish)
)

/** Holds settings-screen state and applies changes to persisted app preferences and workers. */
class SettingsViewModel : ViewModel() {

    private val prefs = AppPrefs(Graph.appContext)

    private val _source = MutableStateFlow(UpdateSource(prefs.updateOwner, prefs.updateRepo))
    val source = _source.asStateFlow()

    private val _backupMail = MutableStateFlow(readBackupMailSettings())
    val backupMail = _backupMail.asStateFlow()

    /** Shared with the check that runs when the app is opened. */
    val update = AppUpdater.state

    /** Enqueues a one-time run for every configured folder pair. */
    fun syncAllNow() = viewModelScope.launch {
        Graph.database.folderPairDao().getAll().forEach { Graph.syncManager.enqueueOneTime(it.id) }
    }

    /** Rebuilds the persisted background schedule from the current folder-pair settings. */
    fun rescheduleAll() = viewModelScope.launch { Graph.syncManager.rescheduleAll() }

    private val _backupStatus = MutableStateFlow<String?>(null)
    val backupStatus = _backupStatus.asStateFlow()

    /** Write accounts, folder pairs and app settings to [dest], sealed under [passphrase]. */
    fun exportSettings(dest: Uri, passphrase: String) = viewModelScope.launch {
        _backupStatus.value = Graph.appContext.getString(R.string.saving_ellipsis)
        _backupStatus.value = runCatching {
            val bytes = SettingsBackup.export(passphrase.toCharArray())
            withContext(Dispatchers.IO) {
                (Graph.appContext.contentResolver.openOutputStream(dest, "wt")
                    ?: throw IllegalStateException(Graph.appContext.getString(R.string.cannot_write_location))).use { it.write(bytes) }
            }
            Graph.appContext.getString(R.string.settings_saved_instructions)
        }.getOrElse { Graph.appContext.getString(R.string.settings_saved_error, it.message.orEmpty()) }
    }

    /** Restores settings from [src], then refreshes the UI state affected by the import. */
    fun importSettings(src: Uri, passphrase: String) = viewModelScope.launch {
        _backupStatus.value = Graph.appContext.getString(R.string.loading_ellipsis)
        _backupStatus.value = runCatching {
            val bytes = withContext(Dispatchers.IO) {
                Graph.appContext.contentResolver.openInputStream(src)?.use { it.readBytes() }
                    ?: throw IllegalStateException(Graph.appContext.getString(R.string.cannot_read_file))
            }
            val result = SettingsBackup.restore(bytes, passphrase.toCharArray())
            // The update source may have just been filled in.
            _source.value = UpdateSource(prefs.updateOwner, prefs.updateRepo)
            _backupMail.value = readBackupMailSettings()
            AppUpdater.sourceChanged()
            result.summary()
        }.getOrElse { it.message ?: Graph.appContext.getString(R.string.settings_load_error) }
    }

    /** Persists the GitHub owner used by the optional update checker. */
    fun setOwner(v: String) {
        prefs.updateOwner = v.trim()
        _source.update { it.copy(owner = v) }
        AppUpdater.sourceChanged()
    }

    /** Persists the GitHub repository and invalidates results for the previous update source. */
    fun setRepo(v: String) {
        prefs.updateRepo = v.trim()
        _source.update { it.copy(repo = v) }
        AppUpdater.sourceChanged()
    }

    /** Enables or disables sending a report after a completed backup. */
    fun setBackupEmailEnabled(v: Boolean) {
        prefs.backupEmailEnabled = v
        _backupMail.update { it.copy(enabled = v) }
    }

    /** Stores the destination address for backup reports. */
    fun setBackupEmailRecipient(v: String) {
        prefs.backupEmailRecipient = v.trim()
        _backupMail.update { it.copy(recipient = v) }
    }

    /** Stores the SMTP server host used for backup-report delivery. */
    fun setBackupSmtpHost(v: String) {
        prefs.backupSmtpHost = v.trim()
        _backupMail.update { it.copy(host = v) }
    }

    /** Stores the SMTP port as entered; it is validated before sending. */
    fun setBackupSmtpPort(v: String) {
        prefs.backupSmtpPort = v
        _backupMail.update { it.copy(port = v) }
    }

    /** Stores the optional SMTP login name. */
    fun setBackupSmtpUsername(v: String) {
        prefs.backupSmtpUsername = v.trim()
        _backupMail.update { it.copy(username = v) }
    }

    /** Stores the sender address used in backup-report messages. */
    fun setBackupSmtpSender(v: String) {
        prefs.backupSmtpSender = v.trim()
        _backupMail.update { it.copy(sender = v) }
    }

    /** Selects implicit TLS instead of required STARTTLS for the SMTP connection. */
    fun setBackupSmtpImplicitTls(v: Boolean) {
        prefs.backupSmtpImplicitTls = v
        _backupMail.update { it.copy(implicitTls = v) }
    }

    /** Persists the SMTP password through [AppPrefs], which encrypts it with the Android Keystore. */
    fun setBackupSmtpPassword(v: String) {
        prefs.backupSmtpPassword = v
        _backupMail.update { it.copy(hasPassword = v.isNotEmpty()) }
    }

    /** Removes the saved SMTP password and clears its presence indicator. */
    fun clearBackupSmtpPassword() {
        prefs.backupSmtpPassword = ""
        _backupMail.update { it.copy(hasPassword = false) }
    }

    /** Builds the UI model from persisted SMTP and backup-report preferences. */
    private fun readBackupMailSettings() = BackupMailSettings(
        enabled = prefs.backupEmailEnabled,
        recipient = prefs.backupEmailRecipient,
        host = prefs.backupSmtpHost,
        port = prefs.backupSmtpPort,
        username = prefs.backupSmtpUsername,
        sender = prefs.backupSmtpSender,
        implicitTls = prefs.backupSmtpImplicitTls,
        hasPassword = prefs.hasBackupSmtpPassword
    )

    /** Starts an explicit update check for the currently configured GitHub source. */
    fun checkForUpdates() = _source.value.let { AppUpdater.check(it.owner.trim(), it.repo.trim()) }

    /** Starts downloading and installing the release currently selected by [AppUpdater]. */
    fun downloadAndInstall() = AppUpdater.downloadAndInstall()
}

/** Displays app permissions, language, backup, SMTP report, and update settings. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(
    openDrawer: () -> Unit,
    vm: SettingsViewModel = viewModel()
) {
    val context = LocalContext.current
    val updateState by vm.update.collectAsState()
    val source by vm.source.collectAsState()
    val backupMail by vm.backupMail.collectAsState()
    var selectedLanguageTag by remember {
        mutableStateOf(AppCompatDelegate.getApplicationLocales().toLanguageTags())
    }
    var showLanguageDialog by remember { mutableStateOf(false) }
    val selectedLanguageCode = selectedLanguageTag.substringBefore(',').substringBefore('-')
    val selectedLanguage = appLanguageOptions.firstOrNull { it.tag == selectedLanguageCode }
        ?: appLanguageOptions.first()
    val selectLanguage: (AppLanguageOption) -> Unit = { option ->
        selectedLanguageTag = option.tag
        AppCompatDelegate.setApplicationLocales(LocaleListCompat.forLanguageTags(option.tag))
        showLanguageDialog = false
    }

    var filesGranted by remember { mutableStateOf(PermissionUtil.hasAllFilesAccess()) }
    val filesLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { filesGranted = PermissionUtil.hasAllFilesAccess() }

    var notifGranted by remember { mutableStateOf(hasNotificationPermission(context)) }
    val notifLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted -> notifGranted = granted }

    val installSettingsLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        if (UpdateChecker.canInstall(context)) vm.downloadAndInstall()
    }

    var batteryUnrestricted by remember { mutableStateOf(isIgnoringBattery(context)) }
    val batteryLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { batteryUnrestricted = isIgnoringBattery(context) }

    val backupStatus by vm.backupStatus.collectAsState()
    // Saving asks for the passphrase first, then where to put the file; loading is the other way round.
    var askExportPassphrase by remember { mutableStateOf(false) }
    var exportPassphrase by remember { mutableStateOf("") }
    var importSource by remember { mutableStateOf<Uri?>(null) }
    var infoDialog by remember { mutableStateOf<SettingsInfoDialog?>(null) }
    val exportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/octet-stream")
    ) { uri ->
        if (uri != null) vm.exportSettings(uri, exportPassphrase)
        exportPassphrase = ""
    }
    val importLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri -> importSource = uri }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.settings)) },
                navigationIcon = {
                    IconButton(onClick = openDrawer) { Icon(Icons.Filled.Menu, contentDescription = stringResource(R.string.menu)) }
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
            Text(stringResource(R.string.permissions), style = MaterialTheme.typography.titleMedium)
            SettingRow(
                title = stringResource(R.string.all_files_access),
                subtitle = stringResource(if (filesGranted) R.string.granted else R.string.required_browse_sync),
                actionLabel = if (filesGranted) null else stringResource(R.string.grant),
                onAction = { filesLauncher.launch(PermissionUtil.allFilesIntent(context)) }
            )
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                SettingRow(
                    title = stringResource(R.string.notifications),
                    subtitle = stringResource(if (notifGranted) R.string.granted else R.string.show_sync_notifications),
                    actionLabel = if (notifGranted) null else stringResource(R.string.enable),
                    onAction = { notifLauncher.launch(Manifest.permission.POST_NOTIFICATIONS) }
                )
            }

            HorizontalDivider()
            Text(stringResource(R.string.app_language), style = MaterialTheme.typography.titleMedium)
            Text(
                stringResource(R.string.app_language_description),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            OutlinedButton(
                onClick = { showLanguageDialog = true },
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(stringResource(selectedLanguage.labelRes))
            }

            HorizontalDivider()
            Text(stringResource(R.string.backup), style = MaterialTheme.typography.titleMedium)
            Button(onClick = { vm.syncAllNow() }, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.sync_all_pairs_now))
            }
            OutlinedButton(onClick = { vm.rescheduleAll() }, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.reapply_background_schedules))
            }

            HorizontalDivider()
            Text(stringResource(R.string.backup_email_smtp), style = MaterialTheme.typography.titleMedium)
            Text(
                stringResource(R.string.backup_email_description),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(stringResource(R.string.send_reports_after_backup))
                Switch(checked = backupMail.enabled, onCheckedChange = vm::setBackupEmailEnabled)
            }
            if (backupMail.enabled) {
                OutlinedTextField(
                    value = backupMail.recipient,
                    onValueChange = vm::setBackupEmailRecipient,
                    label = { Text(stringResource(R.string.recipient_email)) },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = backupMail.host,
                    onValueChange = vm::setBackupSmtpHost,
                    label = { Text(stringResource(R.string.smtp_server)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = backupMail.port,
                    onValueChange = vm::setBackupSmtpPort,
                    label = { Text(stringResource(R.string.smtp_port)) },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = backupMail.sender,
                    onValueChange = vm::setBackupSmtpSender,
                    label = { Text(stringResource(R.string.sender_email)) },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = backupMail.username,
                    onValueChange = vm::setBackupSmtpUsername,
                    label = { Text(stringResource(R.string.smtp_username_optional)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                var smtpPassword by remember { mutableStateOf("") }
                OutlinedTextField(
                    value = smtpPassword,
                    onValueChange = { value ->
                        smtpPassword = value
                        if (value.isNotEmpty()) vm.setBackupSmtpPassword(value)
                    },
                    label = { Text(stringResource(R.string.smtp_password_optional)) },
                    placeholder = { if (backupMail.hasPassword) Text(stringResource(R.string.saved_enter_new_password)) },
                    visualTransformation = PasswordVisualTransformation(),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                if (backupMail.hasPassword) {
                    TextButton(onClick = {
                        smtpPassword = ""
                        vm.clearBackupSmtpPassword()
                    }) { Text(stringResource(R.string.clear_saved_smtp_password)) }
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(stringResource(R.string.use_implicit_tls))
                        Text(
                            stringResource(if (backupMail.implicitTls) R.string.typically_port_465 else R.string.require_starttls_port_587),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Switch(
                        checked = backupMail.implicitTls,
                        onCheckedChange = vm::setBackupSmtpImplicitTls
                    )
                }
            }

            HorizontalDivider()
            Text(stringResource(R.string.move_to_new_phone), style = MaterialTheme.typography.titleMedium)
            Text(
                stringResource(R.string.move_settings_description),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Button(onClick = { askExportPassphrase = true }, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.save_settings_to_file))
            }
            OutlinedButton(onClick = { importLauncher.launch(arrayOf("*/*")) }, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.load_settings_from_file))
            }
            backupStatus?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }

            HorizontalDivider()
            Text(stringResource(R.string.background_reliability), style = MaterialTheme.typography.titleMedium)
            Text(
                stringResource(R.string.background_reliability_description),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            SettingRow(
                title = stringResource(R.string.battery_optimization),
                subtitle = stringResource(if (batteryUnrestricted) R.string.battery_unrestricted else R.string.battery_optimized),
                actionLabel = if (batteryUnrestricted) null else stringResource(R.string.allow),
                onAction = { runCatching { batteryLauncher.launch(ignoreBatteryIntent(context)) } }
            )
            Text(
                stringResource(R.string.samsung_battery_help),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            HorizontalDivider()
            Text(stringResource(R.string.app_updates_github), style = MaterialTheme.typography.titleMedium)
            Text(
                stringResource(R.string.app_updates_description),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            OutlinedTextField(
                value = source.owner,
                onValueChange = vm::setOwner,
                label = { Text(stringResource(R.string.github_owner_username)) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )
            OutlinedTextField(
                value = source.repo,
                onValueChange = vm::setRepo,
                label = { Text(stringResource(R.string.repository_name)) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )
            Text(stringResource(R.string.installed_version, AppUpdater.currentVersion), style = MaterialTheme.typography.bodyMedium)

            Button(
                onClick = { vm.checkForUpdates() },
                enabled = !updateState.checking && !updateState.downloading,
                modifier = Modifier.fillMaxWidth()
            ) {
                if (updateState.checking) {
                    CircularProgressIndicator(
                        Modifier.padding(end = 8.dp),
                        strokeWidth = 2.dp,
                        color = MaterialTheme.colorScheme.onPrimary
                    )
                }
                Text(stringResource(R.string.check_for_updates))
            }

            updateState.status?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }

            if (updateState.available != null) {
                if (updateState.downloading) {
                    LinearProgressIndicator(
                        progress = { updateState.progress / 100f },
                        modifier = Modifier.fillMaxWidth()
                    )
                    Text("${updateState.progress}%", style = MaterialTheme.typography.labelMedium)
                } else {
                    Button(
                        onClick = {
                            if (UpdateChecker.canInstall(context)) {
                                vm.downloadAndInstall()
                            } else {
                                installSettingsLauncher.launch(UpdateChecker.unknownSourcesIntent(context))
                            }
                        },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(stringResource(R.string.download_install, updateState.available!!.tag))
                    }
                }
            }

            HorizontalDivider()
            Text(stringResource(R.string.about), style = MaterialTheme.typography.titleMedium)
            Text("OpenSync ${AppUpdater.currentVersion}", style = MaterialTheme.typography.bodyMedium)
            Text(
                stringResource(R.string.app_description),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            OutlinedButton(
                onClick = { infoDialog = SettingsInfoDialog.COPYRIGHT },
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(stringResource(R.string.copyright))
            }
            OutlinedButton(
                onClick = { infoDialog = SettingsInfoDialog.PRIVACY },
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(stringResource(R.string.privacy))
            }
        }
    }

    infoDialog?.let { dialog ->
        AlertDialog(
            onDismissRequest = { infoDialog = null },
            title = { Text(stringResource(dialog.titleRes)) },
            text = {
                Column(Modifier.heightIn(max = 400.dp).verticalScroll(rememberScrollState())) {
                    Text(stringResource(dialog.messageRes), style = MaterialTheme.typography.bodyMedium)
                }
            },
            confirmButton = {
                Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                    OutlinedButton(onClick = { infoDialog = null }) {
                        Text(stringResource(R.string.close))
                    }
                }
            }
        )
    }

    if (askExportPassphrase) {
        PassphraseDialog(
            title = stringResource(R.string.protect_backup),
            message = stringResource(R.string.backup_encryption_explanation),
            confirm = true,
            actionLabel = stringResource(R.string.next),
            onDismiss = { askExportPassphrase = false },
            onDone = { pass ->
                askExportPassphrase = false
                exportPassphrase = pass
                exportLauncher.launch("opensync-settings.osbackup")
            }
        )
    }
    importSource?.let { src ->
        PassphraseDialog(
            title = stringResource(R.string.backup_passphrase),
            message = stringResource(R.string.enter_backup_passphrase),
            confirm = false,
            actionLabel = stringResource(R.string.load),
            onDismiss = { importSource = null },
            onDone = { pass ->
                importSource = null
                vm.importSettings(src, pass)
            }
        )
    }

    if (showLanguageDialog) {
        AlertDialog(
            onDismissRequest = { showLanguageDialog = false },
            title = { Text(stringResource(R.string.choose_app_language)) },
            text = {
                Column {
                    appLanguageOptions.forEach { option ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { selectLanguage(option) },
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            RadioButton(
                                selected = selectedLanguage.tag == option.tag,
                                onClick = { selectLanguage(option) }
                            )
                            Text(stringResource(option.labelRes))
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showLanguageDialog = false }) {
                    Text(stringResource(R.string.cancel))
                }
            }
        )
    }
}

/** Prompts for a passphrase and, for new backups, requires a matching confirmation. */
@Composable
private fun PassphraseDialog(
    title: String,
    message: String,
    confirm: Boolean,
    actionLabel: String,
    onDismiss: () -> Unit,
    onDone: (String) -> Unit
) {
    var pass by remember { mutableStateOf("") }
    var again by remember { mutableStateOf("") }
    val mismatch = confirm && again.isNotEmpty() && pass != again
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(message, style = MaterialTheme.typography.bodySmall)
                OutlinedTextField(
                    value = pass,
                    onValueChange = { pass = it },
                    label = { Text(stringResource(R.string.passphrase)) },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                    modifier = Modifier.fillMaxWidth()
                )
                if (confirm) {
                    OutlinedTextField(
                        value = again,
                        onValueChange = { again = it },
                        label = { Text(stringResource(R.string.repeat_passphrase)) },
                        singleLine = true,
                        isError = mismatch,
                        visualTransformation = PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = { onDone(pass) },
                enabled = pass.isNotEmpty() && (!confirm || pass == again)
            ) { Text(actionLabel) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) } }
    )
}

/** Displays a setting label and optional action button in one aligned row. */
@Composable
private fun SettingRow(
    title: String,
    subtitle: String,
    actionLabel: String?,
    onAction: () -> Unit
) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            Text(subtitle, style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (actionLabel != null) {
            Button(onClick = onAction) { Text(actionLabel) }
        }
    }
}

/** Returns whether this API level requires notification permission and it is already granted. */
private fun hasNotificationPermission(context: android.content.Context): Boolean =
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED
    } else true

/** Checks whether Android currently exempts the app from battery-optimization restrictions. */
private fun isIgnoringBattery(context: Context): Boolean {
    val pm = context.getSystemService(Context.POWER_SERVICE) as PowerManager
    return pm.isIgnoringBatteryOptimizations(context.packageName)
}

/** Creates the system-settings intent used to request the battery-optimization exemption. */
private fun ignoreBatteryIntent(context: Context): Intent =
    Intent(
        Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
        Uri.parse("package:${context.packageName}")
    )
