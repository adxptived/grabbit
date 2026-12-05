package com.ytloader.app

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import java.io.File
import java.util.UUID

/**
 * Файлы с телефона (5.15): присланные через «Поделиться» и выбранные в «Загрузках» —
 * их можно перевести в MP3/M4A, сжать или вырезать из них фрагмент без интернета.
 */
object LocalFiles {
    private const val TAG = "Local"
    /** Копия присланного файла без задачи (её не создали) живёт час, с задачей-ошибкой — 3 дня */
    private const val ORPHAN_AGE = 60 * 60 * 1000L
    private const val MAX_AGE = 3 * 24 * 60 * 60 * 1000L

    data class Item(val uri: Uri, val name: String, val audio: Boolean, val size: Long)

    fun incomingDir(ctx: Context) = File(ctx.cacheDir, "incoming")

    fun isIncoming(ctx: Context, f: File): Boolean =
        runCatching { f.parentFile?.canonicalPath == incomingDir(ctx).canonicalPath }.getOrDefault(false)

    /** Имя файла из медиатеки или файлового менеджера, иначе из пути. */
    fun displayName(ctx: Context, uri: Uri): String? =
        if (uri.scheme == "content") runCatching {
            ctx.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0) else null
            }
        }.getOrNull()?.takeIf { it.isNotBlank() }
        else uri.lastPathSegment

    private fun size(ctx: Context, uri: Uri): Long =
        if (uri.scheme == "file") File(uri.path.orEmpty()).length()
        else runCatching {
            ctx.contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { c ->
                if (c.moveToFirst() && !c.isNull(0)) c.getLong(0) else -1L
            }
        }.getOrNull() ?: -1L

    fun describe(ctx: Context, uri: Uri, name: String? = null): Item {
        val n = name ?: displayName(ctx, uri) ?: "file"
        val type = runCatching { ctx.contentResolver.getType(uri) }.getOrNull().orEmpty()
        val ext = n.substringAfterLast('.', "").lowercase()
        val audio = type.startsWith("audio/") || ext in AUDIO_EXT
        return Item(uri, n, audio, size(ctx, uri))
    }

    /** Some document providers return a generic MIME type even for media. */
    internal fun isMedia(name: String, mime: String?): Boolean =
        mime?.startsWith("audio/") == true || mime?.startsWith("video/") == true ||
            name.substringAfterLast('.', "").lowercase() in MEDIA_EXT

    internal fun prepareDocument(ctx: Context, uri: Uri): Item {
        require(uri.scheme == "content")
        val item = describe(ctx, uri)
        require(isMedia(item.name, ctx.contentResolver.getType(uri)))
        ctx.contentResolver.openInputStream(uri)?.use { check(it.read() != -1) }
            ?: error(str(R.string.xb_no_file_access))
        return try {
            ctx.contentResolver.takePersistableUriPermission(uri, android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
            item
        } catch (_: SecurityException) {
            copyIncoming(ctx, uri)
        }
    }

    private val AUDIO_EXT = setOf("mp3", "m4a", "aac", "ogg", "oga", "opus", "flac", "wav", "wma", "amr", "3ga")

    private val MEDIA_EXT = AUDIO_EXT + setOf("mp4", "m4v", "mkv", "webm", "mov", "avi", "3gp", "mpeg", "mpg", "ts", "flv", "wmv")

    /**
     * Копия присланного файла у себя: доступ к чужому файлу из «Поделиться» действует, пока
     * открыт экран, а обработка идёт в фоне. Имя — для названия задачи.
     */
    fun copyIncoming(ctx: Context, uri: Uri): Item {
        val name = displayName(ctx, uri) ?: "file"
        val type = runCatching { ctx.contentResolver.getType(uri) }.getOrNull()
        val ext = name.substringAfterLast('.', "").lowercase().takeIf { it.length in 2..5 }
            ?: FileProbe.extForMime(type) ?: if (type?.startsWith("audio/") == true) "m4a" else "mp4"
        val dir = incomingDir(ctx).apply { mkdirs() }
        val out = File(dir, UUID.randomUUID().toString() + "." + ext)
        val input = ctx.contentResolver.openInputStream(uri) ?: error(str(R.string.xb_no_file_access))
        try {
            input.use { i -> out.outputStream().use { i.copyTo(it, 1 shl 20) } }
        } catch (e: Exception) {
            out.delete()
            throw e
        }
        AppLog.i(TAG, "Получен файл: $name (${Formats.sizeText(out.length())})")
        val audio = type?.startsWith("audio/") == true || ext in AUDIO_EXT
        return Item(Uri.fromFile(out), name, audio, out.length())
    }

    /** Название задачи: имя файла без расширения. */
    fun title(name: String): String = name.substringBeforeLast('.').ifBlank { name }

    /** Удаляет копии, которые уже не понадобятся: задачу убрали из списка, она готова или давно с ошибкой. */
    fun cleanup(ctx: Context, tasks: List<DownloadTask>) {
        val files = incomingDir(ctx).listFiles() ?: return
        val now = System.currentTimeMillis()
        val byPath = tasks.filter { it.url.startsWith("file:") }.groupBy { Uri.parse(it.url).path.orEmpty() }
        var n = 0
        for (f in files) {
            val users = byPath[f.path].orEmpty()
            val age = now - f.lastModified()
            val keep = when {
                users.any { it.isActive || it.status == Status.PAUSED } -> true
                users.any { it.status == Status.ERROR } -> age < MAX_AGE
                else -> age < ORPHAN_AGE
            }
            if (!keep && f.delete()) n++
        }
        if (n > 0) AppLog.i(TAG, "Удалены старые копии присланных файлов: $n")
    }
}
