package com.opensync.foldersync.data

import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.Delete
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Update
import com.opensync.foldersync.util.PathUtil
import kotlinx.coroutines.flow.Flow
import java.io.File

enum class SyncDirection(val label: String) {
    TO_REMOTE("To remote (upload)"),
    FROM_REMOTE("From remote (download)"),
    TWO_WAY("Two-way")
}

enum class SyncMode(val label: String) {
    BACKUP("Backup (phone → remote)"),
    RESTORE("Restore (remote → phone)"),
    TWO_WAY("Synchronization (two-way)"),
    LEGACY("Previous behavior")
}

enum class ConflictRule(val label: String) {
    NEWER_WINS("Newer file wins"),
    LOCAL_WINS("Local wins"),
    REMOTE_WINS("Remote wins"),
    SKIP("Skip conflicts")
}

enum class ScheduleMode(val label: String) {
    MANUAL("Manual only"),
    INTERVAL("Repeat every…"),
    DAILY("Daily at a set time")
}

/**
 * A configured synchronization between a local device folder and a remote target.
 * When [remoteAccountId] is null, the "remote" side is another folder on the device
 * (local ↔ local sync) and [remoteFolder] is an absolute device path.
 */
@Entity(tableName = "folder_pairs")
data class FolderPair(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val name: String,
    val localFolder: String,
    @ColumnInfo(defaultValue = "'[]'") val additionalLocalFolders: List<String> = emptyList(),
    val remoteAccountId: Long? = null,
    val remoteFolder: String = "",
    val syncMode: SyncMode = SyncMode.TWO_WAY,
    val direction: SyncDirection = SyncDirection.TWO_WAY,
    val conflictRule: ConflictRule = ConflictRule.NEWER_WINS,
    @ColumnInfo(defaultValue = "1") val versionExistingFiles: Boolean = true,
    val deleteOrphans: Boolean = false,
    val includeSubfolders: Boolean = true,
    val includeFilter: String = "",
    val excludeFilter: String = "",
    val scheduleMode: ScheduleMode = ScheduleMode.MANUAL,
    val scheduleMinutes: Int = 0,
    /** DAILY: hour (0–23) and minute (0–59) of the daily run. */
    val dailyHour: Int = 2,
    val dailyMinute: Int = 0,
    /** DAILY: bitmask of allowed weekdays, bit i where i = Calendar.DAY_OF_WEEK - 1 (0=Sun … 6=Sat). 127 = every day. */
    val daysOfWeek: Int = 0b1111111,
    @ColumnInfo(defaultValue = "1") val requireWifi: Boolean = true,
    val requireCharging: Boolean = false,
    val enabled: Boolean = true,
    val lastSyncTime: Long = 0,
    val lastStatus: String = "",
    @ColumnInfo(defaultValue = "0") val lastCheckedFiles: Int = 0,
    @ColumnInfo(defaultValue = "0") val requireDeviceIdle: Boolean = false,
    @ColumnInfo(defaultValue = "0") val ignoreDotFiles: Boolean = false
) {
    /** The configured local source folders, with the original field kept for database compatibility. */
    val localFolders: List<String>
        get() = listOf(localFolder) + additionalLocalFolders

    /** Non-blank source paths used when building providers and checking folder-pair configuration. */
    val configuredLocalFolders: List<String>
        get() = localFolders
            .map(::canonicalLocalFolderPath)
            .filter(String::isNotBlank)
            .distinct()

    /** Returns a copy with blank and repeated source paths removed before persistence. */
    fun withDistinctLocalFolders(): FolderPair {
        val folders = configuredLocalFolders
        return copy(
            localFolder = folders.firstOrNull().orEmpty(),
            additionalLocalFolders = folders.drop(1)
        )
    }

    private fun canonicalLocalFolderPath(path: String): String {
        val normalized = PathUtil.normalize(path.trim())
        return if (normalized.isBlank()) normalized
        else runCatching { File(normalized).canonicalPath }.getOrDefault(normalized)
    }
}

@Dao
interface FolderPairDao {
    /** Observes all and exposes changes to the caller. */
    @Query("SELECT * FROM folder_pairs ORDER BY name COLLATE NOCASE")
    fun observeAll(): Flow<List<FolderPair>>

    /** Returns the requested scheduled from the current data source. */
    @Query("SELECT * FROM folder_pairs WHERE enabled = 1 AND scheduleMinutes > 0")
    suspend fun getScheduled(): List<FolderPair>

    /** Returns the requested all from the current data source. */
    @Query("SELECT * FROM folder_pairs")
    suspend fun getAll(): List<FolderPair>

    /** Returns the requested by id from the current data source. */
    @Query("SELECT * FROM folder_pairs WHERE id = :id")
    suspend fun getById(id: Long): FolderPair?

    /** Observes changes to by id and exposes them to the caller. */
    @Query("SELECT * FROM folder_pairs WHERE id = :id")
    fun observeById(id: Long): Flow<FolderPair?>

    /** Adds the value to the data store. */
    @Insert
    suspend fun insert(pair: FolderPair): Long

    /** Updates the value and publishes the resulting state. */
    @Update
    suspend fun update(pair: FolderPair)

    /** Deletes the item from the selected storage. */
    @Delete
    suspend fun delete(pair: FolderPair)

    /** Updates status and publishes the resulting state. */
    @Query("UPDATE folder_pairs SET lastSyncTime = :time, lastStatus = :status WHERE id = :id")
    suspend fun updateStatus(id: Long, time: Long, status: String)

    /** Updates the last status and scanned file count for the completed sync. */
    @Query("UPDATE folder_pairs SET lastSyncTime = :time, lastStatus = :status, lastCheckedFiles = :filesChecked WHERE id = :id")
    suspend fun updateStatusWithCheckedFiles(id: Long, time: Long, status: String, filesChecked: Int)
}
