import com.google.common.truth.Truth.assertThat
import com.mob.lee.fastair.io.ProtocolByte
import com.mob.lee.fastair.io.ProtocolType
import com.mob.lee.fastair.io.transfer.ConnectionLostException
import com.mob.lee.fastair.io.transfer.FileAcceptPayload
import com.mob.lee.fastair.io.transfer.FileBeginPayload
import com.mob.lee.fastair.io.transfer.FileCancelPayload
import com.mob.lee.fastair.io.transfer.FileDataPayload
import com.mob.lee.fastair.io.transfer.FileDonePayload
import com.mob.lee.fastair.io.transfer.FileEndPayload
import com.mob.lee.fastair.io.transfer.FileTransferEngine
import com.mob.lee.fastair.io.transfer.LocalFileSystem
import com.mob.lee.fastair.io.transfer.TransferCodec
import com.mob.lee.fastair.io.transfer.TransferListener
import com.mob.lee.fastair.io.transfer.TransferTask
import com.mob.lee.fastair.io.transfer.TransferTaskStore
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong

class FileTransferEngineTest {

    private lateinit var root: File
    private lateinit var senderDir: File
    private lateinit var receiverDir: File

    @Before
    fun setUp() {
        root = Files.createTempDirectory("fastair-engine-test").toFile()
        senderDir = File(root, "sender").apply { mkdirs() }
        receiverDir = File(root, "receiver").apply { mkdirs() }
    }

    @After
    fun tearDown() {
        root.deleteRecursively()
    }

    private class InMemoryTaskStore : TransferTaskStore {
        private val lock = Mutex()
        private val tasks = LinkedHashMap<String, TransferTask>()

        override suspend fun insert(task: TransferTask) {
            lock.withLock { tasks[task.transferId] = task }
        }

        override suspend fun update(task: TransferTask) {
            lock.withLock { tasks[task.transferId] = task }
        }

        override suspend fun find(transferId: String): TransferTask? = lock.withLock {
            tasks[transferId]
        }

        override suspend fun claimNextOutbound(peerId: String, now: Long): TransferTask? {
            return lock.withLock {
                val candidate = tasks.values
                    .filter {
                        it.direction == TransferTask.DIRECTION_SEND &&
                            ((it.state == TransferTask.STATE_QUEUED &&
                                (it.peerId.isBlank() || it.peerId == peerId)) ||
                                (it.state == TransferTask.STATE_PAUSED && it.peerId == peerId))
                    }
                    .sortedBy { it.createdAt }
                    .firstOrNull()
                candidate?.let {
                    val claimed = it.copy(
                        state = TransferTask.STATE_SENDING,
                        peerId = peerId,
                        updatedAt = now
                    )
                    tasks[claimed.transferId] = claimed
                    claimed
                }
            }
        }

        override suspend fun pauseAllActive(now: Long) {
            lock.withLock {
                tasks.keys.toList().forEach { key ->
                    val task = tasks[key] ?: return@forEach
                    if (task.state == TransferTask.STATE_SENDING ||
                        task.state == TransferTask.STATE_RECEIVING
                    ) {
                        tasks[key] = task.copy(state = TransferTask.STATE_PAUSED, updatedAt = now)
                    }
                }
            }
        }

        override suspend fun listByStates(states: Collection<Int>): List<TransferTask> {
            return lock.withLock { tasks.values.filter { it.state in states } }
        }

        suspend fun snapshot(transferId: String): TransferTask? = find(transferId)
    }

    private class Endpoint(
        val id: String,
        val dir: File,
        val scope: CoroutineScope,
        val chunkSize: Int = 8 * 1024,
        val store: InMemoryTaskStore = InMemoryTaskStore(),
        val fs: LocalFileSystem = LocalFileSystem({ dir }, overwrite = { false })
    ) {
        @Volatile
        var outgoing: (suspend (ProtocolByte) -> Boolean)? = null
        val sentFinished = java.util.concurrent.CopyOnWriteArrayList<TransferTask>()
        val engine = FileTransferEngine(
            store = store,
            files = fs,
            scope = scope,
            sendFrame = { frame -> outgoing?.invoke(frame) ?: false },
            listener = object : TransferListener {
                override fun onSendFinished(task: TransferTask) {
                    sentFinished.add(task)
                }
            },
            newRecordId = { System.nanoTime() },
            chunkSize = chunkSize,
            progressPersistBytes = 1L,
            progressPersistMs = 0L,
            acceptTimeoutMs = 5_000L,
            doneTimeoutMs = 5_000L
        )
    }

    private class TestLink(
        val a: Endpoint,
        val b: Endpoint,
        val scope: CoroutineScope,
        private val dropAfterDataFrames: Int? = null,
        private val gateAfterDataFrames: Int? = null
    ) {
        val gateReached = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        private val toA = Channel<ProtocolByte>(64)
        private val toB = Channel<ProtocolByte>(64)

        @Volatile
        private var up = true
        private var dataFrames = 0
        val bytesFromA = AtomicLong(0)

        private val ja = scope.launch {
            for (frame in toA) {
                if (!up) break
                try {
                    a.engine.onFrame(frame)
                } catch (e: Exception) {
                }
            }
        }
        private val jb = scope.launch {
            for (frame in toB) {
                if (!up) break
                try {
                    b.engine.onFrame(frame)
                } catch (e: Exception) {
                }
            }
        }

        init {
            a.outgoing = { frame -> sendFromA(frame) }
            b.outgoing = { frame -> sendFromB(frame) }
            a.engine.onConnected(b.id)
            b.engine.onConnected(a.id)
        }

        private suspend fun sendFromA(frame: ProtocolByte): Boolean {
            if (!up) return false
            if (frame.getType() == ProtocolType.FILE_DATA) {
                val count = synchronized(this) { ++dataFrames }
                if (dropAfterDataFrames != null && count >= dropAfterDataFrames) {
                    scope.launch { drop(ConnectionLostException("test drop")) }
                    return false
                }
                if (gateAfterDataFrames != null && count == gateAfterDataFrames) {
                    gateReached.complete(Unit)
                    gate.await()
                }
                TransferCodec.decodeData(frame)?.let { bytesFromA.addAndGet(it.data.size.toLong()) }
            }
            return try {
                toB.send(frame)
                true
            } catch (e: Exception) {
                false
            }
        }

        private suspend fun sendFromB(frame: ProtocolByte): Boolean {
            if (!up) return false
            return try {
                toA.send(frame)
                true
            } catch (e: Exception) {
                false
            }
        }

        suspend fun drop(cause: Exception? = null) {
            if (!up) return
            up = false
            toA.close()
            toB.close()
            ja.cancel()
            jb.cancel()
            try {
                ja.cancelAndJoin()
            } catch (_: Exception) {
            }
            try {
                jb.cancelAndJoin()
            } catch (_: Exception) {
            }
            a.outgoing = null
            b.outgoing = null
            a.engine.onDisconnected(cause)
            b.engine.onDisconnected(cause)
        }
    }

    private suspend fun awaitState(
        store: InMemoryTaskStore,
        transferId: String,
        expected: Int,
        timeoutMs: Long = 30_000L
    ): TransferTask {
        return withTimeout(timeoutMs) {
            while (true) {
                val task = store.snapshot(transferId)
                if (task?.state == expected) return@withTimeout task
                delay(10)
            }
            @Suppress("UNREACHABLE_CODE")
            error("unreachable")
        }
    }

    private suspend fun awaitTask(
        store: InMemoryTaskStore,
        transferId: String,
        timeoutMs: Long = 30_000L
    ): TransferTask {
        return withTimeout(timeoutMs) {
            while (true) {
                val task = store.snapshot(transferId)
                if (task != null) return@withTimeout task
                delay(10)
            }
            @Suppress("UNREACHABLE_CODE")
            error("unreachable")
        }
    }

    private fun writeSource(name: String, size: Int): File {
        val file = File(senderDir, name)
        val bytes = ByteArray(size) { ((it * 31 + 7) % 251).toByte() }
        file.writeBytes(bytes)
        return file
    }

    private fun senderTask(
        source: File,
        fileName: String = source.name,
        size: Long = source.length(),
        id: String = UUID.randomUUID().toString(),
        createdAt: Long = 1L
    ): TransferTask = TransferTask(
        transferId = id,
        recordId = createdAt,
        direction = TransferTask.DIRECTION_SEND,
        peerId = "",
        sourcePath = source.absolutePath,
        fileName = fileName,
        size = size,
        state = TransferTask.STATE_QUEUED,
        createdAt = createdAt,
        updatedAt = createdAt
    )

    private fun scope() = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Test
    fun singleFileTransferSucceedsAndVerifiesChecksum() = runBlocking {
        val scope = scope()
        val sender = Endpoint("sender-id", senderDir, scope)
        val receiver = Endpoint("receiver-id", receiverDir, scope)
        val source = writeSource("hello.bin", 200 * 1024)
        val task = senderTask(source)
        sender.store.insert(task)
        val link = TestLink(sender, receiver, scope)

        val sent = awaitState(sender.store, task.transferId, TransferTask.STATE_SUCCESS)
        val received = awaitTask(receiver.store, task.transferId)
        assertThat(received.state).isEqualTo(TransferTask.STATE_SUCCESS)
        assertThat(sent.checksum).isNotEmpty()
        val dest = File(received.destPath)
        assertThat(dest.isFile).isTrue()
        assertThat(dest.readBytes()).isEqualTo(source.readBytes())
        assertThat(File(receiverDir, ".fastair").listFiles().orEmpty()).isEmpty()
        link.drop()
        scope.cancel()
    }

    @Test
    fun emptyFileTransferSucceeds() = runBlocking {
        val scope = scope()
        val sender = Endpoint("sender-id", senderDir, scope)
        val receiver = Endpoint("receiver-id", receiverDir, scope)
        val source = writeSource("empty.txt", 0)
        val task = senderTask(source)
        sender.store.insert(task)
        val link = TestLink(sender, receiver, scope)

        awaitState(sender.store, task.transferId, TransferTask.STATE_SUCCESS)
        val received = awaitTask(receiver.store, task.transferId)
        assertThat(received.state).isEqualTo(TransferTask.STATE_SUCCESS)
        assertThat(File(received.destPath).length()).isEqualTo(0L)
        link.drop()
        scope.cancel()
    }

    @Test
    fun sameNameConflictAutoRenamesWithoutOverwritingExistingFile() = runBlocking {
        val scope = scope()
        val sender = Endpoint("sender-id", senderDir, scope)
        val receiver = Endpoint("receiver-id", receiverDir, scope)
        val existing = File(receiverDir, "photo.txt").apply { writeText("original") }
        val source = File(senderDir, "other.txt").apply { writeText("new content") }
        val task = senderTask(source, fileName = "photo.txt")
        sender.store.insert(task)
        val link = TestLink(sender, receiver, scope)

        awaitState(sender.store, task.transferId, TransferTask.STATE_SUCCESS)
        val received = awaitTask(receiver.store, task.transferId)
        assertThat(received.finalName).isEqualTo("photo(1).txt")
        assertThat(existing.readText()).isEqualTo("original")
        assertThat(File(receiverDir, "photo(1).txt").readText()).isEqualTo("new content")
        link.drop()
        scope.cancel()
    }

    @Test
    fun invalidFileNameIsRejectedWithoutWritingOutsideDestination() = runBlocking {
        val scope = scope()
        val sender = Endpoint("sender-id", senderDir, scope)
        val receiver = Endpoint("receiver-id", receiverDir, scope)
        val source = writeSource("data.bin", 1024)
        val task = senderTask(source, fileName = "../evil.bin")
        sender.store.insert(task)
        val link = TestLink(sender, receiver, scope)

        val failed = awaitState(sender.store, task.transferId, TransferTask.STATE_FAILED)
        assertThat(failed.errorCode).isEqualTo(TransferTask.ERROR_INVALID_NAME)
        assertThat(File(root, "evil.bin").exists()).isFalse()
        assertThat(File(receiverDir, "evil.bin").exists()).isFalse()
        link.drop()
        scope.cancel()
    }

    @Test
    fun sourceMissingOrSizeMismatchFailsBeforeReceiverCreatesFile() = runBlocking {
        val scope = scope()
        val sender = Endpoint("sender-id", senderDir, scope)
        val receiver = Endpoint("receiver-id", receiverDir, scope)
        val missingId = UUID.randomUUID().toString()
        sender.store.insert(
            TransferTask(
                transferId = missingId,
                recordId = 1L,
                direction = TransferTask.DIRECTION_SEND,
                sourcePath = File(senderDir, "not-exist.bin").absolutePath,
                fileName = "not-exist.bin",
                size = 100L,
                state = TransferTask.STATE_QUEUED,
                createdAt = 1L,
                updatedAt = 1L
            )
        )
        val source = writeSource("changed.bin", 100)
        val mismatchId = UUID.randomUUID().toString()
        val mismatch = senderTask(source, size = 99L, id = mismatchId, createdAt = 2L)
        sender.store.insert(mismatch)
        val link = TestLink(sender, receiver, scope)

        val missing = awaitState(sender.store, missingId, TransferTask.STATE_FAILED)
        assertThat(missing.errorCode).isEqualTo(TransferTask.ERROR_SOURCE)
        val mismatched = awaitState(sender.store, mismatchId, TransferTask.STATE_FAILED)
        assertThat(mismatched.errorCode).isEqualTo(TransferTask.ERROR_SOURCE)
        assertThat(receiver.store.listByStates(
            listOf(TransferTask.STATE_RECEIVING, TransferTask.STATE_SUCCESS, TransferTask.STATE_PAUSED)
        )).isEmpty()
        assertThat(receiverDir.listFiles().orEmpty()).isEmpty()
        link.drop()
        scope.cancel()
    }

    @Test
    fun multiFileQueueContinuesAfterFailureAndDuplicateTriggersSendOnce() = runBlocking {
        val scope = scope()
        val sender = Endpoint("sender-id", senderDir, scope)
        val receiver = Endpoint("receiver-id", receiverDir, scope)
        val badId = UUID.randomUUID().toString()
        sender.store.insert(
            TransferTask(
                transferId = badId,
                recordId = 1L,
                direction = TransferTask.DIRECTION_SEND,
                sourcePath = File(senderDir, "missing.bin").absolutePath,
                fileName = "missing.bin",
                size = 10L,
                state = TransferTask.STATE_QUEUED,
                createdAt = 1L,
                updatedAt = 1L
            )
        )
        val first = senderTask(writeSource("a.bin", 32 * 1024), id = UUID.randomUUID().toString(), createdAt = 2L)
        val second = senderTask(writeSource("b.bin", 48 * 1024), id = UUID.randomUUID().toString(), createdAt = 3L)
        sender.store.insert(first)
        sender.store.insert(second)
        val link = TestLink(sender, receiver, scope)
        // 重复触发不应重复发送或重复入库。
        sender.engine.requestPump()
        sender.engine.requestPump()
        receiver.engine.requestPump()

        awaitState(sender.store, badId, TransferTask.STATE_FAILED)
        awaitState(sender.store, first.transferId, TransferTask.STATE_SUCCESS)
        awaitState(sender.store, second.transferId, TransferTask.STATE_SUCCESS)
        assertThat(File(receiverDir, "a.bin").length()).isEqualTo(first.size)
        assertThat(File(receiverDir, "b.bin").length()).isEqualTo(second.size)
        assertThat(receiver.store.listByStates(listOf(TransferTask.STATE_SUCCESS))).hasSize(2)
        link.drop()
        scope.cancel()
    }

    @Test
    fun disconnectMidTransferPausesAndResumesFromReceiverOffset() = runBlocking {
        val scope = scope()
        val sender = Endpoint("sender-id", senderDir, scope, chunkSize = 8 * 1024)
        val receiver = Endpoint("receiver-id", receiverDir, scope, chunkSize = 8 * 1024)
        val size = 512 * 1024
        val source = writeSource("big.bin", size)
        val task = senderTask(source)
        sender.store.insert(task)
        val link1 = TestLink(sender, receiver, scope, dropAfterDataFrames = 10)

        val pausedSend = awaitState(sender.store, task.transferId, TransferTask.STATE_PAUSED)
        val pausedRecv = awaitTask(receiver.store, task.transferId)
        assertThat(pausedSend.state).isEqualTo(TransferTask.STATE_PAUSED)
        // 等待接收端暂停并记录已落盘进度。
        val recvPaused = withTimeout(30_000) {
            while (true) {
                val t = receiver.store.snapshot(task.transferId)
                if (t?.state == TransferTask.STATE_PAUSED) return@withTimeout t
                delay(10)
            }
            @Suppress("UNREACHABLE_CODE")
            error("unreachable")
        }
        val offset = recvPaused.bytesDone
        assertThat(offset).isGreaterThan(0L)
        assertThat(offset).isLessThan(size.toLong())
        assertThat(File(recvPaused.partPath).length()).isEqualTo(offset)
        link1.drop()

        // 重连同一对端，从接收端 offset 续传。
        val link2 = TestLink(sender, receiver, scope)
        awaitState(sender.store, task.transferId, TransferTask.STATE_SUCCESS)
        val received = awaitTask(receiver.store, task.transferId)
        assertThat(received.state).isEqualTo(TransferTask.STATE_SUCCESS)
        assertThat(File(received.destPath).readBytes()).isEqualTo(source.readBytes())
        // 第二次连接只应传输剩余字节。
        assertThat(link2.bytesFromA.get()).isEqualTo(size.toLong() - offset)
        assertThat(File(receiverDir, ".fastair").listFiles().orEmpty()).isEmpty()
        link2.drop()
        scope.cancel()
    }

    @Test
    fun receiverIgnoresDuplicateDataFrames() = runBlocking {
        val scope = scope()
        val receiver = Endpoint("receiver-id", receiverDir, scope)
        val sentFrames = ArrayList<ProtocolByte>()
        val engine = FileTransferEngine(
            store = receiver.store,
            files = receiver.fs,
            scope = scope,
            sendFrame = { frame ->
                sentFrames.add(frame)
                true
            },
            progressPersistBytes = 1L,
            progressPersistMs = 0L
        )
        val data = ByteArray(1024) { (it % 200).toByte() }
        val checksum = sha256(data)
        val id = UUID.randomUUID().toString()
        engine.onConnected("sender-id")
        engine.onFrame(TransferCodec.encodeBegin(FileBeginPayload(id, "dup.bin", data.size.toLong(), 0L, checksum)))
        val accept = sentFrames.mapNotNull { TransferCodec.decodeAccept(it) }.single()
        assertThat(accept.offset).isEqualTo(0L)
        engine.onFrame(TransferCodec.encodeData(FileDataPayload(id, 0L, data)))
        engine.onFrame(TransferCodec.encodeData(FileDataPayload(id, 0L, data))) // duplicate
        engine.onFrame(TransferCodec.encodeEnd(FileEndPayload(id, data.size.toLong(), checksum)))
        val done = sentFrames.mapNotNull { TransferCodec.decodeDone(it) }.single()
        assertThat(done.status.code).isEqualTo(0)
        val task = receiver.store.find(id)
        assertThat(task?.state).isEqualTo(TransferTask.STATE_SUCCESS)
        assertThat(File(task!!.destPath).readBytes()).isEqualTo(data)
        engine.onDisconnected(null)
        scope.cancel()
    }

    @Test
    fun receiverRejectsChecksumMismatchAndDeletesPart() = runBlocking {
        val scope = scope()
        val receiver = Endpoint("receiver-id", receiverDir, scope)
        val sentFrames = ArrayList<ProtocolByte>()
        val engine = FileTransferEngine(
            store = receiver.store,
            files = receiver.fs,
            scope = scope,
            sendFrame = { frame ->
                sentFrames.add(frame)
                true
            }
        )
        val original = ByteArray(128) { 1 }
        val corrupted = ByteArray(128) { 2 }
        val id = UUID.randomUUID().toString()
        val checksum = sha256(original)
        engine.onConnected("sender-id")
        engine.onFrame(TransferCodec.encodeBegin(FileBeginPayload(id, "bad.bin", 128, 0L, checksum)))
        engine.onFrame(TransferCodec.encodeData(FileDataPayload(id, 0L, corrupted)))
        engine.onFrame(TransferCodec.encodeEnd(FileEndPayload(id, 128, checksum)))
        val done = sentFrames.mapNotNull { TransferCodec.decodeDone(it) }.single()
        assertThat(done.status.code).isEqualTo(1)
        val task = receiver.store.find(id)
        assertThat(task?.state).isEqualTo(TransferTask.STATE_FAILED)
        assertThat(task?.errorCode).isEqualTo(TransferTask.ERROR_CHECKSUM)
        assertThat(File(task!!.partPath).exists()).isFalse()
        assertThat(File(receiverDir, "bad.bin").exists()).isFalse()
        engine.onDisconnected(null)
        scope.cancel()
    }

    @Test
    fun resumesAfterServiceRestartWithSameStoresAndPartFile() = runBlocking {
        val scope1 = scope()
        val sender1 = Endpoint("sender-id", senderDir, scope1, chunkSize = 8 * 1024)
        val receiver1 = Endpoint("receiver-id", receiverDir, scope1, chunkSize = 8 * 1024)
        val size = 512 * 1024
        val source = writeSource("restart.bin", size)
        val task = senderTask(source)
        sender1.store.insert(task)
        val link1 = TestLink(sender1, receiver1, scope1, dropAfterDataFrames = 8)
        awaitState(sender1.store, task.transferId, TransferTask.STATE_PAUSED)
        val pausedRecv = withTimeout(30_000) {
            while (true) {
                val t = receiver1.store.snapshot(task.transferId)
                if (t?.state == TransferTask.STATE_PAUSED) return@withTimeout t
                delay(10)
            }
            @Suppress("UNREACHABLE_CODE")
            error("unreachable")
        }
        val offset = pausedRecv.bytesDone
        assertThat(offset).isGreaterThan(0L)
        link1.drop()

        // 模拟服务/进程重启：新建引擎实例，复用同一任务存储和接收目录。
        val scope2 = scope()
        val sender2 = Endpoint("sender-id", senderDir, scope2, store = sender1.store, fs = sender1.fs)
        val receiver2 = Endpoint("receiver-id", receiverDir, scope2, store = receiver1.store, fs = receiver1.fs)
        receiver2.engine.pauseAllActiveOnStartup()
        sender2.engine.pauseAllActiveOnStartup()
        val link2 = TestLink(sender2, receiver2, scope2)
        awaitState(sender1.store, task.transferId, TransferTask.STATE_SUCCESS)
        val received = receiver1.store.find(task.transferId)
        assertThat(received?.state).isEqualTo(TransferTask.STATE_SUCCESS)
        assertThat(File(received!!.destPath).readBytes()).isEqualTo(source.readBytes())
        assertThat(link2.bytesFromA.get()).isEqualTo(size.toLong() - offset)
        link2.drop()
        scope1.cancel()
        scope2.cancel()
    }

    @Test
    fun offsetGapIsRejectedAndNextBeginResumes() = runBlocking {
        val scope = scope()
        val receiver = Endpoint("receiver-id", receiverDir, scope)
        val frames = ArrayList<ProtocolByte>()
        val engine = FileTransferEngine(
            store = receiver.store,
            files = receiver.fs,
            scope = scope,
            sendFrame = { frame ->
                frames.add(frame)
                true
            }
        )
        val id = UUID.randomUUID().toString()
        val size = 2048
        val data = ByteArray(size) { (it % 120).toByte() }
        val checksum = sha256(data)
        engine.onConnected("sender-id")
        engine.onFrame(TransferCodec.encodeBegin(FileBeginPayload(id, "gap.bin", size.toLong(), 0L, checksum)))
        // 跳到 offset=1024，缺少前 1024 字节：接收端应报错并暂停任务。
        engine.onFrame(TransferCodec.encodeData(FileDataPayload(id, 1024L, data.copyOfRange(1024, size))))
        assertThat(frames.mapNotNull { TransferCodec.decodeError(it) }.single().code)
            .isEqualTo(TransferTask.ERROR_OFFSET)
        val paused = receiver.store.find(id)
        assertThat(paused?.state).isEqualTo(TransferTask.STATE_PAUSED)

        // 再次 BEGIN 应从 offset=0 重新协商并接受正常数据。
        engine.onFrame(TransferCodec.encodeBegin(FileBeginPayload(id, "gap.bin", size.toLong(), 0L, checksum)))
        val accepts = frames.mapNotNull { TransferCodec.decodeAccept(it) }
        assertThat(accepts.last().offset).isEqualTo(0L)
        engine.onFrame(TransferCodec.encodeData(FileDataPayload(id, 0L, data)))
        engine.onFrame(TransferCodec.encodeEnd(FileEndPayload(id, size.toLong(), checksum)))
        val done = frames.mapNotNull { TransferCodec.decodeDone(it) }.single()
        assertThat(done.status.code).isEqualTo(0)
        assertThat(File(receiver.store.find(id)!!.destPath).readBytes()).isEqualTo(data)
        engine.onDisconnected(null)
        scope.cancel()
    }

    @Test
    fun peerCancelDeletesPartAndMarksReceiverCanceled() = runBlocking {
        val scope = scope()
        val receiver = Endpoint("receiver-id", receiverDir, scope)
        val frames = ArrayList<ProtocolByte>()
        val engine = FileTransferEngine(
            store = receiver.store,
            files = receiver.fs,
            scope = scope,
            sendFrame = { frame ->
                frames.add(frame)
                true
            },
            progressPersistBytes = 1L,
            progressPersistMs = 0L
        )
        val id = UUID.randomUUID().toString()
        val data = ByteArray(2048) { 7 }
        engine.onConnected("sender-id")
        engine.onFrame(TransferCodec.encodeBegin(FileBeginPayload(id, "cancel.bin", data.size.toLong(), 0L, sha256(data))))
        engine.onFrame(TransferCodec.encodeData(FileDataPayload(id, 0L, data)))
        val partPath = receiver.store.find(id)!!.partPath
        assertThat(File(partPath).exists()).isTrue()
        engine.onFrame(TransferCodec.encodeCancel(FileCancelPayload(id, "user canceled")))
        val task = receiver.store.find(id)!!
        assertThat(task.state).isEqualTo(TransferTask.STATE_CANCELED)
        assertThat(File(partPath).exists()).isFalse()
        assertThat(File(receiverDir, "cancel.bin").exists()).isFalse()
        engine.onDisconnected(null)
        scope.cancel()
    }

    @Test
    fun cancelTaskMarksQueuedTaskCanceledAndNotifiesListener() = runBlocking {
        val scope = scope()
        val sender = Endpoint("sender-id", senderDir, scope)
        val source = writeSource("cancel-queue.bin", 128)
        val task = senderTask(source)
        sender.store.insert(task)
        var finished: TransferTask? = null
        val engine = FileTransferEngine(
            store = sender.store,
            files = sender.fs,
            scope = scope,
            sendFrame = { true },
            listener = object : TransferListener {
                override fun onSendFinished(task: TransferTask) {
                    finished = task
                }
            }
        )
        engine.cancelTask(task.transferId)
        assertThat(sender.store.find(task.transferId)?.state)
            .isEqualTo(TransferTask.STATE_CANCELED)
        assertThat(finished?.state).isEqualTo(TransferTask.STATE_CANCELED)
        scope.cancel()
    }

    @Test
    fun cancelActiveOutboundMarksCanceledAndNotifiesOnce() = runBlocking {
        val scope = scope()
        val sender = Endpoint("sender-id", senderDir, scope, chunkSize = 8 * 1024)
        val source = writeSource("cancel-active.bin", 512 * 1024)
        val task = senderTask(source)
        sender.store.insert(task)
        val beginReached = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        var finished: TransferTask? = null
        val engine = FileTransferEngine(
            store = sender.store,
            files = sender.fs,
            scope = scope,
            sendFrame = { frame ->
                if (frame.getType() == ProtocolType.FILE_BEGIN) {
                    beginReached.complete(Unit)
                    gate.await()
                }
                true
            },
            listener = object : TransferListener {
                override fun onSendFinished(task: TransferTask) {
                    if (task.state == TransferTask.STATE_CANCELED) {
                        finished = task
                    }
                }
            }
        )
        engine.onConnected("receiver-id")
        withTimeout(30_000) { beginReached.await() }
        // 发送协程阻塞在 FILE_BEGIN 发送且持有写锁时取消；取消应先更新 DB，
        // 释放闸门后等待 ACCEPT 立即以取消异常结束并只通知一次。
        val cancelJob = scope.launch { engine.cancelTask(task.transferId) }
        awaitState(sender.store, task.transferId, TransferTask.STATE_CANCELED)
        gate.complete(Unit)
        withTimeout(15_000) { cancelJob.join() }
        withTimeout(15_000) {
            while (finished == null) delay(5)
        }
        assertThat(finished?.state).isEqualTo(TransferTask.STATE_CANCELED)
        assertThat(sender.store.find(task.transferId)?.state)
            .isEqualTo(TransferTask.STATE_CANCELED)
        engine.onDisconnected(null)
        scope.cancel()
    }

    private fun sha256(bytes: ByteArray): String {
        val digest = java.security.MessageDigest.getInstance("SHA-256").digest(bytes)
        return digest.joinToString("") { "%02x".format(it) }
    }
}
