package com.mob.lee.fastair.base

import android.os.Bundle

/**
 * 一次 P2P 组网对应的连接参数。
 *
 * 只有在组已形成，并且客户端拿到了合法的 host（或本端是 group owner）时才会
 * 得到 [Result.Ready]。解析规则放在纯 Kotlin 方法里，便于 JVM 单测覆盖。
 */
data class SessionSpec(val host: String, val isHost: Boolean) {

    fun toBundle(): Bundle = Bundle().apply {
        putString(EXTRA_HOST, host)
        putBoolean(EXTRA_GROUP_OWNER, isHost)
        putBoolean(EXTRA_GROUP_FORMED, true)
    }

    sealed class Result {
        data class Ready(val spec: SessionSpec) : Result()
        data class Invalid(val error: Error) : Result()
    }

    enum class Error {
        GROUP_NOT_FORMED,
        MISSING_HOST,
        MISSING_EXTRAS
    }

    companion object {
        const val EXTRA_HOST = "host"
        const val EXTRA_GROUP_OWNER = "groupOwner"
        const val EXTRA_GROUP_FORMED = "groupFormed"

        fun parse(host: String?, isGroupOwner: Boolean, groupFormed: Boolean): Result {
            if (!groupFormed) {
                return Result.Invalid(Error.GROUP_NOT_FORMED)
            }
            val trimmedHost = host?.trim().orEmpty()
            if (!isGroupOwner && trimmedHost.isEmpty()) {
                return Result.Invalid(Error.MISSING_HOST)
            }
            return Result.Ready(SessionSpec(host = trimmedHost, isHost = isGroupOwner))
        }

        fun fromBundle(bundle: Bundle?): Result {
            bundle ?: return Result.Invalid(Error.MISSING_EXTRAS)
            if (!bundle.getBoolean(EXTRA_GROUP_FORMED, false)) {
                return Result.Invalid(Error.GROUP_NOT_FORMED)
            }
            return parse(
                bundle.getString(EXTRA_HOST),
                bundle.getBoolean(EXTRA_GROUP_OWNER, false),
                groupFormed = true
            )
        }
    }
}
