import com.google.common.truth.Truth.assertThat
import com.mob.lee.fastair.io.ConnectionState
import com.mob.lee.fastair.io.HandshakeCodec
import com.mob.lee.fastair.io.HandshakeConfig
import com.mob.lee.fastair.io.ProtocolByte
import com.mob.lee.fastair.io.ProtocolType
import com.mob.lee.fastair.io.SocketOptions
import com.mob.lee.fastair.io.SocketService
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
import java.nio.ByteBuffer
import java.nio.channels.SocketChannel
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * 连接生命周期边界契约测试（第一轮连接修复的验收基线）。
 *
 * 这些用例先固定当前 main 上可观察到的连接行为，覆盖现有
 * SocketServiceTest / SocketServiceWriteTest 没有覆盖的边界：
 * 端口占用、close 终止重连且实例不可复用、客户端先于服务端接入、
 * 服务端单对端串行、丢链回调语义、半包帧、旧连接任务隔离、静默对端判死、
 * 重连窗口拒写与恢复后可写。
 *
 * 断言“当前行为”的用例在后续修复改变契约时必须同步更新，并对应到
 * docs/connection-boundaries.md 中的修复标准；新增期望行为的用例则应在
 * 修复后由红转绿。
 */
class ConnectionBoundaryTest {

    private class Recorder : SocketService.SocketStateListener {
        val states = Collections.synchronizedList(ArrayList<ConnectionState>())
        val payloads = Collections.synchronizedList(ArrayList<ProtocolByte>())
        val disconnectedCalls = Collections.synchronizedList(ArrayList<Exception?>())
        val lostCalls = Collections.synchronizedList(ArrayList<Exception?>())
        val failedCalls = Collections.synchronizedList(ArrayList<Exception>())
        val rejectedCalls = Collections.synchronizedList(ArrayList<Exception>())

        val connected = CountDownLatch(1)
        val failed = CountDownLatch(1)
        val rejected = CountDownLatch(1)
        val lost = CountDownLatch(1)
        @Volatile
        var connectedCount = 0

        override fun onConnected(channel: SocketChannel, extra: Any?) {
            connectedCount++
            connected.countDown()
        }

        override fun onDisconnected(exception: Exception?) {
            disconnectedCalls.add(exception)
        }

        override fun onConnectionLost(exception: Exception?) {
            lostCalls.add(exception)
            lost.countDown()
        }

        override fun onConnectionFailed(exception: Exception) {
            failedCalls.add(exception)
            failed.countDown()
        }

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

        fun awaitFailed(seconds: Long = 10) = failed.await(seconds, TimeUnit.SECONDS)

        fun awaitRejected(seconds: Long = 10) = rejected.await(seconds, TimeUnit.SECONDS)

        fun awaitLost(seconds: Long = 10) = lost.await(seconds, TimeUnit.SECONDS)

        fun awaitConnectedCount(count: Int, seconds: Long = 10): Boolean {
            val deadline = System.currentTimeMillis() + seconds * 1000
            while (System.currentTimeMillis() < deadline) {
                if (connectedCount >= count) {
                    return true
                }
                Thread.sleep(20)
            }
            return false
        }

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

    /** 持续产帧的 Writer，用于占住当前连接的写循环。 */
    private class EndlessWriter : Writer {
        val cancelled = CountDownLatch(1)

        override fun hasNext() = true

        override fun next(): ProtocolByte = ProtocolByte.bytes(ByteArray(9 * 1024))

        override fun cancel(cause: Exception) {
            cancelled.countDown()
        }
    }

    /** 单帧 Writer，可观察它是否被连接层丢弃/取消。 */
    private class TrackingWriter(val value: String) : Writer {
        private var remaining = true
        val cancelled = CountDownLatch(1)

        override fun hasNext() = remaining

        override fun next(): ProtocolByte =
            ProtocolByte.string(value).also { remaining = false }

        override fun cancel(cause: Exception) {
            cancelled.countDown()
        }
    }

    private fun freePort(): Int = ServerSocket(0).use { it.localPort }

    private fun scope() = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private fun handshaking(recorder: Recorder, protocolVersion: Int = HandshakeCodec.PROTOCOL_VERSION) =
        SocketService(
            SocketOptions(
                handshake = HandshakeConfig(
                    serviceType = HandshakeCodec.SERVICE_FILE,
                    deviceId = "boundary-test",
                    protocolVersion = protocolVersion
                )
            )
        ).apply { addListener(recorder) }

    private fun sendAndAwait(service: SocketService, recorder: Recorder, value: String) = runBlocking {
        assertThat(service.write(TrackingWriter(value))).isTrue()
        val deadline = System.currentTimeMillis() + 10_000
        while (System.currentTimeMillis() < deadline) {
            if (recorder.payloads.any {
                    it.getType() == ProtocolType.W && it.getString() == value
                }
            ) {
                return@runBlocking
            }
            kotlinx.coroutines.delay(20)
        }
        throw AssertionError("Peer never received \"$value\"")
    }

    /**
     * 边界：监听端口被占用时进入 FAILED 并回调 onConnectionFailed；
     * 端口释放后同一实例可以再次 open 重新监听并正常服务。
     */
    @Test
    fun bindFailureIsReportedAndInstanceCanListenAgain() {
        val port = freePort()
        val scope = scope()
        val recorder = Recorder()
        val server = SocketService().apply { addListener(recorder) }

        try {
            ServerSocket(port).use {
                scope.launch { server.open(scope, port) }

                assertThat(recorder.awaitState(ConnectionState.FAILED, seconds = 10)).isTrue()
                assertThat(recorder.awaitFailed(seconds = 5)).isTrue()
                assertThat(recorder.failedCalls).hasSize(1)
                assertThat(server.isConnected).isFalse()
            }

            val statesBefore = recorder.stateCount()
            scope.launch { server.open(scope, port) }
            assertThat(recorder.awaitState(
                ConnectionState.CONNECTING, seconds = 10, fromIndex = statesBefore
            )).isTrue()

            val clientRecorder = Recorder()
            val client = SocketService().apply { addListener(clientRecorder) }
            try {
                scope.launch { client.open(scope, port, HOST) }
                assertThat(recorder.awaitConnected(seconds = 10)).isTrue()
                assertThat(clientRecorder.awaitConnected(seconds = 10)).isTrue()
                sendAndAwait(client, recorder, "after-rebind")
            } finally {
                client.close()
            }
        } finally {
            server.close()
            scope.cancel()
        }
    }

    /**
     * 边界：close() 终止重连循环；closed 后再次 open() 直接返回，
     * 实例不可复用，必须新建 SocketService。
     */
    @Test
    fun closeStopsReconnectAndClosedInstanceCannotReopen() {
        val port = freePort()
        val scope = scope()
        val recorder = Recorder()
        val client = SocketService().apply { addListener(recorder) }

        try {
            scope.launch { client.open(scope, port, HOST) }
            assertThat(recorder.awaitState(ConnectionState.RECONNECTING, seconds = 15)).isTrue()

            client.close()
            assertThat(recorder.awaitState(ConnectionState.CLOSED, seconds = 5)).isTrue()
            val statesAtClose = recorder.stateCount()

            Thread.sleep(1500)
            assertThat(recorder.stateCount()).isEqualTo(statesAtClose)

            scope.launch { client.open(scope, port, HOST) }
            Thread.sleep(800)
            assertThat(recorder.stateCount()).isEqualTo(statesAtClose)
            assertThat(client.state).isEqualTo(ConnectionState.CLOSED)
        } finally {
            client.close()
            scope.cancel()
        }
    }

    /**
     * 边界：服务端单对端策略。第一个对端存活期间，第二个连接握手被 BUSY 拒绝，
     * 不会收到业务 onConnected；第一个对端断开后，第二个客户端重试并完成握手接入。
     */
    @Test
    fun serverServesOnePeerAtATimeAndRejectsBusyPeer() {
        val port = freePort()
        val scope = scope()
        val serverRecorder = Recorder()
        val firstRecorder = Recorder()
        val secondRecorder = Recorder()
        val server = handshaking(serverRecorder)
        val first = handshaking(firstRecorder)
        val second = handshaking(secondRecorder)

        try {
            scope.launch { server.open(scope, port) }
            Thread.sleep(300)
            scope.launch { first.open(scope, port, HOST) }
            assertThat(serverRecorder.awaitConnected()).isTrue()
            assertThat(firstRecorder.awaitConnected()).isTrue()

            scope.launch { second.open(scope, port, HOST) }
            assertThat(secondRecorder.awaitRejected(seconds = 10)).isTrue()
            Thread.sleep(800)
            assertThat(serverRecorder.connectedCount).isEqualTo(1)
            assertThat(secondRecorder.connectedCount).isEqualTo(0)

            val serverStatesBefore = serverRecorder.stateCount()
            first.close()
            assertThat(serverRecorder.awaitState(
                ConnectionState.CONNECTING, seconds = 10, fromIndex = serverStatesBefore
            )).isTrue()
            assertThat(secondRecorder.awaitConnectedCount(1, seconds = 20)).isTrue()
            assertThat(serverRecorder.awaitConnectedCount(2, seconds = 10)).isTrue()

            sendAndAwait(second, serverRecorder, "after-accept")
        } finally {
            second.close()
            first.close()
            server.close()
            scope.cancel()
        }
    }

    /**
     * 边界：可恢复的丢链（对端正常关闭）在客户端侧只表现为
     * onStateChanged(RECONNECTING)，不会回调 onDisconnected；
     * 只有永久 close() 才回调 onDisconnected。
     * 业务层必须处理 RECONNECTING，不能依赖 onDisconnected 做清理。
     */
    @Test
    fun peerDropReportsReconnectingWithoutDisconnected() {
        val port = freePort()
        val scope = scope()
        val serverRecorder = Recorder()
        val clientRecorder = Recorder()
        val server = SocketService().apply { addListener(serverRecorder) }
        val client = SocketService().apply { addListener(clientRecorder) }

        try {
            scope.launch { server.open(scope, port) }
            Thread.sleep(300)
            scope.launch { client.open(scope, port, HOST) }
            assertThat(serverRecorder.awaitConnected()).isTrue()
            assertThat(clientRecorder.awaitConnected()).isTrue()

            val clientStates = clientRecorder.stateCount()
            val serverStates = serverRecorder.stateCount()
            server.close()

            assertThat(clientRecorder.awaitState(
                ConnectionState.RECONNECTING, seconds = 15, fromIndex = clientStates
            )).isTrue()
            assertThat(clientRecorder.awaitLost(seconds = 5)).isTrue()
            assertThat(clientRecorder.disconnectedCalls).isEmpty()

            assertThat(serverRecorder.awaitState(
                ConnectionState.CLOSED, seconds = 5, fromIndex = serverStates
            )).isTrue()
            assertThat(serverRecorder.disconnectedCalls).hasSize(1)
            assertThat(serverRecorder.lostCalls).isEmpty()
        } finally {
            client.close()
            server.close()
            scope.cancel()
        }
    }

    /**
     * 边界：半包帧（头部声明 100 字节，只发 10 字节就关闭）不会上报给业务
     * onReadFinished，服务端丢链后可继续接受下一个对端。
     */
    @Test
    fun incompleteFrameIsNotDeliveredAndListenerRecovers() {
        val port = freePort()
        val scope = scope()
        val serverRecorder = Recorder()
        val server = SocketService().apply { addListener(serverRecorder) }

        try {
            scope.launch { server.open(scope, port) }
            Thread.sleep(300)

            val raw = SocketChannel.open()
            var statesBefore = 0
            try {
                raw.configureBlocking(true)
                raw.connect(InetSocketAddress(HOST, port))
                assertThat(serverRecorder.awaitConnected()).isTrue()
                statesBefore = serverRecorder.stateCount()

                val buffer = ByteBuffer.allocate(5 + 10)
                buffer.put(ProtocolType.B)
                buffer.putInt(100)
                buffer.put(ByteArray(10))
                buffer.flip()
                while (buffer.hasRemaining()) {
                    raw.write(buffer)
                }
            } finally {
                raw.close()
            }

            assertThat(serverRecorder.awaitState(
                ConnectionState.CONNECTING, seconds = 10, fromIndex = statesBefore
            )).isTrue()
            assertThat(serverRecorder.payloads).isEmpty()

            val clientRecorder = Recorder()
            val client = SocketService().apply { addListener(clientRecorder) }
            try {
                scope.launch { client.open(scope, port, HOST) }
                assertThat(serverRecorder.awaitConnectedCount(2, seconds = 10)).isTrue()
                sendAndAwait(client, serverRecorder, "after-incomplete")
            } finally {
                client.close()
            }
        } finally {
            server.close()
            scope.cancel()
        }
    }

    /**
     * 边界：旧连接遗留的排队 Writer 在丢链时被取消，不会在新对端上
     * 重新出现；新连接只承接之后提交的任务。
     */
    @Test
    fun staleQueuedTaskNeverReachesReplacementPeer() {
        val port = freePort()
        val scope = scope()
        val server1Recorder = Recorder()
        val server2Recorder = Recorder()
        val clientRecorder = Recorder()
        val client = SocketService().apply { addListener(clientRecorder) }
        val server1 = SocketService().apply { addListener(server1Recorder) }
        val server2 = SocketService().apply { addListener(server2Recorder) }

        try {
            scope.launch { server1.open(scope, port) }
            Thread.sleep(300)
            scope.launch { client.open(scope, port, HOST) }
            assertThat(server1Recorder.awaitConnected()).isTrue()
            assertThat(clientRecorder.awaitConnected()).isTrue()

            // 第一个任务占住写循环，第二个留在队列中。
            val endless = EndlessWriter()
            val queued = TrackingWriter("stale-queued")
            runBlocking {
                assertThat(client.write(endless)).isTrue()
                assertThat(client.write(queued)).isTrue()
            }
            Thread.sleep(300)

            val clientStates = clientRecorder.stateCount()
            server1.close()
            assertThat(clientRecorder.awaitState(
                ConnectionState.RECONNECTING, seconds = 15, fromIndex = clientStates
            )).isTrue()
            assertThat(queued.cancelled.await(10, TimeUnit.SECONDS)).isTrue()

            scope.launch { server2.open(scope, port) }
            assertThat(clientRecorder.awaitConnectedCount(2, seconds = 25)).isTrue()
            assertThat(server2Recorder.awaitConnected(seconds = 10)).isTrue()
            Thread.sleep(500)

            // 旧任务的字符串帧和旧 EndlessWriter 的数据都不能到达新对端。
            assertThat(server2Recorder.payloads).isEmpty()
        } finally {
            client.close()
            server1.close()
            server2.close()
            scope.cancel()
        }
    }

    /**
     * 边界：对端静默（不回心跳、不发任何字节）时，连接应在心跳判死窗口后
     * 关闭并进入重连；心跳帧不能泄漏给业务监听。
     */
    @Test
    fun silentPeerIsDetectedByHeartbeatAndTriggersReconnect() {
        val silentServer = ServerSocket(0)
        val port = silentServer.localPort
        val scope = scope()
        val recorder = Recorder()
        val client = SocketService(
            SocketOptions(heartbeatIntervalMs = 100, heartbeatTimeoutMs = 300)
        ).apply { addListener(recorder) }

        try {
            scope.launch { client.open(scope, port, HOST) }
            assertThat(recorder.awaitConnected(seconds = 10)).isTrue()
            val statesBefore = recorder.stateCount()

            assertThat(recorder.awaitState(
                ConnectionState.RECONNECTING, seconds = 20, fromIndex = statesBefore
            )).isTrue()
            assertThat(recorder.payloads).isEmpty()
        } finally {
            client.close()
            silentServer.close()
            scope.cancel()
        }
    }

    /**
     * 边界：重连窗口内 write() 立即返回 false，不排队；对端重新可用并
     * 重连成功后，新提交的任务能正常送达。
     */
    @Test
    fun reconnectWindowRejectsWritesAndAcceptsAfterPeerReturns() {
        val port = freePort()
        val scope = scope()
        val server1Recorder = Recorder()
        val server2Recorder = Recorder()
        val clientRecorder = Recorder()
        val client = SocketService().apply { addListener(clientRecorder) }
        val server1 = SocketService().apply { addListener(server1Recorder) }
        val server2 = SocketService().apply { addListener(server2Recorder) }

        try {
            scope.launch { server1.open(scope, port) }
            Thread.sleep(300)
            scope.launch { client.open(scope, port, HOST) }
            assertThat(server1Recorder.awaitConnected()).isTrue()
            assertThat(clientRecorder.awaitConnected()).isTrue()

            val clientStates = clientRecorder.stateCount()
            server1.close()
            assertThat(clientRecorder.awaitState(
                ConnectionState.RECONNECTING, seconds = 15, fromIndex = clientStates
            )).isTrue()

            var accepted = true
            runBlocking {
                accepted = client.write(TrackingWriter("during-reconnect"))
            }
            assertThat(accepted).isFalse()

            scope.launch { server2.open(scope, port) }
            assertThat(clientRecorder.awaitConnectedCount(2, seconds = 25)).isTrue()
            assertThat(server2Recorder.awaitConnected(seconds = 10)).isTrue()
            sendAndAwait(client, server2Recorder, "after-reconnect")
        } finally {
            client.close()
            server1.close()
            server2.close()
            scope.cancel()
        }
    }

    private companion object {
        const val HOST = "127.0.0.1"
    }
}
