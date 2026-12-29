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
import com.opensync.foldersync.update.AppPrefs
import kotlinx.coroutines.CancellationException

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
        var completion = "no final result was produced"
        var synchronizationStarted = false
        var rejectedForConcurrentRun = false
        var lastConditionCheckMillis = 0L
        var cachedConditionFailure: String? = null
        fun currentRunConditionFailure(force: Boolean = false): String? {
            if (!isScheduled) return null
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
                "workId=$id, pairId=$pairId, attempt=$runAttemptCount."
        )
        try {
            if (pairId < 0) {
                recordDecision("Checking action: rejected because the folder pair id is invalid ($pairId).")
                completion = "rejected: invalid folder pair id"
                recordDecision("Background action rejected: invalid folder pair id $pairId.")
                return Result.failure()
            }

            val pair = Graph.database.folderPairDao().getById(pairId)
            recordDecision(
                "Checking sync action for pair ${pair?.name ?: "<missing>"} (id=$pairId): " +
                    "exists=${pair != null}, enabled=${pair?.enabled}, scheduleMode=${pair?.scheduleMode}, " +
                    "intervalMinutes=${pair?.scheduleMinutes}, chargingRequired=${pair?.requireCharging}, " +
                    "networkRequired=${pair?.remoteAccountId != null}."
            )
            if (isScheduled) {
                recordDecision(
                    "WorkManager dispatched scheduled work for pair ${pair?.name ?: "<missing>"} (id=$pairId); " +
                        "chargingRequired=${pair?.requireCharging}, " +
                        "networkRequired=${pair?.remoteAccountId != null}."
                )
            }
            val rejectionReason = ScheduledSyncPolicy.rejectionReason(pair, isScheduled)
            if (rejectionReason != null) {
                recordDecision("Background action rejected for pair ${pair?.name ?: "id=$pairId"}: $rejectionReason.")
                rescheduleDaily(pairId)
                completion = "rejected: $rejectionReason"
                return Result.success()
            }
            val activePair = pair ?: run {
                completion = "rejected: folder pair no longer exists"
                recordDecision("Background action rejected: folder pair id=$pairId no longer exists.")
                return Result.failure()
            }
            runningPair = activePair
            recordDecision("Background action approved for pair ${activePair.name} (id=$pairId); starting sync.")

            val anotherSyncRunning = isScheduled && Graph.syncManager.hasOtherRunningSync(pairId, id)
            if (ScheduledSyncPolicy.rejectConcurrentRun(isScheduled, anotherSyncRunning)) {
                rejectedForConcurrentRun = true
                completion = "failed: timer event overlapped another running sync for pair '${activePair.name}' (id=$pairId)"
                recordDecision("ERROR: $completion; no synchronization was started.")
                return Result.failure()
            }

            val initialConditionFailure = currentRunConditionFailure(force = true)
            if (initialConditionFailure != null) {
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
                rescheduleDaily(pairId)
                if (syncLog.success) {
                    recordDecision("Background action executed successfully for pair ${activePair.name} (id=$pairId).")
                    completion = "sync executed successfully"
                    Result.success()
                } else if (SyncRunConditionException.isFailureMessage(syncLog.message)) {
                    completion = "failed: ${syncLog.message}"
                    recordDecision("ERROR: background action failed for pair ${activePair.name} (id=$pairId): ${syncLog.message}")
                    Result.failure()
                } else {
                    recordDecision("Background action completed with errors for pair ${activePair.name} (id=$pairId).")
                    completion = "sync failed; WorkManager retry suppressed"
                    Result.success()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // The failure is already recorded in the sync log; don't spin on retries.
                recordDecision(
                    "Background action failed for pair ${activePair.name} (id=$pairId): " +
                        (e.message ?: e.javaClass.simpleName)
                )
                rescheduleDaily(pairId)
                completion = "sync failed; WorkManager retry suppressed"
                Result.success()
            } finally {
                runCatching { NotificationManagerCompat.from(applicationContext).cancel(notifId) }
            }
        } catch (e: CancellationException) {
            val conditionFailure = runningPair?.let { activePair ->
                currentRunConditionFailure(force = true)
            }
            if (conditionFailure != null) {
                completion = "failed: ${SyncRunConditionException.MESSAGE_PREFIX}$conditionFailure"
                recordDecision("ERROR: $completion; the running sync was aborted.")
            } else {
                completion = "cancelled: ${e.message ?: "worker stopped"}"
            }
            throw e
        } catch (e: Exception) {
            completion = "failed before completion: ${e.message ?: e.javaClass.simpleName}"
            throw e
        } finally {
            val eventSummary = "${if (isScheduled) "Timer" else "One-time work"} event ended: " +
                "workId=$id, pairId=$pairId, status=$completion."
            recordDecision(eventSummary)
            runCatching { Graph.diagnosticLog.appendSummary("SyncWorker: $eventSummary") }
            val prefs = AppPrefs(applicationContext)
            if (rejectedForConcurrentRun) {
                runCatching { Graph.syncManager.sendScheduledDiagnosticLogEmail(pairId, completion) }
            } else if (BackupEmailPolicy.shouldSendNoSyncDiagnosticEmail(
                    isScheduled = isScheduled,
                    synchronizationStarted = synchronizationStarted,
                    conciseLogging = prefs.conciseDiagnosticLogging
                )
            ) {
                runCatching { Graph.syncManager.sendScheduledDiagnosticLogEmail(pairId, completion) }
            }
        }
    }

    /** For daily-scheduled pairs, queue the next occurrence (one-time work does not auto-repeat). */
    private suspend fun rescheduleDaily(pairId: Long) {
        try {
            val pair = Graph.database.folderPairDao().getById(pairId)
            if (pair != null && pair.enabled && pair.scheduleMode == ScheduleMode.DAILY) {
                recordDecision("Re-arming the next daily timer for pair ${pair.name} (id=$pairId).")
                Graph.syncManager.schedulePair(pair)
            } else {
                recordDecision("No next daily timer needed for pair id=$pairId.")
            }
        } catch (e: Exception) {
            recordDecision("Could not re-arm the daily timer for pair id=$pairId: ${e.message ?: e.javaClass.simpleName}")
        }
    }

    /** Writes a worker decision to Logcat and the app's persistent diagnostic history. */
    private fun recordDecision(message: String) {
        Log.i(TAG, message)
        runCatching { Graph.diagnosticLog.append("SyncWorker: $message") }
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
