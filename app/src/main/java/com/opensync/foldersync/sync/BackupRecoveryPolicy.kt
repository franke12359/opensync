package com.opensync.foldersync.sync

import com.opensync.foldersync.data.SYNC_LOG_STATE_RUNNING

/** Decides when an abandoned running backup should be discarded and started over. */
internal object BackupRecoveryPolicy {
    const val STALE_AFTER_MILLIS = 5 * 60 * 1000L

    /** Returns true only when a running backup has had no recorded activity for over five minutes. */
    fun isStalled(state: String, lastActivityTime: Long, now: Long): Boolean =
        state == SYNC_LOG_STATE_RUNNING &&
            lastActivityTime > 0 &&
            now - lastActivityTime > STALE_AFTER_MILLIS
}