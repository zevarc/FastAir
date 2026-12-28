package com.mob.lee.fastair.io.transfer

import com.mob.lee.fastair.utils.defaultSharedPreferences
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.webkit.MimeTypeMap
import androidx.annotation.RequiresApi
import com.mob.lee.fastair.R
import com.mob.lee.fastair.utils.canReadContentUri
import com.mob.lee.fastair.utils.contentUriLastModified
import com.mob.lee.fastair.utils.contentUriSize
import java.io.BufferedInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest

/**
 * Android 侧文件系统适配：
 * - 普通文件路径沿用 LocalFileSystem；
 * - content:// 分享 URI 直接作为传输源流式读取，不预复制到 cache。
 */
class AndroidTransferFileSystem(
    private val context: Context,
    destDir: () -> File,
    overwrite: () -> Boolean
) : TransferFileSystem {

    private val local = LocalFileSystem(destDir, overwrite)

    override fun defaultDestDir(): File = local.defaultDestDir()
    override fun validateName(name: String): Boolean = local.validateName(name)
    override fun resolveFinalName(dir: File, fileName: String, reserved: Set<String>): File =
        local.resolveFinalName(dir, fileName, reserved)
    override fun partFile(dir: File, transferId: String): File = local.partFile(dir, transferId)
    override fun openSink(partFile: File, appendOffset: Long): TransferSink =
        local.openSink(partFile, appendOffset)
    override fun truncate(file: File, length: Long): Boolean = local.truncate(file, length)
    override fun move(partFile: File, dest: File): Boolean = local.move(partFile, dest)
    override fun usableSpace(dir: File): Long = local.usableSpace(dir)
    override fun ensureDir(dir: File): Boolean = local.ensureDir(dir)
    override fun delete(file: File): Boolean = local.delete(file)

    private fun isContent(path: String) = path.startsWith("content://")

    private fun keyDefaultDownload(): String = context.getString(R.string.key_default_download)

    private fun targetTree(): Uri? {
        val value = context.defaultSharedPreferences()
            .getString(keyDefaultDownload(), null)
        return value?.takeIf { it.startsWith("content://") }?.let { Uri.parse(it) }
    }

    override fun resolveReceiveName(fileName: String, reserved: Set<String>): String {
        val tree = targetTree()
        return when {
            tree != null -> uniqueFileName(fileName, safNames(tree), reserved)
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q ->
                uniqueFileName(fileName, mediaDownloadNames(), reserved)
            else -> uniqueFileName(fileName, legacyDownloadNames(), reserved)
        }
    }

    override fun publish(partFile: File, fileName: String): PublishedFile? {
        if (!partFile.isFile) return null
        val tree = targetTree()
        return when {
            tree != null -> publishToTree(partFile, fileName, tree)
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q ->
                publishToMediaStore(partFile, fileName)
            else -> publishToLegacyDownloads(partFile, fileName)
        }
    }

    override fun destinationExists(path: String, size: Long): Boolean {
        if (!isContent(path)) return local.destinationExists(path, size)
        val uri = Uri.parse(path)
        return context.canReadContentUri(uri) && context.contentUriSize(uri) == size
    }

    private fun uniqueFileName(
        fileName: String,
        existing: Set<String>,
        reserved: Set<String>
    ): String {
        val taken = existing + reserved
        if (fileName !in taken) return fileName
        val dot = fileName.lastIndexOf('.')
        val base = if (dot > 0) fileName.substring(0, dot) else fileName
        val ext = if (dot > 0) fileName.substring(dot) else ""
        var index = 1
        while (true) {
            val candidate = "$base($index)$ext"
            if (candidate !in taken) return candidate
            index++
        }
    }

    private fun mimeType(fileName: String): String {
        val ext = fileName.substringAfterLast('.', "").lowercase()
        return MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)
            ?: "application/octet-stream"
    }

    private fun safNames(tree: Uri): Set<String> {
        val names = HashSet<String>()
        val info = treeDocumentUris(tree) ?: return names
        try {
            context.contentResolver.query(
                info.second,
                arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME),
                null,
                null,
                null
            )?.use { cursor ->
                val index = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
                while (cursor.moveToNext()) {
                    if (index >= 0 && !cursor.isNull(index)) {
                        cursor.getString(index)?.let { names.add(it) }
                    }
                }
            }
        } catch (e: Exception) {
        }
        return names
    }

    private fun treeDocumentUris(tree: Uri): Pair<Uri, Uri>? {
        return try {
            val docId = DocumentsContract.getTreeDocumentId(tree)
            val parent = DocumentsContract.buildDocumentUriUsingTree(tree, docId)
            val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, docId)
            parent to children
        } catch (e: Exception) {
            null
        }
    }

    private fun publishToTree(partFile: File, fileName: String, tree: Uri): PublishedFile? {
        val info = treeDocumentUris(tree) ?: return null
        val name = uniqueFileName(fileName, safNames(tree), emptySet())
        val resolver = context.contentResolver
        val docUri = try {
            DocumentsContract.createDocument(resolver, info.first, mimeType(fileName), name)
        } catch (e: Exception) {
            null
        } ?: return null
        return try {
            resolver.openOutputStream(docUri)?.use { output ->
                partFile.inputStream().use { input -> input.copyTo(output, COPY_BUFFER_BYTES) }
            } ?: throw IOException("Cannot open output stream for SAF document")
            partFile.delete()
            PublishedFile(docUri.toString(), name)
        } catch (e: Exception) {
            try {
                resolver.delete(docUri, null, null)
            } catch (_: Exception) {
            }
            null
        }
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    private fun downloadsCollection(): Uri =
        MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)

    @RequiresApi(Build.VERSION_CODES.Q)
    private fun mediaDownloadNames(): Set<String> {
        val names = HashSet<String>()
        try {
            val selection = "${MediaStore.MediaColumns.RELATIVE_PATH} LIKE ?"
            val args = arrayOf("${Environment.DIRECTORY_DOWNLOADS}/FastAir%")
            context.contentResolver.query(
                downloadsCollection(),
                arrayOf(MediaStore.MediaColumns.DISPLAY_NAME),
                selection,
                args,
                null
            )?.use { cursor ->
                val index = cursor.getColumnIndex(MediaStore.MediaColumns.DISPLAY_NAME)
                while (cursor.moveToNext()) {
                    if (index >= 0 && !cursor.isNull(index)) {
                        cursor.getString(index)?.let { names.add(it) }
                    }
                }
            }
        } catch (e: Exception) {
        }
        return names
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    private fun publishToMediaStore(partFile: File, fileName: String): PublishedFile? {
        val name = uniqueFileName(fileName, mediaDownloadNames(), emptySet())
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, mimeType(name))
            put(
                MediaStore.MediaColumns.RELATIVE_PATH,
                "${Environment.DIRECTORY_DOWNLOADS}/FastAir"
            )
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = try {
            resolver.insert(downloadsCollection(), values)
        } catch (e: Exception) {
            null
        } ?: return null
        return try {
            resolver.openOutputStream(uri)?.use { output ->
                partFile.inputStream().use { input -> input.copyTo(output, COPY_BUFFER_BYTES) }
            } ?: throw IOException("Cannot open MediaStore output stream")
            val done = ContentValues().apply {
                put(MediaStore.MediaColumns.IS_PENDING, 0)
            }
            resolver.update(uri, done, null, null)
            partFile.delete()
            PublishedFile(uri.toString(), name)
        } catch (e: Exception) {
            try {
                resolver.delete(uri, null, null)
            } catch (_: Exception) {
            }
            null
        }
    }

    private fun publicDownloads(): File =
        Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS).apply {
            mkdirs()
        }

    private fun legacyDownloadNames(): Set<String> =
        publicDownloads().list()?.toSet() ?: emptySet()

    private fun publishToLegacyDownloads(partFile: File, fileName: String): PublishedFile? {
        val legacy = LocalFileSystem({ publicDownloads() }, { false })
        return legacy.publish(partFile, fileName)
    }

    override fun canReadSource(path: String): Boolean {
        if (!isContent(path)) return local.canReadSource(path)
        return context.canReadContentUri(Uri.parse(path))
    }

    override fun openSource(path: String): TransferSource? {
        if (!isContent(path)) return local.openSource(path)
        val uri = Uri.parse(path)
        val size = context.contentUriSize(uri) ?: return null
        if (size < 0L) return null
        return ContentSource(context, uri, size)
    }

    override fun sha256(path: String): String? {
        if (!isContent(path)) return local.sha256(path)
        val uri = Uri.parse(path)
        return try {
            val digest = MessageDigest.getInstance("SHA-256")
            BufferedInputStream(context.contentResolver.openInputStream(uri) ?: return null, BUFFER_BYTES)
                .use { input ->
                    val buffer = ByteArray(BUFFER_BYTES)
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

    override fun lastModified(path: String): Long {
        if (!isContent(path)) return local.lastModified(path)
        return context.contentUriLastModified(Uri.parse(path))
    }

    private class ContentSource(
        private val context: Context,
        private val uri: Uri,
        override val size: Long
    ) : TransferSource {
        private var input: InputStream? = null
        private var position: Long = 0L

        override fun seek(offset: Long) {
            closeInput()
            position = offset.coerceAtLeast(0L)
        }

        override fun read(maxBytes: Int): ByteArray? {
            if (maxBytes <= 0 || position >= size) return null
            if (input == null) {
                val stream = try {
                    context.contentResolver.openInputStream(uri)
                } catch (e: Exception) {
                    null
                } ?: return null
                try {
                    skipFully(stream, position)
                } catch (e: Exception) {
                    try {
                        stream.close()
                    } catch (_: Exception) {
                    }
                    return null
                }
                input = stream
            }
            val want = minOf(maxBytes.toLong(), size - position).toInt()
            if (want <= 0) return null
            val buffer = ByteArray(want)
            val count = try {
                input!!.read(buffer)
            } catch (e: Exception) {
                null
            } ?: return null
            if (count <= 0) return null
            position += count
            return if (count == want) buffer else buffer.copyOf(count)
        }

        override fun close() {
            closeInput()
        }

        private fun closeInput() {
            try {
                input?.close()
            } catch (_: Exception) {
            }
            input = null
        }

        private fun skipFully(stream: InputStream, count: Long) {
            var remaining = count
            val buffer = ByteArray(64 * 1024)
            while (remaining > 0L) {
                val skipped = stream.skip(remaining)
                if (skipped > 0L) {
                    remaining -= skipped
                } else {
                    val read = stream.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
                    if (read <= 0) throw IOException("Unexpected EOF while seeking content URI")
                    remaining -= read
                }
            }
        }
    }

    companion object {
        private const val BUFFER_BYTES = 256 * 1024
        private const val COPY_BUFFER_BYTES = 256 * 1024
    }
}
