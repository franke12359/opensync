 package com.opensync.foldersync.ui.settings

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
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
import androidx.compose.foundation.border
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.clickable
import com.opensync.foldersync.ui.common.verticalScrollbar
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.TextButton
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.os.LocaleListCompat
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.work.WorkInfo
import com.opensync.foldersync.Graph
import com.opensync.foldersync.R
import com.opensync.foldersync.backup.BackupEmailConfig
import com.opensync.foldersync.backup.BackupEmailSender
import com.opensync.foldersync.backup.SettingsBackup
import com.opensync.foldersync.backup.truncateReadmeBeforeThirdHeading
import com.opensync.foldersync.data.SyncLogRetention
import com.opensync.foldersync.ui.PermissionUtil
import com.opensync.foldersync.ui.WireGuardAccessState
import com.opensync.foldersync.ui.common.DialogCloseButton
import com.opensync.foldersync.ui.common.LogViewerDialog
import com.opensync.foldersync.ui.folderPairScheduleLabel
import com.opensync.foldersync.ui.notes.MarkdownView
import com.opensync.foldersync.sync.SyncScheduleRegistrationPolicy
import com.opensync.foldersync.update.AppPrefs
import com.opensync.foldersync.update.AppUpdater
import com.opensync.foldersync.update.UpdateChecker
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class UpdateSource(val owner: String, val repo: String)

data class BackupMailSettings(
    val enabled: Boolean,
    val dailyLimitEnabled: Boolean,
    val recipient: String,
    val host: String,
    val port: String,
    val username: String,
    val password: String,
    val sender: String,
    val implicitTls: Boolean,
    val hasPassword: Boolean
)

internal data class SystemScheduleEntry(
    val pairId: Long,
    val state: WorkInfo.State,
    val nextScheduleTimeMillis: Long?
)

internal data class SystemScheduleSnapshot(
    val entries: List<SystemScheduleEntry>,
    val error: Boolean = false
)

private fun systemScheduleStateLabel(state: WorkInfo.State): Int = when (state) {
    WorkInfo.State.RUNNING -> R.string.system_schedule_state_running
    WorkInfo.State.BLOCKED -> R.string.system_schedule_state_blocked
    else -> R.string.system_schedule_state_enqueued
}

private enum class SettingsInfoDialog(val titleRes: Int, val messageRes: Int) {
    COPYRIGHT(R.string.copyright_dialog_title, R.string.copyright_dialog_text),
    PRIVACY(R.string.privacy_dialog_title, R.string.privacy_dialog_text)
}

@Composable
private fun InfoDialogTitle(title: String, onClose: () -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(title, modifier = Modifier.weight(1f))
        DialogCloseButton(onClick = onClose)
    }
}

/** One supported app locale; an empty [tag] restores the system language. */
private data class AppLanguageOption(val tag: String, val labelRes: Int)

private val appLanguageOptions = listOf(
    AppLanguageOption("", R.string.language_system),
    AppLanguageOption("en", R.string.language_english),
    AppLanguageOption("de", R.string.language_german),
    AppLanguageOption("da", R.string.language_danish)
)

private fun aboutReadmeAsset(context: Context): String = when (context.resources.configuration.locales[0]?.language) {
    "de" -> "README.md"
    "da" -> "README.da.md"
    else -> "README.en.md"
}

/** Holds settings-screen state and applies changes to persisted app preferences and workers. */
class SettingsViewModel : ViewModel() {

    private val prefs = AppPrefs(Graph.appContext)
    private val diagnosticLog = Graph.diagnosticLog

    private val _source = MutableStateFlow(UpdateSource(prefs.updateOwner, prefs.updateRepo))
    val source = _source.asStateFlow()

    private val _backupMail = MutableStateFlow(readBackupMailSettings())
    val backupMail = _backupMail.asStateFlow()

    private val _conciseDiagnosticLogging = MutableStateFlow(prefs.conciseDiagnosticLogging)
    val conciseDiagnosticLogging = _conciseDiagnosticLogging.asStateFlow()

    private val _syncLogRetention = MutableStateFlow(prefs.syncLogRetention)
    val syncLogRetention = _syncLogRetention.asStateFlow()

    val folderPairs = Graph.database.folderPairDao().observeAll()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    private val _systemScheduleSnapshot = MutableStateFlow<SystemScheduleSnapshot?>(null)
    internal val systemScheduleSnapshot = _systemScheduleSnapshot.asStateFlow()

    /** Shared with the check that runs when the app is opened. */
    val update = AppUpdater.state

    /** Enqueues a one-time run for every configured folder pair. */
    fun syncAllNow(onEnqueued: () -> Unit) = viewModelScope.launch {
        Graph.database.folderPairDao().getAll().forEach { Graph.syncManager.enqueueOneTime(it) }
        onEnqueued()
    }

    /** Replaces existing scheduled work with fresh requests from the current pair settings. */
    fun rescheduleAll() = viewModelScope.launch {
        val result = runCatching { Graph.syncManager.replaceAllSchedules() }
        if (result.isSuccess) refreshSystemSchedules().join()
        else _systemScheduleSnapshot.value = SystemScheduleSnapshot(emptyList(), error = true)
    }

    /** Reads active scheduled sync work from WorkManager for comparison with the app configuration. */
    fun refreshSystemSchedules() = viewModelScope.launch {
        _systemScheduleSnapshot.value = null
        val result = runCatching { Graph.syncManager.getScheduledWorkInfos() }
        _systemScheduleSnapshot.value = result.fold(
            onSuccess = { workInfos ->
                SystemScheduleSnapshot(workInfos.map { (pairId, info) ->
                    SystemScheduleEntry(
                        pairId = pairId,
                        state = info.state,
                        nextScheduleTimeMillis = info.nextScheduleTimeMillis.takeUnless { it == Long.MAX_VALUE }
                    )
                })
            },
            onFailure = { SystemScheduleSnapshot(emptyList(), error = true) }
        )
    }

    private val _backupStatus = MutableStateFlow<String?>(null)
    val backupStatus = _backupStatus.asStateFlow()

    private val _diagnosticLogContent = MutableStateFlow("")
    val diagnosticLogContent = _diagnosticLogContent.asStateFlow()

    private val _diagnosticLogStatus = MutableStateFlow<String?>(null)
    val diagnosticLogStatus = _diagnosticLogStatus.asStateFlow()

    private val _diagnosticLogSending = MutableStateFlow(false)
    val diagnosticLogSending = _diagnosticLogSending.asStateFlow()

    private val _backupEmailTesting = MutableStateFlow(false)
    val backupEmailTesting = _backupEmailTesting.asStateFlow()

    private val _backupEmailTestStatus = MutableStateFlow<String?>(null)
    val backupEmailTestStatus = _backupEmailTestStatus.asStateFlow()

    /** Loads the shared diagnostic history from private app storage. */
    fun loadDiagnosticLog() = viewModelScope.launch {
        _diagnosticLogContent.value = withContext(Dispatchers.IO) { diagnosticLog.read() }
        _diagnosticLogStatus.value = null
    }

    /** Clears the shared diagnostic history. */
    fun clearDiagnosticLog() = viewModelScope.launch {
        withContext(Dispatchers.IO) { diagnosticLog.clear() }
        _diagnosticLogContent.value = ""
        _diagnosticLogStatus.value = Graph.appContext.getString(R.string.diagnostic_log_cleared)
    }

    /** Reports whether the saved SMTP settings are complete enough to send a manual log email. */
    fun canSendDiagnosticLog(): Boolean = runCatching { diagnosticEmailConfig().let(BackupEmailSender::validate) }.isSuccess

    /** Updates the status after the diagnostic text has been copied to the clipboard. */
    fun markDiagnosticLogCopied() {
        _diagnosticLogStatus.value = Graph.appContext.getString(R.string.diagnostic_log_copied)
    }

    /** Sends the shared diagnostic log using the configured SMTP server and recipient. */
    fun sendDiagnosticLog() = viewModelScope.launch {
        _diagnosticLogSending.value = true
        _diagnosticLogStatus.value = null
        val result = runCatching {
            withContext(Dispatchers.IO) {
                val body = diagnosticLog.read()
                if (body.isBlank()) throw IllegalStateException(Graph.appContext.getString(R.string.diagnostic_log_empty))
                BackupEmailSender.send(
                    diagnosticEmailConfig(),
                    Graph.appContext.getString(R.string.diagnostic_log_email_subject),
                    body,
                    onProgress = { message ->
                        runCatching { diagnosticLog.append("Diagnostic email: $message") }
                    }
                )
            }
        }
        _diagnosticLogSending.value = false
        _diagnosticLogStatus.value = result.fold(
            onSuccess = { Graph.appContext.getString(R.string.diagnostic_log_email_sent) },
            onFailure = { Graph.appContext.getString(R.string.diagnostic_log_email_failed, it.message.orEmpty()) }
        )
    }

    private fun diagnosticEmailConfig() = BackupEmailConfig(
        enabled = true,
        recipient = prefs.backupEmailRecipient,
        host = prefs.backupSmtpHost,
        port = prefs.backupSmtpPort.toIntOrNull() ?: 0,
        username = prefs.backupSmtpUsername,
        password = prefs.backupSmtpPassword,
        sender = prefs.backupSmtpSender,
        implicitTls = prefs.backupSmtpImplicitTls
    )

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
            _conciseDiagnosticLogging.value = prefs.conciseDiagnosticLogging
            _syncLogRetention.value = prefs.syncLogRetention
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

    /** Enables or disables the once-per-day limit for scheduled successful reports. */
    fun setBackupEmailDailyLimitEnabled(v: Boolean) {
        prefs.backupEmailDailyLimitEnabled = v
        _backupMail.update { it.copy(dailyLimitEnabled = v) }
    }

    /** Enables or disables concise diagnostic history and email content. */
    fun setConciseDiagnosticLogging(v: Boolean) {
        prefs.conciseDiagnosticLogging = v
        _conciseDiagnosticLogging.value = v
    }

    /** Saves the selected sync-log retention and immediately removes expired completed entries. */
    fun setSyncLogRetention(days: Int) {
        val value = SyncLogRetention(days)
        prefs.syncLogRetention = value
        _syncLogRetention.value = value
        viewModelScope.launch {
            value.cutoff(System.currentTimeMillis())?.let { Graph.database.syncLogDao().deleteExpiredBefore(it) }
        }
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
        _backupMail.update { it.copy(password = v, hasPassword = v.isNotEmpty()) }
    }

    /** Removes the saved SMTP password and clears its presence indicator. */
    fun clearBackupSmtpPassword() {
        prefs.backupSmtpPassword = ""
        _backupMail.update { it.copy(hasPassword = false) }
    }

    /** Saves the current SMTP settings and sends a test email to the configured recipient. */
    fun saveAndTestBackupEmail() = viewModelScope.launch {
        _backupEmailTesting.value = true
        _backupEmailTestStatus.value = null
        logTestEmail("Test email sending started.")
        val result = runCatching {
            val settings = _backupMail.value
            prefs.backupEmailEnabled = settings.enabled
            prefs.backupEmailDailyLimitEnabled = settings.dailyLimitEnabled
            prefs.backupEmailRecipient = settings.recipient.trim()
            prefs.backupSmtpHost = settings.host.trim()
            prefs.backupSmtpPort = settings.port
            prefs.backupSmtpUsername = settings.username.trim()
            prefs.backupSmtpSender = settings.sender.trim()
            prefs.backupSmtpImplicitTls = settings.implicitTls
            withContext(Dispatchers.IO) {
                val aboutAsset = aboutReadmeAsset(Graph.appContext)
                logTestEmail("Loading About information from $aboutAsset.")
                val aboutInfo = runCatching {
                    Graph.appContext.assets.open(aboutAsset)
                        .bufferedReader(Charsets.UTF_8).use { it.readText() }
                }.onFailure {
                    logTestEmail("Could not load About information: ${emailErrorDescription(it)}")
                }.getOrDefault("")
                logTestEmail("Complete About information loaded for test email (${aboutInfo.length} characters).")
                val emailAboutInfo = truncateReadmeBeforeThirdHeading(aboutInfo)
                logTestEmail("About information for test email ends before the third heading (${emailAboutInfo.length} characters).")
                val body = buildString {
                    appendLine(Graph.appContext.getString(R.string.backup_email_test_body))
                    if (emailAboutInfo.isNotBlank()) {
                        appendLine()
                        appendLine(Graph.appContext.getString(R.string.backup_email_test_about))
                        append(emailAboutInfo)
                    }
                }
                BackupEmailSender.send(
                    backupEmailConfig(),
                    Graph.appContext.getString(R.string.backup_email_test_subject),
                    body,
                    onProgress = { message -> logTestEmail(message) }
                )
            }
        }
        _backupEmailTesting.value = false
        result.onSuccess { logTestEmail("Test email sending completed successfully.") }
            .onFailure { logTestEmail("Test email operation failed: ${emailErrorDescription(it)}") }
        _backupEmailTestStatus.value = result.fold(
            onSuccess = { Graph.appContext.getString(R.string.backup_email_test_sent) },
            onFailure = { Graph.appContext.getString(R.string.backup_email_test_failed, it.message.orEmpty()) }
        )
    }

    private fun backupEmailConfig() = BackupEmailConfig(
        enabled = prefs.backupEmailEnabled,
        recipient = prefs.backupEmailRecipient,
        host = prefs.backupSmtpHost,
        port = prefs.backupSmtpPort.toIntOrNull() ?: 0,
        username = prefs.backupSmtpUsername,
        password = prefs.backupSmtpPassword,
        sender = prefs.backupSmtpSender,
        implicitTls = prefs.backupSmtpImplicitTls
    )

    private fun logTestEmail(message: String) {
        runCatching { Graph.diagnosticLog.append("Test email: $message") }
    }

    private fun emailErrorDescription(error: Throwable): String =
        "${error.javaClass.simpleName}: ${error.message.orEmpty()}"
            .replace('\r', ' ')
            .replace('\n', ' ')
            .take(1_000)

    /** Builds the UI model from persisted SMTP and backup-report preferences. */
    private fun readBackupMailSettings() = BackupMailSettings(
        enabled = prefs.backupEmailEnabled,
        dailyLimitEnabled = prefs.backupEmailDailyLimitEnabled,
        recipient = prefs.backupEmailRecipient,
        host = prefs.backupSmtpHost,
        port = prefs.backupSmtpPort,
        username = prefs.backupSmtpUsername,
        password = prefs.backupSmtpPassword,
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
    onOpenFolderPairs: () -> Unit,
    vm: SettingsViewModel = viewModel()
) {
    val context = LocalContext.current
    val updateState by vm.update.collectAsState()
    val source by vm.source.collectAsState()
    val backupMail by vm.backupMail.collectAsState()
    val conciseDiagnosticLogging by vm.conciseDiagnosticLogging.collectAsState()
    val syncLogRetention by vm.syncLogRetention.collectAsState()
    val folderPairs by vm.folderPairs.collectAsState()
    val systemScheduleSnapshot by vm.systemScheduleSnapshot.collectAsState()
    val diagnosticLogContent by vm.diagnosticLogContent.collectAsState()
    val diagnosticLogStatus by vm.diagnosticLogStatus.collectAsState()
    val diagnosticLogSending by vm.diagnosticLogSending.collectAsState()
    val backupEmailTesting by vm.backupEmailTesting.collectAsState()
    val backupEmailTestStatus by vm.backupEmailTestStatus.collectAsState()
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

    var notifGranted by remember { mutableStateOf(PermissionUtil.hasNotificationPermission(context)) }
    val notifLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted -> notifGranted = granted }

    val installSettingsLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        if (UpdateChecker.canInstall(context)) vm.downloadAndInstall()
    }

    var batteryUnrestricted by remember { mutableStateOf(PermissionUtil.isIgnoringBatteryOptimizations(context)) }
    val batteryLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { batteryUnrestricted = PermissionUtil.isIgnoringBatteryOptimizations(context) }

    var wireGuardAccess by remember { mutableStateOf(PermissionUtil.wireGuardAccessState(context)) }
    val wireGuardPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { wireGuardAccess = PermissionUtil.wireGuardAccessState(context) }

    val backupStatus by vm.backupStatus.collectAsState()
    // Saving asks for the passphrase first, then where to put the file; loading is the other way round.
    var askExportPassphrase by remember { mutableStateOf(false) }
    var exportPassphrase by remember { mutableStateOf("") }
    var importSource by remember { mutableStateOf<Uri?>(null) }
    var infoDialog by remember { mutableStateOf<SettingsInfoDialog?>(null) }
    var showReadmeDialog by remember { mutableStateOf(false) }
    var showDiagnosticLogDialog by remember { mutableStateOf(false) }
    var showBackupEmailSettingsDialog by remember { mutableStateOf(false) }
    var showSyncLogRetentionDialog by remember { mutableStateOf(false) }
    var showBackgroundReliabilityDialog by remember { mutableStateOf(false) }
    var syncLogRetentionDraft by remember { mutableStateOf("") }
    var showSchedulesDialog by remember { mutableStateOf(false) }
    var readmeContent by remember { mutableStateOf("") }
    var readmeLoading by remember { mutableStateOf(false) }
    var readmeLoadFailed by remember { mutableStateOf(false) }
    var aboutDocumentTitleRes by remember { mutableStateOf(R.string.about) }
    val scope = rememberCoroutineScope()
    val openAboutDocument: (String, Int) -> Unit = { asset, titleRes ->
        aboutDocumentTitleRes = titleRes
        showReadmeDialog = true
        readmeLoading = true
        readmeLoadFailed = false
        scope.launch {
            val result = runCatching {
                withContext(Dispatchers.IO) {
                    Graph.documentation.get(asset) ?:
                        context.assets.open(asset).bufferedReader(Charsets.UTF_8).use { it.readText() }
                }
            }
            readmeContent = result.getOrDefault("")
            readmeLoadFailed = result.isFailure
            readmeLoading = false
        }
    }
    LaunchedEffect(showSchedulesDialog) {
        if (showSchedulesDialog) vm.refreshSystemSchedules()
    }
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
            SettingsSection {
                Text(stringResource(R.string.permissions), style = MaterialTheme.typography.titleMedium)
                SettingRow(
                    title = stringResource(R.string.all_files_access),
                    subtitle = stringResource(if (filesGranted) R.string.granted else R.string.required_browse_sync),
                    actionLabel = if (filesGranted) null else stringResource(R.string.grant),
                    onAction = { filesLauncher.launch(PermissionUtil.allFilesIntent(context)) }
                )
                SettingRow(
                    title = stringResource(R.string.notifications),
                    subtitle = stringResource(
                        when {
                            !notificationPermissionRequired() -> R.string.permission_not_required
                            notifGranted -> R.string.granted
                            else -> R.string.show_sync_notifications
                        }
                    ),
                    actionLabel = if (notifGranted || !notificationPermissionRequired()) {
                        null
                    } else stringResource(R.string.enable),
                    onAction = {
                        if (notificationPermissionRequired()) {
                            notifLauncher.launch(android.Manifest.permission.POST_NOTIFICATIONS)
                        }
                    }
                )
                SettingRow(
                    title = stringResource(R.string.background_work_permission),
                    subtitle = stringResource(R.string.background_work_permission_status),
                    actionLabel = null,
                    onAction = {}
                )
                SettingRow(
                    title = stringResource(R.string.battery_optimization),
                    subtitle = stringResource(if (batteryUnrestricted) R.string.battery_unrestricted else R.string.battery_optimized),
                    actionLabel = if (batteryUnrestricted) null else stringResource(R.string.background_reliability_details),
                    onAction = { showBackgroundReliabilityDialog = true }
                )
                SettingRow(
                    title = stringResource(R.string.wireguard_system_access),
                    subtitle = stringResource(
                        when (wireGuardAccess) {
                            WireGuardAccessState.NOT_INSTALLED -> R.string.wireguard_not_installed
                            WireGuardAccessState.CONTROL_API_UNAVAILABLE -> R.string.wireguard_control_api_unavailable
                            WireGuardAccessState.PERMISSION_REQUIRED -> R.string.wireguard_permission_required
                            WireGuardAccessState.PERMISSION_GRANTED -> R.string.wireguard_permission_granted
                        }
                    ),
                    actionLabel = if (wireGuardAccess == WireGuardAccessState.PERMISSION_REQUIRED) {
                        stringResource(R.string.grant)
                    } else null,
                    onAction = {
                        if (wireGuardAccess == WireGuardAccessState.PERMISSION_REQUIRED) {
                            wireGuardPermissionLauncher.launch(PermissionUtil.WIREGUARD_CONTROL_PERMISSION)
                        }
                    }
                )
                if (wireGuardAccess == WireGuardAccessState.PERMISSION_REQUIRED ||
                    wireGuardAccess == WireGuardAccessState.PERMISSION_GRANTED
                ) {
                    Text(
                        stringResource(R.string.wireguard_remote_control_help),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            SettingsSection {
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
            }

            SettingsSection {
                Text(stringResource(R.string.backup), style = MaterialTheme.typography.titleMedium)
                Button(onClick = { vm.syncAllNow(onOpenFolderPairs) }, modifier = Modifier.fillMaxWidth()) {
                    Text(stringResource(R.string.sync_all_pairs_now))
                }
                OutlinedButton(onClick = { showSchedulesDialog = true }, modifier = Modifier.fillMaxWidth()) {
                    Text(stringResource(R.string.folder_pair_schedules))
                }
            }

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(12.dp))
                    .padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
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
                    Text(stringResource(R.string.send_reports_after_backup), modifier = Modifier.weight(1f))
                    Switch(
                        checked = backupMail.enabled,
                        onCheckedChange = vm::setBackupEmailEnabled
                    )
                }
                OutlinedButton(
                    onClick = { showBackupEmailSettingsDialog = true },
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(stringResource(R.string.backup_email_settings))
                }
            }
            if (showBackupEmailSettingsDialog) {
                AlertDialog(
                    onDismissRequest = { showBackupEmailSettingsDialog = false },
                    title = {
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            Text(stringResource(R.string.backup_email_smtp), modifier = Modifier.weight(1f))
                            DialogCloseButton(onClick = { showBackupEmailSettingsDialog = false })
                        }
                    },
                    text = {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(max = 520.dp)
                                .verticalScroll(rememberScrollState()),
                            verticalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Column(Modifier.weight(1f)) {
                                    Text(stringResource(R.string.limit_backup_emails_daily))
                                    Text(
                                        stringResource(R.string.limit_backup_emails_daily_description),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                                Switch(
                                    checked = backupMail.dailyLimitEnabled,
                                    onCheckedChange = vm::setBackupEmailDailyLimitEnabled
                                )
                            }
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
                            var smtpPassword by remember(backupMail.password) { mutableStateOf(backupMail.password) }
                            var showSmtpPassword by remember { mutableStateOf(false) }
                            OutlinedTextField(
                                value = smtpPassword,
                                onValueChange = { value ->
                                    smtpPassword = value
                                    if (value.isNotEmpty()) vm.setBackupSmtpPassword(value)
                                },
                                label = { Text(stringResource(R.string.smtp_password_optional)) },
                                placeholder = { if (backupMail.hasPassword) Text(stringResource(R.string.saved_enter_new_password)) },
                                visualTransformation = if (showSmtpPassword) VisualTransformation.None else PasswordVisualTransformation(),
                                trailingIcon = {
                                    IconButton(onClick = { showSmtpPassword = !showSmtpPassword }) {
                                        Icon(
                                            imageVector = if (showSmtpPassword) Icons.Filled.VisibilityOff else Icons.Filled.Visibility,
                                            contentDescription = stringResource(if (showSmtpPassword) R.string.hide else R.string.show)
                                        )
                                    }
                                },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth()
                            )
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
                            OutlinedButton(
                                onClick = vm::saveAndTestBackupEmail,
                                enabled = !backupEmailTesting,
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                if (backupEmailTesting) {
                                    CircularProgressIndicator(
                                        Modifier.padding(end = 8.dp),
                                        strokeWidth = 2.dp,
                                        color = MaterialTheme.colorScheme.primary
                                    )
                                }
                                Text(stringResource(R.string.save_and_test_backup_email))
                            }
                            backupEmailTestStatus?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }
                        }
                    },
                    confirmButton = {
                        TextButton(onClick = { showBackupEmailSettingsDialog = false }) {
                            Text(stringResource(R.string.save))
                        }
                    }
                )
            }

            SettingsSection {
                Button(
                    onClick = {
                        showDiagnosticLogDialog = true
                        vm.loadDiagnosticLog()
                    },
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(stringResource(R.string.diagnostic_log_button))
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(stringResource(R.string.concise_diagnostic_logging))
                        Text(
                            stringResource(R.string.concise_diagnostic_logging_description),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Switch(
                        checked = conciseDiagnosticLogging,
                        onCheckedChange = vm::setConciseDiagnosticLogging
                    )
                }

                Text(stringResource(R.string.sync_log_retention_title), style = MaterialTheme.typography.titleMedium)
                Text(
                    stringResource(R.string.sync_log_retention_description),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                OutlinedButton(
                    onClick = {
                        syncLogRetentionDraft = syncLogRetention.days.toString()
                        showSyncLogRetentionDialog = true
                    },
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        if (syncLogRetention.days == 0) stringResource(R.string.sync_log_retention_never)
                        else stringResource(R.string.sync_log_retention_days, syncLogRetention.days)
                    )
                }
            }

            SettingsSection {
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
            }

            SettingsSection {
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
            }

            HorizontalDivider()
            OutlinedButton(
                onClick = { openAboutDocument(aboutReadmeAsset(context), R.string.about) },
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(stringResource(R.string.about))
            }
            OutlinedButton(
                onClick = { openAboutDocument("ARCHITECTURE.md", R.string.about_architecture_document) },
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(stringResource(R.string.about_architecture_document))
            }
            OutlinedButton(
                onClick = { openAboutDocument("SYNC.md", R.string.about_sync_document) },
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(stringResource(R.string.about_sync_document))
            }
            OutlinedButton(
                onClick = { openAboutDocument("security.md", R.string.about_security_document) },
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(stringResource(R.string.about_security_document))
            }
            OutlinedButton(
                onClick = { openAboutDocument("agents.md", R.string.about_agent_guidelines_document) },
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(stringResource(R.string.about_agent_guidelines_document))
            }
            OutlinedButton(
                onClick = { openAboutDocument("RELEASING.md", R.string.about_release_document) },
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(stringResource(R.string.about_release_document))
            }
            Text("OpenSync ${AppUpdater.currentVersion}", style = MaterialTheme.typography.bodyMedium)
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
            title = { InfoDialogTitle(stringResource(dialog.titleRes)) { infoDialog = null } },
            text = {
                Column(Modifier.heightIn(max = 400.dp).verticalScroll(rememberScrollState())) {
                    Text(stringResource(dialog.messageRes), style = MaterialTheme.typography.bodyMedium)
                }
            },
            confirmButton = {}
        )
    }

    if (showBackgroundReliabilityDialog) {
        AlertDialog(
            onDismissRequest = { showBackgroundReliabilityDialog = false },
            title = {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        stringResource(R.string.background_reliability),
                        modifier = Modifier.weight(1f)
                    )
                    DialogCloseButton(onClick = { showBackgroundReliabilityDialog = false })
                }
            },
            text = {
                Column(
                    Modifier.heightIn(max = 400.dp).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Text(stringResource(R.string.background_reliability_description))
                    Text(stringResource(R.string.samsung_battery_help))
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        showBackgroundReliabilityDialog = false
                        runCatching { batteryLauncher.launch(ignoreBatteryIntent(context)) }
                    }
                ) {
                    Text(stringResource(R.string.allow_unrestricted_background_use))
                }
            }
        )
    }

    if (showReadmeDialog) {
        AlertDialog(
            onDismissRequest = { showReadmeDialog = false },
            title = { InfoDialogTitle(stringResource(aboutDocumentTitleRes)) { showReadmeDialog = false } },
            text = {
                Box(
                    Modifier.fillMaxWidth().heightIn(max = 480.dp),
                    contentAlignment = Alignment.Center
                ) {
                    when {
                        readmeLoading -> CircularProgressIndicator()
                        readmeLoadFailed -> Text(stringResource(R.string.about_document_load_error))
                        else -> MarkdownView(
                            text = readmeContent,
                            baseDir = null,
                            modifier = Modifier.fillMaxWidth().heightIn(max = 480.dp)
                        )
                    }
                }
            },
            confirmButton = {}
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

    if (showSchedulesDialog) {
        AlertDialog(
            onDismissRequest = { showSchedulesDialog = false },
            title = {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        stringResource(R.string.folder_pair_schedules),
                        modifier = Modifier.weight(1f)
                    )
                    DialogCloseButton(onClick = { showSchedulesDialog = false })
                }
            },
            text = {
                val scheduleSnapshot = systemScheduleSnapshot
                Column(
                    Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    if (folderPairs.isEmpty()) {
                        Text(stringResource(R.string.no_folder_pair_schedules))
                    } else {
                        folderPairs.forEach { pair ->
                            val expected = SyncScheduleRegistrationPolicy.isExpected(pair)
                            val systemWork = scheduleSnapshot?.entries
                                ?.firstOrNull { it.pairId == pair.id }
                            val hasSystemWork = systemWork != null
                            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text(pair.name, style = MaterialTheme.typography.titleSmall)
                                Text(
                                    stringResource(
                                        R.string.folder_pair_schedule_status,
                                        stringResource(if (pair.enabled) R.string.on else R.string.off),
                                        folderPairScheduleLabel(pair)
                                    ),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                val registrationStatus = when {
                                    scheduleSnapshot == null -> R.string.system_schedule_checking
                                    scheduleSnapshot.error -> R.string.system_schedule_check_failed
                                    expected && hasSystemWork -> R.string.system_schedule_registered
                                    expected -> R.string.system_schedule_missing
                                    hasSystemWork -> R.string.system_schedule_unexpected
                                    else -> R.string.system_schedule_not_expected
                                }
                                Text(
                                    stringResource(registrationStatus),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                if (expected && systemWork != null) {
                                    val nextRun = systemWork.nextScheduleTimeMillis?.let { timestamp ->
                                        stringResource(
                                            R.string.system_scheduled_sync_next_run,
                                            formatSystemScheduleTime(timestamp)
                                        )
                                    } ?: stringResource(R.string.system_scheduled_sync_next_run_unknown)
                                    Text(
                                        nextRun,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }
                        }
                    }
                    HorizontalDivider()
                    Text(stringResource(R.string.system_scheduled_syncs), style = MaterialTheme.typography.titleSmall)
                    Text(
                        stringResource(R.string.system_scheduled_syncs_timing_note),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    when {
                        scheduleSnapshot == null -> Text(stringResource(R.string.system_scheduled_syncs_loading))
                        scheduleSnapshot.error -> Text(stringResource(R.string.system_scheduled_syncs_error))
                        scheduleSnapshot.entries.isEmpty() -> Text(stringResource(R.string.system_scheduled_syncs_empty))
                        else -> scheduleSnapshot.entries.forEach { entry ->
                            val pairName = folderPairs.firstOrNull { it.id == entry.pairId }?.name
                                ?: stringResource(R.string.system_scheduled_sync_unknown_pair, entry.pairId)
                            Text(
                                stringResource(
                                    R.string.system_scheduled_sync_entry,
                                    pairName,
                                    stringResource(systemScheduleStateLabel(entry.state))
                                ),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            val nextRun = entry.nextScheduleTimeMillis?.let { timestamp ->
                                stringResource(
                                    R.string.system_scheduled_sync_next_run,
                                    formatSystemScheduleTime(timestamp)
                                )
                            } ?: stringResource(R.string.system_scheduled_sync_next_run_unknown)
                            Text(
                                nextRun,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                    val expectedPairs = folderPairs.filter(SyncScheduleRegistrationPolicy::isExpected)
                    if (expectedPairs.isNotEmpty() && scheduleSnapshot != null && !scheduleSnapshot.error) {
                        val registeredPairIds = scheduleSnapshot.entries.mapTo(mutableSetOf()) { it.pairId }
                        Text(
                            stringResource(
                                if (SyncScheduleRegistrationPolicy.allExpectedRegistered(folderPairs, registeredPairIds)) {
                                    R.string.system_schedules_all_registered
                                } else {
                                    R.string.system_schedules_missing
                                }
                            ),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            },
            confirmButton = {
                OutlinedButton(
                    onClick = {
                        vm.rescheduleAll()
                        showSchedulesDialog = false
                    }
                ) {
                    Text(stringResource(R.string.activate_schedules))
                }
            }
        )
    }

    if (showDiagnosticLogDialog) {
        LogViewerDialog(
            title = stringResource(R.string.diagnostic_log_title),
            text = diagnosticLogContent,
            emptyText = stringResource(R.string.diagnostic_log_empty),
            copyLabel = stringResource(R.string.diagnostic_log_copy),
            emailLabel = stringResource(R.string.diagnostic_log_email),
            emailEnabled = vm.canSendDiagnosticLog(),
            sending = diagnosticLogSending,
            status = diagnosticLogStatus,
            clearLabel = stringResource(R.string.diagnostic_log_clear),
            onDismiss = { showDiagnosticLogDialog = false },
            onCopy = {
                val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                clipboard.setPrimaryClip(android.content.ClipData.newPlainText("OpenSync diagnostic log", diagnosticLogContent))
                vm.markDiagnosticLogCopied()
            },
            onEmail = { vm.sendDiagnosticLog() },
            onClear = { vm.clearDiagnosticLog() }
        )
    }

    if (showSyncLogRetentionDialog) {
        val retentionDays = syncLogRetentionDraft.toIntOrNull()?.takeIf { it >= 0 }
        AlertDialog(
            onDismissRequest = { showSyncLogRetentionDialog = false },
            title = { Text(stringResource(R.string.sync_log_retention_title)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = syncLogRetentionDraft,
                        onValueChange = { value ->
                            if (value.all { it in '0'..'9' }) syncLogRetentionDraft = value
                        },
                        label = { Text(stringResource(R.string.sync_log_retention_days_label)) },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        modifier = Modifier.fillMaxWidth()
                    )
                    Text(
                        stringResource(R.string.sync_log_retention_description),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        retentionDays?.let(vm::setSyncLogRetention)
                        showSyncLogRetentionDialog = false
                    },
                    enabled = retentionDays != null
                ) {
                    Text(stringResource(R.string.save))
                }
            },
            dismissButton = {
                TextButton(onClick = { showSyncLogRetentionDialog = false }) {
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
    var showPass by remember { mutableStateOf(false) }
    var showAgain by remember { mutableStateOf(false) }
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
                    visualTransformation = if (showPass) VisualTransformation.None else PasswordVisualTransformation(),
                    trailingIcon = {
                        TextButton(onClick = { showPass = !showPass }) {
                            Text(stringResource(if (showPass) R.string.hide else R.string.show))
                        }
                    },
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
                        visualTransformation = if (showAgain) VisualTransformation.None else PasswordVisualTransformation(),
                        trailingIcon = {
                            TextButton(onClick = { showAgain = !showAgain }) {
                                Text(stringResource(if (showAgain) R.string.hide else R.string.show))
                            }
                        },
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

@Composable
private fun SettingsSection(content: @Composable () -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(12.dp))
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        content()
    }
}

/** Reports whether this Android version requires runtime notification permission. */
private fun notificationPermissionRequired(): Boolean =
    Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU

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

/** Creates the system-settings intent used to request the battery-optimization exemption. */
private fun ignoreBatteryIntent(context: Context): Intent =
    Intent(
        Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
        Uri.parse("package:${context.packageName}")
    )
