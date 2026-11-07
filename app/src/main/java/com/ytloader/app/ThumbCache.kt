package com.ytloader.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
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
    private var appCtx: Context? = null
    private lateinit var scope: CoroutineScope
    private val mutex = Mutex()

    fun init(ctx: Context, scope: CoroutineScope) {
        dir = File(ctx.filesDir, "thumbs").apply { mkdirs() }
        appCtx = ctx.applicationContext
        this.scope = scope
    }

    fun file(id: String): File? = dir?.let { File(it, "$id.jpg") }

    /** Что показывать: сохранённый файл, а пока его нет — ссылку; у файлов без картинки — значок вида (5.15). */
    fun model(t: DownloadTask): Any? = file(t.id)?.takeIf { it.length() > 0 } ?: t.thumbnail ?: placeholder(t)

    /** Значок для задачи без картинки: файл, субтитры или звук с телефона. */
    fun placeholder(t: DownloadTask): Int? = when {
        t.isFileJob -> R.drawable.thumb_file
        t.isSubsJob -> R.drawable.thumb_subs
        t.isLocalJob && (t.audioOnly || t.mime?.startsWith("audio/") == true) -> R.drawable.thumb_audio
        t.isLocalJob -> R.drawable.thumb_video
        else -> null
    }

    /** Превью из картинки, которая уже скачана (5.15), — без второй загрузки по сети. */
    fun fromImageFile(id: String, src: File) {
        val out = file(id) ?: return
        runCatching {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(src.path, bounds)
            if (bounds.outWidth <= 0) return
            var sample = 1
            while (bounds.outWidth / (sample * 2) >= MAX_WIDTH) sample *= 2
            val bmp = BitmapFactory.decodeFile(src.path, BitmapFactory.Options().apply { inSampleSize = sample }) ?: return
            write(out, scaled(bmp))
        }
    }

    /**
     * Превью файла с телефона (5.15): обложка из тегов звука или кадр видео на первой секунде.
     * false — картинки нет (тогда в списке значок).
     */
    fun saveLocalPreview(ctx: Context, id: String, uri: android.net.Uri): Boolean {
        val out = file(id) ?: return false
        val r = android.media.MediaMetadataRetriever()
        return try {
            r.setDataSource(ctx, uri)
            val art = r.embeddedPicture
            val bmp = art?.let { decodeScaled(it) }
                ?: r.getFrameAtTime(1_000_000, android.media.MediaMetadataRetriever.OPTION_CLOSEST_SYNC)?.let { scaled(it) }
                ?: return false
            write(out, bmp)
            true
        } catch (e: Exception) {
            false
        } finally {
            runCatching { r.release() }
        }
    }

    private fun scaled(bmp: Bitmap): Bitmap {
        if (bmp.width <= MAX_WIDTH) return bmp
        val h = (bmp.height * MAX_WIDTH.toFloat() / bmp.width).toInt().coerceAtLeast(1)
        return Bitmap.createScaledBitmap(bmp, MAX_WIDTH, h, true).also { if (it !== bmp) bmp.recycle() }
    }

    private fun write(out: File, bmp: Bitmap) {
        val tmp = File(out.parentFile, out.name + ".tmp")
        tmp.outputStream().use { bmp.compress(Bitmap.CompressFormat.JPEG, 85, it) }
        bmp.recycle()
        tmp.renameTo(out)
    }

    /** Сохранить превью задач, у которых его ещё нет (в фоне, по одному). */
    fun fetchMissing(tasks: List<DownloadTask>) {
        if (dir == null) return
        val todo = tasks.filter { !it.thumbnail.isNullOrBlank() && file(it.id)?.exists() == false }
        if (todo.isEmpty()) return
        scope.launch(Dispatchers.IO) {
            // новая задача: карточка и список как раз показывают эту картинку — пусть она ляжет в кэш
            // картинок, и копия возьмётся оттуда, а не скачается второй раз (сеть занята загрузкой видео)
            delay(SETTLE_MS)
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
            val bytes = cachedBytes(url) ?: Saver.fetchImage(listOf(url))
            val bmp = decodeScaled(bytes) ?: return false
            val tmp = File(out.parentFile, out.name + ".tmp")
            tmp.outputStream().use { bmp.compress(Bitmap.CompressFormat.JPEG, 85, it) }
            bmp.recycle()
            tmp.renameTo(out)
        } catch (e: Exception) {
            false
        }
    }

    private const val SETTLE_MS = 1500L

    /** Картинка из дискового кэша Coil (её уже показали карточка или список) — без сети. */
    @OptIn(coil.annotation.ExperimentalCoilApi::class)
    private fun cachedBytes(url: String): ByteArray? {
        val ctx = appCtx ?: return null
        return runCatching {
            val cache = coil.Coil.imageLoader(ctx).diskCache ?: return null
            cache.openSnapshot(url)?.use { it.data.toFile().readBytes() }?.takeIf { it.size > 1000 }
        }.getOrNull()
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

    fun files(): List<File> = dir?.listFiles()?.filter { it.isFile }.orEmpty()

    fun clear() {
        dir?.listFiles()?.forEach { it.delete() }
    }
}
