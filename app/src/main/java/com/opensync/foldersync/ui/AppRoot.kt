package com.opensync.foldersync.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import com.opensync.foldersync.ui.common.verticalScrollbar
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Cloud
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.PhotoLibrary
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Sync
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalDrawerSheet
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.material3.NavigationDrawerItem
import androidx.compose.material3.NavigationDrawerItemDefaults
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberDrawerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.dp
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import com.opensync.foldersync.ui.accounts.AccountEditScreen
import com.opensync.foldersync.ui.accounts.AccountsScreen
import com.opensync.foldersync.pdf.PdfRequest
import com.opensync.foldersync.notes.NoteEditRequest
import com.opensync.foldersync.notes.NoteRequest
import com.opensync.foldersync.ui.explorer.ExplorerScreen
import com.opensync.foldersync.ui.gallery.GalleryScreen
import com.opensync.foldersync.ui.notes.NoteEditorScreen
import com.opensync.foldersync.ui.notes.NoteViewerScreen
import com.opensync.foldersync.ui.notes.NotesScreen
import com.opensync.foldersync.ui.pdf.PdfAnnotateScreen
import com.opensync.foldersync.ui.pdf.PdfFormScreen
import com.opensync.foldersync.ui.pdf.PdfPageOrganizerScreen
import com.opensync.foldersync.ui.pdf.PdfSignScreen
import com.opensync.foldersync.ui.pdf.PdfViewerScreen
import com.opensync.foldersync.ui.logs.SyncLogScreen
import com.opensync.foldersync.ui.pairs.FolderPairEditScreen
import com.opensync.foldersync.ui.pairs.FolderPairsScreen
import com.opensync.foldersync.ui.settings.SettingsScreen
import com.opensync.foldersync.ui.vault.VaultScreen
import com.opensync.foldersync.update.AppUpdater
import com.opensync.foldersync.R
import kotlinx.coroutines.launch

private data class DrawerEntry(val route: String, val label: String, val icon: ImageVector)

/** Renders the app root UI from its current state and forwards user actions to the relevant callbacks. */
@Composable
fun AppRoot() {
    val navController = rememberNavController()
    val drawerState = rememberDrawerState(DrawerValue.Closed)
    val scope = rememberCoroutineScope()

    val backStackEntry by navController.currentBackStackEntryAsState()
    val currentRoute = backStackEntry?.destination?.route

    val fullscreen by FullscreenState.active.collectAsState()
    val openDrawer: () -> Unit = { scope.launch { drawerState.open() } }
    val navigateTo: (String) -> Unit = { route ->
        scope.launch { drawerState.close() }
        if (route != currentRoute) {
            navController.navigate(route) {
                launchSingleTop = true
                restoreState = route != "pairs"
                popUpTo(navController.graph.startDestinationId) {
                    inclusive = route == "pairs"
                    saveState = route != "pairs"
                }
            }
        }
    }

    ModalNavigationDrawer(
        drawerState = drawerState,
        gesturesEnabled = drawerState.isOpen || !fullscreen,
        drawerContent = {
            DrawerContent(currentRoute = currentRoute, onNavigate = navigateTo)
        }
    ) {
        NavHost(navController = navController, startDestination = "pairs") {
            composable("files") {
                ExplorerScreen(
                    openDrawer = openDrawer,
                    onOpenPdf = { path ->
                        PdfRequest.path = path
                        navController.navigate("pdf")
                    }
                )
            }
            composable("gallery") { GalleryScreen(openDrawer = openDrawer) }
            composable("vault") {
                VaultScreen(
                    openDrawer = openDrawer,
                    onOpenPdf = { p -> PdfRequest.path = p; navController.navigate("pdf") }
                )
            }
            composable("notes") {
                NotesScreen(
                    openDrawer = openDrawer,
                    onOpenPdf = { p -> PdfRequest.path = p; navController.navigate("pdf") },
                    onOpenNote = { p -> NoteRequest.path = p; navController.navigate("note_view") },
                    onNewNote = { dir ->
                        NoteEditRequest.path = null
                        NoteEditRequest.dir = dir
                        navController.navigate("note_edit")
                    },
                    onEditNote = { p ->
                        NoteEditRequest.path = p
                        NoteEditRequest.dir = null
                        navController.navigate("note_edit")
                    }
                )
            }
            composable("note_view") {
                NoteViewerScreen(
                    onBack = { navController.popBackStack() },
                    onEdit = { p ->
                        NoteEditRequest.path = p
                        NoteEditRequest.dir = null
                        navController.navigate("note_edit") { popUpTo("notes") }
                    }
                )
            }
            composable("note_edit") {
                NoteEditorScreen(
                    onBack = { navController.popBackStack() },
                    onSaved = { navController.popBackStack() }
                )
            }
            composable("pdf") {
                PdfViewerScreen(
                    onBack = { navController.popBackStack() },
                    onEditPages = { navController.navigate("pdf_pages") },
                    onAnnotate = { navController.navigate("pdf_annotate") },
                    onSign = { navController.navigate("pdf_sign") },
                    onFillForm = { navController.navigate("pdf_form") }
                )
            }
            composable("pdf_pages") {
                PdfPageOrganizerScreen(
                    onBack = { navController.popBackStack() },
                    onSaved = { newPath ->
                        PdfRequest.path = newPath
                        navController.navigate("pdf") {
                            popUpTo("files") { inclusive = false }
                        }
                    }
                )
            }
            composable("pdf_annotate") {
                PdfAnnotateScreen(
                    onBack = { navController.popBackStack() },
                    onSaved = { newPath ->
                        PdfRequest.path = newPath
                        navController.navigate("pdf") {
                            popUpTo("files") { inclusive = false }
                        }
                    }
                )
            }
            composable("pdf_sign") {
                PdfSignScreen(
                    onBack = { navController.popBackStack() },
                    onSaved = { newPath ->
                        PdfRequest.path = newPath
                        navController.navigate("pdf") {
                            popUpTo("files") { inclusive = false }
                        }
                    }
                )
            }
            composable("pdf_form") {
                PdfFormScreen(
                    onBack = { navController.popBackStack() },
                    onSaved = { newPath ->
                        PdfRequest.path = newPath
                        navController.navigate("pdf") {
                            popUpTo("files") { inclusive = false }
                        }
                    }
                )
            }
            composable("pairs") {
                FolderPairsScreen(
                    openDrawer = openDrawer,
                    onAdd = { navController.navigate("pair/0") },
                    onEdit = { id -> navController.navigate("pair/$id") },
                    onOpenSyncLog = { pairId, logId -> navController.navigate("logs/$pairId/$logId") }
                )
            }
            composable("accounts") {
                AccountsScreen(
                    openDrawer = openDrawer,
                    onAdd = { navController.navigate("account/0") },
                    onEdit = { id -> navController.navigate("account/$id") }
                )
            }
            composable("logs") { SyncLogScreen(openDrawer = openDrawer) }
            composable(
                "logs/{pairId}/{logId}",
                arguments = listOf(
                    navArgument("pairId") { type = NavType.LongType },
                    navArgument("logId") { type = NavType.LongType }
                )
            ) { entry ->
                SyncLogScreen(
                    openDrawer = openDrawer,
                    pairId = entry.arguments?.getLong("pairId"),
                    targetLogId = entry.arguments?.getLong("logId")
                )
            }
            composable("settings") {
                SettingsScreen(
                    openDrawer = openDrawer,
                    onOpenFolderPairs = { navigateTo("pairs") }
                )
            }

            composable(
                "pair/{id}",
                arguments = listOf(navArgument("id") { type = NavType.LongType })
            ) { entry ->
                FolderPairEditScreen(
                    pairId = entry.arguments?.getLong("id") ?: 0L,
                    onBack = { navController.popBackStack() }
                )
            }
            composable(
                "account/{id}",
                arguments = listOf(navArgument("id") { type = NavType.LongType })
            ) { entry ->
                AccountEditScreen(
                    accountId = entry.arguments?.getLong("id") ?: 0L,
                    onBack = { navController.popBackStack() }
                )
            }
        }
    }

    UpdatePrompt()
    StartupPermissionNotice(onOpenSettings = { navigateTo("settings") })
}

/** Renders the drawer content UI from its current state and forwards user actions to the relevant callbacks. */
@Composable
private fun DrawerContent(currentRoute: String?, onNavigate: (String) -> Unit) {
    ModalDrawerSheet {
        val scrollState = rememberScrollState()
        Column(Modifier.verticalScrollbar(scrollState).verticalScroll(scrollState)) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(24.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(stringResource(R.string.app_name), style = MaterialTheme.typography.headlineSmall)
                Spacer(Modifier.weight(1f))
                Text(
                    stringResource(R.string.app_version, AppUpdater.currentVersion),
                    style = MaterialTheme.typography.headlineSmall
                )
            }
            HorizontalDivider(Modifier.padding(vertical = 8.dp))
            SectionLabel(R.string.browse)
            DrawerRow("files", R.string.files, Icons.Filled.Folder, currentRoute, onNavigate)
            DrawerRow("gallery", R.string.gallery, Icons.Filled.PhotoLibrary, currentRoute, onNavigate)
            DrawerRow("notes", R.string.notes, Icons.Filled.Description, currentRoute, onNavigate)
            DrawerRow("vault", R.string.vault, Icons.Filled.Lock, currentRoute, onNavigate)

            HorizontalDivider(Modifier.padding(vertical = 8.dp))
            SectionLabel(R.string.backup)
            DrawerRow("pairs", R.string.folder_pairs, Icons.Filled.Sync, currentRoute, onNavigate)
            DrawerRow("logs", R.string.sync_log, Icons.Filled.History, currentRoute, onNavigate)

            HorizontalDivider(Modifier.padding(vertical = 8.dp))
            SectionLabel(R.string.manage)
            DrawerRow("accounts", R.string.accounts, Icons.Filled.Cloud, currentRoute, onNavigate)
            DrawerRow("settings", R.string.settings, Icons.Filled.Settings, currentRoute, onNavigate)
        }
    }
}

/** Alerts the user at app startup when a supported user-managed permission is missing. */
@Composable
private fun StartupPermissionNotice(onOpenSettings: () -> Unit) {
    val context = LocalContext.current
    var showNotice by rememberSaveable { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        showNotice = PermissionUtil.hasMissingUserManagedPermission(context)
    }

    if (showNotice) {
        AlertDialog(
            onDismissRequest = { showNotice = false },
            title = { Text(stringResource(R.string.startup_permissions_title)) },
            text = { Text(stringResource(R.string.startup_permissions_message)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        showNotice = false
                        onOpenSettings()
                    }
                ) { Text(stringResource(R.string.startup_permissions_open)) }
            },
            dismissButton = {
                TextButton(onClick = { showNotice = false }) {
                    Text(stringResource(R.string.startup_permissions_later))
                }
            }
        )
    }
}

/** Renders the section label UI from its current state and forwards user actions to the relevant callbacks. */
@Composable
private fun SectionLabel(textRes: Int) {
    Text(
        stringResource(textRes),
        style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(start = 28.dp, top = 8.dp, bottom = 4.dp)
    )
}

/** Renders the drawer row UI from its current state and forwards user actions to the relevant callbacks. */
@Composable
private fun DrawerRow(
    route: String,
    labelRes: Int,
    icon: ImageVector,
    currentRoute: String?,
    onNavigate: (String) -> Unit
) {
    NavigationDrawerItem(
        icon = { Icon(icon, contentDescription = null) },
        label = { Text(stringResource(labelRes)) },
        selected = currentRoute == route || (route == "logs" && currentRoute?.startsWith("logs/") == true),
        onClick = { onNavigate(route) },
        modifier = Modifier.padding(NavigationDrawerItemDefaults.ItemPadding)
    )
}
