package com.mob.lee.fastair.io

import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.io.Closeable
import java.io.EOFException
import java.net.InetSocketAddress
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.nio.channels.SelectionKey
import java.nio.channels.Selector
import java.nio.channels.ServerSocketChannel
import java.nio.channels.SocketChannel
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * 连接层可注入参数：握手配置、超时、时钟与 dialer。
 *
 * 默认值保持原有连接行为；测试可以注入更短的超时、受控时钟或自定义 dialer。
 */
class SocketOptions(
    val handshake: HandshakeConfig? = null,
    val connectTimeoutMs: Long = SocketService.CONNECT_TIMEOUT_MS,
    val heartbeatIntervalMs: Long = SocketService.HEARTBEAT_INTERVAL_MS,
    val heartbeatTimeoutMs: Long = SocketService.HEARTBEAT_TIMEOUT_MS,
    val writeTimeoutMs: Long = SocketService.WRITE_TIMEOUT_MS,
    val clock: () -> Long = { System.nanoTime() / 1_000_000L },
    val dialer: (host: String, port: Int, timeoutMs: Long) -> SocketChannel = { host, port, timeoutMs ->
        SocketService.connectWithTimeout(host, port, timeoutMs)
    }
)

/**
 * Created by Andy on 2017/11/29.
 */
class SocketService(private val options: SocketOptions = SocketOptions()) {

    /**
     * 待发送任务队列。只装 [Writer] 对象，不装字节：帧是 [handleWrite] 逐帧惰性
     * 驱动的，堆内存占用不随文件大小增长。
     *
     * 容量有界，满了让 [write] 挂起，把背压传回调用方；否则一次批量排队会在
     * 对端不读时无限堆积。
     */
    private val writers = Channel<QueuedWriter>(WRITE_QUEUE_CAPACITY)

    /** 当前连接的代次；用于丢弃在连接切换瞬间才入队的旧连接任务。 */
    @Volatile
    private var connectionGeneration = 0L

    private data class QueuedWriter(val writer: Writer, val generation: Long)

    /**
     * 指示当前连接是否已经开启
     */
    @Volatile
    var isConnected: Boolean = false
        private set

    /**
     * 当前连接所处的生命周期阶段
     * @see ConnectionState
     */
    @Volatile
    var state: ConnectionState = ConnectionState.IDLE
        private set

    /**
     * 通信通道
     */
    @Volatile
    private var channel: SocketChannel? = null

    @Volatile
    private var server: ServerSocketChannel? = null

    /** 服务端当前占用的对端；单对端策略下新连接会被拒绝。 */
    private val activePeer = AtomicReference<SocketChannel?>(null)

    private val listeners = CopyOnWriteArrayList<SocketStateListener>()

    /** 是否仍应维持连接；[close] 置为false后所有循环退出 */
    @Volatile
    private var running = false

    private val closed = AtomicBoolean(false)

    /** 最近一次读到任何字节的时间（使用注入的单调时钟），用于心跳判死 */
    @Volatile
    private var lastReadAt: Long = 0L

    /** 当前阻塞写帧的开始/最近进度时间，0 表示没有进行中的写。 */
    @Volatile
    private var writeBlockedSince: Long = 0L

    /** 本次连接丢失的原因（心跳/写超时/非法帧等），用于断链回调。 */
    @Volatile
    private var peerDisconnectCause: Exception? = null

    /** 握手阶段收到的对端稳定设备标识（未启用握手时为空）。 */
    @Volatile
    var remoteDeviceId: String? = null
        private set

    private var host: String? = null
    private var extra: Any? = null

    private fun now(): Long = options.clock()

    /**
     * 建立连接，host为空作为服务器，否则作为客户端。
     *
     * 客户端在连接失败后按指数退避重试，服务器在对端断开后回到监听状态等待下一个对端，
     * 两者都不会因为一次中断而放弃。该方法在 [close] 被调用前不会返回。
     *
     * @param context 承载读写循环的作用域
     * @param port 端口号
     * @param host 主机地址，当该参数为null时，则开启一个socket监听
     * @param extra 连接建立后随 [SocketStateListener.onConnected] 下发的附加数据
     **/
    suspend fun open(context: CoroutineScope, port: Int, host: String? = null, extra: Any? = null) {
        if (closed.get()) {
            return
        }
        Log.i(TAG, "try to connect ${host}:${port}")
        this.host = host
        this.extra = extra
        this.running = true
        this.peerDisconnectCause = null
        try {
            if (null != host) {
                clientLoop(context, port, host)
            } else {
                serverLoop(context, port)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Connect exception: ${e.message}")
            if (!closed.get()) {
                close(e)
            }
        }
    }

    /**
     * 客户端：连接失败或对端断开后按指数退避重试，直到 [close]。
     */
    private suspend fun clientLoop(context: CoroutineScope, port: Int, host: String) {
        var attempt = 0
        // Give the peer's group a moment to finish bringing its interface up.
        delay(INITIAL_DELAY_MS)
        while (running) {
            setState(ConnectionState.CONNECTING)
            var c: SocketChannel? = null
            try {
                c = options.dialer(host, port, options.connectTimeoutMs)
                attempt = 0
                Log.i(TAG, "Connect ${host} : ${port} success")
                onPeerReady(context, c)
            } catch (e: Exception) {
                Log.w(TAG, "Connect ${host} : ${port} failed: ${e.message}")
                closeQuietly(c)
                if (!running) {
                    break
                }
                attempt++
            }
            if (running) {
                setState(ConnectionState.RECONNECTING)
                val wait = backoffDelay(attempt)
                Log.i(TAG, "Reconnect in ${wait}ms")
                delay(wait)
            }
        }
    }

    /**
     * 服务器：常驻监听。对端断开后不关闭监听socket，而是回到accept等待下一个对端。
     *
     * 监听端口绑定失败不会永久关闭实例：进入 [ConnectionState.FAILED] 并回调
     * [SocketStateListener.onConnectionFailed]，后续可以再次调用 [open] 重试。
     * 同一时间只服务一个对端，额外连接会收到忙拒绝（握手模式下为 HELLO_REJECT）。
     */
    private suspend fun serverLoop(context: CoroutineScope, port: Int) {
        setState(ConnectionState.CONNECTING)
        var s: ServerSocketChannel? = null
        try {
            s = ServerSocketChannel.open()
            s.socket().reuseAddress = true
            s.socket().bind(InetSocketAddress(port))
            s.configureBlocking(true)
            server = s
        } catch (e: Exception) {
            Log.e(TAG, "Bind ${port} failed: ${e.message}")
            closeQuietly(s)
            running = false
            setState(ConnectionState.FAILED)
            listeners.forEach { it.onConnectionFailed(e) }
            return
        }
        Log.i(TAG, "Start listen ${port}")
        val listening = s
        try {
            while (running) {
                val c = try {
                    server?.accept()
                } catch (e: Exception) {
                    // Closing the server socket is how `close` unblocks this accept.
                    Log.i(TAG, "Accept interrupted: ${e.message}")
                    null
                }
                if (null == c || !running) {
                    break
                }
                Log.i(TAG, "Accept connect ${port} success")
                c.socket().tcpNoDelay = true
                c.configureBlocking(true)
                if (!activePeer.compareAndSet(null, c)) {
                    Log.w(TAG, "Another peer is active, rejecting new connection.")
                    rejectPeer(c, "busy")
                    continue
                }
                context.launch {
                    try {
                        onPeerReady(context, c)
                    } finally {
                        activePeer.compareAndSet(c, null)
                        if (running) {
                            setState(ConnectionState.CONNECTING)
                        }
                    }
                }
            }
        } finally {
            closeQuietly(listening)
            if (server === listening) {
                server = null
            }
        }
    }

    /** 单对端策略下拒绝新对端；握手模式尽量告知原因。 */
    private fun rejectPeer(c: SocketChannel, reason: String) {
        try {
            if (options.handshake != null) {
                val frame = ProtocolByte.wrap(reason.toByteArray(Charsets.UTF_8), ProtocolType.HELLO_REJECT).bytes
                while (frame.hasRemaining()) {
                    c.write(frame)
                }
            }
        } catch (_: Exception) {
            // Peer may already be gone.
        }
        closeQuietly(c)
    }

    /**
     * 为一个已建立的对端完成握手、运行读写与心跳，直到该对端断开。
     * 返回后调用方决定是重连还是回到监听。
     */
    private suspend fun onPeerReady(context: CoroutineScope, c: SocketChannel) {
        // A close may have landed while the connect was still completing.
        if (!running) {
            closeQuietly(c)
            return
        }
        // Publish the channel before handshake so close() can unblock it.
        channel = c
        remoteDeviceId = null
        val handshake = options.handshake
        if (null != handshake) {
            val failure = performHandshake(c, handshake)
            if (null != failure) {
                Log.w(TAG, "Handshake failed: ${failure.message}")
                if (channel === c) {
                    channel = null
                }
                if (running && !closed.get()) {
                    listeners.forEach { it.onPeerRejected(failure) }
                }
                closeQuietly(c)
                return
            }
        }
        if (!running || closed.get()) {
            if (channel === c) {
                channel = null
            }
            closeQuietly(c)
            return
        }
        peerDisconnectCause = null
        connectionGeneration += 1L
        lastReadAt = now()
        writeBlockedSince = 0L
        isConnected = true
        setState(ConnectionState.CONNECTED)
        val writeMutex = Mutex()
        val perConnection = Job(context.coroutineContext[Job])
        // Let listeners reset per-session state before the read loop can deliver frames.
        listeners.forEach { it.onConnected(c, extra) }
        val readJob = context.launch(perConnection + Dispatchers.IO) { handleRead(c) }
        context.launch(perConnection + Dispatchers.IO) { handleWrite(c, writeMutex) }
        context.launch(perConnection + Dispatchers.IO) { handleHeartbeat(c, writeMutex) }
        context.launch(perConnection + Dispatchers.IO) { handleWatchdog(c) }

        readJob.join()
        perConnection.cancelAndJoin()
        // Anything still queued belongs to this connection and can never be sent
        // now. Letting it survive into the next connection would put bare body
        // frames on the wire, and the peer would splice them into a file.
        discardPendingWriters()
        closeQuietly(c)
        if (channel === c) {
            channel = null
        }
        writeBlockedSince = 0L
        isConnected = false
        if (!closed.get()) {
            val cause = peerDisconnectCause
            listeners.forEach { it.onConnectionLost(cause) }
        }
    }

    /**
     * 在非阻塞模式下完成应用层握手，带总超时；返回 null 表示成功。
     * 成功或失败后都把 channel 切回阻塞模式，交给主读写循环。
     */
    private fun performHandshake(c: SocketChannel, config: HandshakeConfig): Exception? {
        val selector = try {
            Selector.open()
        } catch (e: Exception) {
            return e
        }
        try {
            c.configureBlocking(false)
            val deadline = now() + config.timeoutMs
            val hello = ProtocolByte.wrap(
                HandshakeCodec.encode(config.protocolVersion, config.serviceType, config.deviceId),
                ProtocolType.HELLO
            ).bytes
            writeWithDeadline(c, selector, hello, deadline)

            val header = ByteBuffer.wrap(readExactWithDeadline(c, selector, ProtocolByte.HEAD_LENGTH, deadline))
            val type = header.get()
            val length = header.getInt()
            if (type == ProtocolType.HELLO_REJECT) {
                val reason = if (length in 0..MAX_HANDSHAKE_BYTES) {
                    String(readExactWithDeadline(c, selector, length, deadline), Charsets.UTF_8)
                } else {
                    "rejected"
                }
                return IllegalStateException("peer rejected handshake: $reason")
            }
            if (type != ProtocolType.HELLO) {
                return IllegalStateException("unexpected handshake frame type $type")
            }
            if (length < 0 || length > MAX_HANDSHAKE_BYTES) {
                return IllegalStateException("invalid handshake length $length")
            }
            val payload = HandshakeCodec.decode(readExactWithDeadline(c, selector, length, deadline))
                ?: return IllegalStateException("invalid handshake payload")
            if (payload.protocolVersion != config.protocolVersion) {
                return IllegalStateException(
                    "protocol version mismatch: peer=${payload.protocolVersion}, local=${config.protocolVersion}"
                )
            }
            if (payload.serviceType != config.serviceType) {
                return IllegalStateException(
                    "service type mismatch: peer=${payload.serviceType}, local=${config.serviceType}"
                )
            }
            remoteDeviceId = payload.deviceId
            return null
        } catch (e: Exception) {
            return e
        } finally {
            try {
                selector.close()
            } catch (_: Exception) {
            }
            try {
                if (c.isOpen) {
                    c.configureBlocking(true)
                }
            } catch (_: Exception) {
            }
        }
    }

    private fun writeWithDeadline(c: SocketChannel, selector: Selector, bytes: ByteBuffer, deadline: Long) {
        while (bytes.hasRemaining()) {
            val remaining = deadline - now()
            if (remaining <= 0L) {
                throw SocketTimeoutException("handshake timeout")
            }
            c.register(selector, SelectionKey.OP_WRITE)
            val ready = selector.select(remaining.coerceAtLeast(1L))
            selector.selectedKeys().clear()
            if (ready > 0) {
                c.write(bytes)
            }
        }
    }

    private fun readExactWithDeadline(c: SocketChannel, selector: Selector, size: Int, deadline: Long): ByteArray {
        val buffer = ByteBuffer.allocate(size)
        while (buffer.hasRemaining()) {
            val remaining = deadline - now()
            if (remaining <= 0L) {
                throw SocketTimeoutException("handshake timeout")
            }
            c.register(selector, SelectionKey.OP_READ)
            val ready = selector.select(remaining.coerceAtLeast(1L))
            selector.selectedKeys().clear()
            if (ready > 0) {
                val count = c.read(buffer)
                if (count < 0) {
                    throw EOFException("peer closed during handshake")
                }
            }
        }
        return buffer.array()
    }

    /**
     * 提交一个写任务。
     *
     * 队列满时挂起等待，把写压力传回调用方，避免无限缓冲；对端长时间不消费
     * （超过 [WRITE_STALL_TIMEOUT_MS]）则放弃并返回 false。
     *
     * @return false 表示这批数据确定无法送达，调用方应自行收尾
     *         （关闭流、把记录标记为失败），不能指望重连后补发。
     */
    suspend fun write(writer: Writer): Boolean {
        if (!running || closed.get() || !isConnected) {
            return false
        }
        val generation = connectionGeneration
        val accepted = withTimeoutOrNull(WRITE_STALL_TIMEOUT_MS) {
            writers.send(QueuedWriter(writer, generation))
            true
        }
        if (true != accepted) {
            Log.w(TAG, "Write queue stayed full for ${WRITE_STALL_TIMEOUT_MS}ms, dropping task.")
            return false
        }
        return true
    }

    /**
     * 永久关闭连接，释放端口。可重复调用。
     */
    fun close(e: Exception? = null) {
        if (!closed.compareAndSet(false, true)) {
            return
        }
        running = false
        state = ConnectionState.CLOSED
        writers.close()
        // Nobody will drain the queue any more; release what is left in it.
        discardPendingWriters()
        closeQuietly(channel)
        channel = null
        closeQuietly(server)
        server = null
        activePeer.set(null)
        writeBlockedSince = 0L
        isConnected = false
        listeners.forEach { it.onStateChanged(ConnectionState.CLOSED) }
        listeners.forEach { it.onDisconnected(e) }
    }

    /**
     * 读取数据
     *
     * 1、读取固定的5个字节，里面包含4个字节的内容长度，和1个字节的类型标识
     * 2、分解类型和长度
     * 3、读取真正内容
     * 4、组装成消息对象，通知每个监听
     *
     * 心跳帧在此处消化，不会下发给监听者。握手帧在 onPeerReady 里提前处理。
     *
     * @see ProtocolType
     * @see ProtocolByte
     */
    private suspend fun handleRead(c: SocketChannel) {
        Log.i(TAG, "Start handle read.")
        while (running && c.isOpen) {
            try {
                listeners.forEach { it.onReadStart(c) }
                val head = readFix(c, ProtocolByte.HEAD_LENGTH)
                if (head.remaining() < ProtocolByte.HEAD_LENGTH) {
                    Log.i(TAG, "Peer closed the connection.")
                    break
                }
                val type = head.get()
                val length = head.getInt()
                if (length < 0 || length > MAX_FRAME_BYTES) {
                    val error = IllegalStateException("Invalid frame length $length")
                    Log.e(TAG, "Invalid frame length $length, dropping connection.")
                    peerDisconnectCause = error
                    listeners.forEach { it.onReadError(c, error) }
                    break
                }
                lastReadAt = now()
                if (ProtocolType.HEARTBEAT == type) {
                    continue
                }
                val bytes = readFix(c, length)
                if (bytes.remaining() < length) {
                    Log.i(TAG, "Peer closed mid-payload.")
                    break
                }
                listeners.forEach {
                    it.onReadFinished(c, ProtocolByte.wrap(bytes.array(), type))
                }
            } catch (e: Exception) {
                if (!running || !c.isOpen) {
                    Log.i(TAG, "Read loop stopped: ${e.message}")
                    break
                }
                Log.e(TAG, "Read exception: ${e.message}")
                peerDisconnectCause = e
                listeners.forEach { it.onReadError(c, e) }
                break
            }
        }
    }

    /**
     * 发送数据。帧是逐帧惰性从 [Writer] 拉取的，堆占用不随文件大小增长。
     * 写锁保证与心跳帧不会交错；写阻塞由 watchdog 超时关闭通道解除。
     */
    private suspend fun handleWrite(c: SocketChannel, writeMutex: Mutex) {
        Log.i(TAG, "Start handle write.")
        while (running && c.isOpen) {
            val queued = try {
                writers.receive()
            } catch (e: Exception) {
                Log.i(TAG, "Write loop stopped: ${e.message}")
                return
            }
            val writer = queued.writer
            // The connection may have been replaced while this task sat in the
            // queue (or completed enqueueing during teardown); sending it now
            // would corrupt the new peer's stream.
            if (!running || channel !== c || queued.generation != connectionGeneration) {
                Log.i(TAG, "Discarding queued writer for a stale connection.")
                notifyCancelled(c, writer, IllegalStateException("connection no longer active"))
                continue
            }
            try {
                listeners.forEach { it.onWriteStart(c, writer) }
                for (d in writer) {
                    // A peer that closed gracefully keeps accepting bytes into the
                    // socket buffer, so a blocking write would never notice the
                    // cancellation that tears this connection down.
                    currentCoroutineContext().ensureActive()
                    val bytes = d.bytes
                    writeMutex.withLock {
                        currentCoroutineContext().ensureActive()
                        writeBlockedSince = now()
                        try {
                            while (bytes.hasRemaining()) {
                                val written = c.write(bytes)
                                if (written > 0) {
                                    writeBlockedSince = now()
                                }
                            }
                        } finally {
                            writeBlockedSince = 0L
                        }
                    }
                }
                listeners.forEach { it.onWriteFinished(c, writer) }
            } catch (e: Exception) {
                // Also reached when the connection is being torn down: a peer that
                // closed gracefully keeps accepting into its socket buffer, so the
                // blocking write only ends when ensureActive() throws above.
                if (e !is CancellationException) {
                    Log.e(TAG, "Write exception: ${e.message}")
                }
                listeners.forEach { it.onWriteError(c, e, writer) }
                writer.cancel(e)
                // Unblock the read loop so the connection is torn down once.
                closeQuietly(c)
                return
            }
        }
    }

    /**
     * 把队列里剩余的任务逐个作废，让它们释放持有的资源并标记为失败。
     * 不清理的话，一个被中断的发送会一直停在传输中状态。
     */
    private fun discardPendingWriters() {
        while (true) {
            val queued = writers.tryReceive().getOrNull() ?: break
            notifyCancelled(
                channel,
                queued.writer,
                IllegalStateException("connection lost before the task was sent")
            )
        }
    }

    private fun notifyCancelled(c: SocketChannel?, writer: Writer, cause: Exception) {
        val target = c
        if (null != target) {
            listeners.forEach { it.onWriteError(target, cause, writer) }
        }
        try {
            writer.cancel(cause)
        } catch (e: Exception) {
            Log.e(TAG, "Writer cancel failed: ${e.message}")
        }
    }

    /**
     * 周期性直接发送心跳帧；心跳不占业务写队列，队列满时也不会被饿死。
     * 与业务数据帧共用写锁，按整帧写出，避免帧交错。
     */
    private suspend fun handleHeartbeat(c: SocketChannel, writeMutex: Mutex) {
        while (running && c.isOpen) {
            delay(options.heartbeatIntervalMs)
            if (!running || !c.isOpen) {
                return
            }
            // Do not queue behind a long business write; watchdog will handle a
            // wedged peer. Skipping this round still leaves the next tick.
            if (!writeMutex.tryLock()) {
                continue
            }
            try {
                if (!running || !c.isOpen) {
                    return
                }
                val frame = ProtocolByte.wrap(EMPTY, ProtocolType.HEARTBEAT).bytes
                writeBlockedSince = now()
                try {
                    while (frame.hasRemaining()) {
                        val written = c.write(frame)
                        if (written > 0) {
                            writeBlockedSince = now()
                        }
                    }
                } finally {
                    writeBlockedSince = 0L
                }
            } catch (e: Exception) {
                if (running && c.isOpen) {
                    Log.w(TAG, "Heartbeat write failed: ${e.message}")
                }
                closeQuietly(c)
                return
            } finally {
                writeMutex.unlock()
            }
        }
    }

    /**
     * 独立看门狗：心跳超时或单次写长时间无进展时关闭通道，触发重连。
     * 关闭通道是打断阻塞读/写的手段。
     */
    private suspend fun handleWatchdog(c: SocketChannel) {
        val interval = minOf(options.heartbeatIntervalMs, WATCHDOG_INTERVAL_MS).coerceAtLeast(20L)
        while (running && c.isOpen) {
            delay(interval)
            if (!running || !c.isOpen) {
                return
            }
            val now = now()
            if (now - lastReadAt > options.heartbeatTimeoutMs) {
                Log.w(TAG, "Heartbeat timeout, dropping connection.")
                closeQuietly(c)
                return
            }
            val blockedSince = writeBlockedSince
            if (blockedSince > 0L && now - blockedSince > options.writeTimeoutMs) {
                Log.w(TAG, "Write stalled for more than ${options.writeTimeoutMs}ms, dropping connection.")
                closeQuietly(c)
                return
            }
        }
    }

    /**
     * 读取特定长度的字节，可能会阻塞
     */
    private fun readFix(channel: SocketChannel, targetSize: Int): ByteBuffer {
        val buffer = ByteBuffer.allocate(targetSize)
        while (buffer.hasRemaining() && running) {
            // A positive count means data was read; the channel is blocking so a
            // call parks until data arrives. -1 (EOF) means the peer closed.
            if (-1 == channel.read(buffer)) {
                break
            }
        }
        buffer.flip()
        return buffer
    }

    /**
     * 指数退避：500ms起，每次翻倍，封顶[MAX_BACKOFF_MS]
     */
    private fun backoffDelay(attempt: Int): Long = backoffDelayOf(attempt)

    private fun setState(next: ConnectionState) {
        if (state == next) {
            return
        }
        state = next
        Log.i(TAG, "Connection state -> $next")
        listeners.forEach { it.onStateChanged(next) }
    }

    private fun closeQuietly(c: Closeable?) {
        try {
            c?.close()
        } catch (e: Exception) {
            // Already closed, or the peer vanished first.
        }
    }

    fun addListener(listener: SocketStateListener): SocketStateListener {
        listeners.add(listener)
        return listener
    }

    fun removeListener(listener: SocketStateListener?) {
        listeners.remove(listener)
    }

    fun isGroupOwner() = null != server

    interface SocketStateListener {
        fun onConnected(channel: SocketChannel, extra: Any?)

        /**
         * 连接被永久关闭时回调，瞬时断开不会触发。
         * 瞬时断开请使用[onStateChanged]和[onConnectionLost]。
         */
        fun onDisconnected(exception: Exception?)

        /**
         * 连接状态变化，包括自动重连过程中的[ConnectionState.RECONNECTING]。
         */
        fun onStateChanged(state: ConnectionState) {}

        /**
         * 瞬时断链（连接会继续重连），用于业务层清理当前会话上下文。
         */
        fun onConnectionLost(exception: Exception?) {}

        /**
         * 监听端口绑定等致命连接建立失败；实例可重试/重建。
         */
        fun onConnectionFailed(exception: Exception) {}

        /**
         * 单个对端的握手/接入被拒绝（版本不符、服务类型不符、超时、对端忙）。
         */
        fun onPeerRejected(exception: Exception) {}

        fun onReadStart(channel: SocketChannel)
        fun onReadFinished(channel: SocketChannel, data: ProtocolByte)
        fun onReadError(channel: SocketChannel, exception: Exception)

        fun onWriteStart(channel: SocketChannel, writer: Writer)
        fun onWriteFinished(channel: SocketChannel, writer: Writer)

        fun onWriteError(channel: SocketChannel, exception: Exception, writer: Writer?)
    }

    companion object {
        const val TAG = "SocketService"

        /** 心跳发送间隔 */
        const val HEARTBEAT_INTERVAL_MS = 3_000L

        /** 判死窗口：超过该时长未收到任何字节即认为对端已消失 */
        const val HEARTBEAT_TIMEOUT_MS = 10_000L

        /** 单次 socket 写长时间无进展则判死 */
        const val WRITE_TIMEOUT_MS = 10_000L

        /** 客户端建连超时 */
        const val CONNECT_TIMEOUT_MS = 5_000L

        /** 首次连接前的等待，留给对端网络接口就绪 */
        const val INITIAL_DELAY_MS = 500L

        const val BASE_BACKOFF_MS = 500L

        const val MAX_BACKOFF_MS = 10_000L

        /** 单个协议帧的上限，防止错误长度导致巨额分配 */
        const val MAX_FRAME_BYTES = 8 * 1024 * 1024

        /** 握手负载上限 */
        const val MAX_HANDSHAKE_BYTES = 4 * 1024

        /** 看门狗检查间隔上限 */
        const val WATCHDOG_INTERVAL_MS = 1_000L

        /**
         * 待发送任务队列容量。满后 [write] 挂起，把背压传回调用方。
         * 队列只装 Writer 对象，不装字节，所以这个数字很小就够。
         */
        const val WRITE_QUEUE_CAPACITY = 32

        /** 队列持续满这么久就放弃该任务，避免调用方永久挂起 */
        const val WRITE_STALL_TIMEOUT_MS = HEARTBEAT_TIMEOUT_MS

        /**
         * 第[attempt]次重试前应等待的毫秒数。从[BASE_BACKOFF_MS]起每次翻倍，
         * 封顶[MAX_BACKOFF_MS]。
         */
        @JvmStatic
        fun backoffDelayOf(attempt: Int): Long {
            val shift = (attempt - 1).coerceIn(0, MAX_BACKOFF_SHIFT)
            return (BASE_BACKOFF_MS shl shift).coerceAtMost(MAX_BACKOFF_MS)
        }

        /**
         * 非阻塞连接 + Selector 超时，避免不可达地址在阻塞 connect 上长时间挂起。
         * 返回时 channel 已切回阻塞模式。
         */
        @JvmStatic
        fun connectWithTimeout(host: String, port: Int, timeoutMs: Long): SocketChannel {
            val c = SocketChannel.open()
            var selector: Selector? = null
            try {
                c.socket().reuseAddress = true
                c.socket().tcpNoDelay = true
                c.configureBlocking(false)
                val immediate = c.connect(InetSocketAddress(host, port))
                if (!immediate) {
                    selector = Selector.open()
                    c.register(selector, SelectionKey.OP_CONNECT)
                    try {
                        val deadline = System.nanoTime() + timeoutMs * 1_000_000L
                        while (true) {
                            val remaining = deadline - System.nanoTime()
                            if (remaining <= 0L) {
                                throw SocketTimeoutException("Connect ${host}:${port} timed out after ${timeoutMs}ms")
                            }
                            val ready = selector.select((remaining / 1_000_000L).coerceAtLeast(1L))
                            selector.selectedKeys().clear()
                            if (c.isConnected) {
                                break
                            }
                            if (ready > 0 && c.finishConnect()) {
                                break
                            }
                        }
                    } finally {
                        selector.close()
                        selector = null
                    }
                }
                c.configureBlocking(true)
                return c
            } catch (e: Exception) {
                try {
                    c.close()
                } catch (_: Exception) {
                }
                throw e
            } finally {
                try {
                    selector?.close()
                } catch (_: Exception) {
                }
            }
        }

        private const val MAX_BACKOFF_SHIFT = 5

        private val EMPTY = ByteArray(0)
    }
}
