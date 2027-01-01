package com.opensync.foldersync.sync

import android.content.Context
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.SystemClock
import android.util.Log
import androidx.core.app.NotificationManagerCompat
import androidx.work.CoroutineWorker
import androidx.work.ForegroundInfo
import androidx.work.WorkerParameters
import android.annotation.SuppressLint
import com.opensync.foldersync.Graph
import com.opensync.foldersync.Notifications
import com.opensync.foldersync.backup.BackupEmailPolicy
import com.opensync.foldersync.data.FolderPair
import com.opensync.foldersync.data.ScheduleMode
import com.opensync.foldersync.data.SyncMode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean

/** Background worker that runs a single folder pair's sync with a progress notification. */
class SyncWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {
    @Volatile private var runningPair: FolderPair? = null

    /** Provides the do work result required by the sync worker component. */
    @SuppressLint("MissingPermission")
    override suspend fun doWork(): Result {
        val pairId = inputData.getLong(KEY_PAIR_ID, -1L)
        val isScheduled = inputData.getBoolean(KEY_IS_SCHEDULED, true)
        var pairName = "unknown folder pair"
        var completion = "no final result was produced"
        var synchronizationStarted = false
        var synchronizationCompleted = false
        var syncLogId: Long? = null
        var rejectedForConcurrentRun = false
        var watchdogStartedAt: Long? = null
        var idleWakeMonitor: DeviceIdleWakeMonitor? = null
        val idleWakeDetected = AtomicBoolean(false)
        var lastConditionCheckMillis = 0L
        var cachedConditionFailure: String? = null
        fun currentRunConditionFailure(force: Boolean = false): String? {
            if (!isScheduled) return null
            if (idleWakeDetected.get()) return SyncRunConditionPolicy.IDLE_CONDITION_FAILURE_REASON
            val now = SystemClock.elapsedRealtime()
            if (force || now - lastConditionCheckMillis >= CONDITION_CHECK_INTERVAL_MILLIS) {
                lastConditionCheckMillis = now
                cachedConditionFailure = runningPair?.let { pair ->
                    SyncRunConditionChecker.failureReason(applicationContext, pair)
                }
            }
            return cachedConditionFailure
        }
        recordDecision(
            "${if (isScheduled) "Timer" else "One-time work"} event received: " +
                "workId=$id, attempt=$runAttemptCount."
        )
        try {
            if (pairId < 0) {
                recordDecision("Checking action: rejected because the folder pair is invalid.")
                completion = "rejected: invalid folder pair configuration"
                recordDecision("Background action rejected: invalid folder pair.")
                return Result.failure()
            }

            val pair = Graph.database.folderPairDao().getById(pairId)
            pairName = pair?.name ?: "unknown folder pair"
            val connectionDescription = pair?.let(SyncNetworkPolicy::connectionDescription) ?: "unavailable"
            recordDecision(
                "Checking sync action for '$pairName': " +
                    "exists=${pair != null}, enabled=${pair?.enabled}, scheduleMode=${pair?.scheduleMode}, " +
                    "intervalMinutes=${pair?.scheduleMinutes}, dailyTime=${pair?.dailyHour?.toString()?.padStart(2, '0')}:" +
                    "${pair?.dailyMinute?.toString()?.padStart(2, '0')}, daysOfWeekMask=${pair?.daysOfWeek}, " +
                    "network=$connectionDescription, " +
                    "chargingRequired=${pair?.let { it.requireCharging || it.requireDeviceIdle } == true}, " +
                    "chargingAndScreenOffRequired=${pair?.requireDeviceIdle}."
            )
            if (isScheduled) {
                recordDecision(
                    "WorkManager dispatched scheduled work for '$pairName'; " +
                        "all WorkManager constraints were satisfied at dispatch, " +
                        "network=$connectionDescription, " +
                        "chargingRequired=${pair?.let { it.requireCharging || it.requireDeviceIdle } == true}, " +
                        "chargingAndScreenOffRequired=${pair?.requireDeviceIdle}."
                )
            } else {
                recordDecision(
                    "Manual run for '$pairName' bypasses timer-only " +
                        "network, charging, and device-idle conditions."
                )
            }
            val rejectionReason = ScheduledSyncPolicy.rejectionReason(pair, isScheduled)
            if (rejectionReason != null) {
                recordDecision("Background action rejected for '$pairName': $rejectionReason.")
                rescheduleDaily(pairId)
                completion = "rejected: $rejectionReason"
                return Result.success()
            }
            val activePair = pair ?: run {
                completion = "rejected: folder pair no longer exists"
                recordDecision("Background action rejected: folder pair no longer exists.")
                return Result.failure()
            }
            runningPair = activePair
            pairName = activePair.name
            if (isScheduled && activePair.requireDeviceIdle) {
                idleWakeMonitor = DeviceIdleWakeMonitor(
                    applicationContext,
                    isScheduled = true,
                    idleRequired = true
                ) {
                    idleWakeDetected.set(true)
                    recordDecision(
                        "Required charging and screen-off condition ended for '$pairName'; " +
                            "the running sync will abort at its next condition check."
                    )
                }.also(DeviceIdleWakeMonitor::start)
            }
            recordDecision("Background action approved for '$pairName'; starting sync.")

            val anotherSyncRunning = isScheduled && Graph.syncManager.hasOtherRunningSync(pairId, id)
            if (ScheduledSyncPolicy.rejectConcurrentRun(isScheduled, anotherSyncRunning)) {
                rejectedForConcurrentRun = true
                completion = "failed: timer event overlapped another running sync for '$pairName'"
                recordDecision("ERROR: $completion; no synchronization was started.")
                return Result.failure()
            }

            val initialConditionFailure = currentRunConditionFailure(force = true)
            if (initialConditionFailure != null) {
                if (SyncRunConditionPolicy.shouldDeferForIdleCondition(isScheduled, initialConditionFailure)) {
                    completion = "deferred: waiting for charging with the screen off"
                    recordDecision(
                        "Timer for '$pairName' deferred because the device is not both charging and screen-off; " +
                            "WorkManager will retry when the condition is checked again."
                    )
                    return Result.retry()
                }
                completion = "failed: ${SyncRunConditionException.MESSAGE_PREFIX}$initialConditionFailure"
                recordDecision("ERROR: $completion; no synchronization was started.")
                rescheduleDaily(pairId)
                return Result.failure()
            }

            val notifId = Notifications.PROGRESS_ID_BASE + pairId.toInt()
            runCatching { setForeground(foregroundInfo(notifId, "Preparing…", 0, 0, true)) }

            val progress = object : SyncEngine.Progress {
                override fun phase(message: String) {
                    val notif = Notifications.progress(
                        applicationContext, "Syncing", message, true, 0, 0
                    )
                    runCatching { NotificationManagerCompat.from(applicationContext).notify(notifId, notif) }
                }

                override fun update(message: String, done: Int, total: Int) {
                    val notif = Notifications.progress(
                        applicationContext, "Syncing", message, total == 0, total, done
                    )
                    runCatching { NotificationManagerCompat.from(applicationContext).notify(notifId, notif) }
                }

                override fun warning(message: String) {
                    val warningId = Notifications.WARNING_ID_BASE + pairId.toInt()
                    val notification = Notifications.warning(applicationContext, message)
                    runCatching {
                        NotificationManagerCompat.from(applicationContext).notify(warningId, notification)
                    }
                }
            }

            return try {
                if (isScheduled) {
                    val (previousStart, startedAt) = SyncRunInterruptionWatchdog.markStarted(
                        applicationContext,
                        id
                    )
                    watchdogStartedAt = startedAt
                    if (ScheduledSyncPolicy.shouldResumeInterruptedRetry(isScheduled, previousStart)) {
                        recordDecision(
                            "Restarting scheduled sync after the previous worker stopped unexpectedly; " +
                                "workId=$id, previousStartedAt=$previousStart."
                        )
                    }
                    SyncRunInterruptionWatchdog.enqueue(applicationContext, id, pairId, startedAt)
                    recordDecision("Scheduled sync interruption watchdog registered for workId=$id.")
                }
                synchronizationStarted = true
                val syncLog = Graph.syncManager.syncNow(
                    pairId = pairId,
                    progress = progress,
                    isScheduled = isScheduled,
                    isCancelled = {
                        currentRunConditionFailure(force = isStopped)?.let { reason ->
                            throw SyncRunConditionException(reason)
                        }
                        isStopped
                    }
                )
                syncLogId = syncLog.id
                synchronizationCompleted = true
                rescheduleDaily(pairId)
                if (syncLog.success) {
                    recordDecision("Background action executed successfully for '$pairName'.")
                    completion = "sync executed successfully"
                    Result.success()
                } else if (SyncRunConditionException.isFailureMessage(syncLog.message)) {
                    completion = "failed: ${syncLog.message}"
                    recordDecision("ERROR: background action failed for '$pairName': ${syncLog.message}")
                    Result.failure()
                } else {
                    completion = "failed: ${syncLog.message}"
                    recordDecision("ERROR: background sync failed for '$pairName': ${syncLog.message}")
                    Result.success()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val error = SyncFailureDetails.describe(e)
                recordDecision(
                    "ERROR: Sync startup or execution failed for '$pairName': $error"
                )
                rescheduleDaily(pairId)
                completion = "failed: $error"
                Result.success()
            } finally {
                runCatching { NotificationManagerCompat.from(applicationContext).cancel(notifId) }
            }
        } catch (e: CancellationException) {
            val conditionFailure = if (runningPair != null) currentRunConditionFailure(force = true) else null
            if (conditionFailure != null) {
                completion = "failed: ${SyncRunConditionException.MESSAGE_PREFIX}$conditionFailure"
                recordDecision("ERROR: $completion; the running sync was aborted.")
                withContext(NonCancellable) { rescheduleDaily(pairId) }
            } else {
                completion = "cancelled: ${e.message ?: "worker stopped"}"
            }
            throw e
        } catch (e: Exception) {
            val detailedError = SyncFailureDetails.describe(e)
            completion = "failed before completion: $detailedError"
            recordDecision("ERROR: Background worker failed before sync completion for '$pairName': $detailedError")
            throw e
        } finally {
            runCatching { idleWakeMonitor?.close() }
            val eventSummary = "${if (isScheduled) "Timer" else "One-time work"} event ended: " +
                "workId=$id, pair='$pairName', status=$completion."
            recordDecision(eventSummary)
            val backupFailureReportQueued = synchronizationCompleted &&
                runningPair?.syncMode == SyncMode.BACKUP && completion.startsWith("failed:")
            val interruptedScheduledRun = SyncWorkerEmailPolicy.shouldQueueInterruptedRunEmail(
                isScheduled = isScheduled,
                completion = completion,
                backupFailureReportQueued = backupFailureReportQueued
            )
            if (rejectedForConcurrentRun || interruptedScheduledRun ||
                SyncWorkerEmailPolicy.shouldQueueNoSyncDiagnosticEmail(
                    isScheduled = isScheduled,
                    synchronizationStarted = synchronizationStarted,
                    completion = completion
                )
            ) {
                runCatching {
                    Graph.syncManager.enqueueScheduledDiagnosticLogEmail(
                        pairId = pairId,
                        pairName = pairName,
                        eventSummary = completion,
                        syncLogId = syncLogId
                    )
                }
                    .onFailure { error ->
                        runCatching {
                            Graph.diagnosticLog.append(
                                "Scheduled timer diagnostic email could not be queued: " +
                                    (error.message ?: error.javaClass.simpleName)
                            )
                        }
                    }
            }
            watchdogStartedAt?.let { startedAt ->
                runCatching { SyncRunInterruptionWatchdog.clear(applicationContext, id, startedAt) }
                runCatching { SyncRunInterruptionWatchdog.cancel(applicationContext, id) }
            }
        }
    }

    /** For daily-scheduled pairs, queue the next occurrence (one-time work does not auto-repeat). */
    private suspend fun rescheduleDaily(pairId: Long) {
        try {
            val pair = Graph.database.folderPairDao().getById(pairId)
            if (pair != null && pair.enabled && pair.scheduleMode == ScheduleMode.DAILY) {
                recordDecision("Re-arming the next daily timer for '${pair.name}'.")
                Graph.syncManager.schedulePair(pair)
            } else {
                recordDecision("No next daily timer needed for '${pair?.name ?: "unknown folder pair"}'.")
            }
        } catch (e: Exception) {
            recordDecision("Could not re-arm the daily timer for '${runningPair?.name ?: "unknown folder pair"}': ${e.message ?: e.javaClass.simpleName}")
        }
    }

    /** Writes a worker decision to Logcat and the app's persistent diagnostic history. */
    private fun recordDecision(message: String) {
        Log.i(TAG, message)
        runCatching { Graph.diagnosticLog.appendSummary("SyncWorker: $message") }
    }

    /** Provides the foreground info result required for expedited background work. */
    override suspend fun getForegroundInfo(): ForegroundInfo {
        val pairId = inputData.getLong(KEY_PAIR_ID, -1L)
        val notifId = if (pairId > 0) Notifications.PROGRESS_ID_BASE + pairId.toInt() else Notifications.PROGRESS_ID_BASE
        return foregroundInfo(notifId, "Preparing…", 0, 0, true)
    }

    /** Provides the foreground info result required by the sync worker component. */
    private fun foregroundInfo(
        notifId: Int, text: String, done: Int, total: Int, indeterminate: Boolean
    ): ForegroundInfo {
        val notif = Notifications.progress(applicationContext, "Syncing", text, indeterminate, total, done)
        return if (Build.VERSION.SDK_INT >= 34) {
            ForegroundInfo(notifId, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            ForegroundInfo(notifId, notif)
        }
    }

    companion object {
        private const val TAG = "SyncWorker"
        private const val CONDITION_CHECK_INTERVAL_MILLIS = 1_000L
        const val KEY_PAIR_ID = "pair_id"
        const val KEY_IS_SCHEDULED = "is_scheduled"
    }
}

internal object SyncFailureDetails {
    /** Formats the complete exception, cause, and suppressed-exception chain for diagnostics. */
    fun describe(error: Throwable): String = buildString {
        val seen = java.util.Collections.newSetFromMap(
            java.util.IdentityHashMap<Throwable, Boolean>()
        )

        fun appendThrowable(label: String, throwable: Throwable) {
            if (!seen.add(throwable)) {
                append("; ").append(label).append("circular exception reference")
                return
            }
            if (isNotEmpty()) append("; ")
            append(label)
                .append(throwable.javaClass.name)
                .append(": ")
                .append(throwable.message?.replace("\r", "\\r")?.replace("\n", "\\n") ?: "no message")
            throwable.suppressed.forEach { appendThrowable("suppressed: ", it) }
            throwable.cause?.let { appendThrowable("caused by ", it) }
        }

        appendThrowable("", error)
    }
}

internal object SyncWorkerEmailPolicy {
    fun shouldQueueNoSyncDiagnosticEmail(
        isScheduled: Boolean,
        synchronizationStarted: Boolean,
        completion: String
    ): Boolean = !completion.startsWith("cancelled:") &&
        !completion.startsWith("deferred:") &&
        BackupEmailPolicy.shouldSendNoSyncDiagnosticEmail(
            isScheduled = isScheduled,
            synchronizationStarted = synchronizationStarted
        )

    fun shouldQueueInterruptedRunEmail(
        isScheduled: Boolean,
        completion: String,
        backupFailureReportQueued: Boolean
    ): Boolean {
        val interrupted = completion.startsWith("failed:") ||
            completion.startsWith("failed before completion:")
        return isScheduled && interrupted && !backupFailureReportQueued
    }
}
