package com.ytloader.app.ui

import com.ytloader.app.R

import com.ytloader.app.str

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.widget.Toast
import com.ytloader.app.AppLog
import com.ytloader.app.DownloadRepo
import com.ytloader.app.DownloadService
import com.ytloader.app.DownloadTask
import com.ytloader.app.Status
import java.io.File
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Действия над загрузкой — общие для списка и экрана подробностей. */
object TaskActions {

    /** Главное действие по кнопке: пауза / продолжить / открыть / повторить. */
    fun primary(ctx: Context, t: DownloadTask) {
        when (t.status) {
            Status.RUNNING, Status.QUEUED -> DownloadRepo.pause(t.id)
            Status.PAUSED, Status.ERROR, Status.CANCELED -> {
                DownloadRepo.resume(t.id)
                DownloadService.start(ctx)
            }
            Status.DONE -> open(ctx, t)
        }
    }

    /** Видео и музыка — во встроенном плеере, остальное — в другом приложении. */
    fun open(ctx: Context, t: DownloadTask) {
        val uri = t.resultUri ?: return
        val mime = t.mime ?: "video/*"
        if (mime.startsWith("video") || mime.startsWith("audio")) {
            val art = com.ytloader.app.ThumbCache.file(t.id)?.takeIf { it.exists() }?.let { Uri.fromFile(it).toString() } ?: t.thumbnail
            runCatching {
                ctx.startActivity(com.ytloader.app.player.PlayerActivity.intent(ctx, Uri.parse(uri), mime, t.title, t.platform, art))
            }.onSuccess { return }.onFailure { AppLog.e("UI", "Встроенный плеер не открылся", it) }
        }
        openExternal(ctx, t)
    }

    fun openExternal(ctx: Context, t: DownloadTask) {
        val uri = t.resultUri ?: return
        try {
            ctx.startActivity(
                Intent(Intent.ACTION_VIEW).setDataAndType(Uri.parse(uri), t.mime ?: "video/*")
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            )
        } catch (e: ActivityNotFoundException) {
            toast(ctx, str(R.string.task_net_prilozheniya_dlya_otkrytiya, t.savedPath))
        } catch (e: Exception) {
            AppLog.e("UI", "Не удалось открыть файл", e)
            toast(ctx, str(R.string.task_fayl_ne_nayden_vozmozhno))
        }
    }

    fun share(ctx: Context, t: DownloadTask) {
        val uri = t.resultUri ?: return
        val send = Intent(Intent.ACTION_SEND).setType(t.mime ?: "video/*")
            .putExtra(Intent.EXTRA_STREAM, Uri.parse(uri))
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        ctx.startActivity(Intent.createChooser(send, str(R.string.dl_podelitsya)))
    }

    fun copyLink(ctx: Context, t: DownloadTask) {
        (ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager)
            .setPrimaryClip(ClipData.newPlainText("url", t.url))
        toast(ctx, str(R.string.task_ssylka_skopirovana))
    }

    /** Удаляет файл с телефона и запись из списка. */
    fun deleteFile(ctx: Context, t: DownloadTask) {
        val app = ctx.applicationContext
        DownloadRepo.remove(t.id)
        // удаление файла (обращение к медиатеке) — в фоне, интерфейс не ждёт
        com.ytloader.app.App.scope.launch {
            val ok = deleteNow(app, t)
            AppLog.i("UI", "Удалён файл «${t.title}»: ${if (ok) "да" else "не найден"}")
            withContext(kotlinx.coroutines.Dispatchers.Main) {
                toast(app, if (ok) str(R.string.task_fayl_udalen) else str(R.string.task_zapis_ubrana_fayl_ne))
            }
        }
    }

    private fun deleteNow(ctx: Context, t: DownloadTask): Boolean {
        var ok = false
        try {
            val uri = t.resultUri?.let(Uri::parse)
            if (uri != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && uri.authority == "media") {
                ok = ctx.contentResolver.delete(uri, null, null) > 0
            }
            // файл в папке, выбранной через системный диалог
            if (!ok && uri != null && android.provider.DocumentsContract.isDocumentUri(ctx, uri)) {
                ok = android.provider.DocumentsContract.deleteDocument(ctx.contentResolver, uri)
            }
            if (!ok) t.savedPath?.let { p -> File(p).takeIf { it.isAbsolute }?.let { ok = it.delete() } }
        } catch (e: Exception) {
            AppLog.e("UI", "Не удалось удалить файл", e)
        }
        return ok
    }

    private fun toast(ctx: Context, s: String) = Toast.makeText(ctx, s, Toast.LENGTH_SHORT).show()
}
