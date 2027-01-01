package com.opensync.foldersync.data

import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.PrimaryKey
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

/** A record of a single completed (or failed) sync run, shown in the Sync log screen. */
@Entity(tableName = "sync_logs")
data class SyncLog(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val pairId: Long,
    val pairName: String,
    val startTime: Long,
    val endTime: Long,
    val success: Boolean,
    val filesCopied: Int,
    val filesDeleted: Int,
    val conflicts: Int,
    val bytesTransferred: Long,
    val message: String,
    val state: String = SYNC_LOG_STATE_COMPLETE,
    val details: String = "",
    @ColumnInfo(defaultValue = "0") val lastActivityTime: Long = 0,
    @ColumnInfo(defaultValue = "0") val filesChecked: Int = 0,
    @ColumnInfo(defaultValue = "'UNKNOWN'") val syncTrigger: String = SYNC_TRIGGER_UNKNOWN
)

const val SYNC_LOG_STATE_RUNNING = "RUNNING"
const val SYNC_LOG_STATE_INTERRUPTED = "INTERRUPTED"
const val SYNC_LOG_STATE_SUCCEEDED = "SUCCEEDED"
const val SYNC_LOG_STATE_FAILED = "FAILED"
const val SYNC_LOG_STATE_COMPLETE = "COMPLETE"
const val SYNC_TRIGGER_MANUAL = "MANUAL"
const val SYNC_TRIGGER_SCHEDULED = "SCHEDULED"
const val SYNC_TRIGGER_UNKNOWN = "UNKNOWN"

@Dao
interface SyncLogDao {
    /** Observes recent and exposes changes to the caller. */
    @Query("SELECT * FROM sync_logs ORDER BY CASE WHEN endTime = 0 THEN 1 ELSE 0 END DESC, endTime DESC, startTime DESC LIMIT :limit")
    fun observeRecent(limit: Int = 200): Flow<List<SyncLog>>

    /** Observes completed runs for one folder pair, ordered from newest to oldest. */
    @Query("SELECT * FROM sync_logs WHERE pairId = :pairId AND endTime > 0 ORDER BY endTime DESC, startTime DESC")
    fun observeForPair(pairId: Long): Flow<List<SyncLog>>

    /** Adds the value to the data store. */
    @Insert
    suspend fun insert(log: SyncLog): Long

    /** Returns the requested by id from the current data source. */
    @Query("SELECT * FROM sync_logs WHERE id = :id LIMIT 1")
    suspend fun getById(id: Long): SyncLog?

    /** Finds the matching resumable backup in the available data. */
    @Query("SELECT * FROM sync_logs WHERE pairId = :pairId AND state IN ('RUNNING', 'INTERRUPTED') ORDER BY startTime DESC LIMIT 1")
    suspend fun findResumableBackup(pairId: Long): SyncLog?

    /** Sanitizes any oversized details strings to prevent SQLite CursorWindow 2MB crashes. */
    @Query("UPDATE sync_logs SET details = '[... Log details truncated to 500 KB ...]' || char(10) || substr(details, -499900) WHERE length(details) > 500000")
    suspend fun sanitizeOversizedDetails(): Int

    /** Provides the append detail sync result required by the sync log component. */
    @Query("UPDATE sync_logs SET details = CASE WHEN details = '' AND length(:entry) <= 500000 THEN :entry WHEN details = '' THEN '[... Log truncated to 500 KB ...]' || char(10) || substr(:entry, -499900) WHEN length(details) + length(:entry) + 1 <= 500000 THEN details || char(10) || :entry ELSE '[... Log truncated to 500 KB ...]' || char(10) || substr(details || char(10) || :entry, -499900) END, lastActivityTime = :activityTime WHERE id = :id")
    fun appendDetailSync(id: Long, entry: String, activityTime: Long)

    /** Provides the record backup copy sync result required by the sync log component. */
    @Query("UPDATE sync_logs SET filesCopied = filesCopied + 1, bytesTransferred = bytesTransferred + :bytes, lastActivityTime = :activityTime WHERE id = :id")
    fun recordBackupCopySync(id: Long, bytes: Long, activityTime: Long)

    /** Refreshes the activity timestamp while a backup is making progress. */
    @Query("UPDATE sync_logs SET lastActivityTime = :activityTime WHERE id = :id AND state = 'RUNNING'")
    fun touchBackupSync(id: Long, activityTime: Long)

    /** Provides the finish backup result required by the sync log component. */
    @Query("UPDATE sync_logs SET state = :state, endTime = :endTime, lastActivityTime = :endTime, success = :success, filesCopied = :filesCopied, filesDeleted = :filesDeleted, conflicts = :conflicts, bytesTransferred = :bytesTransferred, message = :message, details = :details, filesChecked = :filesChecked, syncTrigger = :syncTrigger WHERE id = :id")
    suspend fun finishBackup(
        id: Long,
        state: String,
        endTime: Long,
        success: Boolean,
        filesCopied: Int,
        filesDeleted: Int,
        conflicts: Int,
        bytesTransferred: Long,
        message: String,
        details: String,
        filesChecked: Int,
        syncTrigger: String
    )

    /** Provides the mark backup running result required by the sync log component. */
    @Query("UPDATE sync_logs SET state = 'RUNNING', endTime = 0, lastActivityTime = :activityTime, message = 'Backup running', filesChecked = 0, syncTrigger = :syncTrigger WHERE id = :id")
    suspend fun markBackupRunning(id: Long, activityTime: Long, syncTrigger: String)

    /** Records the number of files scanned for an in-progress backup. */
    @Query("UPDATE sync_logs SET filesChecked = :filesChecked, lastActivityTime = :activityTime WHERE id = :id AND state = 'RUNNING'")
    fun recordBackupScannedFiles(id: Long, filesChecked: Int, activityTime: Long)

    /** Provides the mark backup interrupted result required by the sync log component. */
    @Query("UPDATE sync_logs SET state = 'INTERRUPTED', endTime = :endTime, lastActivityTime = :endTime, message = :message WHERE id = :id")
    suspend fun markBackupInterrupted(id: Long, endTime: Long, message: String)

    /** Clears the value from the current state. */
    @Query("DELETE FROM sync_logs WHERE state NOT IN ('RUNNING', 'INTERRUPTED')")
    suspend fun clear()

    /** Deletes one completed entry without removing an active or resumable backup. */
    @Query("DELETE FROM sync_logs WHERE id = :id AND state NOT IN ('RUNNING', 'INTERRUPTED')")
    suspend fun deleteCompletedById(id: Long): Int

    /** Clears for pair from the current state. */
    @Query("DELETE FROM sync_logs WHERE pairId = :pairId")
    suspend fun clearForPair(pairId: Long)

    /** Deletes expired completed entries while preserving resumable jobs. */
    @Query("DELETE FROM sync_logs WHERE state NOT IN ('RUNNING', 'INTERRUPTED') AND endTime > 0 AND endTime < :cutoff")
    suspend fun deleteExpiredBefore(cutoff: Long): Int
}
