package com.mob.lee.fastair.utils

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.provider.OpenableColumns

/**
 * 只读取 ContentProvider 元数据（不复制文件内容），用于分享入口与传输源。
 */
fun Context.contentUriSize(uri: Uri): Long? {
    try {
        contentResolver.openAssetFileDescriptor(uri, "r")?.use { descriptor ->
            if (descriptor.length >= 0L) {
                return descriptor.length
            }
        }
    } catch (e: Exception) {
        // fall back to OpenableColumns query
    }
    return try {
        contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) {
                val index = cursor.getColumnIndex(OpenableColumns.SIZE)
                if (index >= 0 && !cursor.isNull(index)) cursor.getLong(index) else null
            } else {
                null
            }
        }
    } catch (e: Exception) {
        null
    }
}

fun Context.contentUriDisplayName(uri: Uri): String? {
    try {
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) {
                val index = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (index >= 0 && !cursor.isNull(index)) {
                    cursor.getString(index)?.takeIf { it.isNotBlank() }?.let { return it }
                }
            }
        }
    } catch (e: Exception) {
        // fall back to last path segment
    }
    return uri.lastPathSegment
}

fun Context.contentUriLastModified(uri: Uri): Long {
    val isDocument = DocumentsContract.isDocumentUri(this, uri)
    val candidates = if (isDocument) {
        listOf(
            DocumentsContract.Document.COLUMN_LAST_MODIFIED,
            MediaStore.MediaColumns.DATE_MODIFIED
        )
    } else {
        listOf(MediaStore.MediaColumns.DATE_MODIFIED)
    }
    for (column in candidates) {
        try {
            contentResolver.query(uri, arrayOf(column), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val index = cursor.getColumnIndex(column)
                    if (index >= 0 && !cursor.isNull(index)) {
                        val value = cursor.getLong(index)
                        if (value > 0L) {
                            return if (value < 10_000_000_000L) value * 1000L else value
                        }
                    }
                }
            }
        } catch (e: Exception) {
            // try next column
        }
    }
    return 0L
}

fun Context.canReadContentUri(uri: Uri): Boolean {
    return try {
        contentResolver.openAssetFileDescriptor(uri, "r")?.use { true } ?: false
    } catch (e: Exception) {
        false
    }
}
