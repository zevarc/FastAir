package com.mob.lee.fastair.base

import android.content.Context
import android.content.Intent
import android.util.Log
import com.mob.lee.fastair.R
import com.mob.lee.fastair.service.FileService
import com.mob.lee.fastair.service.MessageService

/**
 * 统一管理 P2P 文件/消息会话的启动与停止。
 *
 * P2P 组形成时同时启动两个服务；组丢失、用户断开时同时停止它们并取消重连。
 * 页面只负责触发这里，不再各自 stopService。
 */
object ConnectionCoordinator {
    private const val TAG = "ConnectionCoordinator"

    @Volatile
    var currentSpec: SessionSpec? = null
        private set

    fun onGroupFormed(context: Context, spec: SessionSpec) {
        currentSpec = spec
        startSession(context, FileService::class.java, spec)
        startSession(context, MessageService::class.java, spec)
    }

    /**
     * 进入需要连接的页面前确保会话服务已经启动。
     * 优先使用协调器保存的当前 spec；进程重建后可由调用方传入从 P2P 信息解析出的 spec。
     */
    fun ensureSession(context: Context, spec: SessionSpec? = currentSpec): Boolean {
        val target = spec ?: currentSpec ?: return false
        currentSpec = target
        startSession(context, FileService::class.java, target)
        startSession(context, MessageService::class.java, target)
        return true
    }

    /** P2P 组丢失或用户主动断开：停止所有会话并清理重连状态。 */
    fun onGroupLost(context: Context?) {
        currentSpec = null
        stopSession(context, FileService::class.java)
        stopSession(context, MessageService::class.java)
    }

    private fun <T> startSession(context: Context, service: Class<T>, spec: SessionSpec) {
        val intent = Intent(context, service).apply {
            putExtras(spec.toBundle())
        }
        try {
            context.startService(intent)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start ${service.simpleName}", e)
            ConnectionEvents.report(R.string.init_failed)
        }
    }

    private fun <T> stopSession(context: Context?, service: Class<T>) {
        val ctx = context ?: return
        try {
            ctx.stopService(Intent(ctx, service))
        } catch (e: Exception) {
            Log.e(TAG, "Failed to stop ${service.simpleName}", e)
        }
    }
}
