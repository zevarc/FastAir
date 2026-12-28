package com.mob.lee.fastair.io.transfer

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.Closeable
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.security.MessageDigest

interface TransferSource : Closeable {
    val size: Long
    fun seek(offset: Long)
    fun read(maxBytes: Int): ByteArray?
}

interface TransferSink : Closeable {
    fun write(data: ByteArray)
}

/**
 * 传输层使用的文件系统抽象；JVM 测试使用临时目录实现同一份逻辑。
 */
data class PublishedFile(val path: String, val name: String)

interface TransferFileSystem {
    fun defaultDestDir(): File
    fun validateName(name: String): Boolean
    fun resolveFinalName(dir: File, fileName: String, reserved: Set<String>): File
    fun resolveReceiveName(fileName: String, reserved: Set<String>): String
    fun publish(partFile: File, fileName: String): PublishedFile?
    fun destinationExists(path: String, size: Long): Boolean
    fun partFile(dir: File, transferId: String): File
    fun openSource(path: String): TransferSource?
    fun canReadSource(path: String): Boolean
    fun openSink(partFile: File, appendOffset: Long): TransferSink
    fun truncate(file: File, length: Long): Boolean
    fun move(partFile: File, dest: File): Boolean
    fun sha256(path: String): String?
    fun lastModified(path: String): Long
    fun usableSpace(dir: File): Long
    fun ensureDir(dir: File): Boolean
    fun delete(file: File): Boolean
}

/**
 * 基于本地 File 的实现，Android 与 JVM 单测共用。
 *
 * @param destDir 目标目录提供器
 * @param overwrite 目标同名文件是否覆盖；默认不覆盖，自动生成 name(1).ext
 */
class LocalFileSystem(
    private val destDir: () -> File,
    private val overwrite: () -> Boolean = { false },
    private val bufferBytes: Int = 256 * 1024
) : TransferFileSystem {

    override fun defaultDestDir(): File = destDir().apply { mkdirs() }

    override fun validateName(name: String): Boolean {
        if (name.isEmpty() || name == "." || name == "..") return false
        if (name.any { it == '/' || it == '\\' || it == '\u0000' || it.code < 0x20 }) return false
        if (name.length > 255) return false
        return name.toByteArray(Charsets.UTF_8).size <= 255
    }

    override fun resolveFinalName(dir: File, fileName: String, reserved: Set<String>): File {
        val direct = File(dir, fileName)
        if (!direct.exists() && fileName !in reserved) {
            return direct
        }
        if (overwrite() && fileName !in reserved) {
            return direct
        }
        val base = direct.nameWithoutExtension
        val ext = direct.extension
        var index = 1
        while (true) {
            val candidateName = if (ext.isEmpty()) "$base($index)" else "$base($index).$ext"
            if (candidateName !in reserved) {
                val candidate = File(dir, candidateName)
                if (!candidate.exists()) {
                    return candidate
                }
            }
            index++
        }
    }

    override fun canReadSource(path: String): Boolean {
        val file = File(path)
        return file.isFile && file.canRead()
    }

    override fun resolveReceiveName(fileName: String, reserved: Set<String>): String {
        return resolveFinalName(defaultDestDir(), fileName, reserved).name
    }

    override fun publish(partFile: File, fileName: String): PublishedFile? {
        if (!partFile.isFile) return null
        val dest = resolveFinalName(defaultDestDir(), fileName, emptySet())
        if (!move(partFile, dest)) return null
        return PublishedFile(dest.absolutePath, dest.name)
    }

    override fun destinationExists(path: String, size: Long): Boolean {
        val file = File(path)
        return file.isFile && file.length() == size
    }

    override fun partFile(dir: File, transferId: String): File {
        return File(File(dir, PART_DIR), "$transferId.part")
    }

    override fun openSource(path: String): TransferSource? {
        val file = File(path)
        if (!file.isFile || !file.canRead()) return null
        val input = try {
            FileInputStream(file)
        } catch (e: Exception) {
            return null
        }
        return object : TransferSource {
            override val size: Long = file.length()

            override fun seek(offset: Long) {
                input.channel.position(offset)
            }

            override fun read(maxBytes: Int): ByteArray? {
                if (maxBytes <= 0) return null
                val buffer = ByteArray(maxBytes)
                val count = input.read(buffer)
                return when {
                    count <= 0 -> null
                    count == buffer.size -> buffer
                    else -> buffer.copyOf(count)
                }
            }

            override fun close() {
                input.close()
            }
        }
    }

    override fun openSink(partFile: File, appendOffset: Long): TransferSink {
        val parent = partFile.parentFile
        if (null != parent && !parent.exists() && !parent.mkdirs() && !parent.isDirectory) {
            throw java.io.IOException("Cannot create directory ${parent.absolutePath}")
        }
        if (appendOffset > 0L && partFile.exists()) {
            RandomAccessFile(partFile, "rw").use { it.setLength(appendOffset) }
            val output = FileOutputStream(partFile, true)
            val buffered = BufferedOutputStream(output, bufferBytes)
            return object : TransferSink {
                override fun write(data: ByteArray) {
                    buffered.write(data)
                }

                override fun close() {
                    buffered.close()
                }
            }
        }
        val output = FileOutputStream(partFile, false)
        val buffered = BufferedOutputStream(output, bufferBytes)
        return object : TransferSink {
            override fun write(data: ByteArray) {
                buffered.write(data)
            }

            override fun close() {
                buffered.close()
            }
        }
    }

    override fun truncate(file: File, length: Long): Boolean {
        if (!file.exists()) {
            return length == 0L
        }
        return try {
            RandomAccessFile(file, "rw").use { it.setLength(length.coerceAtLeast(0L)) }
            true
        } catch (e: Exception) {
            false
        }
    }

    override fun move(partFile: File, dest: File): Boolean {
        if (!partFile.isFile) return false
        val parent = dest.parentFile
        if (null != parent && !parent.exists() && !parent.mkdirs() && !parent.isDirectory) {
            return false
        }
        if (dest.exists()) {
            if (!overwrite()) return false
            if (!dest.delete()) return false
        }
        if (partFile.renameTo(dest)) return true
        // Fallback across filesystems; same-directory rename normally succeeds.
        return try {
            partFile.inputStream().use { input ->
                dest.outputStream().use { output -> input.copyTo(output, bufferBytes) }
            }
            partFile.delete()
            true
        } catch (e: Exception) {
            false
        }
    }

    override fun sha256(path: String): String? {
        return sha256File(File(path))
    }

    override fun lastModified(path: String): Long = File(path).lastModified()

    private fun sha256File(file: File): String? {
        if (!file.isFile) return null
        return try {
            val digest = MessageDigest.getInstance("SHA-256")
            BufferedInputStream(file.inputStream(), bufferBytes).use { input ->
                val buffer = ByteArray(bufferBytes)
                while (true) {
                    val read = input.read(buffer)
                    if (read <= 0) break
                    digest.update(buffer, 0, read)
                }
            }
            digest.digest().joinToString("") { "%02x".format(it) }
        } catch (e: Exception) {
            null
        }
    }

    override fun usableSpace(dir: File): Long = dir.usableSpace

    override fun ensureDir(dir: File): Boolean = dir.exists() || dir.mkdirs()

    override fun delete(file: File): Boolean = !file.exists() || file.delete()

    companion object {
        const val PART_DIR = ".fastair"
    }
}
