package com.mob.lee.fastair.model

import android.content.ContentUris
import android.database.Cursor
import android.net.Uri
import android.provider.MediaStore

abstract class Category {
    abstract val title: Int

    open fun uri(): Uri = MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL)

    open fun columns(): Array<String> = arrayOf(
        MediaStore.MediaColumns._ID,
        MediaStore.MediaColumns.SIZE,
        MediaStore.MediaColumns.DATE_MODIFIED,
        MediaStore.MediaColumns.DISPLAY_NAME
    )

    open fun select(): String? = null

    open fun value(): Array<String>? = null

    open fun read(cursor: Cursor): Record {
        val id = cursor.getLong(cursor.getColumnIndexOrThrow(MediaStore.MediaColumns._ID))
        val modified = cursor.getLong(cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DATE_MODIFIED))
        val nameIndex = cursor.getColumnIndex(MediaStore.MediaColumns.DISPLAY_NAME)
        val displayName = if (nameIndex >= 0 && !cursor.isNull(nameIndex)) {
            cursor.getString(nameIndex)
        } else {
            null
        }
        return Record(
            id,
            cursor.getLong(cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.SIZE)),
            if (modified > 0L) modified * 1000L else System.currentTimeMillis(),
            ContentUris.withAppendedId(uri(), id).toString(),
            Record.STATE_ORIGIN,
            displayName = displayName
        )
    }
}
