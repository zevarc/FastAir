package com.mob.lee.fastair.localhost

import android.content.Context
import android.net.Uri
import com.mob.lee.fastair.io.http.*
import com.mob.lee.fastair.io.socket.Writer
import java.io.FileInputStream
import java.io.IOException
import java.io.InputStream
import java.nio.channels.SocketChannel

class DownloadHandler(val context: Context) : Handler {
    companion object {
        const val PREV = "/downloads"
    }

    override fun canHandleIt(request: Request) = request.url.startsWith(PREV)

    override suspend fun handle(request: Request, channel: SocketChannel): Writer {
        val path = request.urlParam("path") ?: request.url.substring(PREV.length)
        val stream: () -> InputStream = {
            if (path.startsWith("content://")) {
                context.contentResolver.openInputStream(Uri.parse(path))
                    ?: throw IOException("Cannot open $path")
            } else {
                FileInputStream(path)
            }
        }
        return ResourceResponse(stream, OCTET)
    }
}
