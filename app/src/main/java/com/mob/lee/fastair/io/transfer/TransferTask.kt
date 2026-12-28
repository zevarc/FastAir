package com.mob.lee.fastair.io.transfer

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * 文件传输任务（发送或接收），是队列、进度与断点续传的持久化状态源。
 *
 * 使用 UUID 作为主键，避免与 MediaStore 的本地媒体主键冲突；
 * `Record` 表只作为本地媒体/传输历史展示镜像。
 */
@Entity(
    tableName = "transfer_task",
    indices = [
        Index("state"),
        Index(value = ["peerId", "state"])
    ]
)
data class TransferTask(
    @PrimaryKey val transferId: String,
    val recordId: Long? = null,
    val direction: Int,
    val peerId: String = "",
    val sourcePath: String = "",
    val destPath: String = "",
    val partPath: String = "",
    val fileName: String = "",
    val finalName: String = "",
    val size: Long = 0,
    val bytesDone: Long = 0,
    val checksum: String = "",
    val state: Int,
    val errorCode: Int = 0,
    val errorMessage: String = "",
    val createdAt: Long = 0,
    val updatedAt: Long = 0
) {
    companion object {
        const val DIRECTION_SEND = 0
        const val DIRECTION_RECEIVE = 1

        const val STATE_PENDING_CONFIRM = 10
        const val STATE_QUEUED = 11
        const val STATE_SENDING = 12
        const val STATE_RECEIVING = 13
        const val STATE_PAUSED = 14
        const val STATE_SUCCESS = 15
        const val STATE_FAILED = 16
        const val STATE_CANCELED = 17

        const val ERROR_NONE = 0
        const val ERROR_INVALID_NAME = 1
        const val ERROR_NO_SPACE = 2
        const val ERROR_IO = 3
        const val ERROR_CHECKSUM = 4
        const val ERROR_TIMEOUT = 5
        const val ERROR_PROTOCOL = 6
        const val ERROR_SOURCE = 7
        const val ERROR_OFFSET = 8
        const val ERROR_PEER = 9
        const val ERROR_CANCELED = 10
        const val ERROR_CONNECTION_LOST = 11
    }
}
