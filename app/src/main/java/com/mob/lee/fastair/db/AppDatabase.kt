package com.mob.lee.fastair.db

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import com.mob.lee.fastair.io.transfer.TransferTask
import com.mob.lee.fastair.model.Record

/**
 * Created by Andy on 2017/12/30.
 */
@Database(entities = [Record::class, TransferTask::class], version = 3, exportSchema = false)
abstract class AppDatabase : RoomDatabase() {

    abstract fun recordDao(): RecordDao
    abstract fun transferTaskDao(): TransferTaskDao

    companion object {
        const val NAME = "fastair"

        @Volatile
        private var instance: AppDatabase? = null

        fun get(context: Context): AppDatabase {
            return instance ?: synchronized(this) {
                instance ?: Room.databaseBuilder(
                    context.applicationContext,
                    AppDatabase::class.java,
                    NAME
                ).addMigrations(MIGRATION_1_2, MIGRATION_2_3).build().also { instance = it }
            }
        }

        val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `Record` ADD COLUMN `displayName` TEXT")
            }
        }

        val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `transfer_task` (" +
                        "`transferId` TEXT NOT NULL, " +
                        "`recordId` INTEGER, " +
                        "`direction` INTEGER NOT NULL, " +
                        "`peerId` TEXT NOT NULL, " +
                        "`sourcePath` TEXT NOT NULL, " +
                        "`destPath` TEXT NOT NULL, " +
                        "`partPath` TEXT NOT NULL, " +
                        "`fileName` TEXT NOT NULL, " +
                        "`finalName` TEXT NOT NULL, " +
                        "`size` INTEGER NOT NULL, " +
                        "`bytesDone` INTEGER NOT NULL, " +
                        "`checksum` TEXT NOT NULL, " +
                        "`state` INTEGER NOT NULL, " +
                        "`errorCode` INTEGER NOT NULL, " +
                        "`errorMessage` TEXT NOT NULL, " +
                        "`createdAt` INTEGER NOT NULL, " +
                        "`updatedAt` INTEGER NOT NULL, " +
                        "PRIMARY KEY(`transferId`))"
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_transfer_task_state` ON `transfer_task` (`state`)"
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_transfer_task_peerId_state` " +
                        "ON `transfer_task` (`peerId`, `state`)"
                )
            }
        }
    }
}
