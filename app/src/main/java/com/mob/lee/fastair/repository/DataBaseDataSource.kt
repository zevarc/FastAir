package com.mob.lee.fastair.repository

import android.content.Context
import androidx.room.withTransaction
import com.mob.lee.fastair.db.AppDatabase
import com.mob.lee.fastair.db.RecordDao
import com.mob.lee.fastair.model.DataWrap

class DataBaseDataSource : DataSource {

    suspend fun <D> withDatabase(
        context: Context?,
        action: suspend (AppDatabase) -> DataWrap<D>
    ): DataWrap<D> {
        context ?: return DataWrap(DataWrap.ERROR, msg = "context is null")
        return try {
            val db = AppDatabase.get(context)
            db.withTransaction { action(db) }
        } catch (e: Exception) {
            DataWrap(DataWrap.ERROR, msg = e.message)
        }
    }

    suspend fun <D> recordDao(
        context: Context?,
        action: suspend RecordDao.() -> DataWrap<D>
    ): DataWrap<D> = withDatabase(context) { action(it.recordDao()) }
}
