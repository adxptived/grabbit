package com.ytloader.app

import android.content.ContentValues
import android.content.Context
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.webkit.MimeTypeMap
import androidx.core.content.FileProvider
import java.io.File

data class SavedFile(val uri: Uri, val path: String, val mime: String)

/** Копирует готовый файл в Загрузки/<папка из настроек>. */
object Saver {
    fun mimeOf(f: File): String =
        MimeTypeMap.getSingleton().getMimeTypeFromExtension(f.extension.lowercase())
            ?: when (f.extension.lowercase()) {
                "mkv" -> "video/x-matroska"
                "opus" -> "audio/ogg"
                "m4a" -> "audio/mp4"
                else -> "application/octet-stream"
            }

    fun save(ctx: Context, src: File): SavedFile {
        val folder = Prefs.folder
        val mime = mimeOf(src)
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val resolver = ctx.contentResolver
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, src.name)
                put(MediaStore.Downloads.MIME_TYPE, mime)
                put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/" + folder)
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: error("Не удалось создать файл в «Загрузках»")
            try {
                resolver.openFileDescriptor(uri, "w")!!.use { pfd ->
                    java.io.FileOutputStream(pfd.fileDescriptor).channel.use { out -> fastCopy(src, out) }
                }
            } catch (e: Exception) {
                resolver.delete(uri, null, null)
                throw e
            }
            values.clear()
            values.put(MediaStore.Downloads.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
            SavedFile(uri, "Download/$folder/${src.name}", mime)
        } else {
            @Suppress("DEPRECATION")
            val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), folder)
            dir.mkdirs()
            val dst = File(dir, src.name)
            java.io.FileOutputStream(dst).channel.use { out -> fastCopy(src, out) }
            MediaScannerConnection.scanFile(ctx, arrayOf(dst.absolutePath), arrayOf(mime), null)
            val uri = FileProvider.getUriForFile(ctx, ctx.packageName + ".files", dst)
            SavedFile(uri, dst.absolutePath, mime)
        }
    }

    /** Копирование через FileChannel — заметно быстрее потокового для больших видео. */
    private fun fastCopy(src: File, out: java.nio.channels.FileChannel) {
        java.io.FileInputStream(src).channel.use { input ->
            val size = input.size()
            var pos = 0L
            while (pos < size) {
                val n = input.transferTo(pos, minOf(64L shl 20, size - pos), out)
                if (n <= 0) break
                pos += n
            }
            if (pos < size) error("Скопировано не полностью: $pos из $size")
        }
    }
}
