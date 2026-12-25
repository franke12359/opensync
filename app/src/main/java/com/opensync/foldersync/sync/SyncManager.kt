package com.opensync.foldersync.sync

import android.content.Context
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.workDataOf
import com.opensync.foldersync.backup.BackupEmailConfig
import com.opensync.foldersync.backup.BackupEmailSender
import com.opensync.foldersync.data.AppDatabase
import com.opensync.foldersync.data.FolderPair
import com.opensync.foldersync.data.ScheduleMode
import com.opensync.foldersync.data.SyncMode
import com.opensync.foldersync.data.SyncDirection
import com.opensync.foldersync.data.SyncLog
import com.opensync.foldersync.data.SYNC_LOG_STATE_FAILED
import com.opensync.foldersync.data.SYNC_LOG_STATE_INTERRUPTED
import com.opensync.foldersync.data.SYNC_LOG_STATE_RUNNING
import com.opensync.foldersync.data.SYNC_LOG_STATE_SUCCEEDED
import com.opensync.foldersync.provider.ProviderFactory
import com.opensync.foldersync.update.AppPrefs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.Calendar
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/** Runs syncs on demand and manages their WorkManager schedules. */
class SyncManager(
    private val appContext: Context,
    private val db: AppDatabase
) {
    private val tempDir get() = appContext.cacheDir

    /** Runs a folder pair synchronously (call from a coroutine / worker) and records a log. */
    suspend fun syncNow(
        pairId: Long,
        progress: SyncEngine.Progress? = null,
        isCancelled: () -> Boolean = { false }
    ): SyncLog = withContext(Dispatchers.IO) {
        val pair = db.folderPairDao().getById(pairId)
            ?: throw IllegalArgumentException("Folder pair $pairId not found")
        val isBackup = pair.syncMode == SyncMode.BACKUP
        val backupSession = if (isBackup) beginBackupLog(pair) else null
        val prevState = db.syncStateDao().getForPair(pairId)
        val start = backupSession?.second ?: System.currentTimeMillis()
        val lastHeartbeat = AtomicLong(start)

        /** Persists backup activity at most once every few seconds. */
        fun touchBackupActivity() {
            val session = backupSession ?: return
            val now = System.currentTimeMillis()
            while (true) {
                val previous = lastHeartbeat.get()
                if (now - previous < 10_000L) return
                if (lastHeartbeat.compareAndSet(previous, now)) {
                    db.syncLogDao().touchBackupSync(session.first, now)
                    return
                }
            }
        }

        /** Produces log backup for the sync workflow. */
        fun logBackup(message: String) {
            backupSession?.let { (id, _) ->
                val now = System.currentTimeMillis()
                db.syncLogDao().appendDetailSync(id, formatBackupLogEntry(message), now)
                lastHeartbeat.set(now)
            }
        }

        // Publish live progress for the status UI, forwarding to the caller's notification progress.
        SyncProgressBus.update(ActiveSync(pairId, pair.name, "Starting…", 0, 0))
        val publishProgress: (String, Int, Int, Int?) -> Unit = { message, done, total, filePercent ->
            SyncProgressBus.update(ActiveSync(pairId, pair.name, message, done, total, filePercent))
        }
        val liveProgress = object : SyncEngine.Progress {
            /** Updates the current value and publishes the resulting state. */
            override fun update(message: String, done: Int, total: Int) {
                touchBackupActivity()
                publishProgress(message, done, total, null)
                progress?.update(message, done, total)
            }

            /** Updates file and publishes the resulting state. */
            override fun updateFile(message: String, done: Int, total: Int, filePercent: Int) {
                touchBackupActivity()
                publishProgress(message, done, total, filePercent)
                progress?.updateFile(message, done, total, filePercent)
            }

            /** Provides the log result required by the sync manager component. */
            override fun log(message: String) {
                logBackup(message)
            }

            /** Provides the file copied result required by the sync manager component. */
            override fun fileCopied(bytes: Long) {
                backupSession?.let { (id, _) ->
                    val now = System.currentTimeMillis()
                    db.syncLogDao().recordBackupCopySync(id, bytes, now)
                    lastHeartbeat.set(now)
                }
            }
        }

        val result = try {
            val local = ProviderFactory.forLocal(pair.localFolder)
            val remote = if (pair.remoteAccountId == null) {
                ProviderFactory.forLocal(pair.remoteFolder)
            } else {
                val account = db.accountDao().getById(pair.remoteAccountId)
                    ?: throw IllegalStateException("Remote account not found for '${pair.name}'")
                ProviderFactory.forAccount(account, pair.remoteFolder)
            }
            val engine = SyncEngine(local, remote, pair, tempDir)
            engine.run(prevState, liveProgress, isCancelled)
        } catch (e: CancellationException) {
            if (backupSession != null) {
                logBackup("Backup interrupted; the next run will resume this protocol.")
                db.syncLogDao().markBackupInterrupted(backupSession.first, System.currentTimeMillis(), "Interrupted; eligible to resume")
                db.folderPairDao().updateStatus(pairId, System.currentTimeMillis(), "Backup interrupted; eligible to resume")
            }
            throw e
        } catch (e: InterruptedException) {
            if (backupSession != null) {
                logBackup("Backup interrupted; the next run will resume this protocol.")
                db.syncLogDao().markBackupInterrupted(backupSession.first, System.currentTimeMillis(), "Interrupted; eligible to resume")
                db.folderPairDao().updateStatus(pairId, System.currentTimeMillis(), "Backup interrupted; eligible to resume")
                throw CancellationException("Backup interrupted").apply { initCause(e) }
            }
            SyncEngine.Result(
                success = false, filesCopied = 0, filesDeleted = 0, conflicts = 0, bytes = 0,
                message = "Error: ${e.message ?: e.javaClass.simpleName}", newState = prevState
            )
        } catch (e: Exception) {
            SyncEngine.Result(
                success = false, filesCopied = 0, filesDeleted = 0, conflicts = 0, bytes = 0,
                message = "Error: ${e.message ?: e.javaClass.simpleName}", newState = prevState
            )
        } finally {
            SyncProgressBus.clear(pairId)
        }
        val end = System.currentTimeMillis()

        if (result.success) {
            if (pair.syncMode == SyncMode.TWO_WAY ||
                pair.syncMode == SyncMode.LEGACY && pair.direction == SyncDirection.TWO_WAY
            ) {
                db.syncStateDao().replaceForPair(pairId, result.newState)
            } else {
                db.syncStateDao().deleteForPair(pairId)
            }
        }

        if (backupSession != null) {
            val current = db.syncLogDao().getById(backupSession.first)
            val copied = current?.filesCopied ?: result.filesCopied
            val deleted = current?.filesDeleted ?: result.filesDeleted
            val bytes = current?.bytesTransferred ?: result.bytes
            val summary = buildString {
                append(if (result.success) "Backup completed successfully" else "Backup finished with errors")
                append(": $copied file(s) copied, $deleted file(s) deleted, ")
                append("${result.conflicts} conflict(s), ${bytes} bytes transferred.")
                append(" ${result.message}")
            }
            logBackup("SUMMARY: $summary")
            db.syncLogDao().finishBackup(
                id = backupSession.first,
                state = if (result.success) SYNC_LOG_STATE_SUCCEEDED else SYNC_LOG_STATE_FAILED,
                endTime = end,
                success = result.success,
                filesCopied = copied,
                filesDeleted = deleted,
                conflicts = result.conflicts,
                bytesTransferred = bytes,
                message = summary
            )
            db.folderPairDao().updateStatus(pairId, end, summary)
            sendBackupEmail(backupSession.first, pair)
            return@withContext db.syncLogDao().getById(backupSession.first)
                ?: throw IllegalStateException("Backup log disappeared")
        }

        db.folderPairDao().updateStatus(pairId, end, result.message)

        val log = SyncLog(
            pairId = pairId, pairName = pair.name, startTime = start, endTime = end,
            success = result.success, filesCopied = result.filesCopied,
            filesDeleted = result.filesDeleted, conflicts = result.conflicts,
            bytesTransferred = result.bytes, message = result.message,
            state = if (result.success) SYNC_LOG_STATE_SUCCEEDED else SYNC_LOG_STATE_FAILED
        )
        val id = db.syncLogDao().insert(log)
        log.copy(id = id)
    }

    /** Reopens the interrupted protocol for [pair], or creates a new running backup log. */
    private suspend fun beginBackupLog(pair: FolderPair): Pair<Long, Long> {
        val dao = db.syncLogDao()
        val existing = dao.findResumableBackup(pair.id)
        val now = System.currentTimeMillis()
        if (existing != null) {
            val lastActivity = existing.lastActivityTime.takeIf { it > 0 } ?: existing.startTime
            if (BackupRecoveryPolicy.isStalled(existing.state, lastActivity, now)) {
                val staleMessage = "Backup inactive for more than five minutes; previous attempt abandoned and restarted."
                dao.appendDetailSync(existing.id, formatBackupLogEntry(staleMessage), now)
                dao.finishBackup(
                    id = existing.id,
                    state = SYNC_LOG_STATE_FAILED,
                    endTime = now,
                    success = false,
                    filesCopied = existing.filesCopied,
                    filesDeleted = existing.filesDeleted,
                    conflicts = existing.conflicts,
                    bytesTransferred = existing.bytesTransferred,
                    message = staleMessage
                )
                return createBackupLog(pair, now, "Restarted from the beginning after a stale backup was abandoned.")
            }

            dao.markBackupRunning(existing.id, now)
            val reason = if (existing.state == SYNC_LOG_STATE_INTERRUPTED) {
                "Resuming after a recorded interruption."
            } else {
                "Resuming after the previous worker stopped unexpectedly."
            }
            dao.appendDetailSync(existing.id, formatBackupLogEntry(reason), now)
            return existing.id to existing.startTime
        }

        return createBackupLog(pair, now)
    }

    /** Creates a new protocol record, optionally noting why an earlier attempt was discarded. */
    private suspend fun createBackupLog(pair: FolderPair, now: Long, reason: String? = null): Pair<Long, Long> {
        val initialLog = SyncLog(
            pairId = pair.id,
            pairName = pair.name,
            startTime = now,
            endTime = 0,
            success = false,
            filesCopied = 0,
            filesDeleted = 0,
            conflicts = 0,
            bytesTransferred = 0,
            message = "Backup running",
            state = SYNC_LOG_STATE_RUNNING,
            details = buildList {
                add(formatBackupLogEntry("Backup started for '${pair.name}'."))
                reason?.let { add(formatBackupLogEntry(it)) }
            }.joinToString("\n"),
            lastActivityTime = now
        )
        return db.syncLogDao().insert(initialLog) to now
    }

    /** Sends the completed protocol once per local day when SMTP reporting is enabled and valid. */
    private suspend fun sendBackupEmail(logId: Long, pair: FolderPair) {
        val prefs = AppPrefs(appContext)
        val dao = db.syncLogDao()
        /** Produces log email for the sync workflow. */
        fun logEmail(message: String) {
            dao.appendDetailSync(logId, formatBackupLogEntry("Email: $message"), System.currentTimeMillis())
        }

        if (!prefs.backupEmailEnabled) {
            logEmail("not sent; email reporting is disabled.")
            return
        }

        val config = BackupEmailConfig(
            enabled = prefs.backupEmailEnabled,
            recipient = prefs.backupEmailRecipient,
            host = prefs.backupSmtpHost,
            port = prefs.backupSmtpPort.toIntOrNull() ?: -1,
            username = prefs.backupSmtpUsername,
            password = prefs.backupSmtpPassword,
            sender = prefs.backupSmtpSender,
            implicitTls = prefs.backupSmtpImplicitTls
        )
        try {
            BackupEmailSender.validate(config)
        } catch (e: Exception) {
            logEmail("not sent; SMTP settings are incomplete or invalid (${safeError(e)}).")
            return
        }

        if (!prefs.reserveBackupEmailAttempt()) {
            logEmail("not sent; the daily email limit has already been used.")
            return
        }

        val log = dao.getById(logId) ?: return
        val status = if (log.success) "Successful" else "Failed"
        val body = buildString {
            appendLine("OpenSync backup report")
            appendLine("Folder pair: ${log.pairName}")
            appendLine("Status: $status")
            appendLine("Started: ${formatTimestamp(log.startTime)}")
            appendLine("Finished: ${formatTimestamp(log.endTime)}")
            appendLine("Copied: ${log.filesCopied}; deleted: ${log.filesDeleted}; conflicts: ${log.conflicts}")
            appendLine("Transferred: ${log.bytesTransferred} bytes")
            appendLine("Summary: ${log.message}")
            appendLine()
            appendLine("Detailed protocol:")
            append(log.details)
        }
        logEmail("sending report to ${config.recipient.trim()} via ${config.host.trim()}:${config.port}.")
        try {
            BackupEmailSender.send(config, "OpenSync backup report: ${pair.name} — $status", body)
            logEmail("report sent successfully.")
        } catch (e: Exception) {
            logEmail("send failed (${safeError(e)}); no further attempt will be made today.")
        }
    }

    /** Prefixes a detail with a timestamp and escapes line breaks to keep entries individually readable. */
    private fun formatBackupLogEntry(message: String): String {
        val timestamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.ROOT).format(Date())
        val safeMessage = message.replace("\r", "\\r").replace("\n", "\\n")
        return "[$timestamp] $safeMessage"
    }

    /** Formats timestamp for display or transport. */
    private fun formatTimestamp(timeMillis: Long): String =
        SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.ROOT).format(Date(timeMillis))

    /** Provides the safe error result required by the sync manager component. */
    private fun safeError(error: Exception): String =
        (error.message ?: error.javaClass.simpleName).replace("\r", " ").replace("\n", " ")

    /** Enqueue an immediate one-off sync via WorkManager (survives app close, shows a notification). */
    fun enqueueOneTime(pairId: Long) {
        val request = OneTimeWorkRequestBuilder<SyncWorker>()
            .setInputData(workDataOf(SyncWorker.KEY_PAIR_ID to pairId))
            .build()
        WorkManager.getInstance(appContext)
            .enqueueUniqueWork(oneTimeName(pairId), ExistingWorkPolicy.REPLACE, request)
    }

    /** Register or cancel the schedule for a single pair, per its [FolderPair.scheduleMode]. */
    fun schedulePair(pair: FolderPair) {
        val wm = WorkManager.getInstance(appContext)
        val name = periodicName(pair.id)
        if (!pair.enabled) {
            wm.cancelUniqueWork(name)
            return
        }
        when (pair.scheduleMode) {
            ScheduleMode.MANUAL -> wm.cancelUniqueWork(name)

            ScheduleMode.INTERVAL -> {
                if (pair.scheduleMinutes <= 0) {
                    wm.cancelUniqueWork(name)
                    return
                }
                val minutes = pair.scheduleMinutes.coerceAtLeast(15).toLong()
                val request = PeriodicWorkRequestBuilder<SyncWorker>(minutes, TimeUnit.MINUTES)
                    .setConstraints(constraintsFor(pair))
                    .setInputData(workDataOf(SyncWorker.KEY_PAIR_ID to pair.id))
                    .build()
                wm.enqueueUniquePeriodicWork(name, ExistingPeriodicWorkPolicy.UPDATE, request)
            }

            ScheduleMode.DAILY -> {
                val delay = nextDailyDelayMillis(pair)
                if (delay == null) {
                    wm.cancelUniqueWork(name)
                    return
                }
                val request = OneTimeWorkRequestBuilder<SyncWorker>()
                    .setInitialDelay(delay, TimeUnit.MILLISECONDS)
                    .setConstraints(constraintsFor(pair))
                    .setInputData(workDataOf(SyncWorker.KEY_PAIR_ID to pair.id))
                    .build()
                // OneTime work persists across reboots; the worker re-enqueues the next day.
                wm.enqueueUniqueWork(name, ExistingWorkPolicy.REPLACE, request)
            }
        }
    }

    /** Provides the constraints for result required by the sync manager component. */
    private fun constraintsFor(pair: FolderPair): Constraints {
        val network = when {
            pair.remoteAccountId == null -> NetworkType.NOT_REQUIRED
            pair.requireWifi -> NetworkType.UNMETERED
            else -> NetworkType.CONNECTED
        }
        return Constraints.Builder()
            .setRequiredNetworkType(network)
            .setRequiresCharging(pair.requireCharging)
            .build()
    }

    /** Milliseconds until the next allowed daily run (today at HH:MM if still ahead, else the next allowed weekday). */
    private fun nextDailyDelayMillis(pair: FolderPair): Long? {
        val days = if (pair.daysOfWeek == 0) 0b1111111 else pair.daysOfWeek
        val nowMillis = System.currentTimeMillis()
        val cand = Calendar.getInstance().apply {
            set(Calendar.HOUR_OF_DAY, pair.dailyHour.coerceIn(0, 23))
            set(Calendar.MINUTE, pair.dailyMinute.coerceIn(0, 59))
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }
        repeat(8) {
            if (cand.timeInMillis > nowMillis) {
                val bit = cand.get(Calendar.DAY_OF_WEEK) - 1 // 1=Sun … 7=Sat → bit 0…6
                if ((days shr bit) and 1 == 1) return cand.timeInMillis - nowMillis
            }
            cand.add(Calendar.DAY_OF_MONTH, 1)
        }
        return null
    }

    /** Provides the reschedule all result required by the sync manager component. */
    suspend fun rescheduleAll() {
        db.folderPairDao().getAll().forEach { schedulePair(it) }
    }

    /** Stop a running/queued sync for this pair (both scheduled and one-off work). */
    fun cancelSync(pairId: Long) {
        val wm = WorkManager.getInstance(appContext)
        wm.cancelUniqueWork(oneTimeName(pairId))
        wm.cancelUniqueWork(periodicName(pairId))
    }

    /** Provides the periodic name result required by the sync manager component. */
    private fun periodicName(id: Long) = "sync_$id"
    /** Produces one time name for the sync workflow. */
    private fun oneTimeName(id: Long) = "syncnow_$id"
}
