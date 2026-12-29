package com.opensync.foldersync.sync

import android.content.Context
import android.util.Log
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.Operation
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.workDataOf
import com.opensync.foldersync.Graph
import com.opensync.foldersync.backup.BackupEmailConfig
import com.opensync.foldersync.backup.BackupEmailPolicy
import com.opensync.foldersync.backup.BackupEmailSender
import com.opensync.foldersync.data.AppDatabase
import com.opensync.foldersync.data.DestinationSnapshotEntry
import com.opensync.foldersync.data.FolderPair
import com.opensync.foldersync.data.ScheduleMode
import com.opensync.foldersync.data.SyncMode
import com.opensync.foldersync.data.SyncDirection
import com.opensync.foldersync.data.SyncLog
import com.opensync.foldersync.data.SYNC_LOG_STATE_FAILED
import com.opensync.foldersync.data.SYNC_LOG_STATE_INTERRUPTED
import com.opensync.foldersync.data.SYNC_LOG_STATE_RUNNING
import com.opensync.foldersync.data.SYNC_LOG_STATE_SUCCEEDED
import com.opensync.foldersync.data.SYNC_TRIGGER_MANUAL
import com.opensync.foldersync.data.SYNC_TRIGGER_SCHEDULED
import com.opensync.foldersync.provider.MultiLocalProvider
import com.opensync.foldersync.provider.ProviderFactory
import com.opensync.foldersync.provider.RemoteFile
import com.opensync.foldersync.update.AppPrefs
import com.opensync.foldersync.util.PathUtil
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.Calendar
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/** Runs syncs on demand and manages their WorkManager schedules. */
class SyncManager(
    private val appContext: Context,
    private val db: AppDatabase
) {
    private val tempDir get() = appContext.cacheDir

    private fun triggerFor(isScheduled: Boolean): String =
        if (isScheduled) SYNC_TRIGGER_SCHEDULED else SYNC_TRIGGER_MANUAL

    /** Runs a folder pair synchronously (call from a coroutine / worker) and records a log. */
    suspend fun syncNow(
        pairId: Long,
        progress: SyncEngine.Progress? = null,
        isScheduled: Boolean = false,
        isCancelled: () -> Boolean = { false }
    ): SyncLog = withContext(Dispatchers.IO) {
        val pair = db.folderPairDao().getById(pairId)
            ?: throw IllegalArgumentException("Folder pair $pairId not found")
        val isBackup = pair.syncMode == SyncMode.BACKUP
        val backupSession = if (isBackup) beginBackupLog(pair, isScheduled) else null
        val prevState = db.syncStateDao().getForPair(pairId)
        val snapshotDao = db.destinationSnapshotDao()
        val snapshotKey = DestinationSnapshotPolicy.configKey(pair)
        val cachedDestination = if (DestinationSnapshotPolicy.shouldReuse(pair, isScheduled) &&
            snapshotDao.getMeta(pairId, snapshotKey) != null
        ) {
            snapshotDao.getEntries(pairId).map { entry ->
                RemoteFile(
                    relPath = entry.relPath,
                    name = PathUtil.name(entry.relPath),
                    isDirectory = entry.isDirectory,
                    size = entry.size,
                    modifiedTime = entry.modifiedTime,
                    modifiedTimeHasTimeOfDay = entry.modifiedTimeHasTimeOfDay
                )
            }
        } else {
            null
        }
        val start = backupSession?.second ?: System.currentTimeMillis()
        val lastHeartbeat = AtomicLong(start)
        var filesChecked = 0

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

        /** Records the activity in the shared diagnostic log. */
        fun logBackup(message: String, isSummary: Boolean = false) {
            val entry = "Sync '${pair.name}': $message"
            if (isSummary) Graph.diagnosticLog.appendSummary(entry) else Graph.diagnosticLog.append(entry)
            if (backupSession != null) lastHeartbeat.set(System.currentTimeMillis())
        }
        logBackup("${if (isScheduled) "Scheduled background" else "Manual"} sync run started.")

        // Publish live progress for the status UI, forwarding to the caller's notification progress.
        SyncProgressBus.update(ActiveSync(pairId, pair.name, "Starting…", 0, 0))
        var currentDestinationDirectory: String? = null
        var transferredBytes = 0L
        fun publishProgress(
            message: String,
            done: Int,
            total: Int,
            filePercent: Int?,
            destinationDirectory: String? = currentDestinationDirectory,
            currentTransferredBytes: Long = transferredBytes
        ) {
            if (destinationDirectory != null) currentDestinationDirectory = destinationDirectory
            transferredBytes = currentTransferredBytes
            SyncProgressBus.update(
                ActiveSync(
                    pairId, pair.name, message, done, total, filePercent,
                    currentDestinationDirectory, transferredBytes
                )
            )
        }
        val liveProgress = object : SyncEngine.Progress {
            /** Publishes connection and scan status without changing file-count progress. */
            override fun phase(message: String) {
                touchBackupActivity()
                publishProgress(message, 0, 0, null)
                progress?.phase(message)
            }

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

            override fun updateTransfer(
                message: String,
                destinationDirectory: String,
                done: Int,
                total: Int,
                filePercent: Int,
                transferredBytes: Long
            ) {
                touchBackupActivity()
                publishProgress(
                    message,
                    done,
                    total,
                    filePercent,
                    destinationDirectory,
                    transferredBytes
                )
                progress?.updateTransfer(
                    message,
                    destinationDirectory,
                    done,
                    total,
                    filePercent,
                    transferredBytes
                )
            }

            /** Provides the log result required by the sync manager component. */
            override fun log(message: String) {
                logBackup(message)
            }

            /** Records a warning and forwards it to the active notification. */
            override fun warning(message: String) {
                logBackup(message)
                progress?.warning(message)
            }

            /** Records provider diagnostics in the sync log without forwarding them as a warning. */
            override fun diagnostic(message: String) {
                logBackup(message)
            }

            /** Records the total scanned file count for the current run. */
            override fun filesScanned(count: Int) {
                filesChecked = count
                backupSession?.let { (id, _) ->
                    db.syncLogDao().recordBackupScannedFiles(id, count, System.currentTimeMillis())
                }
                progress?.filesScanned(count)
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
            val local = when (pair.configuredLocalFolders.size) {
                0 -> throw IllegalStateException("No local source folder is configured for '${pair.name}'")
                1 -> ProviderFactory.forLocal(pair.configuredLocalFolders.single())
                else -> MultiLocalProvider(pair.configuredLocalFolders)
            }
            val remote = if (pair.remoteAccountId == null) {
                ProviderFactory.forLocal(pair.remoteFolder)
            } else {
                val account = db.accountDao().getById(pair.remoteAccountId)
                    ?: throw IllegalStateException("Remote account not found for '${pair.name}'")
                ProviderFactory.forAccount(account, pair.remoteFolder) { message ->
                    Graph.diagnosticLog.append("Sync '${pair.name}': $message")
                }
            }
            val engine = SyncEngine(
                local = local,
                remote = remote,
                pair = pair,
                tempDir = tempDir,
                directoryCoordinator = SyncDirectoryCoordinator(
                    appContext.noBackupFilesDir.resolve("sync-directory-locks")
                )
            )
            engine.run(
                prevState = prevState,
                progress = liveProgress,
                isCancelled = isCancelled,
                cachedDestination = cachedDestination
            )
        } catch (e: CancellationException) {
            if (DestinationSnapshotPolicy.shouldStore(pair)) snapshotDao.deleteForPair(pairId)
            logBackup("Sync interrupted; the next run may resume where possible.")
            if (backupSession != null) {
                db.syncLogDao().markBackupInterrupted(backupSession.first, System.currentTimeMillis(), "Interrupted; eligible to resume")
                db.folderPairDao().updateStatus(pairId, System.currentTimeMillis(), "Backup interrupted; eligible to resume")
            }
            throw e
        } catch (e: InterruptedException) {
            if (DestinationSnapshotPolicy.shouldStore(pair)) snapshotDao.deleteForPair(pairId)
            logBackup("Sync interrupted: ${e.message ?: e.javaClass.simpleName}")
            if (backupSession != null) {
                db.syncLogDao().markBackupInterrupted(backupSession.first, System.currentTimeMillis(), "Interrupted; eligible to resume")
                db.folderPairDao().updateStatus(pairId, System.currentTimeMillis(), "Backup interrupted; eligible to resume")
                throw CancellationException("Backup interrupted").apply { initCause(e) }
            }
            SyncEngine.Result(
                success = false, filesCopied = 0, filesDeleted = 0, conflicts = 0, bytes = 0,
                message = "Error: ${e.message ?: e.javaClass.simpleName}", newState = prevState,
                filesChecked = filesChecked
            )
        } catch (e: Exception) {
            SyncEngine.Result(
                success = false, filesCopied = 0, filesDeleted = 0, conflicts = 0, bytes = 0,
                message = "Error: ${e.message ?: e.javaClass.simpleName}", newState = prevState,
                filesChecked = filesChecked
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
            val destinationSnapshot = result.destinationSnapshot
            if (destinationSnapshot != null) {
                snapshotDao.replaceForPair(
                    pairId = pairId,
                    configKey = snapshotKey,
                    entries = destinationSnapshot.map { entry ->
                        DestinationSnapshotEntry(
                            pairId = pairId,
                            relPath = entry.relPath,
                            isDirectory = entry.isDirectory,
                            size = entry.size,
                            modifiedTime = entry.modifiedTime,
                            modifiedTimeHasTimeOfDay = entry.modifiedTimeHasTimeOfDay
                        )
                    }
                )
                logBackup("Saved ${destinationSnapshot.count { !it.isDirectory }} destination file name(s) and timestamps.")
            } else {
                snapshotDao.deleteForPair(pairId)
            }
        } else {
            snapshotDao.deleteForPair(pairId)
        }

        if (backupSession != null) {
            val current = db.syncLogDao().getById(backupSession.first)
            val copied = current?.filesCopied ?: result.filesCopied
            val deleted = current?.filesDeleted ?: result.filesDeleted
            val bytes = current?.bytesTransferred ?: result.bytes
            val checked = current?.filesChecked ?: result.filesChecked
            val trigger = triggerFor(isScheduled)
            val summary = buildString {
                append(if (result.success) "Backup completed successfully" else "Backup finished with errors")
                append(": $copied file(s) copied, $deleted file(s) deleted, ")
                append("${result.conflicts} conflict(s), $checked file(s) checked, ${bytes} bytes transferred.")
                append(" ${result.message}")
            }
            logBackup(summary, isSummary = true)
            db.syncLogDao().finishBackup(
                id = backupSession.first,
                state = if (result.success) SYNC_LOG_STATE_SUCCEEDED else SYNC_LOG_STATE_FAILED,
                endTime = end,
                success = result.success,
                filesCopied = copied,
                filesDeleted = deleted,
                conflicts = result.conflicts,
                bytesTransferred = bytes,
                message = summary,
                filesChecked = checked,
                syncTrigger = trigger
            )
            db.folderPairDao().updateStatusWithCheckedFiles(pairId, end, summary, checked)
            val emailSent = sendBackupEmail(backupSession.first, pair, result.success, isScheduled)
            if (BackupEmailPolicy.shouldClearDiagnosticLog(result.success, emailSent)) {
                Graph.diagnosticLog.clear()
            }
            return@withContext db.syncLogDao().getById(backupSession.first)
                ?: throw IllegalStateException("Backup log disappeared")
        }

        db.folderPairDao().updateStatusWithCheckedFiles(pairId, end, result.message, result.filesChecked)
        logBackup(
            "${if (result.success) "Sync completed" else "Sync finished with errors"}: " +
                "${result.filesCopied} copied, ${result.filesDeleted} deleted, ${result.conflicts} conflicts, " +
                "${result.filesChecked} checked, ${result.bytes} bytes transferred. ${result.message}",
            isSummary = true
        )

        val log = SyncLog(
            pairId = pairId, pairName = pair.name, startTime = start, endTime = end,
            success = result.success, filesCopied = result.filesCopied,
            filesDeleted = result.filesDeleted, conflicts = result.conflicts,
            bytesTransferred = result.bytes, message = result.message,
            state = if (result.success) SYNC_LOG_STATE_SUCCEEDED else SYNC_LOG_STATE_FAILED,
            details = "",
            filesChecked = result.filesChecked,
            syncTrigger = triggerFor(isScheduled)
        )
        val id = db.syncLogDao().insert(log)
        log.copy(id = id)
    }

    /** Reports whether another scheduled or manual work item for this pair is already running. */
    suspend fun hasOtherRunningSync(pairId: Long, currentWorkId: UUID): Boolean = withContext(Dispatchers.IO) {
        val workManager = WorkManager.getInstance(appContext)
        listOf(periodicName(pairId), oneTimeName(pairId)).any { name ->
            workManager.getWorkInfosForUniqueWork(name).get().any { workInfo ->
                workInfo.state == WorkInfo.State.RUNNING && workInfo.id != currentWorkId
            }
        }
    }

    /** Reopens the interrupted protocol for [pair], or creates a new running backup log. */
    private suspend fun beginBackupLog(pair: FolderPair, isScheduled: Boolean): Pair<Long, Long> {
        val dao = db.syncLogDao()
        val existing = dao.findResumableBackup(pair.id)
        val now = System.currentTimeMillis()
        val trigger = triggerFor(isScheduled)
        if (existing != null) {
            val lastActivity = existing.lastActivityTime.takeIf { it > 0 } ?: existing.startTime
            if (BackupRecoveryPolicy.isStalled(existing.state, lastActivity, now)) {
                val staleMessage = "Backup inactive for more than five minutes; previous attempt abandoned and restarted."
                Graph.diagnosticLog.append("Backup '${pair.name}': $staleMessage")
                dao.finishBackup(
                    id = existing.id,
                    state = SYNC_LOG_STATE_FAILED,
                    endTime = now,
                    success = false,
                    filesCopied = existing.filesCopied,
                    filesDeleted = existing.filesDeleted,
                    conflicts = existing.conflicts,
                    bytesTransferred = existing.bytesTransferred,
                    message = staleMessage,
                    filesChecked = existing.filesChecked,
                    syncTrigger = existing.syncTrigger
                )
                return createBackupLog(pair, now, trigger, "Restarted from the beginning after a stale backup was abandoned.")
            }

            dao.markBackupRunning(existing.id, now, trigger)
            val reason = if (existing.state == SYNC_LOG_STATE_INTERRUPTED) {
                "Resuming after a recorded interruption."
            } else {
                "Resuming after the previous worker stopped unexpectedly."
            }
            Graph.diagnosticLog.append("Backup '${pair.name}': $reason")
            return existing.id to existing.startTime
        }

        return createBackupLog(pair, now, trigger)
    }

    /** Creates a new protocol record, optionally noting why an earlier attempt was discarded. */
    private suspend fun createBackupLog(pair: FolderPair, now: Long, trigger: String, reason: String? = null): Pair<Long, Long> {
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
            details = "",
            lastActivityTime = now,
            syncTrigger = trigger
        )
        Graph.diagnosticLog.append("Backup '${pair.name}' started.")
        reason?.let { Graph.diagnosticLog.append("Backup '${pair.name}': $it") }
        return db.syncLogDao().insert(initialLog) to now
    }

    /** Sends the completed report when SMTP reporting is enabled, valid, and allowed by its limit. */
    private suspend fun sendBackupEmail(
        logId: Long,
        pair: FolderPair,
        syncSucceeded: Boolean,
        isScheduled: Boolean
    ): Boolean {
        val prefs = AppPrefs(appContext)
        val dao = db.syncLogDao()
        /** Produces log email for the sync workflow. */
        fun logEmail(message: String) {
            Graph.diagnosticLog.append("Backup '${pair.name}': Email: $message")
        }

        if (!prefs.backupEmailEnabled) {
            logEmail("not sent; email reporting is disabled.")
            return false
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
            return false
        }

        if (!prefs.reserveBackupEmailAttempt(
                syncSucceeded,
                isScheduled,
                dailyLimitEnabled = prefs.backupEmailDailyLimitEnabled
            )
        ) {
            logEmail("not sent; the daily limit for successful sync reports has already been used.")
            return false
        }

        val log = dao.getById(logId) ?: return false
        val status = if (log.success) "Successful" else "Failed"
        val trigger = BackupEmailPolicy.triggerLabel(isScheduled)
        logEmail("sending full diagnostic log to ${config.recipient.trim()} via ${config.host.trim()}:${config.port}.")
        val body = buildString {
            appendLine("OpenSync backup report")
            appendLine("Folder pair: ${log.pairName}")
            appendLine("Status: $status")
            appendLine("Trigger: $trigger")
            appendLine("Started: ${formatTimestamp(log.startTime)}")
            appendLine("Finished: ${formatTimestamp(log.endTime)}")
            appendLine("Copied: ${log.filesCopied}; deleted: ${log.filesDeleted}; conflicts: ${log.conflicts}")
            appendLine("Transferred: ${log.bytesTransferred} bytes")
            appendLine("Summary: ${log.message}")
            appendLine()
            appendLine("Complete diagnostic log:")
            append(Graph.diagnosticLog.read())
        }
        return try {
            BackupEmailSender.send(
                config,
                "OpenSync backup report: ${pair.name} - $status - $trigger",
                body,
                onProgress = ::logEmail
            )
            logEmail("report sent successfully.")
            true
        } catch (e: Exception) {
            logEmail("send failed (${safeError(e)}); no further attempt will be made today.")
            false
        }
    }


    /** Formats timestamp for display or transport. */
    private fun formatTimestamp(timeMillis: Long): String =
        SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.ROOT).format(Date(timeMillis))

    /** Provides the safe error result required by the sync manager component. */
    private fun safeError(error: Exception): String =
        (error.message ?: error.javaClass.simpleName).replace("\r", " ").replace("\n", " ")

    /** Sends the detailed diagnostic history after a scheduled event that never reached sync. */
    suspend fun sendScheduledDiagnosticLogEmail(pairId: Long, eventSummary: String): Boolean =
        withContext(Dispatchers.IO) {
            val prefs = AppPrefs(appContext)
            if (!prefs.backupEmailEnabled) {
                Graph.diagnosticLog.append("Scheduled timer diagnostic email not sent; email reporting is disabled.")
                return@withContext false
            }
            val config = BackupEmailConfig(
                enabled = true,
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
                val failed = eventSummary.startsWith("failed:", ignoreCase = true)
                val body = buildString {
                    appendLine("OpenSync scheduled timer event")
                    appendLine("Folder pair id: $pairId")
                    appendLine("Status: ${if (failed) "Failed" else "No synchronization started"}")
                    appendLine("Result: $eventSummary")
                    appendLine("Finished: ${formatTimestamp(System.currentTimeMillis())}")
                    appendLine()
                    appendLine("Complete diagnostic log:")
                    append(Graph.diagnosticLog.read())
                }
                BackupEmailSender.send(
                    config,
                    "OpenSync timer event: ${if (failed) "failed" else "no synchronization"} (pair $pairId)",
                    body,
                    onProgress = { message ->
                        Graph.diagnosticLog.append("Scheduled timer diagnostic email: $message")
                    }
                )
                Graph.diagnosticLog.append("Scheduled timer diagnostic email sent successfully for pair id=$pairId.")
                true
            } catch (e: Exception) {
                val error = safeError(e)
                Graph.diagnosticLog.append("Scheduled timer diagnostic email failed for pair id=$pairId: $error")
                false
            }
        }

    /** Enqueue an immediate one-off sync via WorkManager (survives app close, shows a notification). */
    fun enqueueOneTime(pairId: Long) {
        logSchedule("One-time background work requested for pair id=$pairId.")
        val request = OneTimeWorkRequestBuilder<SyncWorker>()
            .setInputData(workDataOf(
                SyncWorker.KEY_PAIR_ID to pairId,
                SyncWorker.KEY_IS_SCHEDULED to false
            ))
            .build()
        val operation = WorkManager.getInstance(appContext)
            .enqueueUniqueWork(oneTimeName(pairId), ExistingWorkPolicy.REPLACE, request)
        trackWorkOperation(operation, "One-time work for pair id=$pairId")
    }

    /** Register or cancel the schedule for a single pair, per its [FolderPair.scheduleMode]. */
    fun schedulePair(pair: FolderPair, preserveExistingDaily: Boolean = false): List<Operation> {
        val wm = WorkManager.getInstance(appContext)
        val name = periodicName(pair.id)
        val networkType = SyncNetworkPolicy.requiredNetworkType(pair)
        val operations = mutableListOf<Operation>()
        fun track(operation: Operation, description: String) {
            trackWorkOperation(operation, description)
            operations += operation
        }
        logSchedule(
            "Timer configuration checked for pair '${pair.name}' (id=${pair.id}): " +
                "enabled=${pair.enabled}, mode=${pair.scheduleMode}, intervalMinutes=${pair.scheduleMinutes}, " +
                "chargingRequired=${pair.requireCharging}, networkRequirement=$networkType."
        )
        if (!pair.enabled) {
            track(wm.cancelUniqueWork(name), "Timer cancellation for disabled pair id=${pair.id}")
            return operations
        }
        when (pair.scheduleMode) {
            ScheduleMode.MANUAL ->
                track(wm.cancelUniqueWork(name), "Timer cancellation for manual-only pair id=${pair.id}")

            ScheduleMode.INTERVAL -> {
                if (pair.scheduleMinutes <= 0) {
                    track(
                        wm.cancelUniqueWork(name),
                        "Timer cancellation for unconfigured interval pair id=${pair.id}"
                    )
                    return operations
                }
                val minutes = pair.scheduleMinutes.coerceAtLeast(15).toLong()
                val request = PeriodicWorkRequestBuilder<SyncWorker>(minutes, TimeUnit.MINUTES)
                    .setConstraints(constraintsFor(pair))
                    .addTag(SCHEDULED_WORK_TAG)
                    .setInputData(workDataOf(
                        SyncWorker.KEY_PAIR_ID to pair.id,
                        SyncWorker.KEY_IS_SCHEDULED to true
                    ))
                    .build()
                logSchedule(
                    "Interval timer set requested for pair '${pair.name}' (id=${pair.id}): " +
                        "every $minutes minutes; chargingRequired=${pair.requireCharging}, " +
                        "networkRequirement=$networkType."
                )
                val operation = wm.enqueueUniquePeriodicWork(
                    name,
                    SyncSchedulePolicy.intervalWorkPolicy(),
                    request
                )
                track(operation, "Interval timer for pair id=${pair.id}")
            }

            ScheduleMode.DAILY -> {
                val delay = nextDailyDelayMillis(pair)
                if (delay == null) {
                    track(
                        wm.cancelUniqueWork(name),
                        "Timer cancellation because no daily run is configured for pair id=${pair.id}"
                    )
                    return operations
                }
                val request = OneTimeWorkRequestBuilder<SyncWorker>()
                    .setInitialDelay(delay, TimeUnit.MILLISECONDS)
                    .setConstraints(constraintsFor(pair))
                    .addTag(SCHEDULED_WORK_TAG)
                    .setInputData(workDataOf(
                        SyncWorker.KEY_PAIR_ID to pair.id,
                        SyncWorker.KEY_IS_SCHEDULED to true
                    ))
                    .build()
                // OneTime work persists across reboots; the worker re-enqueues the next day.
                val policy = SyncSchedulePolicy.dailyWorkPolicy(preserveExistingDaily)
                logSchedule(
                    "Daily timer set requested for pair '${pair.name}' (id=${pair.id}) for " +
                        "${formatTimestamp(System.currentTimeMillis() + delay)} (delay=${TimeUnit.MILLISECONDS.toMinutes(delay)} minutes); " +
                        "policy=$policy, chargingRequired=${pair.requireCharging}, networkRequirement=$networkType."
                )
                val operation = wm.enqueueUniqueWork(
                    name,
                    policy,
                    request
                )
                track(operation, "Daily timer for pair id=${pair.id}")
            }
        }
        return operations
    }

    /** Reads active WorkManager entries under the unique names reserved for scheduled pair work. */
    suspend fun getScheduledWorkInfos(): List<Pair<Long, WorkInfo>> = withContext(Dispatchers.IO) {
        val wm = WorkManager.getInstance(appContext)
        db.folderPairDao().getAll().flatMap { pair ->
            wm.getWorkInfosForUniqueWork(periodicName(pair.id)).get()
                .filter { info ->
                    info.state == WorkInfo.State.ENQUEUED ||
                        info.state == WorkInfo.State.RUNNING ||
                        info.state == WorkInfo.State.BLOCKED
                }
                .map { info -> pair.id to info }
        }
    }

    private fun trackWorkOperation(operation: Operation, description: String) {
        operation.result.addListener({
            try {
                operation.result.get()
                logSchedule("WorkManager accepted $description.")
            } catch (error: Exception) {
                logSchedule("WorkManager could not apply $description: ${safeError(error)}")
            }
        }, DIRECT_EXECUTOR)
    }

    private fun logSchedule(message: String) {
        Log.i("SyncManager", message)
        runCatching { Graph.diagnosticLog.append("SyncManager: $message") }
    }

    /** Provides the constraints for result required by the sync manager component. */
    private fun constraintsFor(pair: FolderPair): Constraints {
        return Constraints.Builder()
            .setRequiredNetworkType(SyncNetworkPolicy.requiredNetworkType(pair))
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
    suspend fun rescheduleAll(preserveExistingDaily: Boolean = false) {
        db.folderPairDao().getAll().forEach { schedulePair(it, preserveExistingDaily) }
    }

    /** Cancels all registered schedules and replaces them with the current pair settings. */
    suspend fun replaceAllSchedules() = withContext(Dispatchers.IO) {
        val workManager = WorkManager.getInstance(appContext)
        val pairs = db.folderPairDao().getAll()
        workManager.cancelAllWorkByTag(SCHEDULED_WORK_TAG).result.get()
        pairs.forEach { pair -> workManager.cancelUniqueWork(periodicName(pair.id)).result.get() }
        pairs.forEach { pair -> schedulePair(pair).forEach { it.result.get() } }
        logSchedule("Re-registered scheduled work for ${pairs.size} folder pair(s).")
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

    private companion object {
        const val SCHEDULED_WORK_TAG = "opensync_scheduled_sync"
        val DIRECT_EXECUTOR = Executor { command -> command.run() }
    }

}
