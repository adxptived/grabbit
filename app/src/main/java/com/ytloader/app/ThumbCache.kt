package com.ytloader.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File

/**
 * Превью загрузок, сохранённые на телефон: список «Загрузки» показывает их без сети,
 * и они не пропадают, когда ссылка на картинку устаревает (Twitch, VK и др.).
 * Картинки уменьшаются до 480 px по ширине — около 20–40 КБ на превью.
 */
object ThumbCache {
    private const val TAG = "Thumbs"
    private const val MAX_WIDTH = 480

    private var dir: File? = null
    private lateinit var scope: CoroutineScope
    private val mutex = Mutex()

    fun init(ctx: Context, scope: CoroutineScope) {
        dir = File(ctx.filesDir, "thumbs").apply { mkdirs() }
        this.scope = scope
    }

    fun file(id: String): File? = dir?.let { File(it, "$id.jpg") }

    /** Что показывать: сохранённый файл, а пока его нет — ссылку. */
    fun model(t: DownloadTask): Any? = file(t.id)?.takeIf { it.length() > 0 } ?: t.thumbnail

    /** Сохранить превью задач, у которых его ещё нет (в фоне, по одному). */
    fun fetchMissing(tasks: List<DownloadTask>) {
        if (dir == null) return
        val todo = tasks.filter { !it.thumbnail.isNullOrBlank() && file(it.id)?.exists() == false }
        if (todo.isEmpty()) return
        scope.launch(Dispatchers.IO) {
            mutex.withLock {
                var ok = 0
                for (t in todo) if (save(t)) ok++
                if (ok > 0) AppLog.d(TAG, "Сохранено превью: $ok из ${todo.size}")
            }
        }
    }

    private fun save(t: DownloadTask): Boolean {
        val out = file(t.id) ?: return false
        if (out.exists()) return true
        val url = t.thumbnail ?: return false
        return try {
            val bytes = Saver.fetchImage(listOf(url))
            val bmp = decodeScaled(bytes) ?: return false
            val tmp = File(out.parentFile, out.name + ".tmp")
            tmp.outputStream().use { bmp.compress(Bitmap.CompressFormat.JPEG, 85, it) }
            bmp.recycle()
            tmp.renameTo(out)
        } catch (e: Exception) {
            false
        }
    }

    private fun decodeScaled(bytes: ByteArray): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0) return null
        var sample = 1
        while (bounds.outWidth / (sample * 2) >= MAX_WIDTH) sample *= 2
        val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample })
            ?: return null
        if (bmp.width <= MAX_WIDTH) return bmp
        val h = (bmp.height * MAX_WIDTH.toFloat() / bmp.width).toInt().coerceAtLeast(1)
        return Bitmap.createScaledBitmap(bmp, MAX_WIDTH, h, true).also { if (it !== bmp) bmp.recycle() }
    }

    fun delete(id: String) {
        file(id)?.delete()
    }

    /** Удалить превью задач, которых больше нет в списке. */
    fun prune(keepIds: Set<String>) {
        dir?.listFiles()?.forEach { f ->
            if (f.name.removeSuffix(".tmp").removeSuffix(".jpg") !in keepIds) f.delete()
        }
    }

    fun size(): Long = dir?.walkTopDown()?.filter { it.isFile }?.sumOf { it.length() } ?: 0L

    fun clear() {
        dir?.listFiles()?.forEach { it.delete() }
    }
}
