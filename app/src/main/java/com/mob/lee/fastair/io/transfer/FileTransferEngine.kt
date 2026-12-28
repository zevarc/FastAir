package com.mob.lee.fastair.io.transfer

import com.mob.lee.fastair.io.ProtocolByte
import com.mob.lee.fastair.io.ProtocolType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

class ConnectionLostException(message: String, cause: Throwable? = null) : Exception(message, cause)
class PeerTransferException(val code: Int, message: String) : Exception(message)
class TransferCanceledException(message: String = "transfer canceled") : Exception(message)

interface TransferListener {
    fun onSendStarted(task: TransferTask) {}
    fun onSendProgress(task: TransferTask) {}
    fun onSendFinished(task: TransferTask) {}
    fun onReceiveStarted(task: TransferTask) {}
    fun onReceiveProgress(task: TransferTask) {}
    fun onReceiveFinished(task: TransferTask) {}
}

/**
 * 文件传输引擎：单调度器负责 outbound 任务，单帧处理器负责 inbound 任务。
 *
 * 纯 Kotlin 实现，不依赖 Android Context；文件系统与任务持久化通过接口注入，
 * 因此可以在 JVM 上用临时目录和内存 TaskStore 完整测试。
 */
class FileTransferEngine(
    private val store: TransferTaskStore,
    private val files: TransferFileSystem,
    private val scope: CoroutineScope,
    private val sendFrame: suspend (ProtocolByte) -> Boolean,
    private val listener: TransferListener = object : TransferListener {},
    private val newRecordId: () -> Long = { System.currentTimeMillis() },
    private val now: () -> Long = { System.currentTimeMillis() },
    private val chunkSize: Int = DEFAULT_CHUNK_SIZE,
    private val progressPersistBytes: Long = DEFAULT_PROGRESS_PERSIST_BYTES,
    private val progressPersistMs: Long = DEFAULT_PROGRESS_PERSIST_MS,
    private val acceptTimeoutMs: Long = DEFAULT_ACCEPT_TIMEOUT_MS,
    private val doneTimeoutMs: Long = DEFAULT_DONE_TIMEOUT_MS
) {
    private val lock = Any()
    private val sendMutex = Mutex()
    private val pumpRequested = AtomicBoolean(false)
    private val pumpRunning = AtomicBoolean(false)

    @Volatile
    private var connectedPeerId: String? = null

    private var activeInbound: Inbound? = null
    private var pendingAccept: CompletableDeferred<FileAcceptPayload>? = null
    private var pendingDone: CompletableDeferred<FileDonePayload>? = null

    @Volatile
    private var activeOutboundId: String? = null

    @Volatile
    private var activeOutboundError: PeerTransferException? = null

    @Volatile
    private var startupPaused = false

    private class Inbound(
        var task: TransferTask,
        var sink: TransferSink?,
        val alreadyComplete: Boolean
    ) {
        var lastPersistBytes: Long = task.bytesDone
        var lastPersistAt: Long = 0L
    }

    private enum class SendResult {
        SUCCESS,
        FAILED,
        CANCELED,
        CONNECTION_LOST
    }

    /** 服务/进程启动恢复：把遗留的 SENDING/RECEIVING 任务置为 PAUSED，等待重连恢复。 */
    suspend fun pauseAllActiveOnStartup() {
        if (startupPaused) return
        startupPaused = true
        store.pauseAllActive(now())
    }

    fun onConnected(peerId: String) {
        synchronized(lock) {
            connectedPeerId = peerId
        }
        requestPump()
    }

    suspend fun onDisconnected(cause: Exception?) {
        val accept: CompletableDeferred<FileAcceptPayload>?
        val done: CompletableDeferred<FileDonePayload>?
        val inbound: Inbound?
        synchronized(lock) {
            connectedPeerId = null
            accept = pendingAccept
            done = pendingDone
            pendingAccept = null
            pendingDone = null
            inbound = activeInbound
            activeInbound = null
        }
        val lost = ConnectionLostException(cause?.message ?: "connection lost", cause)
        accept?.completeExceptionally(lost)
        done?.completeExceptionally(lost)
        if (inbound != null) {
            pauseInbound(inbound, lost)
        }
    }

    suspend fun shutdown() {
        onDisconnected(null)
    }

    suspend fun cancelTask(transferId: String) {
        val task = store.find(transferId) ?: return
        if (task.state == TransferTask.STATE_SUCCESS) return
        val canceled = task.copy(
            state = TransferTask.STATE_CANCELED,
            errorCode = TransferTask.ERROR_CANCELED,
            errorMessage = "canceled",
            updatedAt = now()
        )
        store.update(canceled)
        val outboundActive = synchronized(lock) { activeOutboundId == transferId }
        if (outboundActive) {
            val cancel = TransferCanceledException("canceled by user")
            activeOutboundError = PeerTransferException(TransferTask.ERROR_CANCELED, "canceled")
            val accept: CompletableDeferred<FileAcceptPayload>?
            val done: CompletableDeferred<FileDonePayload>?
            synchronized(lock) {
                accept = pendingAccept
                done = pendingDone
            }
            accept?.completeExceptionally(cancel)
            done?.completeExceptionally(cancel)
            sendQuietly(TransferCodec.encodeCancel(FileCancelPayload(transferId, "canceled")))
            return
        }
        val inbound = synchronized(lock) {
            activeInbound?.takeIf { it.task.transferId == transferId }
        }
        if (inbound != null) {
            try {
                inbound.sink?.close()
            } catch (_: Exception) {
            }
            inbound.sink = null
            files.delete(File(inbound.task.partPath))
            synchronized(lock) {
                if (activeInbound === inbound) activeInbound = null
            }
            listener.onReceiveFinished(canceled)
            sendQuietly(TransferCodec.encodeCancel(FileCancelPayload(transferId, "canceled")))
            return
        }
        if (task.direction == TransferTask.DIRECTION_SEND) {
            sendQuietly(TransferCodec.encodeCancel(FileCancelPayload(transferId, "canceled")))
            listener.onSendFinished(canceled)
        } else {
            listener.onReceiveFinished(canceled)
        }
    }

    /** 提交调度请求；所有触发入口只调用此方法，不直接创建 Writer。 */
    fun requestPump() {
        if (connectedPeerId == null) return
        pumpRequested.set(true)
        if (!pumpRunning.compareAndSet(false, true)) return
        scope.launch {
            try {
                do {
                    pumpRequested.set(false)
                    drainOutbound()
                } while (pumpRequested.get() && connectedPeerId != null)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // drainOutbound handles per-task failures; unexpected errors are logged via listener path.
            } finally {
                pumpRunning.set(false)
                if (pumpRequested.get() && connectedPeerId != null) {
                    requestPump()
                }
            }
        }
    }

    private suspend fun drainOutbound() {
        while (true) {
            val peer = connectedPeerId ?: return
            val task = store.claimNextOutbound(peer, now()) ?: return
            val result = runOutbound(task)
            if (result == SendResult.CONNECTION_LOST) {
                return
            }
        }
    }

    private suspend fun runOutbound(initial: TransferTask): SendResult {
        var task = initial
        var source: TransferSource? = null
        var acceptDeferred: CompletableDeferred<FileAcceptPayload>? = null
        var doneDeferred: CompletableDeferred<FileDonePayload>? = null
        synchronized(lock) {
            activeOutboundId = task.transferId
            activeOutboundError = null
        }
        try {
            val opened = files.openSource(task.sourcePath)
            if (opened == null) {
                return failOutbound(task, TransferTask.ERROR_SOURCE, "source file missing or unreadable")
            }
            source = opened
            if (opened.size != task.size) {
                return failOutbound(
                    task,
                    TransferTask.ERROR_SOURCE,
                    "source size changed: expected ${task.size}, actual ${opened.size}"
                )
            }
            var checksum = task.checksum
            if (checksum.isBlank()) {
                val computed = files.sha256(task.sourcePath)
                    ?: return failOutbound(task, TransferTask.ERROR_SOURCE, "cannot read source checksum")
                checksum = computed
                task = task.copy(checksum = checksum, updatedAt = now())
                store.update(task)
            }
            listener.onSendStarted(task)
            activeOutboundError?.let { throw it }

            val accept = CompletableDeferred<FileAcceptPayload>()
            acceptDeferred = accept
            synchronized(lock) {
                pendingAccept = accept
            }
            val begin = TransferCodec.encodeBegin(
                FileBeginPayload(
                    task.transferId,
                    task.fileName,
                    task.size,
                    files.lastModified(task.sourcePath),
                    checksum
                )
            )
            if (!send(begin)) {
                throw ConnectionLostException("send FILE_BEGIN failed")
            }
            val accepted = try {
                withTimeout(acceptTimeoutMs) { accept.await() }
            } catch (e: TimeoutCancellationException) {
                return failOutbound(task, TransferTask.ERROR_TIMEOUT, "waiting for FILE_ACCEPT timed out")
            }
            if (accepted.status == AcceptStatus.ERROR) {
                return failOutbound(
                    task,
                    TransferTask.ERROR_PEER,
                    accepted.message.ifBlank { "peer rejected transfer" }
                )
            }
            val offset = accepted.offset.coerceIn(0L, task.size)
            if (offset > 0L) {
                source?.seek(offset)
            }
            task = task.copy(bytesDone = offset, updatedAt = now())
            store.update(task)
            if (offset > 0L) {
                listener.onSendProgress(task)
            }

            var sent = offset
            var lastPersistBytes = offset
            var lastPersistAt = now()
            while (sent < task.size) {
                activeOutboundError?.let { throw it }
                val toRead = minOf(chunkSize.toLong(), task.size - sent).toInt()
                val bytes = source?.read(toRead) ?: break
                if (bytes.isEmpty()) break
                val frame = TransferCodec.encodeData(FileDataPayload(task.transferId, sent, bytes))
                if (!send(frame)) {
                    throw ConnectionLostException("send FILE_DATA failed")
                }
                sent += bytes.size
                task = task.copy(bytesDone = sent, updatedAt = now())
                val currentTime = now()
                if (sent - lastPersistBytes >= progressPersistBytes ||
                    currentTime - lastPersistAt >= progressPersistMs
                ) {
                    store.update(task)
                    lastPersistBytes = sent
                    lastPersistAt = currentTime
                }
                listener.onSendProgress(task)
            }
            if (sent != task.size) {
                return failOutbound(
                    task,
                    TransferTask.ERROR_SOURCE,
                    "source ended early: sent $sent of ${task.size}"
                )
            }
            activeOutboundError?.let { throw it }

            val done = CompletableDeferred<FileDonePayload>()
            doneDeferred = done
            synchronized(lock) {
                pendingDone = done
            }
            if (!send(TransferCodec.encodeEnd(FileEndPayload(task.transferId, task.size, checksum)))) {
                throw ConnectionLostException("send FILE_END failed")
            }
            val doneResult = try {
                withTimeout(doneTimeoutMs) { done.await() }
            } catch (e: TimeoutCancellationException) {
                return failOutbound(task, TransferTask.ERROR_TIMEOUT, "waiting for FILE_DONE timed out")
            }
            return when (doneResult.status) {
                DoneStatus.OK -> {
                    val finished = task.copy(
                        state = TransferTask.STATE_SUCCESS,
                        bytesDone = task.size,
                        finalName = doneResult.finalName.ifBlank { task.fileName },
                        errorCode = TransferTask.ERROR_NONE,
                        errorMessage = "",
                        updatedAt = now()
                    )
                    task = finished
                    store.update(finished)
                    listener.onSendFinished(finished)
                    SendResult.SUCCESS
                }

                DoneStatus.CANCELED -> {
                    val finished = task.copy(
                        state = TransferTask.STATE_CANCELED,
                        errorCode = TransferTask.ERROR_CANCELED,
                        errorMessage = doneResult.message.ifBlank { "peer canceled" },
                        updatedAt = now()
                    )
                    store.update(finished)
                    listener.onSendFinished(finished)
                    SendResult.CANCELED
                }

                DoneStatus.FAILED -> {
                    val finished = task.copy(
                        state = TransferTask.STATE_FAILED,
                        errorCode = TransferTask.ERROR_PEER,
                        errorMessage = doneResult.message.ifBlank { "peer reported failure" },
                        updatedAt = now()
                    )
                    store.update(finished)
                    listener.onSendFinished(finished)
                    SendResult.FAILED
                }
            }
        } catch (e: CancellationException) {
            withContext(NonCancellable) {
                pauseOutboundIfNeeded(task, e)
            }
            throw e
        } catch (e: ConnectionLostException) {
            val paused = pauseOutbound(task, e)
            return if (paused) SendResult.CONNECTION_LOST else SendResult.FAILED
        } catch (e: TransferCanceledException) {
            return cancelOutbound(task, e)
        } catch (e: PeerTransferException) {
            return failOutbound(task, e.code, e.message ?: "peer error")
        } catch (e: TimeoutCancellationException) {
            return failOutbound(task, TransferTask.ERROR_TIMEOUT, e.message ?: "timeout")
        } catch (e: Exception) {
            if (connectedPeerId == null) {
                val paused = pauseOutbound(task, e)
                return if (paused) SendResult.CONNECTION_LOST else SendResult.FAILED
            }
            return failOutbound(task, TransferTask.ERROR_IO, e.message ?: "transfer failed")
        } finally {
            try {
                source?.close()
            } catch (_: Exception) {
            }
            synchronized(lock) {
                if (pendingAccept === acceptDeferred) pendingAccept = null
                if (pendingDone === doneDeferred) pendingDone = null
                if (activeOutboundId == task.transferId) {
                    activeOutboundId = null
                    activeOutboundError = null
                }
            }
        }
    }

    private suspend fun failOutbound(task: TransferTask, code: Int, message: String): SendResult {
        val latest = store.find(task.transferId) ?: task
        if (latest.state == TransferTask.STATE_CANCELED) {
            listener.onSendFinished(latest)
            return SendResult.CANCELED
        }
        val failed = task.copy(
            state = TransferTask.STATE_FAILED,
            errorCode = code,
            errorMessage = message.take(512),
            updatedAt = now()
        )
        store.update(failed)
        listener.onSendFinished(failed)
        return SendResult.FAILED
    }

    private suspend fun pauseOutbound(task: TransferTask, cause: Throwable): Boolean {
        val latest = store.find(task.transferId)
        if (latest?.state == TransferTask.STATE_CANCELED) {
            return false
        }
        val paused = (latest ?: task).copy(
            state = TransferTask.STATE_PAUSED,
            errorCode = TransferTask.ERROR_CONNECTION_LOST,
            errorMessage = (cause.message ?: "connection lost").take(512),
            updatedAt = now()
        )
        store.update(paused)
        listener.onSendFinished(paused)
        return true
    }

    private suspend fun pauseOutboundIfNeeded(task: TransferTask, cause: Throwable) {
        val latest = store.find(task.transferId) ?: return
        if (latest.state != TransferTask.STATE_SENDING) return
        val paused = latest.copy(
            state = TransferTask.STATE_PAUSED,
            errorCode = TransferTask.ERROR_CONNECTION_LOST,
            errorMessage = (cause.message ?: "interrupted").take(512),
            updatedAt = now()
        )
        store.update(paused)
        listener.onSendFinished(paused)
    }

    private suspend fun cancelOutbound(task: TransferTask, cause: Throwable): SendResult {
        val latest = store.find(task.transferId) ?: task
        val canceled = if (latest.state == TransferTask.STATE_CANCELED) {
            latest
        } else {
            latest.copy(
                state = TransferTask.STATE_CANCELED,
                errorCode = TransferTask.ERROR_CANCELED,
                errorMessage = (cause.message ?: "canceled").take(512),
                updatedAt = now()
            )
        }
        store.update(canceled)
        listener.onSendFinished(canceled)
        return SendResult.CANCELED
    }

    private suspend fun send(frame: ProtocolByte): Boolean = sendMutex.withLock {
        if (connectedPeerId == null) return false
        try {
            sendFrame(frame)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            false
        }
    }

    private suspend fun sendQuietly(frame: ProtocolByte) {
        try {
            send(frame)
        } catch (_: Exception) {
        }
    }

    // ---------------------------------------------------------------------
    // Incoming frames
    // ---------------------------------------------------------------------

    suspend fun onFrame(data: ProtocolByte) {
        when (data.getType()) {
            ProtocolType.FILE_BEGIN -> TransferCodec.decodeBegin(data)?.let { handleBegin(it) }
            ProtocolType.FILE_ACCEPT -> TransferCodec.decodeAccept(data)?.let { accept ->
                val pending = synchronized(lock) {
                    if (activeOutboundId == accept.transferId) pendingAccept else null
                }
                pending?.complete(accept)
            }

            ProtocolType.FILE_DATA -> TransferCodec.decodeData(data)?.let { handleData(it) }
            ProtocolType.FILE_END -> TransferCodec.decodeEnd(data)?.let { handleEnd(it) }
            ProtocolType.FILE_DONE -> TransferCodec.decodeDone(data)?.let { done ->
                val pending = synchronized(lock) {
                    if (activeOutboundId == done.transferId) pendingDone else null
                }
                pending?.complete(done)
            }

            ProtocolType.FILE_ERROR -> TransferCodec.decodeError(data)?.let { error ->
                handleRemoteError(error)
            }

            ProtocolType.FILE_CANCEL -> TransferCodec.decodeCancel(data)?.let { cancel ->
                handleRemoteCancel(cancel)
            }
        }
    }

    private suspend fun handleRemoteError(error: FileErrorPayload) {
        val activeOutbound = activeOutboundId
        if (error.transferId == activeOutbound) {
            val err = PeerTransferException(error.code, error.message.ifBlank { "peer error" })
            activeOutboundError = err
            val accept: CompletableDeferred<FileAcceptPayload>?
            val done: CompletableDeferred<FileDonePayload>?
            synchronized(lock) {
                accept = pendingAccept
                done = pendingDone
            }
            accept?.completeExceptionally(err)
            done?.completeExceptionally(err)
            return
        }
        val inbound = synchronized(lock) {
            activeInbound?.takeIf { it.task.transferId == error.transferId }
        }
        if (inbound != null) {
            pauseInbound(inbound, PeerTransferException(error.code, error.message))
        }
    }

    private suspend fun handleRemoteCancel(cancel: FileCancelPayload) {
        if (cancel.transferId == activeOutboundId) {
            val current = store.find(cancel.transferId)
            if (current != null && current.state != TransferTask.STATE_SUCCESS &&
                current.state != TransferTask.STATE_CANCELED
            ) {
                store.update(
                    current.copy(
                        state = TransferTask.STATE_CANCELED,
                        errorCode = TransferTask.ERROR_CANCELED,
                        errorMessage = cancel.reason.ifBlank { "peer canceled" }.take(512),
                        updatedAt = now()
                    )
                )
            }
            activeOutboundError = PeerTransferException(TransferTask.ERROR_CANCELED, "peer canceled")
            val ex = TransferCanceledException("peer canceled")
            val accept: CompletableDeferred<FileAcceptPayload>?
            val done: CompletableDeferred<FileDonePayload>?
            synchronized(lock) {
                accept = pendingAccept
                done = pendingDone
            }
            accept?.completeExceptionally(ex)
            done?.completeExceptionally(ex)
            return
        }
        val inbound = synchronized(lock) {
            activeInbound?.takeIf { it.task.transferId == cancel.transferId }
        }
        if (inbound != null) {
            try {
                inbound.sink?.close()
            } catch (_: Exception) {
            }
            inbound.sink = null
            files.delete(File(inbound.task.partPath))
            synchronized(lock) {
                if (activeInbound === inbound) activeInbound = null
            }
            val canceled = inbound.task.copy(
                state = TransferTask.STATE_CANCELED,
                errorCode = TransferTask.ERROR_CANCELED,
                errorMessage = cancel.reason.ifBlank { "peer canceled" },
                updatedAt = now()
            )
            store.update(canceled)
            listener.onReceiveFinished(canceled)
        }
    }

    private suspend fun handleBegin(begin: FileBeginPayload) {
        val peer = connectedPeerId ?: return
        if (!files.validateName(begin.fileName)) {
            sendError(begin.transferId, TransferTask.ERROR_INVALID_NAME, "invalid file name")
            return
        }
        val dir = files.defaultDestDir()
        if (!files.ensureDir(dir)) {
            sendError(begin.transferId, TransferTask.ERROR_IO, "cannot create destination directory")
            return
        }
        val active = synchronized(lock) { activeInbound }
        if (active != null && active.task.transferId != begin.transferId) {
            sendError(begin.transferId, TransferTask.ERROR_PROTOCOL, "another receive is active")
            return
        }
        val existing = store.find(begin.transferId)
        if (existing != null) {
            if (existing.direction != TransferTask.DIRECTION_RECEIVE ||
                (existing.peerId.isNotBlank() && existing.peerId != peer)
            ) {
                sendError(begin.transferId, TransferTask.ERROR_PEER, "transfer belongs to another peer")
                return
            }
            if (existing.state == TransferTask.STATE_SUCCESS) {
                val inbound = Inbound(existing, null, alreadyComplete = true)
                synchronized(lock) {
                    activeInbound = inbound
                }
                sendAccept(
                    begin.transferId,
                    AcceptStatus.READY,
                    existing.size,
                    existing.finalName.ifBlank { begin.fileName }
                )
                return
            }
            val part = existing.partPath.takeIf { it.isNotBlank() }
                ?.let { File(it) }
                ?: files.partFile(dir, begin.transferId)
            val metadataMatch = existing.fileName == begin.fileName &&
                existing.size == begin.size &&
                (existing.checksum.isBlank() || begin.checksum.isBlank() ||
                    existing.checksum.equals(begin.checksum, ignoreCase = true))
            val resumableState = existing.state == TransferTask.STATE_RECEIVING ||
                existing.state == TransferTask.STATE_PAUSED
            if (resumableState && metadataMatch && part.isFile) {
                val partLength = part.length()
                var offset = minOf(existing.bytesDone, partLength).coerceIn(0L, existing.size)
                if (offset < partLength) {
                    files.truncate(part, offset)
                }
                if (files.usableSpace(dir) < existing.size - offset) {
                    sendError(begin.transferId, TransferTask.ERROR_NO_SPACE, "not enough free space")
                    return
                }
                val sink = try {
                    files.openSink(part, offset)
                } catch (e: Exception) {
                    sendError(begin.transferId, TransferTask.ERROR_IO, "cannot open part file")
                    return
                }
                val receiveName = existing.finalName.ifBlank {
                    files.resolveReceiveName(existing.fileName, reservedNames(existing.transferId))
                }
                val updated = existing.copy(
                    peerId = peer,
                    bytesDone = offset,
                    partPath = part.absolutePath,
                    finalName = receiveName,
                    state = TransferTask.STATE_RECEIVING,
                    errorCode = TransferTask.ERROR_NONE,
                    errorMessage = "",
                    updatedAt = now()
                )
                store.update(updated)
                val inbound = Inbound(updated, sink, alreadyComplete = false)
                inbound.lastPersistBytes = offset
                inbound.lastPersistAt = now()
                synchronized(lock) {
                    activeInbound = inbound
                }
                listener.onReceiveStarted(updated)
                sendAccept(
                    begin.transferId,
                    if (offset > 0L) AcceptStatus.RESUME else AcceptStatus.READY,
                    offset,
                    updated.finalName
                )
                return
            }
            // Metadata mismatch or non-resumable state: reset this transferId.
            files.delete(part)
        }
        startFreshReceive(begin, peer, dir, existing)
    }

    private suspend fun startFreshReceive(
        begin: FileBeginPayload,
        peer: String,
        dir: File,
        existing: TransferTask?
    ) {
        if (files.usableSpace(dir) < begin.size) {
            sendError(begin.transferId, TransferTask.ERROR_NO_SPACE, "not enough free space")
            return
        }
        val reserved = reservedNames(begin.transferId)
        val finalName = files.resolveReceiveName(begin.fileName, reserved)
        val part = files.partFile(dir, begin.transferId)
        files.delete(part)
        val sink = try {
            files.openSink(part, 0L)
        } catch (e: Exception) {
            sendError(begin.transferId, TransferTask.ERROR_IO, "cannot create part file")
            return
        }
        val currentTime = now()
        val task = TransferTask(
            transferId = begin.transferId,
            recordId = existing?.recordId ?: newRecordId(),
            direction = TransferTask.DIRECTION_RECEIVE,
            peerId = peer,
            destPath = "",
            partPath = part.absolutePath,
            fileName = begin.fileName,
            finalName = finalName,
            size = begin.size,
            bytesDone = 0L,
            checksum = begin.checksum,
            state = TransferTask.STATE_RECEIVING,
            createdAt = existing?.createdAt ?: currentTime,
            updatedAt = currentTime
        )
        store.insert(task)
        val inbound = Inbound(task, sink, alreadyComplete = false)
        inbound.lastPersistAt = currentTime
        synchronized(lock) {
            activeInbound = inbound
        }
        listener.onReceiveStarted(task)
        sendAccept(begin.transferId, AcceptStatus.READY, 0L, finalName)
    }

    private suspend fun reservedNames(excludeTransferId: String): Set<String> {
        val states = listOf(TransferTask.STATE_RECEIVING, TransferTask.STATE_PAUSED)
        return store.listByStates(states)
            .asSequence()
            .filter {
                it.direction == TransferTask.DIRECTION_RECEIVE &&
                    it.transferId != excludeTransferId &&
                    it.finalName.isNotBlank()
            }
            .map { it.finalName }
            .toSet()
    }

    private suspend fun handleData(data: FileDataPayload) {
        val inbound = synchronized(lock) { activeInbound }
        if (inbound == null) {
            sendError(data.transferId, TransferTask.ERROR_PROTOCOL, "no active receive")
            return
        }
        if (data.transferId != inbound.task.transferId) return
        if (inbound.alreadyComplete) {
            sendError(data.transferId, TransferTask.ERROR_PROTOCOL, "transfer already completed")
            return
        }
        val sink = inbound.sink ?: return
        var offset = data.offset
        var bytes = data.data
        val currentDone = inbound.task.bytesDone
        if (offset < 0L || bytes.size.toLong() > inbound.task.size - offset) {
            sendError(data.transferId, TransferTask.ERROR_OFFSET, "data exceeds declared file size")
            pauseInbound(inbound, PeerTransferException(
                TransferTask.ERROR_OFFSET, "data exceeds declared file size"))
            return
        }
        if (offset + bytes.size <= currentDone) {
            // Duplicate/retransmitted chunk already persisted; idempotent ignore.
            return
        }
        if (offset < currentDone) {
            val trim = (currentDone - offset).toInt()
            bytes = bytes.copyOfRange(trim, bytes.size)
            offset = currentDone
        }
        if (offset != currentDone) {
            val error = PeerTransferException(
                TransferTask.ERROR_OFFSET,
                "offset mismatch: expected $currentDone, got $offset"
            )
            sendError(data.transferId, error.code, error.message ?: "offset mismatch")
            pauseInbound(inbound, error)
            return
        }
        try {
            sink.write(bytes)
        } catch (e: Exception) {
            try {
                sink.close()
            } catch (_: Exception) {
            }
            inbound.sink = null
            synchronized(lock) {
                if (activeInbound === inbound) activeInbound = null
            }
            val failed = inbound.task.copy(
                state = TransferTask.STATE_FAILED,
                errorCode = TransferTask.ERROR_IO,
                errorMessage = (e.message ?: "write failed").take(512),
                updatedAt = now()
            )
            store.update(failed)
            listener.onReceiveFinished(failed)
            sendError(data.transferId, TransferTask.ERROR_IO, "write to disk failed")
            return
        }
        val newDone = currentDone + bytes.size
        val task = inbound.task.copy(bytesDone = newDone, updatedAt = now())
        inbound.task = task
        val currentTime = now()
        if (newDone - inbound.lastPersistBytes >= progressPersistBytes ||
            currentTime - inbound.lastPersistAt >= progressPersistMs
        ) {
            store.update(task)
            inbound.lastPersistBytes = newDone
            inbound.lastPersistAt = currentTime
        }
        listener.onReceiveProgress(task)
    }

    private suspend fun handleEnd(end: FileEndPayload) {
        val inbound = synchronized(lock) { activeInbound }
        if (inbound == null) {
            sendDone(end.transferId, DoneStatus.FAILED, "", "no active receive")
            return
        }
        if (inbound.task.transferId != end.transferId) return
        val task = inbound.task
        if (inbound.alreadyComplete) {
            synchronized(lock) {
                if (activeInbound === inbound) activeInbound = null
            }
            if (files.destinationExists(task.destPath, task.size)) {
                sendDone(task.transferId, DoneStatus.OK, task.finalName, "")
            } else {
                sendDone(task.transferId, DoneStatus.FAILED, task.finalName, "received file missing")
            }
            return
        }
        val sink = inbound.sink
        inbound.sink = null
        try {
            sink?.close()
        } catch (e: Exception) {
            failInbound(task, TransferTask.ERROR_IO, e.message ?: "close failed", deletePart = false)
            inboundDone(inbound)
            return
        }
        val part = File(task.partPath)
        if (end.totalSize != task.size || task.bytesDone != task.size) {
            failInbound(
                task,
                TransferTask.ERROR_PROTOCOL,
                "incomplete transfer: expected ${task.size}, got ${task.bytesDone}",
                deletePart = false
            )
            sendDone(task.transferId, DoneStatus.FAILED, task.finalName, "incomplete transfer")
            inboundDone(inbound)
            return
        }
        val expectedChecksum = end.checksum.ifBlank { task.checksum }
        if (expectedChecksum.isNotBlank()) {
            val actual = files.sha256(part.absolutePath)
            if (actual == null || !actual.equals(expectedChecksum, ignoreCase = true)) {
                files.delete(part)
                failInbound(
                    task,
                    TransferTask.ERROR_CHECKSUM,
                    "checksum mismatch",
                    deletePart = true
                )
                sendDone(task.transferId, DoneStatus.FAILED, task.finalName, "checksum mismatch")
                inboundDone(inbound)
                return
            }
        }
        val publishName = task.finalName.ifBlank {
            files.resolveReceiveName(task.fileName, emptySet())
        }
        val published = files.publish(part, publishName)
        if (published == null) {
            failInbound(task, TransferTask.ERROR_IO, "cannot publish received file", deletePart = false)
            sendDone(task.transferId, DoneStatus.FAILED, task.finalName, "cannot finalize file")
            inboundDone(inbound)
            return
        }
        val finished = task.copy(
            state = TransferTask.STATE_SUCCESS,
            bytesDone = task.size,
            finalName = published.name,
            destPath = published.path,
            partPath = "",
            checksum = expectedChecksum.ifBlank { task.checksum },
            errorCode = TransferTask.ERROR_NONE,
            errorMessage = "",
            updatedAt = now()
        )
        store.update(finished)
        listener.onReceiveFinished(finished)
        sendDone(finished.transferId, DoneStatus.OK, finished.finalName, "")
        inboundDone(inbound)
    }

    private suspend fun failInbound(
        task: TransferTask,
        code: Int,
        message: String,
        deletePart: Boolean
    ) {
        if (deletePart) {
            files.delete(File(task.partPath))
        }
        val failed = task.copy(
            state = TransferTask.STATE_FAILED,
            errorCode = code,
            errorMessage = message.take(512),
            updatedAt = now()
        )
        store.update(failed)
        listener.onReceiveFinished(failed)
    }

    private fun inboundDone(inbound: Inbound) {
        synchronized(lock) {
            if (activeInbound === inbound) activeInbound = null
        }
    }

    private suspend fun pauseInbound(inbound: Inbound, cause: Exception) {
        val sink = inbound.sink
        inbound.sink = null
        try {
            sink?.close()
        } catch (_: Exception) {
        }
        synchronized(lock) {
            if (activeInbound === inbound) activeInbound = null
        }
        val latest = store.find(inbound.task.transferId) ?: inbound.task
        if (latest.state == TransferTask.STATE_RECEIVING) {
            val part = File(latest.partPath)
            if (part.exists()) {
                files.truncate(part, latest.bytesDone)
            }
            val paused = latest.copy(
                state = TransferTask.STATE_PAUSED,
                errorCode = TransferTask.ERROR_CONNECTION_LOST,
                errorMessage = (cause.message ?: "connection lost").take(512),
                updatedAt = now()
            )
            store.update(paused)
            listener.onReceiveFinished(paused)
        }
    }

    private suspend fun sendAccept(
        transferId: String,
        status: AcceptStatus,
        offset: Long,
        finalName: String,
        message: String = ""
    ) {
        send(
            TransferCodec.encodeAccept(
                FileAcceptPayload(transferId, status, offset, finalName, message)
            )
        )
    }

    private suspend fun sendDone(
        transferId: String,
        status: DoneStatus,
        finalName: String,
        message: String
    ) {
        send(
            TransferCodec.encodeDone(
                FileDonePayload(transferId, status, finalName, message)
            )
        )
    }

    private suspend fun sendError(transferId: String, code: Int, message: String) {
        sendQuietly(
            TransferCodec.encodeError(
                FileErrorPayload(transferId, code, message.take(512))
            )
        )
    }

    companion object {
        const val DEFAULT_CHUNK_SIZE = 64 * 1024
        const val DEFAULT_PROGRESS_PERSIST_BYTES = 1024L * 1024L
        const val DEFAULT_PROGRESS_PERSIST_MS = 1_000L
        const val DEFAULT_ACCEPT_TIMEOUT_MS = 10_000L
        const val DEFAULT_DONE_TIMEOUT_MS = 30_000L
    }
}
