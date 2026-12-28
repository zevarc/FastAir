package com.mob.lee.fastair.io

/**
 * 建连后的应用层握手。
 *
 * 两端连上 TCP 后先交换一条 HELLO 帧，携带协议版本、服务类型（文件/消息）
 * 和设备标识；只有版本与服务类型都匹配才允许进入业务层。
 */
object HandshakeCodec {
    const val PROTOCOL_VERSION = 2
    const val SERVICE_FILE = 1
    const val SERVICE_MESSAGE = 2
    const val MAGIC = "FA"

    data class Payload(
        val protocolVersion: Int,
        val serviceType: Int,
        val deviceId: String
    )

    fun encode(version: Int, serviceType: Int, deviceId: String): ByteArray {
        val safeDeviceId = deviceId
            .replace('|', '_')
            .replace('\n', ' ')
            .replace('\r', ' ')
            .take(MAX_DEVICE_ID_LENGTH)
        return "$MAGIC|$version|$serviceType|$safeDeviceId".toByteArray(Charsets.UTF_8)
    }

    fun decode(bytes: ByteArray): Payload? {
        val parts = String(bytes, Charsets.UTF_8).split('|', limit = 4)
        if (parts.size != 4 || parts[0] != MAGIC) {
            return null
        }
        val version = parts[1].toIntOrNull() ?: return null
        val serviceType = parts[2].toIntOrNull() ?: return null
        val deviceId = parts[3]
        if (deviceId.isBlank()) {
            return null
        }
        return Payload(version, serviceType, deviceId)
    }

    private const val MAX_DEVICE_ID_LENGTH = 64
}

data class HandshakeConfig(
    val serviceType: Int,
    val deviceId: String,
    val protocolVersion: Int = HandshakeCodec.PROTOCOL_VERSION,
    val timeoutMs: Long = 5_000L
)
