package com.mob.lee.fastair.localhost

import android.content.ContentValues
import android.content.Context
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import android.webkit.MimeTypeMap
import androidx.annotation.RequiresApi
import com.mob.lee.fastair.io.http.*
import com.mob.lee.fastair.io.socket.Writer
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.nio.channels.SocketChannel

class UploadHandler(val context: Context) : Handler {

    override fun canHandleIt(request: Request) = request.url == "/upload" && POST == request.method

    override suspend fun handle(request: Request, channel: SocketChannel): Writer {
        var size = request.bodyLength() ?: 0
        val buffer = request.consumeBody()
        buffer ?: return JsonResponse.json(null, NOTFOUNT)

        val before = buffer.position()
        val part = Parser.parsePart(buffer)
        part ?: return JsonResponse.json(null, NOTFOUNT)
        val after = buffer.position()

        size -= after - before

        val fileName = part.second.split(";").find { it.contains("filename") }
        fileName ?: return JsonResponse.json(null, NOTFOUNT)
        val name = fileName.split("=")[1].trim().trim('"')
        val mime = MimeTypeMap.getSingleton()
            .getMimeTypeFromExtension(name.substringAfterLast('.', "").lowercase())
            ?: "application/octet-stream"

        val ok = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            writeToMediaStore(name, mime, request, size)
        } else {
            writeToLegacyFile(name, request, size)
        }
        return JsonResponse.json(null, if (ok) SUCCESS else SERVERERROR)
    }

    private suspend fun copyBody(request: Request, output: OutputStream, initialSize: Long) {
        var size = initialSize
        do {
            request.consumeBody()?.also {
                size -= it.remaining()
                if (it.remaining() > 0) {
                    output.write(it.array(), it.position(), it.remaining())
                    it.position(it.limit())
                }
            }
        } while (size > 0)
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    private suspend fun writeToMediaStore(
        name: String,
        mime: String,
        request: Request,
        size: Long
    ): Boolean {
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, mime)
            put(
                MediaStore.MediaColumns.RELATIVE_PATH,
                "${Environment.DIRECTORY_DOWNLOADS}/FastAir"
            )
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = try {
            resolver.insert(
                MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY),
                values
            )
        } catch (e: Exception) {
            null
        } ?: return false
        return try {
            resolver.openOutputStream(uri)?.use { output ->
                copyBody(request, output, size)
            } ?: throw IOException("Cannot open output stream")
            val done = ContentValues().apply {
                put(MediaStore.MediaColumns.IS_PENDING, 0)
            }
            resolver.update(uri, done, null, null)
            true
        } catch (e: Exception) {
            Log.e("UploadHandler", "MediaStore upload failed", e)
            try {
                resolver.delete(uri, null, null)
            } catch (_: Exception) {
            }
            false
        }
    }

    private suspend fun writeToLegacyFile(name: String, request: Request, size: Long): Boolean {
        return try {
            val dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
            if (!dir.exists() && !dir.mkdirs()) return false
            val file = File(dir, name)
            file.outputStream().use { output -> copyBody(request, output, size) }
            MediaScannerConnection.scanFile(context, arrayOf(file.absolutePath), null, null)
            true
        } catch (e: Exception) {
            Log.e("UploadHandler", "Legacy upload failed", e)
            false
        }
    }
}
