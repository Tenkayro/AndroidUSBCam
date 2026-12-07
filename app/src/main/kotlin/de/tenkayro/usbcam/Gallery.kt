package de.tenkayro.usbcam

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.provider.MediaStore
import androidx.core.content.edit
import java.io.FileDescriptor
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

internal data class Capture(val uri: Uri, val mime: String)

internal class Gallery(context: Context) {
    private val resolver = context.contentResolver
    private val prefs = context.getSharedPreferences("gallery", Context.MODE_PRIVATE)

    fun recent(): Capture? {
        val uri = prefs.getString("uri", null)?.let(Uri::parse) ?: return null
        return runCatching {
            resolver.query(uri, arrayOf(MediaStore.MediaColumns._ID), null, null, null)
                ?.use { cursor -> if (cursor.moveToFirst()) resolver.getType(uri)?.let { Capture(uri, it) } else null }
        }.getOrNull()
    }

    fun photo(bitmap: Bitmap, quality: Int): Capture {
        val capture = pending("image/jpeg", "jpg",
            MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), "Pictures/USBCam")
        try {
            checkNotNull(resolver.openOutputStream(capture.uri)).use {
                check(bitmap.compress(Bitmap.CompressFormat.JPEG, quality, it)) { throw UiFailure(R.string.photo_save_failed) }
            }
            return publish(capture)
        } catch (error: Exception) {
            discard(capture)
            throw error
        }
    }

    fun startVideo(create: (FileDescriptor) -> Recording): Pair<Capture, Recording> {
        val capture = pending("video/mp4", "mp4",
            MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), "Movies/USBCam")
        try {
            val video = checkNotNull(resolver.openFileDescriptor(capture.uri, "rw")).use {
                create(it.fileDescriptor)
            }
            return capture to video
        } catch (error: Exception) {
            discard(capture)
            throw error
        }
    }

    fun completeVideo(capture: Capture, encoded: Result<Unit>): Result<Capture> {
        return encoded.mapCatching { publish(capture) }.onFailure { discard(capture) }
    }

    private fun pending(mime: String, extension: String, collection: Uri, path: String): Capture {
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.ROOT).format(Date())
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, "USBCam_$stamp.$extension")
            put(MediaStore.MediaColumns.MIME_TYPE, mime)
            put(MediaStore.MediaColumns.RELATIVE_PATH, path)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = checkNotNull(resolver.insert(collection, values)) { throw UiFailure(R.string.gallery_create_failed) }
        return Capture(uri, mime)
    }

    private fun publish(capture: Capture): Capture {
        check(resolver.update(capture.uri, ContentValues().apply {
            put(MediaStore.MediaColumns.IS_PENDING, 0)
        }, null, null) == 1) { throw UiFailure(R.string.gallery_publish_failed) }
        prefs.edit { putString("uri", capture.uri.toString()) }
        return capture
    }

    private fun discard(capture: Capture) {
        runCatching { resolver.delete(capture.uri, null, null) }
    }
}
