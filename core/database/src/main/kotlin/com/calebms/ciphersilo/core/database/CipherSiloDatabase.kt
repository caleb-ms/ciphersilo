package com.calebms.ciphersilo.core.database

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase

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
    version = 1,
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

        fun create(context: Context): CipherSiloDatabase =
            Room.databaseBuilder(
                context.applicationContext,
                CipherSiloDatabase::class.java,
                DB_NAME
            ).build()
    }
}
