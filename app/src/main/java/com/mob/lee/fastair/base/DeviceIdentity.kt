package com.mob.lee.fastair.base

import android.content.Context
import java.util.UUID

/**
 * 稳定的安装级设备标识，用于本地 P2P 握手与断点续传任务归属校验。
 * 首次生成后保存在 SharedPreferences 中，不涉网络。
 */
object DeviceIdentity {
    private const val PREFS = "fastair_identity"
    private const val KEY = "device_id"

    @Volatile
    private var cached: String? = null

    @Synchronized
    fun id(context: Context): String {
        cached?.let { return it }
        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val existing = prefs.getString(KEY, null)
        if (!existing.isNullOrBlank()) {
            cached = existing
            return existing
        }
        val generated = UUID.randomUUID().toString()
        prefs.edit().putString(KEY, generated).apply()
        cached = generated
        return generated
    }
}
