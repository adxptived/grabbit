package com.ytloader.app

import android.content.ContentValues
import android.content.Context
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.webkit.MimeTypeMap
import androidx.annotation.RequiresApi
import androidx.core.content.FileProvider
import java.io.File
import kotlinx.coroutines.CancellationException

data class SavedFile(val uri: Uri, val path: String, val mime: String) {
    val destination: String get() = if (path.startsWith("/")) path else uri.toString()
}

/** Копирует готовый файл в Загрузки/<папка из настроек>. */
object Saver {
    fun mimeOf(f: File): String = mimeForExtension(f.extension,
        MimeTypeMap.getSingleton().getMimeTypeFromExtension(f.extension.lowercase(java.util.Locale.ROOT)))

    private val knownMime = mapOf(
        "mp4" to "video/mp4", "m4v" to "video/mp4", "webm" to "video/webm", "mkv" to "video/x-matroska",
        "mp3" to "audio/mpeg", "opus" to "audio/ogg", "ogg" to "audio/ogg", "m4a" to "audio/mp4",
        "flac" to "audio/flac", "wav" to "audio/wav", "jpg" to "image/jpeg", "jpeg" to "image/jpeg",
        "png" to "image/png", "srt" to "application/x-subrip", "vtt" to "text/vtt", "txt" to "text/plain",
    )

    /** Чистое разрешение типов; registered — необязательная запись системной MIME-таблицы. */
    internal fun mimeForExtension(extension: String, registered: String? = null): String =
        knownMime[extension.lowercase(java.util.Locale.ROOT)] ?: registered ?: "application/octet-stream"

    internal fun needsStoragePermission(ctx: Context): Boolean =
        Build.VERSION.SDK_INT <= Build.VERSION_CODES.P && Prefs.treeUri.isEmpty() &&
            androidx.core.content.ContextCompat.checkSelfPermission(ctx, android.Manifest.permission.WRITE_EXTERNAL_STORAGE) !=
            android.content.pm.PackageManager.PERMISSION_GRANTED

    /** Безопасное имя папки: без символов, которые не любят SD-карты и Windows. */
    fun safeFolderName(name: String): String? =
        name.replace(Regex("[\\\\/:*?\"<>|%\\p{Cntrl}]"), "_").replace(Regex("\\s+"), " ")
            .trim().trim('.').let { SaverNames.truncate(it, 240) }.trim().takeIf { it.isNotEmpty() }

    /** [onProgress] — доля скопированного 0..1: для файлов в несколько ГБ копирование идёт десятки секунд. */
    fun save(
        ctx: Context, src: File, subfolder: String? = null, onProgress: ((Float) -> Unit)? = null,
        isCancelled: () -> Boolean = { false }, onDestination: (String) -> Unit = {},
    ): SavedFile {
        checkCancelled(isCancelled)
        val mime = mimeOf(src)
        val sub = SaverNames.folders(subfolder).joinToString("/").ifEmpty { null }
        // своя папка (SD-карта и т.п.) — через системный доступ к документам
        val tree = Prefs.treeUri
        if (tree.isNotEmpty()) {
            return tryTree(ctx, tree, src, mime, sub, onProgress, isCancelled, onDestination)
        }
        val folder = Prefs.folder + (sub?.let { "/$it" } ?: "")
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            saveDownloads(ctx, src, mime, folder, onProgress, isCancelled, onDestination)
        } else {
            saveLegacy(ctx, src, mime, folder, onProgress, isCancelled, onDestination)
        }
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    private fun saveDownloads(
        ctx: Context, src: File, mime: String, folder: String, onProgress: ((Float) -> Unit)?,
        isCancelled: () -> Boolean, onDestination: (String) -> Unit,
    ): SavedFile {
        val resolver = ctx.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, SaverNames.candidate(src.name))
            put(MediaStore.Downloads.MIME_TYPE, mime)
            put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/" + folder)
            put(MediaStore.Downloads.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            ?: error(str(R.string.xa_save_err_create_downloads))
        try {
            onDestination(uri.toString())
            checkCancelled(isCancelled)
            resolver.openFileDescriptor(uri, "w")!!.use { pfd ->
                java.io.FileOutputStream(pfd.fileDescriptor).channel.use { out -> fastCopy(src, out, onProgress, isCancelled) }
            }
            checkCancelled(isCancelled)
            values.clear()
            values.put(MediaStore.Downloads.IS_PENDING, 0)
            check(resolver.update(uri, values, null, null) == 1) { str(R.string.xa_save_err_publish_downloads) }
        } catch (e: Exception) {
            runCatching { resolver.delete(uri, null, null) }
            throw e
        }
        // MediaStore мог переименовать файл («видео (1).mp4») — в карточке показываем настоящее имя
        val name = displayName(ctx, uri) ?: src.name
        return SavedFile(uri, "Download/$folder/$name", mime)
    }

    private fun saveLegacy(
        ctx: Context, src: File, mime: String, folder: String, onProgress: ((Float) -> Unit)?,
        isCancelled: () -> Boolean, onDestination: (String) -> Unit,
    ): SavedFile {
        @Suppress("DEPRECATION")
        val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), folder)
        dir.mkdirs()
        val dst = SaverNames.reserve(dir, src.name)
        return try {
            onDestination(dst.absolutePath)
            checkCancelled(isCancelled)
            java.io.FileOutputStream(dst).channel.use { out -> fastCopy(src, out, onProgress, isCancelled) }
            // S-07: FileProvider открывает только Download/Grabbit. Своя папка вне её —
            // файл всё равно сохраняется, но «Открыть» из приложения будет недоступно.
            val uri = runCatching { FileProvider.getUriForFile(ctx, ctx.packageName + ".files", dst) }
                .getOrElse { Uri.fromFile(dst) }
            MediaScannerConnection.scanFile(ctx, arrayOf(dst.absolutePath), arrayOf(mime), null)
            SavedFile(uri, dst.absolutePath, mime)
        } catch (e: Exception) {
            dst.delete()
            throw e
        }
    }

    // Параметры копирования едины для MediaStore, SAF и старых файловых устройств.
    @Suppress("LongParameterList")
    private fun tryTree(
        ctx: Context, tree: String, src: File, mime: String, sub: String?, onProgress: ((Float) -> Unit)?,
        isCancelled: () -> Boolean, onDestination: (String) -> Unit,
    ): SavedFile {
        var destination: String? = null
        return try {
            saveToTree(ctx, Uri.parse(tree), src, mime, sub, onProgress, isCancelled) { dest ->
                destination = dest
                onDestination(dest)
            }
        } catch (e: CancellationException) {
            destination?.let { deleteDestination(ctx, it) }
            throw e
        } catch (e: Exception) {
            checkCancelled(isCancelled)
            // Сохраняем pendingDest, если очистить документ не удалось: журнал нужен для повтора.
            destination?.let { deleteDestination(ctx, it) }
            throw if (SpaceBudget.isNoSpace(e)) e else DestinationFailure(e)
        }
    }

    private fun checkCancelled(isCancelled: () -> Boolean) {
        if (isCancelled()) throw CancellationException("Копирование остановлено")
    }

    /** Удаляет как pending-запись, так и уже опубликованный результат проигравшей попытки. */
    fun deleteDestination(ctx: Context, destination: String): Boolean = try {
        if (destination.startsWith("/")) {
            val file = File(destination)
            !file.exists() || file.delete()
        } else {
            val uri = Uri.parse(destination)
            if (android.provider.DocumentsContract.isDocumentUri(ctx, uri)) {
                deleteDocument(ctx, uri)
            } else {
                ctx.contentResolver.delete(uri, null, null)
                true
            }
        }
    } catch (_: java.io.FileNotFoundException) {
        true // повторная очистка после отмены уже удалила документ
    } catch (e: Exception) {
        AppLog.e("Saver", "Не удалось удалить незавершённое назначение", e)
        false
    }

    private fun deleteDocument(ctx: Context, uri: Uri): Boolean {
        // DocumentFile.exists() скрывает SecurityException как «не существует»:
        // потеря доступа должна оставить URI в журнале, а не создать дубликат.
        val exists = ctx.contentResolver.query(uri,
            arrayOf(android.provider.DocumentsContract.Document.COLUMN_DOCUMENT_ID), null, null, null,
        )?.use { it.moveToFirst() } ?: true
        return !exists || android.provider.DocumentsContract.deleteDocument(ctx.contentResolver, uri)
    }

    // Сериализация lookup/create исключает гонку двух наших загрузок в одной папке.
    @Suppress("LongParameterList")
    private fun saveToTree(
        ctx: Context, tree: Uri, src: File, mime: String, sub: String?, onProgress: ((Float) -> Unit)?,
        isCancelled: () -> Boolean, onDestination: (String) -> Unit,
    ): SavedFile {
        val doc = synchronized(SaverSaf) {
            val dir = SaverSaf.directory(ctx, tree, SaverNames.folders(sub))
            SaverSaf.create(ctx, tree, dir, src.name, mime)
        }
        onDestination(doc.toString())
        checkCancelled(isCancelled)
        ctx.contentResolver.openFileDescriptor(doc, "w")?.use { pfd ->
            java.io.FileOutputStream(pfd.fileDescriptor).channel.use { out -> fastCopy(src, out, onProgress, isCancelled) }
        } ?: throw DestinationFailure()
        checkCancelled(isCancelled)
        val name = displayName(ctx, doc) ?: src.name
        return SavedFile(doc, listOfNotNull(treeLabel(ctx, tree.toString()), sub, name).joinToString("/"), mime)
    }

    /** Имя файла, под которым MediaStore его записал. */
    private fun displayName(ctx: Context, uri: Uri): String? = runCatching {
        ctx.contentResolver.query(uri, arrayOf(MediaStore.MediaColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        }
    }.getOrNull()?.takeIf { it.isNotBlank() }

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
    private fun fastCopy(
        src: File, out: java.nio.channels.FileChannel, onProgress: ((Float) -> Unit)?, isCancelled: () -> Boolean,
    ) {
        java.io.FileInputStream(src).channel.use { input ->
            val size = input.size()
            var pos = 0L
            // кусками по 16 МБ — чтобы показывать проценты на этапе «Сохраняю»
            val step = if (onProgress != null) 16L shl 20 else 64L shl 20
            while (pos < size) {
                checkCancelled(isCancelled)
                val n = input.transferTo(pos, minOf(step, size - pos), out)
                if (n <= 0) break
                pos += n
                onProgress?.invoke(if (size > 0) pos.toFloat() / size else 1f)
            }
            checkCancelled(isCancelled)
            if (pos < size) error(str(R.string.xa_copy_incomplete, pos, size))
        }
    }

    /** Сохраняет картинку (обложку) в «Изображения/Grabbit». */
    fun saveImage(ctx: Context, bytes: ByteArray, baseName: String): String {
        val name = SaverNames.candidate(baseName.replace(Regex("[\\\\/:*?\"<>|]"), "_") + ".jpg")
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
            val f = SaverNames.reserve(dir, name)
            try {
                f.writeBytes(bytes)
            } catch (e: Exception) {
                f.delete()
                throw e
            }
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
                val c = Http.open(
                    u,
                    Http.Request(headers = mapOf("User-Agent" to "Mozilla/5.0"), connectTimeoutMs = 8_000, readTimeoutMs = 15_000),
                )
                connection = c
                if (c.responseCode != 200 || c.contentLength > maxBytes) continue
                c.inputStream.use { input ->
                    val output = java.io.ByteArrayOutputStream()
                    val buffer = ByteArray(32 * 1024)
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
