package dev.yicam.client

import android.annotation.TargetApi
import android.content.ContentValues
import android.content.Context
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import java.io.File
import kotlin.coroutines.resume
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import uniffi.yi_cam_core.MediaItem

/**
 * Copies a downloaded camera file into the user's photo library.
 *
 * Android 10+ goes through MediaStore (no permission). Android 8/9 writes to
 * public DCIM with WRITE_EXTERNAL_STORAGE and asks the media scanner for the
 * resulting content URI, so callers can open it without a FileProvider.
 */
object MediaSaver {
    suspend fun save(context: Context, item: MediaItem, source: File): Uri =
        withContext(Dispatchers.IO) {
            val video = item.kind == "video"
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                saveModern(context, item, source, video)
            } else {
                saveLegacy(context, item, source)
            }
        }

    @TargetApi(Build.VERSION_CODES.Q)
    private fun saveModern(
        context: Context,
        item: MediaItem,
        source: File,
        video: Boolean,
    ): Uri {
        val resolver = context.contentResolver
        val collection = if (video) {
            MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        } else {
            MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        }
        val relativePath = if (video) {
            "${Environment.DIRECTORY_MOVIES}/YI Action Camera"
        } else {
            "${Environment.DIRECTORY_DCIM}/YI Action Camera"
        }
        val mime = if (video) "video/mp4" else "image/jpeg"
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, item.name)
            put(MediaStore.MediaColumns.MIME_TYPE, mime)
            put(MediaStore.MediaColumns.RELATIVE_PATH, relativePath)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }

        val uri = resolver.insert(collection, values)
            ?: error("MediaStore rejected the file")
        return try {
            val output = resolver.openOutputStream(uri)
                ?: error("Could not open the media destination")
            output.use { stream ->
                source.inputStream().use { input -> input.copyTo(stream) }
            }
            values.clear()
            values.put(MediaStore.MediaColumns.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
            uri
        } catch (error: Throwable) {
            resolver.delete(uri, null, null)
            throw error
        }
    }

    @Suppress("DEPRECATION")
    private suspend fun saveLegacy(context: Context, item: MediaItem, source: File): Uri {
        val base = Environment.getExternalStoragePublicDirectory(
            if (item.kind == "video") Environment.DIRECTORY_MOVIES else Environment.DIRECTORY_DCIM,
        )
        val directory = File(base, "YI Action Camera").apply { mkdirs() }
        val target = uniqueFile(directory, item.name)
        source.copyTo(target, overwrite = false)
        return scan(context, target) ?: Uri.fromFile(target)
    }

    private suspend fun scan(context: Context, file: File): Uri? =
        suspendCancellableCoroutine { continuation ->
            MediaScannerConnection.scanFile(
                context,
                arrayOf(file.absolutePath),
                null,
            ) { _, uri ->
                if (continuation.isActive) {
                    continuation.resume(uri)
                }
            }
        }

    private fun uniqueFile(directory: File, name: String): File {
        var candidate = File(directory, name)
        if (!candidate.exists()) {
            return candidate
        }

        val dot = name.lastIndexOf('.')
        val stem = if (dot > 0) name.substring(0, dot) else name
        val extension = if (dot > 0) name.substring(dot) else ""
        var index = 1
        while (candidate.exists()) {
            candidate = File(directory, "$stem ($index)$extension")
            index++
        }
        return candidate
    }
}
