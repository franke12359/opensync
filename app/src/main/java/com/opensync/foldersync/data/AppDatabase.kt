package com.opensync.foldersync.data

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.TypeConverters
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

@Database(
    entities = [Account::class, FolderPair::class, SyncLog::class, SyncStateEntry::class],
    version = 8,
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

        /** Builds the requested value from the supplied inputs. */
        fun build(context: Context): AppDatabase =
            Room.databaseBuilder(context, AppDatabase::class.java, "opensync.db")
                .addMigrations(MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5, MIGRATION_5_6, MIGRATION_6_7, MIGRATION_7_8)
                .fallbackToDestructiveMigration()
                .build()
    }
}
