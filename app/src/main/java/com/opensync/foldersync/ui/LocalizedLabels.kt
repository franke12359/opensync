package com.opensync.foldersync.ui

import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import com.opensync.foldersync.R
import com.opensync.foldersync.data.AccountType
import com.opensync.foldersync.data.ConflictRule
import com.opensync.foldersync.data.FolderPair
import com.opensync.foldersync.data.ScheduleMode
import com.opensync.foldersync.data.SyncDirection
import com.opensync.foldersync.data.SyncMode
import com.opensync.foldersync.files.SortBy

/** Resolves an account type to its translated display label. */
@Composable
internal fun accountTypeLabel(type: AccountType): String = stringResource(accountTypeLabelRes(type))

/** Maps an account type to the string resource used by the UI. */
internal fun accountTypeLabelRes(type: AccountType): Int = when (type) {
        AccountType.LOCAL -> R.string.local_device
        AccountType.FTP -> R.string.ftp
        AccountType.FTPS -> R.string.ftp_tls
        AccountType.SFTP -> R.string.sftp_ssh
        AccountType.WEBDAV -> R.string.account_type_webdav
        AccountType.SMB -> R.string.smb_windows_share
        AccountType.S3 -> R.string.s3_cloud
        AccountType.DROPBOX -> R.string.account_type_dropbox
        AccountType.ONEDRIVE -> R.string.account_type_onedrive
        AccountType.GOOGLE_DRIVE -> R.string.account_type_google_drive
    }

/** Resolves a sync direction to the active app language. */
@Composable
internal fun syncDirectionLabel(direction: SyncDirection): String = stringResource(
    when (direction) {
        SyncDirection.TO_REMOTE -> R.string.direction_to_remote
        SyncDirection.FROM_REMOTE -> R.string.direction_from_remote
        SyncDirection.TWO_WAY -> R.string.two_way
    }
)

/** Resolves a folder-pair operating mode to its translated display label. */
@Composable
internal fun syncModeLabel(mode: SyncMode): String = stringResource(
    when (mode) {
        SyncMode.BACKUP -> R.string.backup_mode
        SyncMode.RESTORE -> R.string.restore_mode
        SyncMode.TWO_WAY -> R.string.sync_two_way
        SyncMode.LEGACY -> R.string.previous_behavior
    }
)

/** Resolves a conflict policy to its translated display label. */
@Composable
internal fun conflictRuleLabel(rule: ConflictRule): String = stringResource(
    when (rule) {
        ConflictRule.NEWER_WINS -> R.string.newer_file_wins
        ConflictRule.LOCAL_WINS -> R.string.local_wins
        ConflictRule.REMOTE_WINS -> R.string.remote_wins
        ConflictRule.SKIP -> R.string.skip_conflicts
    }
)

/** Resolves a schedule mode to its translated display label. */
@Composable
internal fun scheduleModeLabel(mode: ScheduleMode): String = stringResource(
    when (mode) {
        ScheduleMode.MANUAL -> R.string.manual_only
        ScheduleMode.INTERVAL -> R.string.repeat_every
        ScheduleMode.DAILY -> R.string.daily_set_time
    }
)

/** Resolves a folder pair's configured schedule to a translated display label. */
@Composable
internal fun folderPairScheduleLabel(pair: FolderPair): String = when (pair.scheduleMode) {
    ScheduleMode.MANUAL -> stringResource(R.string.manual)
    ScheduleMode.INTERVAL ->
        if (pair.scheduleMinutes > 0) stringResource(R.string.every_minutes, pair.scheduleMinutes)
        else stringResource(R.string.manual)
    ScheduleMode.DAILY -> stringResource(
        R.string.daily_at,
        "%02d:%02d".format(pair.dailyHour, pair.dailyMinute),
        scheduleDaysSuffix(pair.daysOfWeek)
    )
}

/** Adds the selected weekdays to a daily schedule label when the schedule is not every day. */
@Composable
private fun scheduleDaysSuffix(mask: Int): String {
    if (mask == 0 || mask == 0b1111111) return ""
    val letters = listOf(
        stringResource(R.string.day_sunday_short),
        stringResource(R.string.day_monday_short),
        stringResource(R.string.day_tuesday_short),
        stringResource(R.string.day_wednesday_short),
        stringResource(R.string.day_thursday_short),
        stringResource(R.string.day_friday_short),
        stringResource(R.string.day_saturday_short)
    )
    val on = letters.filterIndexed { i, _ -> (mask shr i) and 1 == 1 }
    if (on.isEmpty()) return ""
    return " (${on.joinToString(", ")})"
}

/** Resolves a file sort field to its translated display label. */
@Composable
internal fun sortByLabel(sortBy: SortBy): String = stringResource(
    when (sortBy) {
        SortBy.NAME -> R.string.sort_name
        SortBy.SIZE -> R.string.sort_size
        SortBy.DATE -> R.string.sort_date
        SortBy.TYPE -> R.string.sort_type
    }
)