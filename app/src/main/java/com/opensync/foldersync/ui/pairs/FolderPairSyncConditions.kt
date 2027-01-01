package com.opensync.foldersync.ui.pairs

import com.opensync.foldersync.data.FolderPair
import com.opensync.foldersync.data.ScheduleMode
import com.opensync.foldersync.data.Account
import com.opensync.foldersync.data.AccountType
import com.opensync.foldersync.util.PathUtil

/** Lists the configured or missing prerequisites that can keep a folder pair from running. */
internal object FolderPairSyncConditions {
    /** A single reason or prerequisite presented beneath a folder-pair card. */
    enum class Condition {
        AUTOMATIC_SYNC_DISABLED,
        MANUAL_ONLY,
        LOCAL_FOLDER_MISSING,
        REMOTE_ACCOUNT_MISSING,
        SHARED_STORAGE_PERMISSION_MISSING,
        INVALID_INTERVAL,
        NETWORK_REQUIRED,
        LAN_WIFI_REQUIRED,
        CHARGING_REQUIRED,
        DEVICE_IDLE_REQUIRED,
        NO_SCHEDULED_DAYS,
        SCHEDULED_RUN
    }

    /** Evaluates pair configuration and known account/storage state without guessing live connectivity. */
    fun evaluate(
        pair: FolderPair,
        accounts: Map<Long, Account>?,
        hasAllFilesAccess: Boolean,
        externalStorageRoot: String
    ): List<Condition> = buildList {
        if (pair.configuredLocalFolders.isEmpty()) add(Condition.LOCAL_FOLDER_MISSING)
        if (pair.remoteAccountId != null && accounts != null && pair.remoteAccountId !in accounts) {
            add(Condition.REMOTE_ACCOUNT_MISSING)
        }

        if (!hasAllFilesAccess && pairUsesSharedStorage(pair, accounts, externalStorageRoot)) {
            add(Condition.SHARED_STORAGE_PERMISSION_MISSING)
        }

        if (!pair.enabled) {
            add(Condition.AUTOMATIC_SYNC_DISABLED)
            return@buildList
        }

        when (pair.scheduleMode) {
            ScheduleMode.MANUAL -> add(Condition.MANUAL_ONLY)
            ScheduleMode.INTERVAL -> {
                if (pair.scheduleMinutes <= 0) {
                    add(Condition.INVALID_INTERVAL)
                    return@buildList
                }
                add(Condition.SCHEDULED_RUN)
                addScheduledConstraints(pair)
            }
            ScheduleMode.DAILY -> {
                if (pair.daysOfWeek != 0 && pair.daysOfWeek and 0b1111111 == 0) {
                    add(Condition.NO_SCHEDULED_DAYS)
                    return@buildList
                }
                add(Condition.SCHEDULED_RUN)
                addScheduledConstraints(pair)
            }
        }
    }

    /** Adds the constraints that WorkManager applies to scheduled work for this pair. */
    private fun MutableList<Condition>.addScheduledConstraints(pair: FolderPair) {
        if (pair.remoteAccountId != null) {
            add(if (pair.requireWifi) Condition.LAN_WIFI_REQUIRED else Condition.NETWORK_REQUIRED)
        }
        if (pair.requireCharging || pair.requireDeviceIdle) add(Condition.CHARGING_REQUIRED)
        if (pair.requireDeviceIdle) add(Condition.DEVICE_IDLE_REQUIRED)
    }

    /** Checks whether either locally accessed side is inside Android's shared external storage. */
    private fun pairUsesSharedStorage(
        pair: FolderPair,
        accounts: Map<Long, Account>?,
        externalStorageRoot: String
    ): Boolean {
        val roots = buildList {
            addAll(pair.configuredLocalFolders)
            val account = pair.remoteAccountId?.let { accounts?.get(it) }
            when {
                pair.remoteAccountId == null -> add(pair.remoteFolder)
                account?.type == AccountType.LOCAL -> add(PathUtil.join(account.basePath, pair.remoteFolder))
            }
        }
        val root = normalizePath(externalStorageRoot).trimEnd('/')
        if (root.isEmpty()) return false
        return roots.any { path ->
            val normalized = normalizePath(path)
            normalized == root || normalized.startsWith("$root/")
        }
    }

    /** Normalizes separators for safe path-prefix comparison without accessing the filesystem. */
    private fun normalizePath(path: String): String = path.replace('\\', '/').trimEnd('/')
}