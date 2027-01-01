package com.opensync.foldersync.ui.pairs

import com.opensync.foldersync.data.FolderPair
import com.opensync.foldersync.data.ScheduleMode
import com.opensync.foldersync.data.Account
import com.opensync.foldersync.data.AccountType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FolderPairSyncConditionsTest {
    private val externalRoot = "/storage/emulated/0"

    @Test
    fun disabledManualPairReportsDisabledAndMissingLocalFolder() {
        val conditions = FolderPairSyncConditions.evaluate(
            pair = FolderPair(name = "Pair", localFolder = "", enabled = false),
            accounts = emptyMap(),
            hasAllFilesAccess = true,
            externalStorageRoot = externalRoot
        )

        assertTrue(conditions.contains(FolderPairSyncConditions.Condition.AUTOMATIC_SYNC_DISABLED))
        assertTrue(conditions.contains(FolderPairSyncConditions.Condition.LOCAL_FOLDER_MISSING))
        assertFalse(conditions.contains(FolderPairSyncConditions.Condition.MANUAL_ONLY))
    }

    @Test
    fun scheduledRemotePairListsNetworkAndChargingRequirements() {
        val pair = FolderPair(
            name = "Pair",
            localFolder = "/storage/emulated/0/Source",
            remoteAccountId = 7,
            scheduleMode = ScheduleMode.INTERVAL,
            scheduleMinutes = 30,
            requireCharging = true,
            requireDeviceIdle = true
        )

        val conditions = FolderPairSyncConditions.evaluate(pair, mapOf(7L to Account(id = 7, name = "NAS", type = AccountType.SMB)), true, externalRoot)

        assertEquals(
            listOf(
                FolderPairSyncConditions.Condition.SCHEDULED_RUN,
                FolderPairSyncConditions.Condition.LAN_WIFI_REQUIRED,
                FolderPairSyncConditions.Condition.CHARGING_REQUIRED,
                FolderPairSyncConditions.Condition.DEVICE_IDLE_REQUIRED
            ),
            conditions
        )
    }

    @Test
    fun idleRequirementAlsoReportsChargingPrerequisite() {
        val pair = FolderPair(
            name = "Idle only",
            localFolder = "/private/source",
            scheduleMode = ScheduleMode.INTERVAL,
            scheduleMinutes = 30,
            requireDeviceIdle = true
        )

        val conditions = FolderPairSyncConditions.evaluate(pair, emptyMap(), true, externalRoot)

        assertTrue(conditions.contains(FolderPairSyncConditions.Condition.CHARGING_REQUIRED))
        assertTrue(conditions.contains(FolderPairSyncConditions.Condition.DEVICE_IDLE_REQUIRED))
    }

    @Test
    fun remotePairWithoutLanWifiRestrictionReportsOnlyNetworkRequirement() {
        val pair = FolderPair(
            name = "Pair",
            localFolder = "/private/source",
            remoteAccountId = 7,
            scheduleMode = ScheduleMode.INTERVAL,
            scheduleMinutes = 30,
            requireWifi = false
        )

        val conditions = FolderPairSyncConditions.evaluate(
            pair,
            mapOf(7L to Account(id = 7, name = "NAS", type = AccountType.SMB)),
            true,
            externalRoot
        )

        assertTrue(conditions.contains(FolderPairSyncConditions.Condition.NETWORK_REQUIRED))
        assertFalse(conditions.contains(FolderPairSyncConditions.Condition.LAN_WIFI_REQUIRED))
    }


    @Test
    fun missingAccountAndSharedStoragePermissionAreReportedOnlyWhenKnownToBeMissing() {
        val pair = FolderPair(
            name = "Pair",
            localFolder = "/storage/emulated/0/Source",
            remoteAccountId = 7,
            scheduleMode = ScheduleMode.MANUAL
        )

        val conditions = FolderPairSyncConditions.evaluate(pair, emptyMap(), false, externalRoot)

        assertTrue(conditions.contains(FolderPairSyncConditions.Condition.REMOTE_ACCOUNT_MISSING))
        assertTrue(conditions.contains(FolderPairSyncConditions.Condition.SHARED_STORAGE_PERMISSION_MISSING))
        assertFalse(
            FolderPairSyncConditions.evaluate(pair, null, false, externalRoot)
                .contains(FolderPairSyncConditions.Condition.REMOTE_ACCOUNT_MISSING)
        )
    }

    @Test
    fun intervalWithoutPositiveMinutesIsNotShownAsScheduled() {
        val pair = FolderPair(
            name = "Pair",
            localFolder = "/private/source",
            scheduleMode = ScheduleMode.INTERVAL,
            scheduleMinutes = 0
        )

        val conditions = FolderPairSyncConditions.evaluate(pair, emptyMap(), false, externalRoot)

        assertEquals(listOf(FolderPairSyncConditions.Condition.INVALID_INTERVAL), conditions)
    }

    @Test
    fun dailyPairWithNoValidWeekdayDoesNotClaimToBeScheduled() {
        val pair = FolderPair(
            name = "Pair",
            localFolder = "/private/source",
            scheduleMode = ScheduleMode.DAILY,
            daysOfWeek = 0b10000000
        )

        val conditions = FolderPairSyncConditions.evaluate(pair, emptyMap(), true, externalRoot)

        assertEquals(listOf(FolderPairSyncConditions.Condition.NO_SCHEDULED_DAYS), conditions)
    }

    @Test
    fun localPrivateFolderDoesNotRequireSharedStorageAccess() {
        val pair = FolderPair(name = "Pair", localFolder = "/data/user/0/app/files/source")

        val conditions = FolderPairSyncConditions.evaluate(pair, emptyMap(), false, externalRoot)

        assertFalse(conditions.contains(FolderPairSyncConditions.Condition.SHARED_STORAGE_PERMISSION_MISSING))
    }

    @Test
    fun localAccountRootIsCheckedForSharedStorageAccess() {
        val pair = FolderPair(
            name = "Pair",
            localFolder = "/data/user/0/app/files/source",
            remoteAccountId = 7,
            remoteFolder = "target"
        )
        val localAccount = Account(
            id = 7,
            name = "Local",
            type = AccountType.LOCAL,
            basePath = externalRoot
        )

        val conditions = FolderPairSyncConditions.evaluate(pair, mapOf(7L to localAccount), false, externalRoot)

        assertTrue(conditions.contains(FolderPairSyncConditions.Condition.SHARED_STORAGE_PERMISSION_MISSING))
    }
}