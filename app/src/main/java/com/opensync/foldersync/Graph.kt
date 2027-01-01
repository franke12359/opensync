package com.opensync.foldersync

import android.content.Context
import com.opensync.foldersync.data.AppDatabase
import com.opensync.foldersync.diagnostics.DiagnosticLogStore
import com.opensync.foldersync.documentation.DocumentationStore
import com.opensync.foldersync.sync.SyncManager
import com.opensync.foldersync.update.AppPrefs
import java.io.File

/** Tiny manual dependency container, initialized from [FolderSyncApp]. */
object Graph {
    lateinit var database: AppDatabase
        private set
    lateinit var syncManager: SyncManager
        private set
    lateinit var appContext: Context
        private set
    lateinit var diagnosticLog: DiagnosticLogStore
        private set
    internal val documentation = DocumentationStore()

    /** Initializes the component and its required state. */
    fun init(context: Context) {
        appContext = context.applicationContext
        val diagnosticFile = File(appContext.filesDir, DiagnosticLogStore.FILE_NAME)
        val legacyFtpLog = File(appContext.filesDir, "ftp-activity.log")
        if (!diagnosticFile.exists() && legacyFtpLog.isFile) {
            runCatching { legacyFtpLog.copyTo(diagnosticFile) }
        }
        val prefs = AppPrefs(appContext)
        diagnosticLog = DiagnosticLogStore(diagnosticFile, conciseLogging = { prefs.conciseDiagnosticLogging })
        database = AppDatabase.build(appContext)
        syncManager = SyncManager(appContext, database)
    }
}
