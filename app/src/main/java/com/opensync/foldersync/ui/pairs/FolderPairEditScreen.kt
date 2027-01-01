package com.opensync.foldersync.ui.pairs

import android.app.TimePickerDialog
import android.os.Environment
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import com.opensync.foldersync.ui.common.verticalScrollbar
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import com.opensync.foldersync.Graph
import com.opensync.foldersync.R
import com.opensync.foldersync.data.Account
import com.opensync.foldersync.data.ConflictRule
import com.opensync.foldersync.data.FolderPair
import com.opensync.foldersync.data.ScheduleMode
import com.opensync.foldersync.data.SyncMode
import com.opensync.foldersync.data.SyncDirection
import com.opensync.foldersync.files.ExplorerLocation
import com.opensync.foldersync.files.ExplorerRepository
import com.opensync.foldersync.provider.RemoteFile
import com.opensync.foldersync.ui.accountTypeLabel
import com.opensync.foldersync.ui.conflictRuleLabel
import com.opensync.foldersync.ui.scheduleModeLabel
import com.opensync.foldersync.ui.syncDirectionLabel
import com.opensync.foldersync.ui.syncModeLabel
import com.opensync.foldersync.ui.components.DropdownField
import com.opensync.foldersync.ui.common.DialogCloseButton
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.io.File

class FolderPairEditViewModel : ViewModel() {
    private val db = Graph.database

    val accounts = db.accountDao().observeAll()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    private val _pair = MutableStateFlow(FolderPair(name = "", localFolder = "", remoteFolder = ""))
    val pair = _pair.asStateFlow()
    private var loaded = false

    /** Loads data into the current state. */
    fun load(id: Long) {
        if (loaded) return
        loaded = true
        if (id > 0) viewModelScope.launch { db.folderPairDao().getById(id)?.let { _pair.value = it } }
    }

    /** Updates the value and publishes the resulting state. */
    fun update(transform: (FolderPair) -> FolderPair) { _pair.value = transform(_pair.value) }

    /** Persists the value for later use. */
    fun save(onDone: () -> Unit) = viewModelScope.launch {
        val p = _pair.value.withDistinctLocalFolders()
        val id = if (p.id == 0L) db.folderPairDao().insert(p) else {
            db.folderPairDao().update(p); p.id
        }
        Graph.syncManager.schedulePair(p.copy(id = id))
        onDone()
    }

    /** Deletes the item from the selected storage. */
    fun delete(onDone: () -> Unit) = viewModelScope.launch {
        val p = _pair.value
        if (p.id != 0L) {
            db.folderPairDao().delete(p)
            db.syncStateDao().deleteForPair(p.id)
            db.destinationSnapshotDao().deleteForPair(p.id)
            Graph.syncManager.schedulePair(p.copy(enabled = false))
        }
        onDone()
    }
}

/** Renders the folder pair edit screen UI from its current state and forwards user actions to the relevant callbacks. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun FolderPairEditScreen(
    pairId: Long,
    onBack: () -> Unit,
    vm: FolderPairEditViewModel = viewModel()
) {
    LaunchedEffect(pairId) { vm.load(pairId) }
    val context = LocalContext.current
    val pair by vm.pair.collectAsState()
    val accounts by vm.accounts.collectAsState()
    val selectedAccount = accounts.firstOrNull { it.id == pair.remoteAccountId }
    val displayedExcludeFilter = if (pair.ignoreDotFiles) {
        updateDotPrefixBlacklistPatterns(pair.excludeFilter, enabled = true)
    } else {
        pair.excludeFilter
    }
    val ignoreDotFilesEnabled = pair.ignoreDotFiles || hasDotPrefixBlacklistPatterns(pair.excludeFilter)

    var showLocalPicker by remember { mutableStateOf(false) }
    var localFolderPickerTarget by remember { mutableStateOf(0) }
    var showAddLocalFolderDialog by remember { mutableStateOf(false) }
    var pendingLocalFolder by rememberSaveable { mutableStateOf("") }
    var showRemotePicker by remember { mutableStateOf(false) }
    var showAccountPicker by remember { mutableStateOf(false) }

    fun updateLocalFolders(paths: List<String>) {
        vm.update {
            it.copy(
                localFolder = paths.firstOrNull().orEmpty(),
                additionalLocalFolders = paths.drop(1)
            )
        }
    }

    fun addLocalFolder(path: String) {
        val cleaned = path.trim()
        if (cleaned.isNotBlank() && cleaned !in pair.configuredLocalFolders) {
            updateLocalFolders(pair.localFolders + cleaned)
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(if (pair.id == 0L) R.string.new_folder_pair else R.string.edit_folder_pair)) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.back))
                    }
                },
                actions = {
                    TextButton(
                        onClick = { vm.save(onBack) },
                        enabled = pair.name.isNotBlank() && pair.configuredLocalFolders.isNotEmpty()
                    ) { Text(stringResource(R.string.save)) }
                }
            )
        }
    ) { inner ->
        val scrollState = rememberScrollState()
        Column(
            Modifier
                .padding(inner)
                .imePadding()
                .verticalScrollbar(scrollState)
                .padding(16.dp)
                .verticalScroll(scrollState),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            SettingsGroup(stringResource(R.string.pair_group_general)) {
                OutlinedTextField(
                    value = pair.name,
                    onValueChange = { v -> vm.update { it.copy(name = v) } },
                    label = { Text(stringResource(R.string.name)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
            }

            SettingsGroup(
                stringResource(
                    if (pair.syncMode == SyncMode.RESTORE) R.string.pair_destination_section
                    else R.string.pair_source_section
                )
            ) {
                pair.localFolders.forEachIndexed { index, folder ->
                    var folderValue by remember(index) {
                        mutableStateOf(TextFieldValue(folder, TextRange(folder.length)))
                    }
                    LaunchedEffect(folder) {
                        if (folderValue.text != folder) {
                            folderValue = TextFieldValue(folder, TextRange(folder.length))
                        }
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        OutlinedTextField(
                            value = folderValue,
                            onValueChange = { value ->
                                folderValue = value
                                updateLocalFolders(pair.localFolders.mapIndexed { itemIndex, item ->
                                    if (itemIndex == index) value.text else item
                                })
                            },
                            label = { Text(stringResource(R.string.local_folder)) },
                            singleLine = true,
                            trailingIcon = {
                                IconButton(onClick = {
                                    localFolderPickerTarget = index
                                    showLocalPicker = true
                                }) {
                                    Icon(Icons.Filled.Folder, contentDescription = stringResource(R.string.browse))
                                }
                            },
                            modifier = Modifier.weight(1f)
                        )
                        IconButton(onClick = {
                            updateLocalFolders(pair.localFolders.filterIndexed { itemIndex, _ -> itemIndex != index })
                        }) {
                            Icon(
                                Icons.Filled.Close,
                                contentDescription = stringResource(
                                    if (pair.syncMode == SyncMode.RESTORE) R.string.remove_destination_folder
                                    else R.string.remove_source_folder
                                )
                            )
                        }
                    }
                }
                OutlinedButton(
                    onClick = {
                        pendingLocalFolder = ""
                        showAddLocalFolderDialog = true
                    },
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Icon(Icons.Filled.Add, contentDescription = null)
                    Text(stringResource(if (pair.syncMode == SyncMode.RESTORE) R.string.add_destination_folder else R.string.add_source_folder))
                }
            }

            SettingsGroup(
                stringResource(
                    if (pair.syncMode == SyncMode.RESTORE) R.string.pair_source_section
                    else R.string.pair_destination_section
                )
            ) {
                val remoteOptions: List<Account?> = listOf<Account?>(null) + accounts
                val selectedRemote = remoteOptions.firstOrNull { it?.id == pair.remoteAccountId }
                DropdownField(
                    label = stringResource(if (pair.syncMode == SyncMode.RESTORE) R.string.source_location else R.string.destination_location),
                    options = remoteOptions,
                    selected = selectedRemote,
                    optionLabel = { acc -> acc?.let { "${it.name} (${accountTypeLabel(it.type)})" } ?: stringResource(R.string.local_device_folder) },
                    onSelected = { acc -> vm.update { it.copy(remoteAccountId = acc?.id) } }
                )
                val remoteTrailing: (@Composable () -> Unit)? =
                    if (pair.remoteAccountId == null) {
                        {
                            IconButton(onClick = { showRemotePicker = true }) {
                                Icon(Icons.Filled.Folder, contentDescription = stringResource(R.string.browse))
                            }
                        }
                    } else if (selectedRemote != null) {
                        {
                            IconButton(onClick = { showAccountPicker = true }) {
                                Icon(Icons.Filled.Folder, contentDescription = stringResource(R.string.browse))
                            }
                        }
                    } else null
                OutlinedTextField(
                    value = pair.remoteFolder,
                    onValueChange = { v -> vm.update { it.copy(remoteFolder = v) } },
                    label = {
                        Text(
                            stringResource(
                                when {
                                    pair.remoteAccountId == null -> R.string.second_local_folder
                                    pair.syncMode == SyncMode.RESTORE -> R.string.source_subfolder
                                    else -> R.string.destination_subfolder
                                }
                            )
                        )
                    },
                    singleLine = true,
                    trailingIcon = remoteTrailing,
                    modifier = Modifier.fillMaxWidth()
                )
            }

            SettingsGroup(stringResource(R.string.pair_group_sync_behavior)) {
                val modeOptions = if (pair.syncMode == SyncMode.LEGACY) {
                    listOf(SyncMode.LEGACY, SyncMode.BACKUP, SyncMode.RESTORE, SyncMode.TWO_WAY)
                } else {
                    listOf(SyncMode.BACKUP, SyncMode.RESTORE, SyncMode.TWO_WAY)
                }
                DropdownField(
                    label = stringResource(R.string.operating_mode),
                    options = modeOptions,
                    selected = pair.syncMode,
                    optionLabel = { mode ->
                        if (mode == SyncMode.LEGACY) stringResource(R.string.legacy_mode_label, syncDirectionLabel(pair.direction))
                        else syncModeLabel(mode)
                    },
                    onSelected = { mode ->
                        vm.update { current ->
                            when (mode) {
                                SyncMode.BACKUP -> current.copy(syncMode = mode, direction = SyncDirection.TO_REMOTE)
                                SyncMode.RESTORE -> current.copy(syncMode = mode, direction = SyncDirection.FROM_REMOTE)
                                SyncMode.TWO_WAY -> current.copy(syncMode = mode, direction = SyncDirection.TWO_WAY)
                                SyncMode.LEGACY -> current.copy(syncMode = mode)
                            }
                        }
                    }
                )
                Text(
                    when (pair.syncMode) {
                        SyncMode.BACKUP -> stringResource(R.string.backup_mode_description)
                        SyncMode.RESTORE -> stringResource(R.string.restore_mode_description)
                        SyncMode.TWO_WAY -> stringResource(R.string.two_way_mode_description)
                        SyncMode.LEGACY -> stringResource(R.string.legacy_mode_description)
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                DropdownField(
                    label = stringResource(R.string.conflict_resolution),
                    options = ConflictRule.entries,
                    selected = pair.conflictRule,
                    optionLabel = { conflictRuleLabel(it) },
                    onSelected = { c -> vm.update { it.copy(conflictRule = c) } }
                )
                if (pair.syncMode == SyncMode.BACKUP || pair.syncMode == SyncMode.RESTORE ||
                    pair.syncMode == SyncMode.LEGACY && pair.direction != SyncDirection.TWO_WAY
                ) {
                    SwitchRow(stringResource(R.string.version_existing_files), pair.versionExistingFiles) { enabled ->
                        vm.update { it.copy(versionExistingFiles = enabled) }
                    }
                    Text(
                        stringResource(R.string.version_existing_files_description),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }

                SwitchRow(stringResource(R.string.include_subfolders), pair.includeSubfolders) { b ->
                    vm.update { it.copy(includeSubfolders = b) }
                }
                if (pair.syncMode != SyncMode.BACKUP && pair.syncMode != SyncMode.RESTORE) {
                    SwitchRow(
                        stringResource(if (pair.syncMode == SyncMode.TWO_WAY) R.string.propagate_deletions_both else R.string.propagate_deletions_orphans),
                        pair.deleteOrphans
                    ) { b -> vm.update { it.copy(deleteOrphans = b) } }
                }
                if (pair.remoteAccountId != null) {
                    SwitchRow(stringResource(R.string.lan_wifi), pair.requireWifi) { b ->
                        vm.update { it.copy(requireWifi = b) }
                    }
                }
                SwitchRow(stringResource(R.string.only_charging), pair.requireCharging) { b ->
                    vm.update { it.copy(requireCharging = b) }
                }
                SwitchRow(stringResource(R.string.only_device_idle), pair.requireDeviceIdle) { b ->
                    vm.update { it.copy(requireDeviceIdle = b) }
                }
                SwitchRow(stringResource(R.string.enabled), pair.enabled) { b ->
                    vm.update { it.copy(enabled = b) }
                }
            }

            SettingsGroup(stringResource(R.string.pair_group_filters)) {
                SwitchRow(stringResource(R.string.ignore_dot_files), ignoreDotFilesEnabled) { enabled ->
                    vm.update {
                        it.copy(
                            excludeFilter = updateDotPrefixBlacklistPatterns(it.excludeFilter, enabled),
                            ignoreDotFiles = false
                        )
                    }
                }
                OutlinedTextField(
                    value = pair.includeFilter,
                    onValueChange = { v -> vm.update { it.copy(includeFilter = v) } },
                    label = { Text(stringResource(R.string.include_patterns)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = displayedExcludeFilter,
                    onValueChange = { v -> vm.update { it.copy(excludeFilter = v, ignoreDotFiles = false) } },
                    label = { Text(stringResource(R.string.exclude_patterns)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                Text(
                    stringResource(R.string.filter_directory_pattern_help),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            SettingsGroup(stringResource(R.string.pair_group_schedule)) {
                DropdownField(
                    label = stringResource(R.string.schedule),
                    options = ScheduleMode.entries,
                    selected = pair.scheduleMode,
                    optionLabel = { scheduleModeLabel(it) },
                    onSelected = { m -> vm.update { it.copy(scheduleMode = m) } }
                )

                when (pair.scheduleMode) {
                    ScheduleMode.MANUAL -> {
                        Text(
                            stringResource(R.string.runs_only_sync_tap),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    ScheduleMode.INTERVAL -> {
                        OutlinedTextField(
                            value = if (pair.scheduleMinutes == 0) "" else pair.scheduleMinutes.toString(),
                            onValueChange = { v ->
                                vm.update { it.copy(scheduleMinutes = v.filter(Char::isDigit).toIntOrNull() ?: 0) }
                            },
                            label = { Text(stringResource(R.string.every_n_minutes)) },
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                    ScheduleMode.DAILY -> {
                        OutlinedButton(
                            onClick = {
                                TimePickerDialog(
                                    context,
                                    { _, h, m -> vm.update { it.copy(dailyHour = h, dailyMinute = m) } },
                                    pair.dailyHour, pair.dailyMinute, true
                                ).show()
                            },
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(stringResource(R.string.time_display, "%02d:%02d".format(pair.dailyHour, pair.dailyMinute)))
                        }
                        Text(
                            stringResource(R.string.on_these_days),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        DayOfWeekRow(pair.daysOfWeek) { mask -> vm.update { it.copy(daysOfWeek = mask) } }
                    }
                }
            }

            if (pair.id != 0L) {
                SettingsGroup(stringResource(R.string.pair_group_management)) {
                    OutlinedButton(
                        onClick = { vm.delete(onBack) },
                        modifier = Modifier.fillMaxWidth(),
                        colors = ButtonDefaults.outlinedButtonColors(
                            contentColor = MaterialTheme.colorScheme.error
                        )
                    ) { Text(stringResource(R.string.delete_folder_pair)) }
                }
            }
        }
    }

    if (showLocalPicker) {
        FolderPickerDialog(
            initial = pair.localFolders.getOrNull(localFolderPickerTarget).orEmpty(),
            onDismiss = {
                showLocalPicker = false
                if (localFolderPickerTarget < 0) showAddLocalFolderDialog = true
            },
            onSelect = { path ->
                if (localFolderPickerTarget < 0) addLocalFolder(path)
                else updateLocalFolders(pair.localFolders.mapIndexed { index, folder ->
                    if (index == localFolderPickerTarget) path else folder
                })
                showLocalPicker = false
            }
        )
    }
    if (showAddLocalFolderDialog) {
        val storageRoot = Environment.getExternalStorageDirectory()?.absolutePath ?: "/storage/emulated/0"
        fun suggestedPath(vararg candidates: String): String =
            candidates.firstOrNull { File(storageRoot, it).isDirectory } ?: candidates.first()
        val suggestions = listOf(
            R.string.source_folder_camera to Environment.DIRECTORY_DCIM,
            R.string.source_folder_threema to suggestedPath("Android/media/ch.threema.app/Threema", "Threema"),
            R.string.source_folder_instagram to suggestedPath("Pictures/Instagram", "Instagram"),
            R.string.source_folder_pictures to Environment.DIRECTORY_PICTURES,
            R.string.source_folder_downloads to Environment.DIRECTORY_DOWNLOADS,
            R.string.source_folder_documents to Environment.DIRECTORY_DOCUMENTS,
            R.string.source_folder_whatsapp to suggestedPath(
                "Android/media/com.whatsapp/WhatsApp/Media",
                "Android/media/com.whatsapp.w4b/WhatsApp Business/Media",
                "WhatsApp/Media"
            ),
            R.string.source_folder_signal to suggestedPath("Android/media/org.thoughtcrime.securesms/Signal", "Signal"),
            R.string.source_folder_telegram to suggestedPath("Android/media/org.telegram.messenger/Telegram", "Telegram")
        )
        AlertDialog(
            onDismissRequest = { showAddLocalFolderDialog = false },
            title = {
                Text(
                    stringResource(
                        if (pair.syncMode == SyncMode.RESTORE) R.string.add_destination_folder
                        else R.string.add_source_folder
                    )
                )
            },
            text = {
                Column(
                    Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    suggestions.forEach { (label, relativePath) ->
                        TextButton(
                            onClick = {
                                addLocalFolder(File(storageRoot, relativePath).absolutePath)
                                showAddLocalFolderDialog = false
                            },
                            modifier = Modifier.fillMaxWidth()
                        ) { Text(stringResource(label), modifier = Modifier.fillMaxWidth()) }
                    }
                    OutlinedTextField(
                        value = pendingLocalFolder,
                        onValueChange = { pendingLocalFolder = it },
                        label = { Text(stringResource(R.string.source_folder_path)) },
                        singleLine = true,
                        trailingIcon = {
                            IconButton(onClick = {
                                localFolderPickerTarget = -1
                                showAddLocalFolderDialog = false
                                showLocalPicker = true
                            }) {
                                Icon(Icons.Filled.Folder, contentDescription = stringResource(R.string.browse))
                            }
                        },
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        addLocalFolder(pendingLocalFolder)
                        showAddLocalFolderDialog = false
                    },
                    enabled = pendingLocalFolder.isNotBlank()
                ) { Text(stringResource(R.string.add_source_folder_confirm)) }
            },
            dismissButton = {
                TextButton(onClick = { showAddLocalFolderDialog = false }) {
                    Text(stringResource(R.string.cancel))
                }
            }
        )
    }
    if (showRemotePicker) {
        FolderPickerDialog(
            initial = pair.remoteFolder,
            onDismiss = { showRemotePicker = false },
            onSelect = { path -> vm.update { it.copy(remoteFolder = path) }; showRemotePicker = false }
        )
    }
    if (showAccountPicker && selectedAccount != null) {
        RemoteFolderPickerDialog(
            account = selectedAccount,
            initialPath = pair.remoteFolder,
            onDismiss = { showAccountPicker = false },
            onSelect = { path -> vm.update { it.copy(remoteFolder = path) }; showAccountPicker = false }
        )
    }
}

/** Renders the day of week row UI from its current state and forwards user actions to the relevant callbacks. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun DayOfWeekRow(mask: Int, onChange: (Int) -> Unit) {
    // Bit i = Calendar.DAY_OF_WEEK - 1: 0=Sun … 6=Sat.
    val labels = listOf(
        stringResource(R.string.day_sunday_short),
        stringResource(R.string.day_monday_short),
        stringResource(R.string.day_tuesday_short),
        stringResource(R.string.day_wednesday_short),
        stringResource(R.string.day_thursday_short),
        stringResource(R.string.day_friday_short),
        stringResource(R.string.day_saturday_short)
    )
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        labels.forEachIndexed { i, lbl ->
            val on = (mask shr i) and 1 == 1
            FilterChip(
                selected = on,
                onClick = { onChange(mask xor (1 shl i)) },
                label = { Text(lbl) },
                modifier = Modifier.weight(1f)
            )
        }
    }
}

/** Displays related folder-pair settings inside one outlined section. */
@Composable
private fun SettingsGroup(title: String, content: @Composable ColumnScope.() -> Unit) {
    OutlinedCard(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Text(
                title,
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            content()
        }
    }
}

/** Renders the switch row UI from its current state and forwards user actions to the relevant callbacks. */
@Composable
private fun SwitchRow(label: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(
        Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Text(label, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
        Switch(checked = checked, onCheckedChange = onChange)
    }
}

/** Renders the folder picker dialog UI from its current state and forwards user actions to the relevant callbacks. */
@Composable
private fun FolderPickerDialog(
    initial: String,
    onDismiss: () -> Unit,
    onSelect: (String) -> Unit
) {
    val root = remember {
        val f = File(initial)
        when {
            initial.isBlank() -> Environment.getExternalStorageDirectory() ?: File("/storage/emulated/0")
            f.isDirectory -> f
            f.parentFile != null -> f.parentFile!!
            else -> Environment.getExternalStorageDirectory() ?: File("/storage/emulated/0")
        }
    }
    var current by remember { mutableStateOf(root) }
    val subDirs = remember(current) {
        current.listFiles()?.filter { it.isDirectory }?.sortedBy { it.name.lowercase() } ?: emptyList()
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(current.absolutePath, maxLines = 2, overflow = TextOverflow.Ellipsis,
                style = MaterialTheme.typography.titleSmall)
        },
        text = {
            val pickerState = rememberLazyListState()
            LazyColumn(Modifier.height(320.dp).verticalScrollbar(pickerState), state = pickerState) {
                current.parentFile?.let { parent ->
                    item {
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .clickable { current = parent }
                                .padding(vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(Icons.Filled.Folder, contentDescription = null)
                            Text(stringResource(R.string.go_up), modifier = Modifier.padding(start = 8.dp))
                        }
                    }
                }
                items(subDirs, key = { it.absolutePath }) { dir ->
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .clickable { current = dir }
                            .padding(vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(Icons.Filled.Folder, contentDescription = null)
                        Text(dir.name, modifier = Modifier.padding(start = 8.dp))
                    }
                }
                if (subDirs.isEmpty()) {
                    item { Text(stringResource(R.string.no_subfolders), Modifier.padding(vertical = 12.dp)) }
                }
            }
        },
        confirmButton = {
            Button(onClick = { onSelect(current.absolutePath) }) { Text(stringResource(R.string.select_this_folder)) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) }
        }
    )
}

/** Browses folders on a remote account (SMB shows shares first) so the user can pick a path. */
@Composable
internal fun RemoteFolderPickerDialog(
    account: Account,
    initialPath: String,
    onDismiss: () -> Unit,
    onSelect: (String) -> Unit
) {
    val context = LocalContext.current
    val repo = remember { ExplorerRepository(context) }
    var relDir by remember { mutableStateOf(initialPath.trim('/')) }
    var folders by remember { mutableStateOf<List<RemoteFile>>(emptyList()) }
    var loading by remember { mutableStateOf(true) }
    var error by remember { mutableStateOf<String?>(null) }
    var located by remember { mutableStateOf(false) }

    LaunchedEffect(account.id) {
        located = false
        try {
            repo.setLocation(ExplorerLocation.Remote(account.id))
            located = true
        } catch (e: Exception) {
            error = e.message ?: context.getString(R.string.cannot_open_account)
            loading = false
        }
    }
    LaunchedEffect(relDir, located) {
        if (!located) return@LaunchedEffect
        loading = true
        error = null
        try {
            folders = repo.list(relDir).filter { it.isDirectory }.sortedBy { it.name.lowercase() }
        } catch (e: Exception) {
            error = e.message ?: context.getString(R.string.cannot_list_folder)
            folders = emptyList()
        }
        loading = false
    }
    DisposableEffect(Unit) {
        onDispose { Thread { runCatching { repo.release() } }.start() }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                "${account.name}:/$relDir",
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                style = MaterialTheme.typography.titleSmall
            )
        },
        text = {
            val pickerState = rememberLazyListState()
            LazyColumn(Modifier.height(320.dp).verticalScrollbar(pickerState), state = pickerState) {
                if (relDir.isNotEmpty()) {
                    item {
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .clickable { relDir = relDir.substringBeforeLast('/', "") }
                                .padding(vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(Icons.Filled.Folder, contentDescription = null)
                            Text(stringResource(R.string.go_up), modifier = Modifier.padding(start = 8.dp))
                        }
                    }
                }
                items(folders, key = { it.relPath }) { dir ->
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .clickable { relDir = dir.relPath }
                            .padding(vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(Icons.Filled.Folder, contentDescription = null)
                        Text(dir.name, modifier = Modifier.padding(start = 8.dp))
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
                error?.let { msg ->
                    item {
                        Text(msg, color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(12.dp))
                    }
                }
                if (!loading && error == null && folders.isEmpty()) {
                    item {
                        val empty = stringResource(if (relDir.isEmpty()) R.string.no_shares_folders else R.string.no_subfolders)
                        Text(empty, Modifier.padding(vertical = 12.dp))
                    }
                }
            }
        },
        confirmButton = {
            Button(onClick = { onSelect(relDir) }) { Text(stringResource(R.string.select_this_folder)) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) }
        }
    )
}
