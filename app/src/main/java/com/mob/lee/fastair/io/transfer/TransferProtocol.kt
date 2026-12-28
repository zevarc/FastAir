package com.mob.lee.fastair.io.transfer

import com.mob.lee.fastair.io.ProtocolByte
import com.mob.lee.fastair.io.ProtocolType
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.util.UUID

enum class AcceptStatus(val code: Int) {
    READY(0),
    RESUME(1),
    ERROR(2);

    companion object {
        fun fromCode(code: Int): AcceptStatus? = values().firstOrNull { it.code == code }
    }
}

enum class DoneStatus(val code: Int) {
    OK(0),
    FAILED(1),
    CANCELED(2);

    companion object {
        fun fromCode(code: Int): DoneStatus? = values().firstOrNull { it.code == code }
    }
}

data class FileBeginPayload(
    val transferId: String,
    val fileName: String,
    val size: Long,
    val mtime: Long,
    val checksum: String
)

data class FileAcceptPayload(
    val transferId: String,
    val status: AcceptStatus,
    val offset: Long,
    val finalName: String,
    val message: String = ""
)

data class FileDataPayload(
    val transferId: String,
    val offset: Long,
    val data: ByteArray
)

data class FileEndPayload(
    val transferId: String,
    val totalSize: Long,
    val checksum: String
)

data class FileDonePayload(
    val transferId: String,
    val status: DoneStatus,
    val finalName: String,
    val message: String = ""
)

data class FileErrorPayload(
    val transferId: String,
    val code: Int,
    val message: String
)

data class FileCancelPayload(
    val transferId: String,
    val reason: String = ""
)

/**
 * 文件传输协议 v2 编解码。
 *
 * 帧格式沿用 SocketService 的 [type(1B) + length(4B) + payload]：
 * 控制帧用长度前缀的二进制负载；FILE_DATA 负载为
 * transferId(16B) + offset(8B) + 数据。
 */
object TransferCodec {
    const val MAX_NAME_BYTES = 255
    const val MAX_MESSAGE_BYTES = 1024
    const val MAX_CHECKSUM_BYTES = 128

    fun encodeBegin(p: FileBeginPayload): ProtocolByte {
        val out = ByteArrayOutputStream()
        DataOutputStream(out).use { d ->
            writeUuid(d, p.transferId)
            d.writeLong(p.size)
            d.writeLong(p.mtime)
            writeString(d, p.checksum, MAX_CHECKSUM_BYTES)
            writeString(d, p.fileName, MAX_NAME_BYTES)
        }
        return ProtocolByte.wrap(out.toByteArray(), ProtocolType.FILE_BEGIN)
    }

    fun decodeBegin(data: ProtocolByte): FileBeginPayload? {
        if (data.getType() != ProtocolType.FILE_BEGIN) return null
        return readStream(data) { d ->
            val id = readUuid(d) ?: return@readStream null
            val size = d.readLong()
            val mtime = d.readLong()
            val checksum = readString(d, MAX_CHECKSUM_BYTES) ?: return@readStream null
            val name = readString(d, MAX_NAME_BYTES) ?: return@readStream null
            if (size < 0) return@readStream null
            FileBeginPayload(id, name, size, mtime, checksum)
        }
    }

    fun encodeAccept(p: FileAcceptPayload): ProtocolByte {
        val out = ByteArrayOutputStream()
        DataOutputStream(out).use { d ->
            writeUuid(d, p.transferId)
            d.writeByte(p.status.code)
            d.writeLong(p.offset)
            writeString(d, p.finalName, MAX_NAME_BYTES)
            writeString(d, p.message, MAX_MESSAGE_BYTES)
        }
        return ProtocolByte.wrap(out.toByteArray(), ProtocolType.FILE_ACCEPT)
    }

    fun decodeAccept(data: ProtocolByte): FileAcceptPayload? {
        if (data.getType() != ProtocolType.FILE_ACCEPT) return null
        return readStream(data) { d ->
            val id = readUuid(d) ?: return@readStream null
            val status = AcceptStatus.fromCode(d.readUnsignedByte()) ?: return@readStream null
            val offset = d.readLong()
            val finalName = readString(d, MAX_NAME_BYTES) ?: return@readStream null
            val message = readString(d, MAX_MESSAGE_BYTES) ?: return@readStream null
            if (offset < 0) return@readStream null
            FileAcceptPayload(id, status, offset, finalName, message)
        }
    }

    fun encodeData(p: FileDataPayload): ProtocolByte {
        val buffer = java.nio.ByteBuffer.allocate(24 + p.data.size)
        writeUuid(buffer, p.transferId)
        buffer.putLong(p.offset)
        buffer.put(p.data)
        buffer.flip()
        val bytes = ByteArray(buffer.remaining())
        buffer.get(bytes)
        return ProtocolByte.wrap(bytes, ProtocolType.FILE_DATA)
    }

    fun decodeData(data: ProtocolByte): FileDataPayload? {
        if (data.getType() != ProtocolType.FILE_DATA) return null
        val buffer = data.bytes()
        if (buffer.remaining() < 24) return null
        val id = readUuid(buffer) ?: return null
        val offset = buffer.long
        if (offset < 0) return null
        val bytes = ByteArray(buffer.remaining())
        buffer.get(bytes)
        return FileDataPayload(id, offset, bytes)
    }

    fun encodeEnd(p: FileEndPayload): ProtocolByte {
        val out = ByteArrayOutputStream()
        DataOutputStream(out).use { d ->
            writeUuid(d, p.transferId)
            d.writeLong(p.totalSize)
            writeString(d, p.checksum, MAX_CHECKSUM_BYTES)
        }
        return ProtocolByte.wrap(out.toByteArray(), ProtocolType.FILE_END)
    }

    fun decodeEnd(data: ProtocolByte): FileEndPayload? {
        if (data.getType() != ProtocolType.FILE_END) return null
        return readStream(data) { d ->
            val id = readUuid(d) ?: return@readStream null
            val total = d.readLong()
            val checksum = readString(d, MAX_CHECKSUM_BYTES) ?: return@readStream null
            if (total < 0) return@readStream null
            FileEndPayload(id, total, checksum)
        }
    }

    fun encodeDone(p: FileDonePayload): ProtocolByte {
        val out = ByteArrayOutputStream()
        DataOutputStream(out).use { d ->
            writeUuid(d, p.transferId)
            d.writeByte(p.status.code)
            writeString(d, p.finalName, MAX_NAME_BYTES)
            writeString(d, p.message, MAX_MESSAGE_BYTES)
        }
        return ProtocolByte.wrap(out.toByteArray(), ProtocolType.FILE_DONE)
    }

    fun decodeDone(data: ProtocolByte): FileDonePayload? {
        if (data.getType() != ProtocolType.FILE_DONE) return null
        return readStream(data) { d ->
            val id = readUuid(d) ?: return@readStream null
            val status = DoneStatus.fromCode(d.readUnsignedByte()) ?: return@readStream null
            val finalName = readString(d, MAX_NAME_BYTES) ?: return@readStream null
            val message = readString(d, MAX_MESSAGE_BYTES) ?: return@readStream null
            FileDonePayload(id, status, finalName, message)
        }
    }

    fun encodeError(p: FileErrorPayload): ProtocolByte {
        val out = ByteArrayOutputStream()
        DataOutputStream(out).use { d ->
            writeUuid(d, p.transferId)
            d.writeInt(p.code)
            writeString(d, p.message, MAX_MESSAGE_BYTES)
        }
        return ProtocolByte.wrap(out.toByteArray(), ProtocolType.FILE_ERROR)
    }

    fun decodeError(data: ProtocolByte): FileErrorPayload? {
        if (data.getType() != ProtocolType.FILE_ERROR) return null
        return readStream(data) { d ->
            val id = readUuid(d) ?: return@readStream null
            val code = d.readInt()
            val message = readString(d, MAX_MESSAGE_BYTES) ?: return@readStream null
            FileErrorPayload(id, code, message)
        }
    }

    fun encodeCancel(p: FileCancelPayload): ProtocolByte {
        val out = ByteArrayOutputStream()
        DataOutputStream(out).use { d ->
            writeUuid(d, p.transferId)
            writeString(d, p.reason, MAX_MESSAGE_BYTES)
        }
        return ProtocolByte.wrap(out.toByteArray(), ProtocolType.FILE_CANCEL)
    }

    fun decodeCancel(data: ProtocolByte): FileCancelPayload? {
        if (data.getType() != ProtocolType.FILE_CANCEL) return null
        return readStream(data) { d ->
            val id = readUuid(d) ?: return@readStream null
            val reason = readString(d, MAX_MESSAGE_BYTES) ?: return@readStream null
            FileCancelPayload(id, reason)
        }
    }

    private inline fun <T> readStream(data: ProtocolByte, block: (DataInputStream) -> T?): T? {
        return try {
            val buffer = data.bytes()
            val bytes = ByteArray(buffer.remaining())
            buffer.get(bytes)
            block(DataInputStream(ByteArrayInputStream(bytes)))
        } catch (e: Exception) {
            null
        }
    }

    private fun writeUuid(out: DataOutputStream, id: String) {
        val uuid = UUID.fromString(id)
        out.writeLong(uuid.mostSignificantBits)
        out.writeLong(uuid.leastSignificantBits)
    }

    private fun readUuid(input: DataInputStream): String? {
        val msb = input.readLong()
        val lsb = input.readLong()
        val uuid = UUID(msb, lsb)
        return if (uuid.toString().isBlank()) null else uuid.toString()
    }

    private fun writeUuid(buffer: java.nio.ByteBuffer, id: String) {
        val uuid = UUID.fromString(id)
        buffer.putLong(uuid.mostSignificantBits)
        buffer.putLong(uuid.leastSignificantBits)
    }

    private fun readUuid(buffer: java.nio.ByteBuffer): String? {
        if (buffer.remaining() < 16) return null
        val msb = buffer.long
        val lsb = buffer.long
        return UUID(msb, lsb).toString()
    }

    private fun writeString(out: DataOutputStream, value: String, maxBytes: Int) {
        val bytes = value.toByteArray(Charsets.UTF_8)
        require(bytes.size <= maxBytes) { "string too long: ${bytes.size}" }
        out.writeInt(bytes.size)
        out.write(bytes)
    }

    private fun readString(input: DataInputStream, maxBytes: Int): String? {
        val length = input.readInt()
        if (length < 0 || length > maxBytes) return null
        val bytes = ByteArray(length)
        input.readFully(bytes)
        return String(bytes, Charsets.UTF_8)
    }
}
