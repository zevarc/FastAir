package com.mob.lee.fastair.service

import com.mob.lee.fastair.utils.defaultSharedPreferences
import android.content.Intent
import android.os.Environment
import android.util.Log
import com.mob.lee.fastair.R
import com.mob.lee.fastair.base.ConnectionEvents
import com.mob.lee.fastair.base.Ports
import com.mob.lee.fastair.db.AppDatabase
import com.mob.lee.fastair.db.RoomTransferTaskStore
import com.mob.lee.fastair.io.HandshakeCodec
import com.mob.lee.fastair.io.ProgressListener
import com.mob.lee.fastair.io.ProtocolByte
import com.mob.lee.fastair.io.state.*
import com.mob.lee.fastair.io.transfer.FileTransferEngine
import com.mob.lee.fastair.io.transfer.AndroidTransferFileSystem
import com.mob.lee.fastair.io.transfer.SingleFrameWriter
import com.mob.lee.fastair.io.transfer.TransferListener
import com.mob.lee.fastair.io.transfer.TransferTask
import com.mob.lee.fastair.model.DataWrap
import com.mob.lee.fastair.model.Record
import com.mob.lee.fastair.repository.DataBaseDataSource
import com.mob.lee.fastair.service.Notification.Companion.FILE_TRANSFER
import com.mob.lee.fastair.service.Notification.Companion.FILE_TRANSFER_CODE
import com.mob.lee.fastair.service.Notification.Companion.easyNotify
import com.mob.lee.fastair.utils.RecordId
import com.mob.lee.fastair.utils.updateStorage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.trySendBlocking
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.io.File
import java.nio.channels.SocketChannel

/**
 * Created by Andy on 2017/12/28.
 *
 * Android 适配层：把传输引擎（协议/任务/落盘/续传）接到 SocketService、Room、
 * 通知和 UI 回调上。真正的可靠性逻辑在 `io/transfer/FileTransferEngine`。
 */
class FileService : TransferService() {
    override var port = Ports.FILE
    override val serviceType = HandshakeCodec.SERVICE_FILE

    var mListener: ProgressListener? = null

    private val database by lazy { DataBaseDataSource() }
    private val transferFileSystem by lazy {
        val overwrite = defaultSharedPreferences()
            .getBoolean(getString(R.string.key_default_rewrite), false)
        val staging = File(
            getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: filesDir,
            "incoming"
        )
        AndroidTransferFileSystem(
            context = this,
            destDir = { staging },
            overwrite = { overwrite }
        )
    }
    private val lock = Any()
    private var engineScope: CoroutineScope? = null
    private var engine: FileTransferEngine? = null
    private var engineStarted = false
    private var receiveChannel: Channel<ProtocolByte>? = null
    private var processorJob: Job? = null

    private var mLastDate = 0L
    private var lastTransmitTime = 0L
    private var lastTransmitBytes = 0L
    private var lastProgressTaskId: String? = null

    override suspend fun onNewTask(intent: Intent?) {
        engine?.requestPump()
    }

    /** 取消指定记录当前对应的传输任务（活跃/排队/暂停/待确认）。 */
    fun cancel(recordId: Long) {
        launch(Dispatchers.IO) {
            try {
                val dao = AppDatabase.get(this@FileService).transferTaskDao()
                val task = dao.latestForRecord(recordId) ?: return@launch
                ensureEngine(ensureScope()).cancelTask(task.transferId)
            } catch (e: Exception) {
                Log.e(TAG, "Failed to cancel transfer for record $recordId", e)
            }
        }
    }

    /** 重试指定记录的失败/已取消发送任务（同一 transferId，可被对端幂等续传/确认）。 */
    fun retry(recordId: Long) {
        launch(Dispatchers.IO) {
            try {
                val db = AppDatabase.get(this@FileService)
                val dao = db.transferTaskDao()
                val task = dao.latestForRecord(recordId) ?: return@launch
                if (task.direction != TransferTask.DIRECTION_SEND ||
                    (task.state != TransferTask.STATE_FAILED &&
                        task.state != TransferTask.STATE_CANCELED)
                ) {
                    ConnectionEvents.report(R.string.retry_unavailable)
                    return@launch
                }
                if (!transferFileSystem.canReadSource(task.sourcePath)) {
                    ConnectionEvents.report(R.string.retry_unavailable)
                    return@launch
                }
                val retried = task.copy(
                    state = TransferTask.STATE_QUEUED,
                    peerId = "",
                    bytesDone = 0L,
                    checksum = "",
                    errorCode = TransferTask.ERROR_NONE,
                    errorMessage = "",
                    updatedAt = System.currentTimeMillis()
                )
                dao.update(retried)
                ensureEngine(ensureScope()).requestPump()
                ConnectionEvents.notify(R.string.retry_queued)
            } catch (e: Exception) {
                Log.e(TAG, "Failed to retry transfer for record $recordId", e)
                ConnectionEvents.report(R.string.retry_unavailable)
            }
        }
    }

    override fun onSessionStarted(peerId: String) {
        val scope = ensureScope()
        val transferEngine = ensureEngine(scope)
        val channel = Channel<ProtocolByte>(RECEIVE_QUEUE_CAPACITY)
        synchronized(lock) {
            receiveChannel?.close()
            processorJob?.cancel()
            receiveChannel = channel
            processorJob = scope.launch {
                for (frame in channel) {
                    try {
                        transferEngine.onFrame(frame)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Log.e(TAG, "Failed to handle transfer frame: ${e.message}", e)
                    }
                }
            }
        }
        runBlocking {
            if (!engineStarted) {
                transferEngine.pauseAllActiveOnStartup()
                engineStarted = true
            }
            transferEngine.onConnected(peerId)
        }
    }

    override fun onSessionLost(exception: Exception?) {
        val channel: Channel<ProtocolByte>?
        val job: Job?
        synchronized(lock) {
            channel = receiveChannel
            receiveChannel = null
            job = processorJob
            processorJob = null
        }
        channel?.close()
        val transferEngine = engine
        runBlocking {
            try {
                job?.cancelAndJoin()
            } catch (_: Exception) {
            }
            try {
                transferEngine?.onDisconnected(exception)
            } catch (e: Exception) {
                Log.e(TAG, "Failed to pause transfers on disconnect", e)
            }
        }
    }

    override fun onReadFinished(channel: SocketChannel, data: ProtocolByte) {
        val ch = synchronized(lock) { receiveChannel } ?: return
        try {
            ch.trySendBlocking(data)
        } catch (e: Exception) {
            Log.w(TAG, "Receive queue closed: ${e.message}")
        }
    }

    override fun onDestroy() {
        val channel: Channel<ProtocolByte>?
        val job: Job?
        val transferEngine: FileTransferEngine?
        val scope: CoroutineScope?
        synchronized(lock) {
            channel = receiveChannel
            receiveChannel = null
            job = processorJob
            processorJob = null
            transferEngine = engine
            scope = engineScope
        }
        channel?.close()
        runBlocking {
            try {
                job?.cancelAndJoin()
            } catch (_: Exception) {
            }
            try {
                transferEngine?.shutdown()
            } catch (e: Exception) {
                Log.e(TAG, "Failed to shutdown transfer engine", e)
            }
        }
        scope?.cancel()
        synchronized(lock) {
            engine = null
            engineScope = null
        }
        super.onDestroy()
    }

    private fun ensureScope(): CoroutineScope {
        return synchronized(lock) {
            engineScope ?: CoroutineScope(SupervisorJob() + Dispatchers.IO).also { engineScope = it }
        }
    }

    private fun ensureEngine(scope: CoroutineScope): FileTransferEngine {
        return synchronized(lock) {
            engine ?: createEngine(scope).also { engine = it }
        }
    }

    private fun createEngine(scope: CoroutineScope): FileTransferEngine {
        val db = AppDatabase.get(this)
        val store = RoomTransferTaskStore(db)
        return FileTransferEngine(
            store = store,
            files = transferFileSystem,
            scope = scope,
            sendFrame = { frame -> submit(SingleFrameWriter(frame)) },
            listener = engineListener,
            newRecordId = { RecordId.next() }
        )
    }

    private val engineListener = object : TransferListener {
        override fun onSendStarted(task: TransferTask) {
            resetProgress(task)
            val record = recordFor(task, task.sourcePath, Record.STATE_TRANSPORT)
            easyNotify(FILE_TRANSFER, FILE_TRANSFER_CODE) {
                setContentTitle(getString(R.string.file_transfer))
                setContentText(record.name)
            }
            launch(Dispatchers.Main) { mListener?.invoke(StartRecordState(record)) }
            onUpdateRecord(record)
        }

        override fun onSendProgress(task: TransferTask) {
            emitProgress(task, task.sourcePath, remote = false)
        }

        override fun onSendFinished(task: TransferTask) {
            handleFinished(task, remote = false)
        }

        override fun onReceiveStarted(task: TransferTask) {
            resetProgress(task)
            val record = recordFor(
                task,
                task.destPath.ifBlank { task.finalName.ifBlank { task.fileName } },
                Record.STATE_TRANSPORT,
                remote = true
            )
            easyNotify(FILE_TRANSFER, FILE_TRANSFER_CODE) {
                setContentTitle(getString(R.string.file_transfer))
                setContentText(record.name)
            }
            launch(Dispatchers.Main) { mListener?.invoke(StartRecordState(record)) }
            onUpdateRecord(record)
        }

        override fun onReceiveProgress(task: TransferTask) {
            emitProgress(
                task,
                task.destPath.ifBlank { task.finalName.ifBlank { task.fileName } },
                remote = true
            )
        }

        override fun onReceiveFinished(task: TransferTask) {
            handleFinished(task, remote = true)
        }
    }

    private fun resetProgress(task: TransferTask) {
        lastProgressTaskId = task.transferId
        mLastDate = System.currentTimeMillis()
        lastTransmitTime = 0L
        lastTransmitBytes = 0L
    }

    private fun recordFor(task: TransferTask, path: String, state: Int, remote: Boolean = false): Record {
        val name = if (remote) task.finalName.ifBlank { task.fileName } else task.fileName
        return Record(
            id = task.recordId ?: task.createdAt,
            size = task.size,
            date = task.createdAt,
            path = path,
            state = state,
            duration = maxOf(0L, task.updatedAt - task.createdAt),
            displayName = name.takeIf { it.isNotBlank() }
        )
    }

    private fun emitProgress(task: TransferTask, path: String, remote: Boolean) {
        if (lastProgressTaskId != task.transferId) {
            resetProgress(task)
        }
        val record = recordFor(task, path, Record.STATE_TRANSPORT, remote)
        if (record.size > 0L && System.currentTimeMillis() - mLastDate > 1500) {
            easyNotify(FILE_TRANSFER, FILE_TRANSFER_CODE) {
                setProgress(100, ((task.bytesDone.toFloat() / record.size) * 100).toInt(), false)
                setContentTitle(getString(R.string.file_transfer))
                setContentText(record.name)
            }
            mLastDate = System.currentTimeMillis()
        }
        val now = System.currentTimeMillis()
        val elapsed = now - lastTransmitTime
        if (elapsed >= PROGRESS_THROTTLE_MS) {
            val speedBytesPerSec = if (elapsed > 0L && lastTransmitTime > 0L) {
                (task.bytesDone - lastTransmitBytes) * 1000L / elapsed
            } else {
                0L
            }
            lastTransmitTime = now
            lastTransmitBytes = task.bytesDone
            val duration = maxOf(0L, task.updatedAt - task.createdAt)
            launch(Dispatchers.Main) {
                mListener?.invoke(
                    TransmitState(task.bytesDone, duration, record, speedBytesPerSec)
                )
            }
        }
    }

    private fun handleFinished(task: TransferTask, remote: Boolean) {
        val path = if (remote) {
            task.destPath.ifBlank { task.finalName.ifBlank { task.fileName } }
        } else {
            task.sourcePath
        }
        when (task.state) {
            TransferTask.STATE_SUCCESS -> {
                if (remote) {
                    updateStorage(path)
                }
                val record = recordFor(task, path, Record.STATE_SUCCESS, remote)
                easyNotify(FILE_TRANSFER, FILE_TRANSFER_CODE) {
                    setContentTitle(getString(R.string.transfer_success))
                    setContentText(record.name)
                }
                onUpdateRecord(record)
                launch(Dispatchers.Main) {
                    mListener?.invoke(
                        SuccessState(
                            record,
                            fromRemote = remote,
                            speed = speed(record.size, record.duration)
                        )
                    )
                }
            }

            TransferTask.STATE_FAILED, TransferTask.STATE_CANCELED -> {
                val record = recordFor(task, path, Record.STATE_FAILED, remote)
                easyNotify(FILE_TRANSFER, FILE_TRANSFER_CODE) {
                    setContentTitle(getString(R.string.transfer_failed))
                    setContentText(record.name)
                }
                onUpdateRecord(record)
                val exception = IllegalStateException(
                    task.errorMessage.ifBlank { "transfer failed (${task.errorCode})" }
                )
                launch(Dispatchers.Main) {
                    mListener?.invoke(FailedState(record, exception))
                }
            }

            TransferTask.STATE_PAUSED -> {
                // 保留任务与进度，重连后自动续传；更新记录镜像但不发最终失败事件。
                val record = recordFor(task, path, Record.STATE_TRANSPORT, remote)
                onUpdateRecord(record)
            }

            else -> {
                val record = recordFor(task, path, Record.STATE_TRANSPORT, remote)
                onUpdateRecord(record)
            }
        }
    }

    private fun onUpdateRecord(record: Record) {
        launch(Dispatchers.IO) {
            database.recordDao(this@FileService) {
                insert(record)
                DataWrap.success(null)
            }
        }
    }

    companion object {
        const val TAG = "FileTransfer"
        /** Minimum interval between UI progress callbacks, in milliseconds. */
        const val PROGRESS_THROTTLE_MS = 300L
        private const val RECEIVE_QUEUE_CAPACITY = 32
    }
}
