package com.opensync.foldersync.sync

import android.content.Context
import android.util.Log
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.OutOfQuotaPolicy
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
import com.opensync.foldersync.data.SyncLogDetailsPolicy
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
import com.opensync.foldersync.vpn.WireGuardTunnelSession
import com.opensync.foldersync.util.PathUtil
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import java.util.Calendar
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.Collections
import java.util.UUID
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

internal fun interruptedSyncLog(
    pair: FolderPair,
    startTime: Long,
    endTime: Long,
    details: String,
    filesChecked: Int,
    syncTrigger: String
): SyncLog = SyncLog(
    pairId = pair.id,
    pairName = pair.name,
    startTime = startTime,
    endTime = endTime,
    success = false,
    filesCopied = 0,
    filesDeleted = 0,
    conflicts = 0,
    bytesTransferred = 0,
    message = "Synchronization interrupted",
    state = SYNC_LOG_STATE_FAILED,
    details = details,
    lastActivityTime = endTime,
    filesChecked = filesChecked,
    syncTrigger = syncTrigger
)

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
            ?: throw IllegalArgumentException("Folder pair not found")
        val isBackup = pair.syncMode == SyncMode.BACKUP
        val backupSession = if (isBackup) beginBackupLog(pair, isScheduled) else null
        val prevState = db.syncStateDao().getForPair(pairId)
        val snapshotDao = db.destinationSnapshotDao()
        val sourceSnapshotDao = db.syncSourceSnapshotDao()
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
        val syncDetails = Collections.synchronizedList(mutableListOf<String>())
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

        fun recordSyncLog(message: String, isSummary: Boolean, detailsOnly: Boolean) {
            val now = System.currentTimeMillis()
            val entry = "Sync '${pair.name}': $message"
            if (!detailsOnly) {
                if (isSummary) Graph.diagnosticLog.appendSummary(entry) else Graph.diagnosticLog.append(entry)
            }
            val detailEntry = "${SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.ROOT).format(Date(now))} $entry"
            synchronized(syncDetails) {
                syncDetails.add(detailEntry)
                if (!detailsOnly) SyncProgressBus.appendLog(pairId, detailEntry)
                backupSession?.let { (id, _) -> db.syncLogDao().appendDetailSync(id, detailEntry, now) }
            }
            if (backupSession != null) lastHeartbeat.set(now)
        }

        /** Records the activity in the shared diagnostic log. */
        fun logBackup(message: String, isSummary: Boolean = false) {
            recordSyncLog(message, isSummary, detailsOnly = false)
        }

        /** Records an entry only in the detailed sync log. */
        fun logBackupDetail(message: String) {
            recordSyncLog(message, isSummary = false, detailsOnly = true)
        }
        logBackup("${if (isScheduled) "Scheduled background" else "Manual"} sync run started.")

        // Publish live progress for the status UI, forwarding to the caller's notification progress.
        SyncProgressBus.start(
            ActiveSync(
                pairId,
                pair.name,
                "Starting…",
                0,
                0,
                isScheduled = isScheduled,
                logEntries = recentSyncLogEntries(synchronized(syncDetails) { syncDetails.toList() })
            )
        )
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
                    currentDestinationDirectory, transferredBytes,
                    isScheduled = isScheduled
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

            override fun logDetail(message: String) {
                logBackupDetail(message)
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
            val sourceConfigKey = SourceSnapshotPolicy.configKey(pair)
            val savedSourceSnapshot = if (SourceSnapshotPolicy.isEligible(pair)) {
                sourceSnapshotDao.getMeta(pairId)
                    ?.takeIf { it.configKey == sourceConfigKey }
                    ?.let { sourceSnapshotDao.getEntries(pairId) }
            } else {
                null
            }
            val unchangedSourceResult = if (savedSourceSnapshot != null) {
                liveProgress.phase("Checking local source for changes…")
                val currentSourceSnapshot = runInterruptible {
                    SyncSourceSnapshotScanner.scan(local, pair, isCancelled)
                }
                if (SourceSnapshotPolicy.isUnchanged(savedSourceSnapshot, currentSourceSnapshot)) {
                    val unchangedMessage = "No source changes detected; remote connection and VPN were skipped."
                    logBackup(unchangedMessage)
                    val checkedFiles = currentSourceSnapshot.count { !it.isDirectory }
                    liveProgress.filesScanned(checkedFiles)
                    SyncEngine.Result(
                        success = true,
                        filesCopied = 0,
                        filesDeleted = 0,
                        conflicts = 0,
                        bytes = 0,
                        message = unchangedMessage,
                        newState = prevState,
                        filesChecked = checkedFiles,
                        sourceSnapshot = currentSourceSnapshot
                    )
                } else {
                    null
                }
            } else {
                null
            }
            if (unchangedSourceResult != null) {
                unchangedSourceResult
            } else {
                sourceSnapshotDao.deleteForPair(pairId)
                val remoteAccount = pair.remoteAccountId?.let { accountId ->
                    db.accountDao().getById(accountId)
                        ?: throw IllegalStateException("Remote account not found for '${pair.name}'")
                }
                val remote = if (remoteAccount == null) {
                    ProviderFactory.forLocal(pair.remoteFolder)
                } else {
                    ProviderFactory.forAccount(remoteAccount, pair.remoteFolder) { message ->
                        logBackup("Remote provider: $message")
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
                val vpnSession = if (remoteAccount?.useVpn == true) {
                    if (remoteAccount.wireGuardTunnelName.isBlank()) {
                        logBackup("VPN is enabled for '${remoteAccount.name}', but no WireGuard tunnel name is configured; proceeding with direct connection.")
                        null
                    } else {
                        runCatching {
                            liveProgress.phase("Connecting WireGuard VPN…")
                            logBackup("Starting WireGuard tunnel '${remoteAccount.wireGuardTunnelName}'.")
                            WireGuardTunnelSession.start(appContext, remoteAccount.wireGuardTunnelName) { message ->
                                logBackup(message)
                            }.also { session ->
                                logBackup(if (session.startedByOpenSync) {
                                    "WireGuard tunnel '${remoteAccount.wireGuardTunnelName}' is up; starting remote synchronization."
                                } else {
                                    "A VPN was already active; OpenSync leaves it untouched and will use it for the remote connection."
                                })
                            }
                        }.getOrElse { error ->
                            logBackup("WireGuard VPN tunnel could not be started (${error.message ?: error.javaClass.simpleName}); proceeding with direct connection.")
                            null
                        }
                    }
                } else null
                try {
                    runInterruptible {
                        engine.run(
                            prevState = prevState,
                            progress = liveProgress,
                            isCancelled = isCancelled,
                            cachedDestination = cachedDestination
                        )
                    }
                } finally {
                    if (vpnSession != null) {
                        logBackup("Stopping WireGuard tunnel if it was started by OpenSync.")
                        vpnSession.close()
                    }
                }
            }
        } catch (e: CancellationException) {
            withContext(NonCancellable) {
                if (DestinationSnapshotPolicy.shouldStore(pair)) snapshotDao.deleteForPair(pairId)
                sourceSnapshotDao.deleteForPair(pairId)
                logBackup("Sync interrupted; the next run may resume where possible.")
                val interruptedAt = System.currentTimeMillis()
                if (backupSession != null) {
                    db.syncLogDao().markBackupInterrupted(
                        backupSession.first,
                        interruptedAt,
                        "Interrupted; eligible to resume"
                    )
                    db.folderPairDao().updateStatus(
                        pairId,
                        interruptedAt,
                        "Backup interrupted; eligible to resume"
                    )
                } else {
                    val interruptedLog = interruptedSyncLog(
                        pair = pair,
                        startTime = start,
                        endTime = interruptedAt,
                        details = synchronized(syncDetails) { syncDetails.joinToString("\n") },
                        filesChecked = filesChecked,
                        syncTrigger = triggerFor(isScheduled)
                    )
                    db.syncLogDao().insert(interruptedLog)
                    db.folderPairDao().updateStatusWithCheckedFiles(
                        pairId,
                        interruptedAt,
                        interruptedLog.message,
                        filesChecked
                    )
                }
            }
            throw e
        } catch (e: InterruptedException) {
            if (DestinationSnapshotPolicy.shouldStore(pair)) snapshotDao.deleteForPair(pairId)
            sourceSnapshotDao.deleteForPair(pairId)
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
            logBackup("Sync pipeline exception: ${SyncFailureDetails.describe(e)}")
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
            if (SourceSnapshotPolicy.isEligible(pair) && result.sourceSnapshot != null) {
                sourceSnapshotDao.replaceForPair(pairId, SourceSnapshotPolicy.configKey(pair), result.sourceSnapshot)
            } else {
                sourceSnapshotDao.deleteForPair(pairId)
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
            sourceSnapshotDao.deleteForPair(pairId)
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
            val details = SyncLogDetailsPolicy.detailsToRetain(
                success = result.success,
                details = db.syncLogDao().getById(backupSession.first)?.details.orEmpty(),
                filesCopied = copied
            )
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
                details = details,
                filesChecked = checked,
                syncTrigger = trigger
            )
            db.folderPairDao().updateStatusWithCheckedFiles(pairId, end, summary, checked)
            runCatching { enqueueBackupReportEmail(backupSession.first) }
                .onFailure { error ->
                    Graph.diagnosticLog.append(
                        "Backup '${pair.name}': Email could not be queued: " +
                            (error.message ?: error.javaClass.simpleName)
                    )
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
            details = SyncLogDetailsPolicy.detailsToRetain(
                success = result.success,
                details = synchronized(syncDetails) { syncDetails.joinToString("\n") },
                filesCopied = result.filesCopied
            ),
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
        runCatching { dao.sanitizeOversizedDetails() }
        val existing = runCatching { dao.findResumableBackup(pair.id) }.getOrElse { error ->
            Graph.diagnosticLog.append("Backup '${pair.name}': Warning: Could not query resumable backup log (${error.message}); sanitizing oversized log entries.")
            runCatching { dao.sanitizeOversizedDetails() }
            runCatching { dao.findResumableBackup(pair.id) }.getOrNull()
        }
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
                    details = existing.details,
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

    /** Sends a queued report when SMTP reporting is enabled, valid, and allowed by its limit. */
    private suspend fun sendBackupEmail(
        logId: Long,
        pair: FolderPair?,
        syncSucceeded: Boolean,
        isScheduled: Boolean,
        attemptAlreadyReserved: Boolean
    ): Boolean {
        val prefs = AppPrefs(appContext)
        val dao = db.syncLogDao()
        /** Produces log email for the sync workflow. */
        fun logEmail(message: String) {
            Graph.diagnosticLog.append("Backup '${pair?.name ?: "unknown folder pair"}': Email: $message")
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

        if (!attemptAlreadyReserved && !prefs.reserveBackupEmailAttempt(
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
            if (!log.success && log.details.isNotBlank()) {
                appendLine()
                appendLine("Detailed sync error log:")
                appendLine(log.details)
            }
            appendLine("Complete diagnostic log:")
            append(Graph.diagnosticLog.read())
        }
        return try {
            BackupEmailSender.send(
                config,
                "OpenSync backup report: ${log.pairName} - $status - $trigger",
                body,
                onProgress = ::logEmail
            )
            logEmail("report sent successfully.")
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logEmail("send failed (${safeError(e)}); the background worker may retry.")
            throw e
        }
    }

    /** Enqueues a finished backup report independently of the sync worker's lifetime. */
    fun enqueueBackupReportEmail(logId: Long) {
        val request = OneTimeWorkRequestBuilder<SyncEmailWorker>()
            .setConstraints(emailConstraints())
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, EMAIL_RETRY_DELAY_SECONDS, TimeUnit.SECONDS)
            .setInputData(workDataOf(
                SyncEmailWorker.KEY_KIND to SyncEmailWorker.KIND_BACKUP_REPORT,
                SyncEmailWorker.KEY_LOG_ID to logId
            ))
            .build()
        val operation = WorkManager.getInstance(appContext).enqueueUniqueWork(
            "sync_email_backup_$logId",
            ExistingWorkPolicy.KEEP,
            request
        )
        operation.result.get()
        logSchedule("Queued background backup report email for sync log id=$logId.")
    }

    /** Sends a queued backup report and clears diagnostics only after successful delivery. */
    suspend fun sendBackupReportEmail(logId: Long, retryAttempt: Boolean): Boolean =
        withContext(Dispatchers.IO) {
            val log = db.syncLogDao().getById(logId) ?: return@withContext false
            val pair = db.folderPairDao().getById(log.pairId)
            val isScheduled = log.syncTrigger == SYNC_TRIGGER_SCHEDULED
            val sent = sendBackupEmail(logId, pair, log.success, isScheduled, retryAttempt)
            if (BackupEmailPolicy.shouldClearDiagnosticLog(log.success, sent)) {
                Graph.diagnosticLog.clear()
            }
            sent
        }


    /** Formats timestamp for display or transport. */
    private fun formatTimestamp(timeMillis: Long): String =
        SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.ROOT).format(Date(timeMillis))

    /** Provides the safe error result required by the sync manager component. */
    private fun safeError(error: Exception): String =
        (error.message ?: error.javaClass.simpleName).replace("\r", " ").replace("\n", " ")

    /** Enqueues timer-event diagnostics in a separate, persistent WorkManager request. */
    fun enqueueScheduledDiagnosticLogEmail(
        pairId: Long,
        pairName: String,
        eventSummary: String,
        syncLogId: Long? = null
    ) {
        val request = OneTimeWorkRequestBuilder<SyncEmailWorker>()
            .setConstraints(emailConstraints())
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, EMAIL_RETRY_DELAY_SECONDS, TimeUnit.SECONDS)
            .setInputData(workDataOf(
                SyncEmailWorker.KEY_KIND to SyncEmailWorker.KIND_SCHEDULED_DIAGNOSTIC,
                SyncEmailWorker.KEY_PAIR_ID to pairId,
                SyncEmailWorker.KEY_EVENT_SUMMARY to eventSummary,
                SyncEmailWorker.KEY_SYNC_LOG_ID to (syncLogId ?: -1L)
            ))
            .build()
        WorkManager.getInstance(appContext).enqueue(request).result.get()
        logSchedule("Queued background timer diagnostic email for '$pairName'.")
    }

    /** Sends the diagnostic history and any failed sync details after a scheduled timer error. */
    suspend fun sendScheduledDiagnosticLogEmail(
        pairId: Long,
        eventSummary: String,
        syncLogId: Long? = null
    ): Boolean =
        withContext(Dispatchers.IO) {
            val pairName = db.folderPairDao().getById(pairId)?.name ?: "unknown folder pair"
            val syncLog = syncLogId?.let { db.syncLogDao().getById(it) }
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
            } catch (e: Exception) {
                Graph.diagnosticLog.append(
                    "Scheduled timer diagnostic email not sent; SMTP settings are invalid (${safeError(e)})."
                )
                return@withContext false
            }
            val failed = eventSummary.startsWith("failed", ignoreCase = true)
            val body = buildString {
                appendLine("OpenSync scheduled timer event")
                appendLine("Folder pair: $pairName")
                appendLine("Status: ${if (failed) "Failed" else "No synchronization started"}")
                appendLine("Result: $eventSummary")
                appendLine("Finished: ${formatTimestamp(System.currentTimeMillis())}")
                if (syncLog != null && !syncLog.success && syncLog.details.isNotBlank()) {
                    appendLine()
                    appendLine("Detailed sync error log:")
                    appendLine(syncLog.details)
                }
                appendLine()
                appendLine("Complete diagnostic log:")
                append(Graph.diagnosticLog.read())
            }
            try {
                BackupEmailSender.send(
                    config,
                    "OpenSync timer event: ${if (failed) "failed" else "no synchronization"} ($pairName)",
                    body,
                    onProgress = { message ->
                        Graph.diagnosticLog.append("Scheduled timer diagnostic email: $message")
                    }
                )
                Graph.diagnosticLog.append("Scheduled timer diagnostic email sent successfully for '$pairName'.")
                true
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val error = safeError(e)
                Graph.diagnosticLog.append("Scheduled timer diagnostic email failed for '$pairName': $error")
                throw e
            }
        }

    private fun emailConstraints(): Constraints = Constraints.Builder()
        .setRequiredNetworkType(androidx.work.NetworkType.CONNECTED)
        .build()

    /** Enqueue an immediate one-off sync via WorkManager (survives app close, shows a notification). */
    fun enqueueOneTime(pair: FolderPair) {
        logSchedule(
            "Manual sync requested immediately for '${pair.name}'; " +
                "timer-only network, charging, and device-idle requirements are not applied."
        )
        val request = OneTimeWorkRequestBuilder<SyncWorker>()
            .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
            .setInputData(workDataOf(
                SyncWorker.KEY_PAIR_ID to pair.id,
                SyncWorker.KEY_IS_SCHEDULED to false
            ))
            .build()
        val operation = WorkManager.getInstance(appContext)
            .enqueueUniqueWork(oneTimeName(pair.id), ExistingWorkPolicy.REPLACE, request)
        trackWorkOperation(operation, "One-time work for '${pair.name}'")
    }

    /** Register or cancel the schedule for a single pair, per its [FolderPair.scheduleMode]. */
    fun schedulePair(pair: FolderPair, preserveExistingSchedules: Boolean = false): List<Operation> {
        val wm = WorkManager.getInstance(appContext)
        val name = periodicName(pair.id)
        val connectionDescription = SyncNetworkPolicy.connectionDescription(pair)
        val operations = mutableListOf<Operation>()
        fun track(operation: Operation, description: String) {
            trackWorkOperation(operation, description)
            operations += operation
        }
        logSchedule(
            "Timer configuration checked for '${pair.name}': " +
                "enabled=${pair.enabled}, mode=${pair.scheduleMode}, intervalMinutes=${pair.scheduleMinutes}, " +
                "dailyTime=${pair.dailyHour.toString().padStart(2, '0')}:${pair.dailyMinute.toString().padStart(2, '0')}, " +
                "daysOfWeekMask=${pair.daysOfWeek}, network=$connectionDescription, " +
                "chargingRequired=${SyncRunConditionPolicy.requiresCharging(pair)}, " +
                "chargingAndScreenOffRequired=${pair.requireDeviceIdle}."
        )
        if (!pair.enabled) {
            track(wm.cancelUniqueWork(name), "Timer cancellation for disabled '${pair.name}'")
            return operations
        }
        when (pair.scheduleMode) {
            ScheduleMode.MANUAL ->
                track(wm.cancelUniqueWork(name), "Timer cancellation for manual-only '${pair.name}'")

            ScheduleMode.INTERVAL -> {
                if (pair.scheduleMinutes <= 0) {
                    track(
                        wm.cancelUniqueWork(name),
                        "Timer cancellation for unconfigured interval '${pair.name}'"
                    )
                    return operations
                }
                val minutes = SyncSchedulePolicy.intervalMinutes(pair.scheduleMinutes)
                val request = PeriodicWorkRequestBuilder<SyncWorker>(minutes, TimeUnit.MINUTES)
                    .setConstraints(constraintsFor(pair))
                    .addTag(SCHEDULED_WORK_TAG)
                    .setInputData(workDataOf(
                        SyncWorker.KEY_PAIR_ID to pair.id,
                        SyncWorker.KEY_IS_SCHEDULED to true
                    ))
                    .build()
                logSchedule(
                    "Interval timer set requested for '${pair.name}': " +
                        "workId=${request.id}, every $minutes minutes; " +
                        "network=$connectionDescription, " +
                        "chargingRequired=${SyncRunConditionPolicy.requiresCharging(pair)}, " +
                        "chargingAndScreenOffRequired=${pair.requireDeviceIdle}."
                )
                val operation = wm.enqueueUniquePeriodicWork(
                    name,
                    SyncSchedulePolicy.intervalWorkPolicy(preserveExistingSchedules),
                    request
                )
                track(operation, "Interval timer for '${pair.name}'")
            }

            ScheduleMode.DAILY -> {
                val delay = nextDailyDelayMillis(pair)
                if (delay == null) {
                    track(
                        wm.cancelUniqueWork(name),
                        "Timer cancellation because no daily run is configured for '${pair.name}'"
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
                val policy = SyncSchedulePolicy.dailyWorkPolicy(preserveExistingSchedules)
                logSchedule(
                    "Daily timer set requested for '${pair.name}' for " +
                        "${formatTimestamp(System.currentTimeMillis() + delay)} (delay=${TimeUnit.MILLISECONDS.toMinutes(delay)} minutes); " +
                        "workId=${request.id}, dailyTime=" +
                        "${pair.dailyHour.toString().padStart(2, '0')}:${pair.dailyMinute.toString().padStart(2, '0')}, " +
                        "daysOfWeekMask=${pair.daysOfWeek}, policy=$policy, network=$connectionDescription, " +
                        "chargingRequired=${SyncRunConditionPolicy.requiresCharging(pair)}, " +
                        "chargingAndScreenOffRequired=${pair.requireDeviceIdle}."
                )
                val operation = wm.enqueueUniqueWork(
                    name,
                    policy,
                    request
                )
                track(operation, "Daily timer for '${pair.name}'")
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
        runCatching { Graph.diagnosticLog.appendSummary("SyncManager: $message") }
    }

    /** Provides the constraints for result required by the sync manager component. */
    private fun constraintsFor(pair: FolderPair): Constraints {
        return Constraints.Builder()
            .setRequiredNetworkType(SyncNetworkPolicy.requiredNetworkType(pair))
            .setRequiresCharging(SyncRunConditionPolicy.requiresCharging(pair))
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
    suspend fun rescheduleAll(preserveExistingSchedules: Boolean = false) = withContext(Dispatchers.IO) {
        val workManager = WorkManager.getInstance(appContext)
        db.folderPairDao().getAll().forEach { pair ->
            var preservePairSchedule = preserveExistingSchedules
            if (preserveExistingSchedules && SyncScheduleRegistrationPolicy.isExpected(pair)) {
                val existingWorkInfos = workManager.getWorkInfosForUniqueWork(periodicName(pair.id)).get()
                val existingStates = existingWorkInfos.map { it.state }
                val hasLegacyDeviceIdleConstraint = existingWorkInfos.any { info ->
                    SyncSchedulePolicy.hasActiveSchedule(listOf(info.state)) && info.constraints.requiresDeviceIdle()
                }
                if (SyncSchedulePolicy.shouldPreserveExistingSchedule(
                        preserveExistingSchedules,
                        existingStates,
                        hasLegacyDeviceIdleConstraint
                    )
                ) {
                    logSchedule("Startup preserved existing timer work for '${pair.name}'.")
                    return@forEach
                }
                if (hasLegacyDeviceIdleConstraint) {
                    preservePairSchedule = false
                    logSchedule("Replacing legacy Doze-constrained timer work for '${pair.name}'.")
                }
            }
            schedulePair(pair, preservePairSchedule).forEach { it.result.get() }
        }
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
    suspend fun cancelSync(pairId: Long) = withContext(Dispatchers.IO) {
        val wm = WorkManager.getInstance(appContext)
        wm.cancelUniqueWork(oneTimeName(pairId)).result.get()
        wm.cancelUniqueWork(periodicName(pairId)).result.get()
        db.folderPairDao().getById(pairId)?.let { pair ->
            schedulePair(pair).forEach { it.result.get() }
        }
    }

    /** Provides the periodic name result required by the sync manager component. */
    private fun periodicName(id: Long) = "sync_$id"
    /** Produces one time name for the sync workflow. */
    private fun oneTimeName(id: Long) = "syncnow_$id"

    private companion object {
        const val SCHEDULED_WORK_TAG = "opensync_scheduled_sync"
        const val EMAIL_RETRY_DELAY_SECONDS = 30L
        val DIRECT_EXECUTOR = Executor { command -> command.run() }
    }

}
