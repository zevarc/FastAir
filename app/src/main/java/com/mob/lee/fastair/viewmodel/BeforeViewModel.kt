package com.mob.lee.fastair.viewmodel

import android.content.Context
import androidx.lifecycle.MutableLiveData
import com.mob.lee.fastair.io.transfer.TransferTask
import com.mob.lee.fastair.model.DataWrap
import com.mob.lee.fastair.model.Record
import com.mob.lee.fastair.repository.DataBaseDataSource

/**
 *
 * @Author:         Andy（632518410）
 * @CreateDate:     2020/6/18 15:34
 * @Description:    无
 */
class BeforeViewModel : AppViewModel() {
    val database by lazy {
        DataBaseDataSource()
    }

    val recordsLiveData = MutableLiveData<List<Record>>()
    private val pendingTaskByRecord = HashMap<Long, String>()
    private val selectedTaskIds = HashSet<String>()
    private val knownTaskIds = HashSet<String>()
    private var loadVersion = 0

    fun load(context: Context?) = async(recordsLiveData) {
        val version = ++loadVersion
        val result = database.withDatabase(context) { db ->
            val tasks = db.transferTaskDao().pendingConfirmSend()
            pendingTaskByRecord.clear()
            val activeIds = tasks.map { it.transferId }.toSet()
            selectedTaskIds.retainAll(activeIds)
            val records = tasks.map { task ->
                val recordId = task.recordId ?: task.createdAt
                pendingTaskByRecord[recordId] = task.transferId
                if (task.transferId !in knownTaskIds) {
                    selectedTaskIds.add(task.transferId)
                }
                Record(
                    recordId,
                    task.size,
                    task.createdAt,
                    task.sourcePath,
                    if (task.transferId in selectedTaskIds) Record.STATE_WAIT else Record.STATE_ORIGIN,
                    displayName = task.fileName
                )
            }
            knownTaskIds.clear()
            knownTaskIds.addAll(activeIds)
            DataWrap.success(records)
        }
        if (version != loadVersion) return@async
        if (result.isSuccess()) {
            next(result.data ?: emptyList())
        } else {
            next(emptyList())
        }
    }

    fun toggle(record: Record?) {
        record ?: return
        val taskId = pendingTaskByRecord[record.id] ?: return
        if (selectedTaskIds.remove(taskId)) {
            record.state = Record.STATE_ORIGIN
        } else {
            selectedTaskIds.add(taskId)
            record.state = Record.STATE_WAIT
        }
    }

    fun submit(context: Context?) = asyncWithWrap {
        database.withDatabase(context) { db ->
            val recordDao = db.recordDao()
            val taskDao = db.transferTaskDao()
            val tasks = taskDao.pendingConfirmSend()
            val now = System.currentTimeMillis()
            var selected = 0
            val removedRecords = ArrayList<Record>()
            tasks.forEach { task ->
                if (selectedTaskIds.contains(task.transferId)) {
                    taskDao.update(task.copy(state = TransferTask.STATE_QUEUED, updatedAt = now))
                    selected++
                } else {
                    taskDao.delete(task.transferId)
                    removedRecords.add(
                        Record(
                            task.recordId ?: task.createdAt,
                            task.size,
                            task.createdAt,
                            task.sourcePath
                        )
                    )
                }
            }
            if (removedRecords.isNotEmpty()) {
                recordDao.clearRecord(removedRecords)
            }
            selectedTaskIds.clear()
            pendingTaskByRecord.clear()
            knownTaskIds.clear()
            DataWrap.success(selected)
        }
    }
}
