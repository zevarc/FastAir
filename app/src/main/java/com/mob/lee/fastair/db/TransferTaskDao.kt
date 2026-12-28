package com.mob.lee.fastair.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update
import com.mob.lee.fastair.io.transfer.TransferTask

@Dao
interface TransferTaskDao {

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(task: TransferTask)

    @Update
    suspend fun update(task: TransferTask)

    @Query("SELECT * FROM transfer_task WHERE transferId = :id")
    suspend fun find(id: String): TransferTask?

    @Query(
        "SELECT * FROM transfer_task WHERE recordId = :recordId " +
            "ORDER BY createdAt DESC, updatedAt DESC LIMIT 1"
    )
    suspend fun latestForRecord(recordId: Long): TransferTask?

    @Query(
        "SELECT * FROM transfer_task WHERE direction = ${TransferTask.DIRECTION_SEND} " +
            "AND state = ${TransferTask.STATE_QUEUED} AND (peerId = '' OR peerId = :peerId) " +
            "ORDER BY createdAt ASC LIMIT 1"
    )
    suspend fun nextQueued(peerId: String): TransferTask?

    @Query(
        "SELECT * FROM transfer_task WHERE direction = ${TransferTask.DIRECTION_SEND} " +
            "AND state = ${TransferTask.STATE_PAUSED} AND peerId = :peerId " +
            "ORDER BY createdAt ASC LIMIT 1"
    )
    suspend fun nextPaused(peerId: String): TransferTask?

    @Query(
        "UPDATE transfer_task SET state = :newState, peerId = :peerId, updatedAt = :now " +
            "WHERE transferId = :id AND state = :oldState"
    )
    suspend fun claim(id: String, oldState: Int, newState: Int, peerId: String, now: Long): Int

    @Query(
        "UPDATE transfer_task SET state = ${TransferTask.STATE_PAUSED}, updatedAt = :now " +
            "WHERE state IN (${TransferTask.STATE_SENDING}, ${TransferTask.STATE_RECEIVING})"
    )
    suspend fun pauseAllActive(now: Long): Int

    @Query("SELECT * FROM transfer_task WHERE state IN (:states)")
    suspend fun listByStates(states: List<Int>): List<TransferTask>

    @Query(
        "SELECT * FROM transfer_task WHERE state = ${TransferTask.STATE_PENDING_CONFIRM} " +
            "AND direction = ${TransferTask.DIRECTION_SEND} ORDER BY createdAt ASC"
    )
    suspend fun pendingConfirmSend(): List<TransferTask>

    @Query(
        "DELETE FROM transfer_task WHERE recordId = :recordId " +
            "AND state = ${TransferTask.STATE_PENDING_CONFIRM} " +
            "AND direction = ${TransferTask.DIRECTION_SEND}"
    )
    suspend fun deletePendingConfirmForRecord(recordId: Long)

    @Query("DELETE FROM transfer_task WHERE transferId = :id")
    suspend fun delete(id: String)

    @Query("UPDATE transfer_task SET state = :newState, updatedAt = :now WHERE transferId = :id")
    suspend fun setState(id: String, newState: Int, now: Long): Int
}
