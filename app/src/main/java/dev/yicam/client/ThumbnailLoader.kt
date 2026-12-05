package dev.yicam.client

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import android.widget.ImageView
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

/**
 * Small HTTP image loader for gallery thumbnails and the detail preview.
 *
 * The camera serves plain HTTP and the images are tiny, so this avoids a
 * general-purpose image library. Downloads are limited to four at a time,
 * downsampled before decoding, kept in a memory LRU and mirrored to the app
 * cache so reopening the gallery is instant.
 */
class ThumbnailLoader(context: Context) {
    private val appContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val permits = Semaphore(4)
    private val diskDir = File(appContext.cacheDir, "thumbs").apply { mkdirs() }

    private val memory = object : LruCache<String, Bitmap>(
        (Runtime.getRuntime().maxMemory() / 1024L / 8L).toInt(),
    ) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount / 1024
    }

    fun load(
        url: String,
        target: ImageView,
        maxSize: Int = 512,
        onResult: ((Boolean) -> Unit)? = null,
    ) {
        if (url.isBlank()) {
            onResult?.invoke(false)
            return
        }

        val key = "$maxSize|$url"
        target.tag = key
        target.setImageDrawable(null)
        memory.get(key)?.let { bitmap ->
            target.setImageBitmap(bitmap)
            onResult?.invoke(true)
            return
        }

        scope.launch {
            val bitmap = permits.withPermit {
                memory.get(key)
                    ?: readFromDisk(key, maxSize)?.also { memory.put(key, it) }
                    ?: fetch(url, maxSize)?.also {
                        memory.put(key, it)
                        writeToDisk(key, it)
                    }
            }

            withContext(Dispatchers.Main) {
                if (target.tag == key) {
                    if (bitmap != null) {
                        target.setImageBitmap(bitmap)
                    }
                    onResult?.invoke(bitmap != null)
                }
            }
        }
    }

    fun shutdown() {
        scope.cancel()
    }

    private fun fetch(url: String, maxSize: Int): Bitmap? {
        var connection: HttpURLConnection? = null
        return try {
            connection = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = 10_000
                readTimeout = 20_000
                instanceFollowRedirects = true
                requestMethod = "GET"
            }
            if (connection.responseCode !in 200..299) {
                return null
            }
            val bytes = connection.inputStream.use { it.readBytes() }
            decode(bytes, maxSize)
        } catch (_: Exception) {
            null
        } finally {
            connection?.disconnect()
        }
    }

    private fun readFromDisk(key: String, maxSize: Int): Bitmap? {
        val file = diskFile(key)
        if (!file.isFile) {
            return null
        }
        return runCatching { decode(file.readBytes(), maxSize) }.getOrNull()
    }

    private fun writeToDisk(key: String, bitmap: Bitmap) {
        runCatching {
            diskFile(key).outputStream().use {
                bitmap.compress(Bitmap.CompressFormat.JPEG, 88, it)
            }
        }
    }

    private fun diskFile(key: String): File {
        val digest = MessageDigest.getInstance("SHA-256").digest(key.toByteArray())
        val name = digest.joinToString("") { "%02x".format(it.toInt() and 0xff) }
        return File(diskDir, "$name.jpg")
    }

    private fun decode(bytes: ByteArray, maxSize: Int): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
            return null
        }

        var sample = 1
        while (bounds.outWidth / (sample * 2) >= maxSize ||
            bounds.outHeight / (sample * 2) >= maxSize
        ) {
            sample *= 2
        }

        val options = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = if (maxSize > 800) Bitmap.Config.ARGB_8888 else Bitmap.Config.RGB_565
        }
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
    }
}
