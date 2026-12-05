package com.ytloader.app

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import java.io.File

/** Проверка существования сохранённых файлов и перепривязка перемещённых (Фаза 6 P3). */
internal object FileIntegrity {

    data class RelinkInfo(val uriString: String, val displayPath: String?, val fileSize: Long)

    fun isTaskFilePresent(ctx: Context, task: DownloadTask): Boolean {
        if (task.status != Status.DONE) return true
        val uriStr = task.resultUri?.takeIf { it.isNotBlank() } ?: return true
        return isUriPresent(ctx, uriStr, task.savedPath)
    }

    fun isUriPresent(ctx: Context, uriStr: String, savedPath: String?): Boolean {
        val uri = Uri.parse(uriStr)
        val byUri = when (uri.scheme) {
            "file" -> File(uri.path ?: return false).let { it.isFile && it.length() > 0L }
            "content" -> runCatching {
                ctx.contentResolver.openAssetFileDescriptor(uri, "r")?.use { true } ?: false
            }.getOrDefault(false)
            else -> false
        }
        return byUri || (!savedPath.isNullOrBlank() && File(savedPath).isFile)
    }

    fun findMissingTaskIds(
        tasks: List<DownloadTask>,
        checker: (DownloadTask) -> Boolean,
    ): Pair<List<String>, List<String>> {
        val missing = ArrayList<String>()
        val present = ArrayList<String>()
        tasks.asSequence()
            .filter { it.status == Status.DONE && !it.resultUri.isNullOrBlank() }
            .forEach { t ->
                if (!checker(t)) missing += t.id else if (t.fileMissing) present += t.id
            }
        return missing to present
    }

    fun scanAndMark(ctx: Context, tasks: List<DownloadTask> = DownloadRepo.tasks.value): List<String> {
        val (missing, present) = findMissingTaskIds(tasks) { isTaskFilePresent(ctx, it) }
        if (missing.isNotEmpty()) DownloadRepo.markFileMissing(missing, missing = true)
        if (present.isNotEmpty()) DownloadRepo.markFileMissing(present, missing = false)
        return missing
    }

    fun queryRelinkInfo(ctx: Context, uri: Uri): RelinkInfo {
        var name: String? = null
        var size = 0L
        runCatching {
            ctx.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)
                ?.use { c ->
                    if (c.moveToFirst()) {
                        val nameIdx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                        val sizeIdx = c.getColumnIndex(OpenableColumns.SIZE)
                        if (nameIdx >= 0) name = c.getString(nameIdx)
                        if (sizeIdx >= 0) size = c.getLong(sizeIdx)
                    }
                }
        }
        return RelinkInfo(uri.toString(), name ?: uri.lastPathSegment, size)
    }
}
