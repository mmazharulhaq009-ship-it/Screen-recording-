package com.mazhar.dualcapture

import android.content.*
import android.net.Uri
import android.os.Environment
import android.os.StatFs
import android.provider.MediaStore

data class Clip(val uri: Uri, val name: String, val bytes: Long)

object Storage {
    private const val DIR = "Movies/DualCapture"
    private val videos: Uri = MediaStore.Video.Media.EXTERNAL_CONTENT_URI

    fun values(name: String) = ContentValues().apply {
        put(MediaStore.MediaColumns.DISPLAY_NAME, name)
        put(MediaStore.MediaColumns.MIME_TYPE, "video/mp4")
        put(MediaStore.MediaColumns.RELATIVE_PATH, DIR)
    }

    fun freeBytes() = StatFs(Environment.getExternalStorageDirectory().path).availableBytes

    fun list(c: Context): List<Clip> {
        val out = mutableListOf<Clip>()
        c.contentResolver.query(videos, arrayOf("_id", "_display_name", "_size"),
            "relative_path LIKE ?", arrayOf("$DIR%"), "date_added DESC")?.use {
            while (it.moveToNext())
                out += Clip(ContentUris.withAppendedId(videos, it.getLong(0)), it.getString(1), it.getLong(2))
        }
        return out
    }
}
