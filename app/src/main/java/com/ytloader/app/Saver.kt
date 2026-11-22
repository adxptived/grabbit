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

    /** Безопасное имя папки: без символов, которые не любят SD-карты и Windows. */
    fun safeFolderName(name: String): String? =
        name.replace(Regex("[\\\\/:*?\"<>|%\\p{Cntrl}]"), "_").replace(Regex("\\s+"), " ")
            .trim().trim('.').take(80).trim().takeIf { it.isNotEmpty() }

    /** [onProgress] — доля скопированного 0..1: для файлов в несколько ГБ копирование идёт десятки секунд. */
    fun save(ctx: Context, src: File, subfolder: String? = null, onProgress: ((Float) -> Unit)? = null): SavedFile {
        val mime = mimeOf(src)
        val sub = subfolder?.let { safeFolderName(it) }
        // своя папка (SD-карта и т.п.) — через системный доступ к документам
        Prefs.treeUri.takeIf { it.isNotEmpty() }?.let { tree ->
            try {
                return saveToTree(ctx, Uri.parse(tree), src, mime, sub, onProgress)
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
                ?: error(str(R.string.xa_save_err_create_downloads))
            try {
                resolver.openFileDescriptor(uri, "w")!!.use { pfd ->
                    java.io.FileOutputStream(pfd.fileDescriptor).channel.use { out -> fastCopy(src, out, onProgress) }
                }
                values.clear()
                values.put(MediaStore.Downloads.IS_PENDING, 0)
                check(resolver.update(uri, values, null, null) == 1) { str(R.string.xa_save_err_publish_downloads) }
            } catch (e: Exception) {
                runCatching { resolver.delete(uri, null, null) }
                throw e
            }
            // MediaStore мог переименовать файл («видео (1).mp4») — в карточке показываем настоящее имя
            val name = displayName(ctx, uri) ?: src.name
            SavedFile(uri, "Download/$folder/$name", mime)
        } else {
            @Suppress("DEPRECATION")
            val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), folder)
            dir.mkdirs()
            val dst = reserveFile(dir, src.name)
            try {
                java.io.FileOutputStream(dst).channel.use { out -> fastCopy(src, out, onProgress) }
                val uri = FileProvider.getUriForFile(ctx, ctx.packageName + ".files", dst)
                MediaScannerConnection.scanFile(ctx, arrayOf(dst.absolutePath), arrayOf(mime), null)
                SavedFile(uri, dst.absolutePath, mime)
            } catch (e: Exception) {
                dst.delete()
                throw e
            }
        }
    }

    /** Имя, которое ещё не занято: «видео.mp4» → «видео (1).mp4» */
    private fun reserveFile(dir: File, name: String): File {
        var f = File(dir, name)
        var i = 1
        val base = name.substringBeforeLast('.')
        val ext = name.substringAfterLast('.', "").let { if (it.isEmpty()) "" else ".$it" }
        while (!f.createNewFile()) f = File(dir, "$base (${i++})$ext")
        return f
    }

    private fun saveToTree(ctx: Context, tree: Uri, src: File, mime: String, sub: String?, onProgress: ((Float) -> Unit)?): SavedFile {
        val root = androidx.documentfile.provider.DocumentFile.fromTreeUri(ctx, tree)
            ?.takeIf { it.canWrite() } ?: error(str(R.string.xa_save_err_no_tree_access))
        val dir = sub?.let { n -> childDir(ctx, tree, root, n) } ?: root
        // MIME, для которого система знает расширение, — имя без расширения, иначе провайдер
        // документов допишет второе («видео.mp4.mp4»); неизвестный MIME — имя как есть
        val ext = src.extension.lowercase()
        val known = android.webkit.MimeTypeMap.getSingleton().getExtensionFromMimeType(mime)
        val docMime = if (known != null && known == ext) mime else "application/octet-stream"
        val docName = if (known != null && known == ext) src.nameWithoutExtension else src.name
        val doc = dir.createFile(docMime, docName) ?: error(str(R.string.xa_save_err_create_tree))
        try {
            ctx.contentResolver.openFileDescriptor(doc.uri, "w")!!.use { pfd ->
                java.io.FileOutputStream(pfd.fileDescriptor).channel.use { out -> fastCopy(src, out, onProgress) }
            }
        } catch (e: Exception) {
            doc.delete()
            throw e
        }
        return SavedFile(doc.uri, "${dir.name ?: str(R.string.xa_folder)}/${doc.name ?: src.name}", mime)
    }

    /** Имя файла, под которым MediaStore его записал. */
    private fun displayName(ctx: Context, uri: Uri): String? = runCatching {
        ctx.contentResolver.query(uri, arrayOf(MediaStore.MediaColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        }
    }.getOrNull()?.takeIf { it.isNotBlank() }

    /**
     * Подпапка выбранной папки: один запрос к провайдеру по имени, а не DocumentFile.findFile,
     * который перебирает (и создаёт объект для) каждого файла в папке — медленно на больших папках.
     */
    private fun childDir(
        ctx: Context, tree: Uri, root: androidx.documentfile.provider.DocumentFile, name: String,
    ): androidx.documentfile.provider.DocumentFile? {
        val found = runCatching {
            val parentId = android.provider.DocumentsContract.getDocumentId(root.uri)
            val children = android.provider.DocumentsContract.buildChildDocumentsUriUsingTree(tree, parentId)
            ctx.contentResolver.query(
                children,
                arrayOf(android.provider.DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                    android.provider.DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                    android.provider.DocumentsContract.Document.COLUMN_MIME_TYPE),
                null, null, null,
            )?.use { c ->
                while (c.moveToNext()) {
                    if (c.getString(1) == name && c.getString(2) == android.provider.DocumentsContract.Document.MIME_TYPE_DIR) {
                        return@runCatching androidx.documentfile.provider.DocumentFile.fromTreeUri(
                            ctx, android.provider.DocumentsContract.buildDocumentUriUsingTree(tree, c.getString(0)))
                    }
                }
                null
            }
        }.getOrNull()
        return found ?: root.createDirectory(name)
    }

    /** Понятное имя выбранной папки для настроек. */
    fun treeLabel(ctx: Context, tree: String): String? = runCatching {
        val d = androidx.documentfile.provider.DocumentFile.fromTreeUri(ctx, Uri.parse(tree)) ?: return null
        val id = android.provider.DocumentsContract.getTreeDocumentId(Uri.parse(tree))
        // «primary:Movies/Grabbit» → «Память телефона/Movies/Grabbit», «1234-ABCD:Video» → «SD-карта/Video»
        val (vol, path) = id.substringBefore(':') to id.substringAfter(':', "")
        val volName = if (vol == "primary") str(R.string.xa_storage_phone) else str(R.string.xa_storage_sd)
        if (path.isEmpty()) volName else "$volName/$path".ifEmpty { d.name }
    }.getOrNull()

    /** Копирование через FileChannel — заметно быстрее потокового для больших видео. */
    private fun fastCopy(src: File, out: java.nio.channels.FileChannel, onProgress: ((Float) -> Unit)? = null) {
        java.io.FileInputStream(src).channel.use { input ->
            val size = input.size()
            var pos = 0L
            // кусками по 16 МБ — чтобы показывать проценты на этапе «Сохраняю»
            val step = if (onProgress != null) 16L shl 20 else 64L shl 20
            while (pos < size) {
                val n = input.transferTo(pos, minOf(step, size - pos), out)
                if (n <= 0) break
                pos += n
                onProgress?.invoke(if (size > 0) pos.toFloat() / size else 1f)
            }
            if (pos < size) error(str(R.string.xa_copy_incomplete, pos, size))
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
                ?: error(str(R.string.xa_save_err_create))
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
        val maxBytes = 16 * 1024 * 1024
        for (u in urls) {
            var connection: java.net.HttpURLConnection? = null
            try {
                val c = java.net.URL(u).openConnection() as java.net.HttpURLConnection
                connection = c
                c.connectTimeout = 8000; c.readTimeout = 15000
                c.setRequestProperty("User-Agent", "Mozilla/5.0")
                if (c.responseCode != 200 || c.contentLength > maxBytes) continue
                c.inputStream.use { input ->
                    val output = java.io.ByteArrayOutputStream()
                    val buffer = ByteArray(8192)
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        if (count > maxBytes - output.size()) throw java.io.IOException(str(R.string.xa_cover_too_large))
                        output.write(buffer, 0, count)
                    }
                    if (output.size() > 2000) return output.toByteArray()
                }
            } catch (_: Exception) {
            } finally {
                connection?.disconnect()
            }
        }
        error(str(R.string.xa_cover_download_failed))
    }
}
