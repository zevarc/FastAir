package com.mob.lee.fastair.io.transfer

/**
 * 传输任务持久化抽象。
 *
 * `claimNextOutbound` 必须原子地保证同一任务只被一个调用者领取；
 * 生产实现见 `db/RoomTransferTaskStore`，JVM 测试可用内存实现。
 */
interface TransferTaskStore {
    suspend fun insert(task: TransferTask)
    suspend fun update(task: TransferTask)
    suspend fun find(transferId: String): TransferTask?

    /**
     * 为指定对端领取下一条可发送任务：
     * - 尚未绑定 peer 的 QUEUED 任务（第一次发送）
     * - 属于该 peer 的 PAUSED 任务（断点恢复）
     * 原子改为 SENDING 并绑定 peerId。
     */
    suspend fun claimNextOutbound(peerId: String, now: Long): TransferTask?

    /** 服务重启/启动恢复：把遗留的 SENDING/RECEIVING 任务置为 PAUSED。 */
    suspend fun pauseAllActive(now: Long)

    suspend fun listByStates(states: Collection<Int>): List<TransferTask>
}
