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
                "srt" -> "application/x-subrip"
                "vtt" -> "text/vtt"
                "ass" -> "text/x-ssa"
                else -> "application/octet-stream"
            }

    /** Безопасное имя папки: без символов, которые не любят SD-карты и Windows. */
    fun safeFolderName(name: String): String? =
        name.replace(Regex("[\\\\/:*?\"<>|%\\p{Cntrl}]"), "_").replace(Regex("\\s+"), " ")
            .trim().trim('.').take(80).trim().takeIf { it.isNotEmpty() }

    fun save(ctx: Context, src: File, subfolder: String? = null): SavedFile {
        val mime = mimeOf(src)
        val sub = subfolder?.let { safeFolderName(it) }
        // своя папка (SD-карта и т.п.) — через системный доступ к документам
        Prefs.treeUri.takeIf { it.isNotEmpty() }?.let { tree ->
            try {
                return saveToTree(ctx, Uri.parse(tree), src, mime, sub)
            } catch (e: Exception) {
                AppLog.e("Saver", "Не удалось сохранить в выбранную папку — сохраняю в «Загрузки»", e)
            }
        }
        val folder = Prefs.folder + (sub?.let { "/$it" } ?: "")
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
            val dst = uniqueFile(dir, src.name)
            java.io.FileOutputStream(dst).channel.use { out -> fastCopy(src, out) }
            MediaScannerConnection.scanFile(ctx, arrayOf(dst.absolutePath), arrayOf(mime), null)
            val uri = FileProvider.getUriForFile(ctx, ctx.packageName + ".files", dst)
            SavedFile(uri, dst.absolutePath, mime)
        }
    }

    /** Имя, которое ещё не занято: «видео.mp4» → «видео (1).mp4» */
    private fun uniqueFile(dir: File, name: String): File {
        var f = File(dir, name)
        var i = 1
        val base = name.substringBeforeLast('.')
        val ext = name.substringAfterLast('.', "").let { if (it.isEmpty()) "" else ".$it" }
        while (f.exists()) f = File(dir, "$base (${i++})$ext")
        return f
    }

    private fun saveToTree(ctx: Context, tree: Uri, src: File, mime: String, sub: String?): SavedFile {
        val root = androidx.documentfile.provider.DocumentFile.fromTreeUri(ctx, tree)
            ?.takeIf { it.canWrite() } ?: error("Нет доступа к выбранной папке — выберите её заново в настройках")
        val dir = sub?.let { n -> root.findFile(n)?.takeIf { it.isDirectory } ?: root.createDirectory(n) } ?: root
        val doc = dir.createFile(mime, src.name) ?: error("Не удалось создать файл в выбранной папке")
        try {
            ctx.contentResolver.openFileDescriptor(doc.uri, "w")!!.use { pfd ->
                java.io.FileOutputStream(pfd.fileDescriptor).channel.use { out -> fastCopy(src, out) }
            }
        } catch (e: Exception) {
            doc.delete()
            throw e
        }
        return SavedFile(doc.uri, "${dir.name ?: "Папка"}/${doc.name ?: src.name}", mime)
    }

    /** Понятное имя выбранной папки для настроек. */
    fun treeLabel(ctx: Context, tree: String): String? = runCatching {
        val d = androidx.documentfile.provider.DocumentFile.fromTreeUri(ctx, Uri.parse(tree)) ?: return null
        val id = android.provider.DocumentsContract.getTreeDocumentId(Uri.parse(tree))
        // «primary:Movies/Grabbit» → «Память телефона/Movies/Grabbit», «1234-ABCD:Video» → «SD-карта/Video»
        val (vol, path) = id.substringBefore(':') to id.substringAfter(':', "")
        val volName = if (vol == "primary") "Память телефона" else "SD-карта"
        if (path.isEmpty()) volName else "$volName/$path".ifEmpty { d.name }
    }.getOrNull()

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

    /** Сохраняет картинку (обложку) в «Изображения/Grabbit». */
    fun saveImage(ctx: Context, bytes: ByteArray, baseName: String): String {
        val name = baseName.replace(Regex("[\\\\/:*?\"<>|]"), "_").take(100) + ".jpg"
        val folder = Prefs.folder
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, name)
                put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/" + folder)
            }
            val uri = ctx.contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                ?: error("Не удалось создать файл")
            ctx.contentResolver.openOutputStream(uri)!!.use { it.write(bytes) }
            "Pictures/$folder/$name"
        } else {
            @Suppress("DEPRECATION")
            val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES), folder).apply { mkdirs() }
            val f = File(dir, name)
            f.writeBytes(bytes)
            MediaScannerConnection.scanFile(ctx, arrayOf(f.absolutePath), arrayOf("image/jpeg"), null)
            f.absolutePath
        }
    }

    /** Скачивает картинку по ссылке; для YouTube пробует максимальное разрешение. */
    fun fetchImage(urls: List<String>): ByteArray {
        for (u in urls) {
            try {
                val c = java.net.URL(u).openConnection() as java.net.HttpURLConnection
                c.connectTimeout = 8000; c.readTimeout = 15000
                c.setRequestProperty("User-Agent", "Mozilla/5.0")
                if (c.responseCode == 200) {
                    val bytes = c.inputStream.use { it.readBytes() }
                    if (bytes.size > 2000) return bytes
                }
            } catch (_: Exception) {
            }
        }
        error("Не удалось скачать обложку")
    }
}
