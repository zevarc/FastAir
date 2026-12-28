package com.mob.lee.fastair.repository

import android.content.Context
import android.net.Uri
import android.provider.MediaStore
import android.util.SparseArray
import com.mob.lee.fastair.model.*
import com.mob.lee.fastair.utils.updateStorage
import java.io.File

class StorageDataSource : DataSource {
    companion object {
        fun categories(): Array<Category> {
            return arrayOf(ImageCategory(), MusicCategory(), VideoCategory(), FileCategory())
        }
    }

    private var total = 0
    private val records = SparseArray<List<Record>>()
    private val lock = Any()

    fun invalidate() {
        synchronized(lock) {
            records.clear()
            total = 0
        }
    }

    /**
     * 同步查询分类数据；调用方在 IO 线程执行。
     * 缓存与返回值用锁保护，避免多标签页并发读写同一个 SparseArray。
     */
    fun load(context: Context?, position: Int, forceRefresh: Boolean = false): List<Record> {
        if (context == null) return emptyList()
        if (!forceRefresh) {
            synchronized(lock) {
                val cached = records.get(position)
                if (!cached.isNullOrEmpty()) return cached
            }
        }
        val category = categories().getOrNull(position)
        if (category == null || category is FileCategory) return emptyList()
        val result = ArrayList<Record>()
        try {
            context.contentResolver.query(
                category.uri(),
                category.columns(),
                category.select(),
                category.value(),
                "${MediaStore.MediaColumns.DATE_MODIFIED} DESC"
            )?.use { cursor ->
                result.ensureCapacity(cursor.count)
                while (cursor.moveToNext()) {
                    result.add(category.read(cursor))
                }
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }
        if (result.isNotEmpty()) {
            synchronized(lock) {
                val existing = records.get(position)
                if (existing != null) {
                    total -= existing.size
                }
                records.put(position, result)
                total += result.size
                while (total > 50_000 && records.size() > 1) {
                    val key = records.keyAt(0)
                    val temp = records.get(key)
                    total -= temp?.size ?: 0
                    records.remove(key)
                }
            }
        }
        return result
    }

    suspend fun delete(context: Context?, record: Record): Boolean {
        val path = record.path
        if (path.startsWith("content://")) {
            return try {
                val deleted = context?.contentResolver?.delete(Uri.parse(path), null, null) ?: 0
                deleted > 0
            } catch (e: Exception) {
                false
            }
        }
        val file = File(path)
        return if (file.delete()) {
            context?.updateStorage(path)
            true
        } else {
            false
        }
    }
}
