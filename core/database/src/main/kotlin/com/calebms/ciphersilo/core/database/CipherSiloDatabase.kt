package com.calebms.ciphersilo.core.database

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

@Database(
    entities = [
        FolderEntity::class,
        FileEntity::class,
        BackupRuleEntity::class,
        TransferQueueEntity::class,
        UsageLedgerEntity::class,
        PendingJournalOpEntity::class,
        SyncWatermarkEntity::class,
        DeviceProfileEntity::class
    ],
    version = 4,
    exportSchema = true
)
abstract class CipherSiloDatabase : RoomDatabase() {
    abstract fun folderDao(): FolderDao
    abstract fun fileDao(): FileDao
    abstract fun backupRuleDao(): BackupRuleDao
    abstract fun transferQueueDao(): TransferQueueDao
    abstract fun usageLedgerDao(): UsageLedgerDao
    abstract fun pendingJournalOpDao(): PendingJournalOpDao
    abstract fun syncWatermarkDao(): SyncWatermarkDao
    abstract fun deviceProfileDao(): DeviceProfileDao

    companion object {
        const val DB_NAME = "ciphersilo_vault.db"

        val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE transfer_queue ADD COLUMN displayName TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE transfer_queue ADD COLUMN mimeType TEXT NOT NULL DEFAULT ''")
            }
        }

        val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE files ADD COLUMN hasThumbnail INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE files ADD COLUMN thumbEncryptedSizeBytes INTEGER")
            }
        }

        val MIGRATION_3_4 = object : Migration(3, 4) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE devices ADD COLUMN platform TEXT NOT NULL DEFAULT 'Android'")
                db.execSQL("ALTER TABLE devices ADD COLUMN firstConnectedAt INTEGER NOT NULL DEFAULT 0")
            }
        }

        fun create(context: Context): CipherSiloDatabase =
            Room.databaseBuilder(
                context.applicationContext,
                CipherSiloDatabase::class.java,
                DB_NAME
            )
                .addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4)
                .build()
    }
}
