package com.mob.lee.fastair.localhost

import android.content.Context
import android.graphics.Bitmap
import android.media.ThumbnailUtils
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import android.util.Size
import com.mob.lee.fastair.imageloader.Decoder
import com.mob.lee.fastair.io.http.*
import com.mob.lee.fastair.io.socket.Writer
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.InputStream
import java.lang.Exception
import java.nio.channels.SocketChannel

class ImageHandler(val context: Context) : Handler {
    companion object {
        const val PREV = "/images"
    }

    override fun canHandleIt(request: Request) = request.url.startsWith(PREV)

    override suspend fun handle(request: Request, channel: SocketChannel): Writer {
        val path = request.urlParam("path") ?: request.url.substring(PREV.length)
        if (request.urlParams.containsKey("width")) {
            val width = request.urlParam("width")!!.toInt()
            val height = request.urlParam("height")!!.toInt()
            val id = request.urlParam("id")?.toLongOrNull() ?: 0L
            try {
                val bitmap = fetchThumb(id, path, Size(width, height))
                ByteArrayOutputStream().use {
                    bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)
                    val bytes = it.toByteArray()
                    return ByteResponse({ bytes }, PNG)
                }
            } catch (e: Exception) {
                return JsonResponse.json(null, NOTFOUNT)
            }
        }
        if (path.startsWith("content://")) {
            val uri = Uri.parse(path)
            val stream: () -> InputStream = {
                context.contentResolver.openInputStream(uri)
                    ?: throw IOException("Cannot open $path")
            }
            return ResourceResponse(stream, PNG)
        }
        return ResourceResponse({ FileInputStream(path) }, PNG)
    }

    @Suppress("DEPRECATION")
    fun fetchThumb(id: Long, path: String, size: Size): Bitmap {
        if (path.startsWith("content://")) {
            val uri = Uri.parse(path)
            if (Build.VERSION.SDK_INT >= 29) {
                return context.contentResolver.loadThumbnail(uri, size, null)
            }
            return Decoder.decode(context, path, path, size)
                ?: throw IOException("Cannot decode $path")
        }
        return if (Build.VERSION.SDK_INT >= 29) {
            ThumbnailUtils.createImageThumbnail(File(path), size, null)
        } else {
            MediaStore.Images.Thumbnails.getThumbnail(
                context.contentResolver,
                id,
                MediaStore.Images.Thumbnails.MICRO_KIND,
                null
            )
        }
    }
}
