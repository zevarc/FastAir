package com.mob.lee.fastair.service

import android.app.NotificationManager
import android.content.Intent
import android.os.IBinder
import android.util.Log
import com.mob.lee.fastair.R
import com.mob.lee.fastair.base.AppService
import com.mob.lee.fastair.base.ConnectionEvents
import com.mob.lee.fastair.base.DeviceIdentity
import com.mob.lee.fastair.base.SessionSpec
import com.mob.lee.fastair.base.WifiLocks
import com.mob.lee.fastair.io.ConnectionState
import com.mob.lee.fastair.io.HandshakeConfig
import com.mob.lee.fastair.io.ProtocolByte
import com.mob.lee.fastair.io.SocketOptions
import com.mob.lee.fastair.io.SocketService
import com.mob.lee.fastair.io.Writer
import com.mob.lee.fastair.service.Notification.Companion.channel
import com.mob.lee.fastair.service.Notification.Companion.foreground
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.nio.channels.SocketChannel

abstract class TransferService : AppService(), SocketService.SocketStateListener {
    abstract var port: Int

    /** 文件/消息服务类型，用于握手校验。 */
    abstract val serviceType: Int

    private var mSocket: SocketService? = null
    private var currentSpec: SessionSpec? = null
    private var lastFailureKey: String? = null
    private var lastFailureAt: Long = 0L

    override fun onBind(intent: Intent?): IBinder {
        // 绑定只用于后续批次任务派发，不负责创建连接；首次连接由协调器 startService 触发。
        doAnotherWork(intent)
        return BinderImpl(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        Log.i(TAG, "Start Transfer service intent = $intent")
        val parsed = SessionSpec.fromBundle(intent?.extras)
        if (parsed !is SessionSpec.Result.Ready) {
            Log.w(TAG, "Reject start without valid session: $parsed")
            ConnectionEvents.report(R.string.disconnected)
            stopSelf()
            return START_NOT_STICKY
        }
        val spec = parsed.spec
        val existing = mSocket
        if (null != existing && currentSpec == spec) {
            doAnotherWork(null)
        } else {
            if (null != existing) {
                Log.i(TAG, "Session spec changed, rebuilding socket.")
                closeSocket()
            }
            currentSpec = spec
            WifiLocks.acquire(this)
            val socket = SocketService(socketOptions())
            socket.addListener(this)
            mSocket = socket
            launch(Dispatchers.IO) {
                socket.open(this, port, if (spec.isHost) null else spec.host)
            }
        }
        return START_NOT_STICKY
    }

    private fun socketOptions(): SocketOptions = SocketOptions(
        handshake = HandshakeConfig(
            serviceType = serviceType,
            deviceId = deviceId()
        )
    )

    private fun deviceId(): String = DeviceIdentity.id(this)

    override fun onDestroy() {
        Log.i(TAG, "Transfer service has destroyed.")
        closeSocket()
        super.onDestroy()
    }

    private fun closeSocket() {
        val socket = mSocket ?: return
        socket.removeListener(this)
        socket.close()
        mSocket = null
        currentSpec = null
        WifiLocks.release()
        stopForeground(STOP_FOREGROUND_REMOVE)
    }

    /**
     * 挂起提交写任务，返回 false 时取消 Writer，调用方可以据此更新 UI/记录。
     */
    suspend fun submit(writer: Writer): Boolean {
        val socket = mSocket
        val accepted = socket?.write(writer) ?: false
        if (!accepted) {
            Log.w(TAG, "Write task rejected, cancelling it.")
            writer.cancel(IllegalStateException("not connected"))
        }
        return accepted
    }

    fun write(writer: Writer) {
        launch(Dispatchers.IO) { submit(writer) }
    }

    protected fun hasActiveConnection(): Boolean = true == mSocket?.isConnected

    open suspend fun onNewTask(intent: Intent?) {}

    /** 新连接建立时回调，携带握手得到的对端稳定设备标识。 */
    open fun onSessionStarted(peerId: String) {}

    /** 连接瞬时丢失时回调，供业务层清理当前会话上下文。 */
    open fun onSessionLost(exception: Exception?) {}

    private fun doAnotherWork(intent: Intent?) {
        if (hasActiveConnection()) {
            Log.i(TAG, "Start another work.")
            launch(Dispatchers.IO) { onNewTask(intent) }
        }
    }

    private fun reportFailure(key: String, messageRes: Int) {
        val now = System.nanoTime() / 1_000_000L
        if (key == lastFailureKey && now - lastFailureAt < FAILURE_REPORT_COOLDOWN_MS) {
            return
        }
        lastFailureKey = key
        lastFailureAt = now
        ConnectionEvents.report(messageRes)
    }

    override fun onConnected(channel: SocketChannel, extra: Any?) {
        lastFailureKey = null
        onSessionStarted(mSocket?.remoteDeviceId ?: "")
        launch(Dispatchers.Main) {
            channel(Notification.FILE_TRANSFER, getString(R.string.transfer_service), NotificationManager.IMPORTANCE_HIGH)
            foreground(Notification.FILE_TRANSFER, Notification.FILE_TRANSFER_CODE) {
                setContentTitle(getString(R.string.transfer_service))
            }
        }
        launch(Dispatchers.IO) {
            onNewTask(extra as Intent?)
        }
    }

    override fun onDisconnected(exception: Exception?) {
        launch(Dispatchers.Main) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            mSocket?.removeListener(this@TransferService)
        }
    }

    override fun onConnectionLost(exception: Exception?) {
        Log.w(TAG, "Connection lost: ${exception?.message}")
        onSessionLost(exception)
    }

    override fun onConnectionFailed(exception: Exception) {
        Log.e(TAG, "Connection failed: ${exception.message}", exception)
        reportFailure("failed:${exception.javaClass.simpleName}:${exception.message}", R.string.disconnected)
        // 失败终态不再保留这个 socket 实例，后续 startService 可重新建连。
        launch(Dispatchers.Main) {
            closeSocket()
        }
    }

    override fun onPeerRejected(exception: Exception) {
        val message = exception.message.orEmpty()
        Log.w(TAG, "Peer rejected: $message")
        val messageRes = when {
            message.contains("timeout", ignoreCase = true) -> R.string.connect_timeout
            message.contains("proto", ignoreCase = true) ||
                message.contains("service type", ignoreCase = true) ||
                message.contains("handshake", ignoreCase = true) ->
                R.string.connection_incompatible
            message.contains("busy", ignoreCase = true) -> R.string.p2p_busy_error
            else -> R.string.disconnected
        }
        reportFailure("rejected:$message", messageRes)
    }

    override fun onStateChanged(state: ConnectionState) {
        when (state) {
            ConnectionState.RECONNECTING ->
                Log.w(TAG, "Connection lost, reconnecting.")
            ConnectionState.CONNECTED ->
                Log.i(TAG, "Connection established.")
            else -> {}
        }
    }

    override fun onReadStart(channel: SocketChannel) {

    }

    override fun onReadFinished(channel: SocketChannel, data: ProtocolByte) {

    }

    override fun onReadError(channel: SocketChannel, exception: Exception) {
        Log.e(TAG, "Transfer read error = ${exception.message}")
    }

    override fun onWriteStart(channel: SocketChannel, writer: Writer) {

    }

    override fun onWriteFinished(channel: SocketChannel, writer: Writer) {

    }

    override fun onWriteError(channel: SocketChannel, exception: Exception, writer: Writer?) {
        Log.e(TAG, "Transfer write error = ${exception.message}")
    }

    companion object {
        @JvmStatic
        val TAG = "TransferService"

        /** 同一类连接错误的上报冷却时间，避免重连过程中反复弹提示。 */
        private const val FAILURE_REPORT_COOLDOWN_MS = 10_000L
    }
}
