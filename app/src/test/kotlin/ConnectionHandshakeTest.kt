import com.google.common.truth.Truth.assertThat
import com.mob.lee.fastair.io.ConnectionState
import com.mob.lee.fastair.io.HandshakeCodec
import com.mob.lee.fastair.io.HandshakeConfig
import com.mob.lee.fastair.io.ProtocolByte
import com.mob.lee.fastair.io.ProtocolType
import com.mob.lee.fastair.io.SocketOptions
import com.mob.lee.fastair.io.SocketService
import com.mob.lee.fastair.io.StringWriter
import com.mob.lee.fastair.io.Writer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Test
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.nio.channels.ServerSocketChannel
import java.nio.channels.SocketChannel
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 第一轮连接修复新增的契约测试：握手校验、建连超时注入、写看门狗与
 * 满写队列时心跳不被饿死。
 */
class ConnectionHandshakeTest {

    private class Recorder : SocketService.SocketStateListener {
        val states = Collections.synchronizedList(ArrayList<ConnectionState>())
        val payloads = Collections.synchronizedList(ArrayList<ProtocolByte>())
        val rejectedCalls = Collections.synchronizedList(ArrayList<Exception>())

        val connected = CountDownLatch(1)
        val rejected = CountDownLatch(1)
        @Volatile
        var connectedCount = 0

        override fun onConnected(channel: SocketChannel, extra: Any?) {
            connectedCount++
            connected.countDown()
        }

        override fun onDisconnected(exception: Exception?) {}

        override fun onConnectionLost(exception: Exception?) {}

        override fun onConnectionFailed(exception: Exception) {}

        override fun onPeerRejected(exception: Exception) {
            rejectedCalls.add(exception)
            rejected.countDown()
        }

        override fun onStateChanged(state: ConnectionState) {
            states.add(state)
        }

        override fun onReadStart(channel: SocketChannel) {}

        override fun onReadFinished(channel: SocketChannel, data: ProtocolByte) {
            payloads.add(data)
        }

        override fun onReadError(channel: SocketChannel, exception: Exception) {}

        override fun onWriteStart(channel: SocketChannel, writer: Writer) {}

        override fun onWriteFinished(channel: SocketChannel, writer: Writer) {}

        override fun onWriteError(channel: SocketChannel, exception: Exception, writer: Writer?) {}

        fun awaitConnected(seconds: Long = 10) = connected.await(seconds, TimeUnit.SECONDS)

        fun awaitRejected(seconds: Long = 10) = rejected.await(seconds, TimeUnit.SECONDS)

        fun awaitState(state: ConnectionState, seconds: Long = 10, fromIndex: Int = 0): Boolean {
            val deadline = System.currentTimeMillis() + seconds * 1000
            while (System.currentTimeMillis() < deadline) {
                synchronized(states) {
                    if (states.drop(fromIndex).contains(state)) {
                        return true
                    }
                }
                Thread.sleep(20)
            }
            return false
        }

        fun stateCount() = synchronized(states) { states.size }
    }

    private class EndlessWriter : Writer {
        val cancelled = CountDownLatch(1)

        override fun hasNext() = true

        override fun next(): ProtocolByte = ProtocolByte.bytes(ByteArray(9 * 1024))

        override fun cancel(cause: Exception) {
            cancelled.countDown()
        }
    }

    private class TrackingWriter(val value: String) : Writer {
        private var remaining = true

        override fun hasNext() = remaining

        override fun next(): ProtocolByte = ProtocolByte.string(value).also { remaining = false }
    }

    private fun scope() = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private fun freePort(): Int = ServerSocket(0).use { it.localPort }

    private fun handshaking(
        recorder: Recorder,
        serviceType: Int = HandshakeCodec.SERVICE_FILE,
        protocolVersion: Int = HandshakeCodec.PROTOCOL_VERSION,
        timeoutMs: Long = 5_000L
    ) = SocketService(
        SocketOptions(
            handshake = HandshakeConfig(
                serviceType = serviceType,
                deviceId = "handshake-test",
                protocolVersion = protocolVersion,
                timeoutMs = timeoutMs
            )
        )
    ).apply { addListener(recorder) }

    @Test
    fun handshakeSucceedsAndDataFlows() {
        val port = freePort()
        val scope = scope()
        val serverRecorder = Recorder()
        val clientRecorder = Recorder()
        val server = handshaking(serverRecorder)
        val client = handshaking(clientRecorder)

        try {
            scope.launch { server.open(scope, port) }
            Thread.sleep(300)
            scope.launch { client.open(scope, port, HOST) }

            assertThat(serverRecorder.awaitConnected()).isTrue()
            assertThat(clientRecorder.awaitConnected()).isTrue()

            runBlocking { assertThat(client.write(StringWriter("hello"))).isTrue() }
            val deadline = System.currentTimeMillis() + 10_000
            while (System.currentTimeMillis() < deadline) {
                if (serverRecorder.payloads.any {
                        it.getType() == ProtocolType.W && it.getString() == "hello"
                    }
                ) {
                    break
                }
                Thread.sleep(20)
            }
            assertThat(serverRecorder.payloads.any {
                it.getType() == ProtocolType.W && it.getString() == "hello"
            }).isTrue()
        } finally {
            client.close()
            server.close()
            scope.cancel()
        }
    }

    @Test
    fun handshakeRejectsProtocolVersionMismatch() {
        val port = freePort()
        val scope = scope()
        val serverRecorder = Recorder()
        val clientRecorder = Recorder()
        val server = handshaking(serverRecorder, protocolVersion = 1)
        val client = handshaking(clientRecorder, protocolVersion = 2)

        try {
            scope.launch { server.open(scope, port) }
            Thread.sleep(300)
            scope.launch { client.open(scope, port, HOST) }

            assertThat(serverRecorder.awaitRejected(seconds = 10)).isTrue()
            assertThat(clientRecorder.awaitRejected(seconds = 10)).isTrue()
            assertThat(serverRecorder.connectedCount).isEqualTo(0)
            assertThat(clientRecorder.connectedCount).isEqualTo(0)
        } finally {
            client.close()
            server.close()
            scope.cancel()
        }
    }

    @Test
    fun handshakeRejectsServiceTypeMismatch() {
        val port = freePort()
        val scope = scope()
        val serverRecorder = Recorder()
        val clientRecorder = Recorder()
        val server = handshaking(serverRecorder, serviceType = HandshakeCodec.SERVICE_FILE)
        val client = handshaking(clientRecorder, serviceType = HandshakeCodec.SERVICE_MESSAGE)

        try {
            scope.launch { server.open(scope, port) }
            Thread.sleep(300)
            scope.launch { client.open(scope, port, HOST) }

            assertThat(serverRecorder.awaitRejected(seconds = 10)).isTrue()
            assertThat(clientRecorder.awaitRejected(seconds = 10)).isTrue()
            assertThat(serverRecorder.connectedCount).isEqualTo(0)
            assertThat(clientRecorder.connectedCount).isEqualTo(0)
        } finally {
            client.close()
            server.close()
            scope.cancel()
        }
    }

    @Test
    fun handshakeTimesOutWhenPeerNeverReplies() {
        val silent = ServerSocket(0)
        val port = silent.localPort
        val scope = scope()
        val recorder = Recorder()
        val client = handshaking(recorder, timeoutMs = 200)

        try {
            scope.launch { client.open(scope, port, HOST) }
            assertThat(recorder.awaitRejected(seconds = 10)).isTrue()
            assertThat(recorder.rejectedCalls.first().message.orEmpty())
                .contains("timeout")
            assertThat(recorder.connectedCount).isEqualTo(0)
        } finally {
            client.close()
            silent.close()
            scope.cancel()
        }
    }

    @Test
    fun connectTimeoutIsPassedToDialerAndRetried() {
        val scope = scope()
        val recorder = Recorder()
        var seenTimeout = -1L
        val client = SocketService(
            SocketOptions(
                connectTimeoutMs = 321L,
                dialer = { _, _, timeoutMs ->
                    seenTimeout = timeoutMs
                    throw SocketTimeoutException("dialer timeout")
                }
            )
        ).apply { addListener(recorder) }

        try {
            scope.launch { client.open(scope, freePort(), HOST) }
            assertThat(recorder.awaitState(ConnectionState.RECONNECTING, seconds = 5)).isTrue()
            assertThat(seenTimeout).isEqualTo(321L)
            assertThat(recorder.connectedCount).isEqualTo(0)
        } finally {
            client.close()
            scope.cancel()
        }
    }

    @Test
    fun writeWatchdogAbortsBlockedWrite() {
        val silent = ServerSocket(0)
        val port = silent.localPort
        val scope = scope()
        val recorder = Recorder()
        val client = SocketService(
            SocketOptions(
                heartbeatIntervalMs = 100,
                heartbeatTimeoutMs = 5_000,
                writeTimeoutMs = 300
            )
        ).apply { addListener(recorder) }
        var peer: java.net.Socket? = null

        try {
            scope.launch { client.open(scope, port, HOST) }
            // 接住连接但永不读取，使客户端写缓冲被填满后阻塞在 write。
            peer = silent.accept()
            assertThat(recorder.awaitConnected(seconds = 10)).isTrue()
            val writer = EndlessWriter()
            runBlocking { assertThat(client.write(writer)).isTrue() }
            assertThat(recorder.awaitState(ConnectionState.RECONNECTING, seconds = 5)).isTrue()
            assertThat(writer.cancelled.await(5, TimeUnit.SECONDS)).isTrue()
        } finally {
            try {
                peer?.close()
            } catch (_: Exception) {
            }
            client.close()
            silent.close()
            scope.cancel()
        }
    }

    @Test
    fun heartbeatIsNotStarvedByFullWriteQueue() {
        val serverChannel = ServerSocketChannel.open()
        serverChannel.socket().reuseAddress = true
        serverChannel.socket().bind(InetSocketAddress(HOST, 0))
        val port = (serverChannel.socket().localSocketAddress as InetSocketAddress).port
        val scope = scope()
        val recorder = Recorder()
        val client = SocketService(
            SocketOptions(
                heartbeatIntervalMs = 50,
                heartbeatTimeoutMs = 2_000,
                writeTimeoutMs = 5_000
            )
        ).apply { addListener(recorder) }
        val heartbeatSeen = CountDownLatch(1)
        val stop = AtomicBoolean(false)
        var peer: SocketChannel? = null
        var readerThread: Thread? = null
        var heartbeatThread: Thread? = null

        try {
            scope.launch { client.open(scope, port, HOST) }
            val accepted = serverChannel.accept()
            peer = accepted
            accepted.configureBlocking(true)
            assertThat(recorder.awaitConnected(seconds = 10)).isTrue()

            readerThread = Thread {
                run {
                    val header = ByteBuffer.allocate(5)
                    try {
                        while (!stop.get()) {
                            header.clear()
                            while (header.hasRemaining()) {
                                if (accepted.read(header) < 0) return@run
                            }
                            header.flip()
                            val type = header.get()
                            val length = header.getInt()
                            if (length < 0 || length > 1024 * 1024) return@run
                            val payload = ByteBuffer.allocate(length)
                            while (payload.hasRemaining()) {
                                if (accepted.read(payload) < 0) return@run
                            }
                            if (type == ProtocolType.HEARTBEAT) {
                                heartbeatSeen.countDown()
                            }
                        }
                    } catch (_: Exception) {
                    }
                }
            }.apply {
                isDaemon = true
                start()
            }

            heartbeatThread = Thread {
                val frame = ProtocolByte.wrap(ByteArray(0), ProtocolType.HEARTBEAT).bytes.array()
                try {
                    while (!stop.get()) {
                        val buffer = ByteBuffer.wrap(frame)
                        while (buffer.hasRemaining()) {
                            accepted.write(buffer)
                        }
                        Thread.sleep(20)
                    }
                } catch (_: Exception) {
                }
            }.apply {
                isDaemon = true
                start()
            }

            // 一个无限 Writer 占住写循环，再填满 32 个待发送槽位。
            runBlocking { assertThat(client.write(EndlessWriter())).isTrue() }
            Thread.sleep(100)
            repeat(SocketService.WRITE_QUEUE_CAPACITY) { index ->
                runBlocking { assertThat(client.write(TrackingWriter("q$index"))).isTrue() }
            }

            // 业务队列已满，心跳帧仍必须在不排队的情况下到达对端。
            assertThat(heartbeatSeen.await(5, TimeUnit.SECONDS)).isTrue()
        } finally {
            stop.set(true)
            try {
                peer?.close()
            } catch (_: Exception) {
            }
            try {
                serverChannel.close()
            } catch (_: Exception) {
            }
            client.close()
            scope.cancel()
            readerThread?.interrupt()
            heartbeatThread?.interrupt()
        }
    }

    private companion object {
        const val HOST = "127.0.0.1"
    }
}
