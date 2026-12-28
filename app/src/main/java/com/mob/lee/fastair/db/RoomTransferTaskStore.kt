package com.mob.lee.fastair.db

import androidx.room.withTransaction
import com.mob.lee.fastair.io.transfer.TransferTask
import com.mob.lee.fastair.io.transfer.TransferTaskStore

class RoomTransferTaskStore(private val db: AppDatabase) : TransferTaskStore {

    private val dao get() = db.transferTaskDao()

    override suspend fun insert(task: TransferTask) {
        dao.insert(task)
    }

    override suspend fun update(task: TransferTask) {
        dao.update(task)
    }

    override suspend fun find(transferId: String): TransferTask? = dao.find(transferId)

    override suspend fun claimNextOutbound(peerId: String, now: Long): TransferTask? {
        return db.withTransaction {
            var claimed: TransferTask? = null
            while (claimed == null) {
                val candidate = dao.nextQueued(peerId) ?: dao.nextPaused(peerId) ?: break
                val updated = dao.claim(
                    candidate.transferId,
                    candidate.state,
                    TransferTask.STATE_SENDING,
                    peerId,
                    now
                )
                if (updated == 1) {
                    claimed = candidate.copy(
                        state = TransferTask.STATE_SENDING,
                        peerId = peerId,
                        updatedAt = now
                    )
                }
            }
            claimed
        }
    }

    override suspend fun pauseAllActive(now: Long) {
        dao.pauseAllActive(now)
    }

    override suspend fun listByStates(states: Collection<Int>): List<TransferTask> {
        if (states.isEmpty()) return emptyList()
        return dao.listByStates(states.toList())
    }
}
