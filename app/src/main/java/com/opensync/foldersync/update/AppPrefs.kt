package com.opensync.foldersync.update

import android.content.Context
import com.opensync.foldersync.backup.BackupEmailPolicy
import com.opensync.foldersync.crypto.CryptoManager
import com.opensync.foldersync.data.SyncLogRetention

/** Small SharedPreferences wrapper for app-level settings. */
class AppPrefs(context: Context) {
    private val prefs = context.getSharedPreferences("opensync_prefs", Context.MODE_PRIVATE)

    var updateOwner: String
        get() = prefs.getString(KEY_OWNER, "") ?: ""
        set(value) { prefs.edit().putString(KEY_OWNER, value).apply() }

    var updateRepo: String
        get() = prefs.getString(KEY_REPO, "") ?: ""
        set(value) { prefs.edit().putString(KEY_REPO, value).apply() }

    var backupEmailEnabled: Boolean
        get() = prefs.getBoolean(KEY_BACKUP_EMAIL_ENABLED, false)
        set(value) { prefs.edit().putBoolean(KEY_BACKUP_EMAIL_ENABLED, value).apply() }

    var backupEmailDailyLimitEnabled: Boolean
        get() = prefs.getBoolean(KEY_BACKUP_EMAIL_DAILY_LIMIT_ENABLED, true)
        set(value) { prefs.edit().putBoolean(KEY_BACKUP_EMAIL_DAILY_LIMIT_ENABLED, value).apply() }

    var conciseDiagnosticLogging: Boolean
        get() = prefs.getBoolean(KEY_CONCISE_DIAGNOSTIC_LOGGING, false)
        set(value) { prefs.edit().putBoolean(KEY_CONCISE_DIAGNOSTIC_LOGGING, value).apply() }

    var syncLogRetention: SyncLogRetention
        get() = SyncLogRetention.fromStoredValue(prefs.getString(KEY_SYNC_LOG_RETENTION, SyncLogRetention.NEVER.days.toString()))
        set(value) { prefs.edit().putString(KEY_SYNC_LOG_RETENTION, value.days.toString()).apply() }

    var backupEmailRecipient: String
        get() = prefs.getString(KEY_BACKUP_EMAIL_RECIPIENT, "") ?: ""
        set(value) { prefs.edit().putString(KEY_BACKUP_EMAIL_RECIPIENT, value).apply() }

    var backupSmtpHost: String
        get() = prefs.getString(KEY_BACKUP_SMTP_HOST, "") ?: ""
        set(value) { prefs.edit().putString(KEY_BACKUP_SMTP_HOST, value).apply() }

    var backupSmtpPort: String
        get() = prefs.getString(KEY_BACKUP_SMTP_PORT, "587") ?: "587"
        set(value) { prefs.edit().putString(KEY_BACKUP_SMTP_PORT, value).apply() }

    var backupSmtpUsername: String
        get() = prefs.getString(KEY_BACKUP_SMTP_USERNAME, "") ?: ""
        set(value) { prefs.edit().putString(KEY_BACKUP_SMTP_USERNAME, value).apply() }

    var backupSmtpSender: String
        get() = prefs.getString(KEY_BACKUP_SMTP_SENDER, "") ?: ""
        set(value) { prefs.edit().putString(KEY_BACKUP_SMTP_SENDER, value).apply() }

    var backupSmtpImplicitTls: Boolean
        get() = prefs.getBoolean(KEY_BACKUP_SMTP_IMPLICIT_TLS, false)
        set(value) { prefs.edit().putBoolean(KEY_BACKUP_SMTP_IMPLICIT_TLS, value).apply() }

    var backupSmtpPassword: String
        get() = CryptoManager.decrypt(prefs.getString(KEY_BACKUP_SMTP_PASSWORD, "") ?: "")
        set(value) {
            val editor = prefs.edit()
            if (value.isEmpty()) editor.remove(KEY_BACKUP_SMTP_PASSWORD)
            else editor.putString(KEY_BACKUP_SMTP_PASSWORD, CryptoManager.encrypt(value))
            editor.apply()
        }

    val hasBackupSmtpPassword: Boolean
        get() = prefs.getString(KEY_BACKUP_SMTP_PASSWORD, "").orEmpty().isNotBlank()

    /** Atomically reserve the local calendar day when the scheduled-success email limit is enabled. */
    fun reserveBackupEmailAttempt(
        syncSucceeded: Boolean,
        isScheduled: Boolean = true,
        dailyLimitEnabled: Boolean = true,
        nowMillis: Long = System.currentTimeMillis()
    ): Boolean =
        synchronized(EMAIL_LIMIT_LOCK) {
            val today = BackupEmailPolicy.localDayKey(nowMillis)
            val lastSuccessfulAttemptDay = prefs.getString(KEY_BACKUP_EMAIL_LAST_SUCCESS, "") ?: ""
            if (!BackupEmailPolicy.canAttempt(
                    isScheduled,
                    syncSucceeded,
                    lastSuccessfulAttemptDay,
                    today,
                    dailyLimitEnabled
                )
            ) {
                return false
            }
            if (!dailyLimitEnabled || !isScheduled || !syncSucceeded) return true
            prefs.edit().putString(KEY_BACKUP_EMAIL_LAST_SUCCESS, today).commit()
        }

    /** Folder the user keeps their notes (and Samsung Notes exports) in. */
    var notesDir: String
        get() = prefs.getString(KEY_NOTES_DIR, "") ?: ""
        set(value) { prefs.edit().putString(KEY_NOTES_DIR, value).apply() }

    /** Notes folders that live on an account, as JSON (see [com.opensync.foldersync.notes.RemoteNotes]). */
    var remoteNotesFolders: String
        get() = prefs.getString(KEY_REMOTE_NOTES, "") ?: ""
        set(value) { prefs.edit().putString(KEY_REMOTE_NOTES, value).apply() }

    /** Id of the account notes folder the Notes tab is showing; 0 = the folder on this phone. */
    var activeNotesFolder: Long
        get() = prefs.getLong(KEY_ACTIVE_NOTES, 0L)
        set(value) { prefs.edit().putLong(KEY_ACTIVE_NOTES, value).apply() }

    /** Absolute paths of pinned notes. */
    var pinnedNotes: Set<String>
        get() = prefs.getStringSet(KEY_PINNED, emptySet())?.toSet() ?: emptySet()
        set(value) { prefs.edit().putStringSet(KEY_PINNED, value).apply() }

    /** Last top-level screen the user was on, restored on next launch. */
    var lastRoute: String
        get() = prefs.getString(KEY_LAST_ROUTE, "") ?: ""
        set(value) { prefs.edit().putString(KEY_LAST_ROUTE, value).apply() }

    /** Whether the explorer should include dot-prefixed hidden files. */
    var showHiddenFiles: Boolean
        get() = prefs.getBoolean(KEY_SHOW_HIDDEN_FILES, false)
        set(value) { prefs.edit().putBoolean(KEY_SHOW_HIDDEN_FILES, value).apply() }

    /** Note path a single-note home-screen widget (keyed by its appWidgetId) is pinned to. */
    fun singleNoteWidgetPath(widgetId: Int): String =
        prefs.getString(KEY_SINGLE_NOTE_WIDGET + widgetId, "") ?: ""

    /** Updates single note widget path in the current state. */
    fun setSingleNoteWidgetPath(widgetId: Int, path: String) {
        prefs.edit().putString(KEY_SINGLE_NOTE_WIDGET + widgetId, path).apply()
    }

    /** Removes single note widget from the current state. */
    fun removeSingleNoteWidget(widgetId: Int) {
        prefs.edit().remove(KEY_SINGLE_NOTE_WIDGET + widgetId).apply()
    }

    private companion object {
        val EMAIL_LIMIT_LOCK = Any()
        const val KEY_OWNER = "update_owner"
        const val KEY_REPO = "update_repo"
        const val KEY_BACKUP_EMAIL_ENABLED = "backup_email_enabled"
        const val KEY_BACKUP_EMAIL_DAILY_LIMIT_ENABLED = "backup_email_daily_limit_enabled"
        const val KEY_CONCISE_DIAGNOSTIC_LOGGING = "concise_diagnostic_logging"
        const val KEY_SYNC_LOG_RETENTION = "sync_log_retention"
        const val KEY_BACKUP_EMAIL_RECIPIENT = "backup_email_recipient"
        const val KEY_BACKUP_SMTP_HOST = "backup_smtp_host"
        const val KEY_BACKUP_SMTP_PORT = "backup_smtp_port"
        const val KEY_BACKUP_SMTP_USERNAME = "backup_smtp_username"
        const val KEY_BACKUP_SMTP_SENDER = "backup_smtp_sender"
        const val KEY_BACKUP_SMTP_IMPLICIT_TLS = "backup_smtp_implicit_tls"
        const val KEY_BACKUP_SMTP_PASSWORD = "backup_smtp_password_enc"
        const val KEY_BACKUP_EMAIL_LAST_ATTEMPT = "backup_email_last_attempt"
        const val KEY_BACKUP_EMAIL_LAST_SUCCESS = "backup_email_last_success_attempt"
        const val KEY_BACKUP_EMAIL_LAST_FAILURE = "backup_email_last_failure_attempt"
        const val KEY_NOTES_DIR = "notes_dir"
        const val KEY_REMOTE_NOTES = "remote_notes_folders"
        const val KEY_ACTIVE_NOTES = "active_notes_folder"
        const val KEY_PINNED = "pinned_notes"
        const val KEY_LAST_ROUTE = "last_route"
        const val KEY_SHOW_HIDDEN_FILES = "show_hidden_files"
        const val KEY_SINGLE_NOTE_WIDGET = "single_note_widget_"
    }
}
