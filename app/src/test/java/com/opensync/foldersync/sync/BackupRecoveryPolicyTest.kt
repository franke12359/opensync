package com.opensync.foldersync.sync

import com.opensync.foldersync.data.SYNC_LOG_STATE_INTERRUPTED
import com.opensync.foldersync.data.SYNC_LOG_STATE_RUNNING
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BackupRecoveryPolicyTest {

    @Test
    fun aRunningBackupIsStalledOnlyAfterMoreThanFiveMinutesWithoutActivity() {
        val now = 1_000_000L

        assertFalse(
            BackupRecoveryPolicy.isStalled(
                SYNC_LOG_STATE_RUNNING,
                now - BackupRecoveryPolicy.STALE_AFTER_MILLIS,
                now
            )
        )
        assertTrue(
            BackupRecoveryPolicy.isStalled(
                SYNC_LOG_STATE_RUNNING,
                now - BackupRecoveryPolicy.STALE_AFTER_MILLIS - 1,
                now
            )
        )
    }

    @Test
    fun intentionalInterruptionIsStillEligibleForResume() {
        assertFalse(
            BackupRecoveryPolicy.isStalled(
                SYNC_LOG_STATE_INTERRUPTED,
                lastActivityTime = 1L,
                now = 1_000_000L
            )
        )
    }

    @Test
    fun missingOrFutureActivityTimestampIsNotTreatedAsStalled() {
        val now = 1_000_000L

        assertFalse(BackupRecoveryPolicy.isStalled(SYNC_LOG_STATE_RUNNING, 0L, now))
        assertFalse(BackupRecoveryPolicy.isStalled(SYNC_LOG_STATE_RUNNING, now + 1, now))
    }
}