package com.trydent.scope.capture

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import android.util.Size
import com.trydent.scope.DebugHooks
import java.io.IOException
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

/** A photo or video this app saved. */
data class Capture(val uri: Uri, val video: Boolean, val thumbnail: Bitmap?)

/** Puts captures where every gallery app finds them: DCIM/Scope. */
class Gallery(private val context: Context) {
    private val resolver = context.contentResolver

    private fun entry(video: Boolean): Pair<Uri, ContentValues> {
        val now = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss_SSS"))
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, "Scope_$now" + if (video) ".mp4" else ".jpg")
            put(MediaStore.MediaColumns.MIME_TYPE, if (video) "video/mp4" else "image/jpeg")
            put(MediaStore.MediaColumns.RELATIVE_PATH, FOLDER)
            put(MediaStore.MediaColumns.DATE_TAKEN, System.currentTimeMillis())
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        return (if (video) VIDEOS else IMAGES) to values
    }

    /** A hidden entry; [publish] makes it visible once the file is complete. */
    fun create(video: Boolean): Uri {
        val (collection, values) = entry(video)
        return resolver.insert(collection, values) ?: throw IOException("The gallery took no new file")
    }

    fun publish(uri: Uri) {
        if (DebugHooks.demo) return // made-up pictures stay out of the user's photo library
        resolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
    }

    fun discard(uri: Uri) { runCatching { resolver.delete(uri, null, null) } }

    fun savePhoto(photo: Bitmap): Capture {
        val uri = create(video = false)
        try {
            resolver.openOutputStream(uri).use { out ->
                if (out == null || !photo.compress(Bitmap.CompressFormat.JPEG, 97, out)) throw IOException("The photo could not be written")
            }
            publish(uri)
        } catch (e: Exception) {
            discard(uri)
            throw e
        }
        return Capture(uri, false, thumbnail(uri))
    }

    fun thumbnail(uri: Uri): Bitmap? = runCatching { resolver.loadThumbnail(uri, Size(256, 256), null) }.getOrNull()

    /** The newest capture that still exists. An app sees its own files without any storage permission. */
    fun latest(): Capture? = listOf(false, true).mapNotNull { video ->
        val collection = if (video) VIDEOS else IMAGES
        runCatching {
            resolver.query(
                collection, arrayOf(MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DATE_ADDED),
                "${MediaStore.MediaColumns.RELATIVE_PATH} = ? AND ${MediaStore.MediaColumns.IS_PENDING} = 0", arrayOf("$FOLDER/"),
                "${MediaStore.MediaColumns.DATE_ADDED} DESC, ${MediaStore.MediaColumns._ID} DESC",
            )?.use { if (it.moveToFirst()) Triple(it.getLong(1), ContentUris.withAppendedId(collection, it.getLong(0)), video) else null }
        }.getOrNull()
    }.maxByOrNull { it.first }?.let { Capture(it.second, it.third, thumbnail(it.second)) }

    private companion object {
        val FOLDER = Environment.DIRECTORY_DCIM + "/Scope"
        val IMAGES: Uri = MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val VIDEOS: Uri = MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
    }
}
