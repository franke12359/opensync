package com.opensync.foldersync.data

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.TypeConverters
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

@Database(
    entities = [
        Account::class, FolderPair::class, SyncLog::class, SyncStateEntry::class,
        DestinationSnapshotEntry::class, DestinationSnapshotMeta::class,
        SyncSourceSnapshotEntry::class, SyncSourceSnapshotMeta::class
    ],
    version = 18,
    exportSchema = false
)
@TypeConverters(Converters::class)
abstract class AppDatabase : RoomDatabase() {
    /** Produces account dao for the app database workflow. */
    abstract fun accountDao(): AccountDao
    /** Produces folder pair dao for the app database workflow. */
    abstract fun folderPairDao(): FolderPairDao
    /** Synchronizes log dao with the configured data source. */
    abstract fun syncLogDao(): SyncLogDao
    /** Synchronizes state dao with the configured data source. */
    abstract fun syncStateDao(): SyncStateDao
    /** Provides the cached destination listing used to avoid repeated scans. */
    abstract fun destinationSnapshotDao(): DestinationSnapshotDao
    /** Provides successful local-source snapshots used to avoid unchanged remote syncs. */
    abstract fun syncSourceSnapshotDao(): SyncSourceSnapshotDao

    companion object {
        /** Adds time-of-day scheduling columns; keeps existing interval pairs working. */
        private val MIGRATION_2_3 = object : Migration(2, 3) {
            /** Produces migrate for the app database workflow. */
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE folder_pairs ADD COLUMN scheduleMode TEXT NOT NULL DEFAULT 'MANUAL'")
                db.execSQL("ALTER TABLE folder_pairs ADD COLUMN dailyHour INTEGER NOT NULL DEFAULT 2")
                db.execSQL("ALTER TABLE folder_pairs ADD COLUMN dailyMinute INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE folder_pairs ADD COLUMN daysOfWeek INTEGER NOT NULL DEFAULT 127")
                db.execSQL("UPDATE folder_pairs SET scheduleMode = 'INTERVAL' WHERE scheduleMinutes > 0")
            }
        }

        private val MIGRATION_3_4 = object : Migration(3, 4) {
            /** Produces migrate for the app database workflow. */
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE accounts ADD COLUMN sshHostKeyFingerprint TEXT NOT NULL DEFAULT ''")
            }
        }

        /** Existing pairs keep their previous direction until the user chooses a new mode. */
        private val MIGRATION_4_5 = object : Migration(4, 5) {
            /** Produces migrate for the app database workflow. */
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE folder_pairs ADD COLUMN syncMode TEXT NOT NULL DEFAULT 'LEGACY'")
            }
        }

        private val MIGRATION_5_6 = object : Migration(5, 6) {
            /** Produces migrate for the app database workflow. */
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE sync_logs ADD COLUMN state TEXT NOT NULL DEFAULT 'COMPLETE'")
                db.execSQL("ALTER TABLE sync_logs ADD COLUMN details TEXT NOT NULL DEFAULT ''")
            }
        }

        /** Adds a persistent heartbeat for detecting abandoned backup runs. */
        private val MIGRATION_6_7 = object : Migration(6, 7) {
            /** Migrates existing logs without discarding their history. */
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE sync_logs ADD COLUMN lastActivityTime INTEGER NOT NULL DEFAULT 0")
                db.execSQL("UPDATE sync_logs SET lastActivityTime = CASE WHEN endTime > startTime THEN endTime ELSE startTime END")
            }
        }

        /** Keeps existing pairs on the previous behavior of versioning replaced destination files. */
        private val MIGRATION_7_8 = object : Migration(7, 8) {
            /** Adds the destination versioning preference with a backwards-compatible default. */
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE folder_pairs ADD COLUMN versionExistingFiles INTEGER NOT NULL DEFAULT 1")
            }
        }

        /** Adds scanned file counts and the trigger type to folder-pair status and sync logs. */
        private val MIGRATION_8_9 = object : Migration(8, 9) {
            /** Migrates existing rows while marking historical triggers as unknown. */
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE folder_pairs ADD COLUMN lastCheckedFiles INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE sync_logs ADD COLUMN filesChecked INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE sync_logs ADD COLUMN syncTrigger TEXT NOT NULL DEFAULT 'UNKNOWN'")
            }
        }

        /** Adds an optional Wi-Fi network name to scheduled folder pairs. */
        private val MIGRATION_9_10 = object : Migration(9, 10) {
            /** Preserves existing pairs without restricting them to a named Wi-Fi network. */
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE folder_pairs ADD COLUMN wifiSsid TEXT NOT NULL DEFAULT ''")
            }
        }

        /** Stores destination names and timestamps for successful outgoing syncs. */
        private val MIGRATION_10_11 = object : Migration(10, 11) {
            /** Creates empty snapshot tables without changing existing pair or sync data. */
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS destination_snapshot_entries (" +
                        "pairId INTEGER NOT NULL, relPath TEXT NOT NULL, isDirectory INTEGER NOT NULL, " +
                        "size INTEGER NOT NULL, modifiedTime INTEGER NOT NULL, " +
                        "modifiedTimeHasTimeOfDay INTEGER NOT NULL, " +
                        "PRIMARY KEY(pairId, relPath))"
                )
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS destination_snapshot_meta (" +
                        "pairId INTEGER NOT NULL, configKey TEXT NOT NULL, PRIMARY KEY(pairId))"
                )
            }
        }

        /** Removes the retired Wi-Fi-name scheduling options without discarding folder-pair data. */
        private val MIGRATION_11_12 = object : Migration(11, 12) {
            /** Rebuilds the pair table because SQLite column dropping is not available on all supported devices. */
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE folder_pairs_new (" +
                        "id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                        "name TEXT NOT NULL, localFolder TEXT NOT NULL, remoteAccountId INTEGER, " +
                        "remoteFolder TEXT NOT NULL, syncMode TEXT NOT NULL, direction TEXT NOT NULL, " +
                        "conflictRule TEXT NOT NULL, versionExistingFiles INTEGER NOT NULL DEFAULT 1, " +
                        "deleteOrphans INTEGER NOT NULL, includeSubfolders INTEGER NOT NULL, " +
                        "includeFilter TEXT NOT NULL, excludeFilter TEXT NOT NULL, scheduleMode TEXT NOT NULL, " +
                        "scheduleMinutes INTEGER NOT NULL, dailyHour INTEGER NOT NULL, dailyMinute INTEGER NOT NULL, " +
                        "daysOfWeek INTEGER NOT NULL, requireCharging INTEGER NOT NULL, enabled INTEGER NOT NULL, " +
                        "lastSyncTime INTEGER NOT NULL, lastStatus TEXT NOT NULL, " +
                        "lastCheckedFiles INTEGER NOT NULL DEFAULT 0)"
                )
                db.execSQL(
                    "INSERT INTO folder_pairs_new (id, name, localFolder, remoteAccountId, remoteFolder, " +
                        "syncMode, direction, conflictRule, versionExistingFiles, deleteOrphans, includeSubfolders, " +
                        "includeFilter, excludeFilter, scheduleMode, scheduleMinutes, dailyHour, dailyMinute, " +
                        "daysOfWeek, requireCharging, enabled, lastSyncTime, lastStatus, lastCheckedFiles) " +
                        "SELECT id, name, localFolder, remoteAccountId, remoteFolder, syncMode, direction, " +
                        "conflictRule, versionExistingFiles, deleteOrphans, includeSubfolders, includeFilter, " +
                        "excludeFilter, scheduleMode, scheduleMinutes, dailyHour, dailyMinute, daysOfWeek, " +
                        "requireCharging, enabled, lastSyncTime, lastStatus, lastCheckedFiles FROM folder_pairs"
                )
                db.execSQL("DROP TABLE folder_pairs")
                db.execSQL("ALTER TABLE folder_pairs_new RENAME TO folder_pairs")
            }
        }

        /** Restores the unmetered-network option and adds optional extra local source folders. */
        private val MIGRATION_12_13 = object : Migration(12, 13) {
            /** Keeps existing source paths and defaults older schedules to LAN/Wi-Fi only. */
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE folder_pairs ADD COLUMN requireWifi INTEGER NOT NULL DEFAULT 1")
                db.execSQL("ALTER TABLE folder_pairs ADD COLUMN additionalLocalFolders TEXT NOT NULL DEFAULT '[]'")
            }
        }

        /** Adds IPSec VPN connection support columns to accounts. */
        private val MIGRATION_13_14 = object : Migration(13, 14) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE accounts ADD COLUMN useVpn INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE accounts ADD COLUMN vpnType TEXT NOT NULL DEFAULT 'IPSEC_XAUTH_PSK'")
                db.execSQL("ALTER TABLE accounts ADD COLUMN vpnServer TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE accounts ADD COLUMN vpnIpsecIdentifier TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE accounts ADD COLUMN vpnPskEnc TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE accounts ADD COLUMN vpnUsername TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE accounts ADD COLUMN vpnPasswordEnc TEXT NOT NULL DEFAULT ''")
            }
        }

        /** Adds the selected official WireGuard tunnel name to remote accounts. */
        private val MIGRATION_14_15 = object : Migration(14, 15) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE accounts ADD COLUMN wireGuardTunnelName TEXT NOT NULL DEFAULT ''")
            }
        }

        /** Adds the optional device-idle constraint to each folder-pair schedule. */
        private val MIGRATION_15_16 = object : Migration(15, 16) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE folder_pairs ADD COLUMN requireDeviceIdle INTEGER NOT NULL DEFAULT 0")
            }
        }

        /** Adds the option to omit dot-prefixed entries from a folder-pair sync. */
        private val MIGRATION_16_17 = object : Migration(16, 17) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE folder_pairs ADD COLUMN ignoreDotFiles INTEGER NOT NULL DEFAULT 0")
            }
        }

        /** Stores local-source metadata only after a successful unidirectional sync. */
        private val MIGRATION_17_18 = object : Migration(17, 18) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS sync_source_snapshot_entries (" +
                        "pairId INTEGER NOT NULL, relPath TEXT NOT NULL, isDirectory INTEGER NOT NULL, " +
                        "size INTEGER NOT NULL, modifiedTime INTEGER NOT NULL, PRIMARY KEY(pairId, relPath))"
                )
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS sync_source_snapshot_meta (" +
                        "pairId INTEGER NOT NULL, configKey TEXT NOT NULL, PRIMARY KEY(pairId))"
                )
            }
        }

        /** Builds the requested value from the supplied inputs. */
        fun build(context: Context): AppDatabase =
            Room.databaseBuilder(context, AppDatabase::class.java, "opensync.db")
                .addMigrations(
                    MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5, MIGRATION_5_6,
                    MIGRATION_6_7, MIGRATION_7_8, MIGRATION_8_9, MIGRATION_9_10, MIGRATION_10_11,
                    MIGRATION_11_12, MIGRATION_12_13, MIGRATION_13_14, MIGRATION_14_15, MIGRATION_15_16,
                    MIGRATION_16_17, MIGRATION_17_18
                )
                .fallbackToDestructiveMigration(dropAllTables = true)
                .build()
    }
}
