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
import com.ytloader.app.Formats
import coil.load
import java.io.File
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Действия над загрузкой — общие для списка и экрана подробностей. */
object TaskActions {

    /** Главное действие по кнопке: пауза / продолжить / открыть / повторить. */
    fun primary(ctx: Context, t: DownloadTask) {
        if (t.isScheduled) {
            DownloadRepo.startNow(t.id)
            DownloadService.start(ctx)
            return
        }
        when (t.status) {
            Status.RUNNING, Status.QUEUED -> DownloadRepo.pause(t.id)
            Status.PAUSED, Status.ERROR, Status.CANCELED -> {
                DownloadRepo.resume(t.id)
                DownloadService.start(ctx)
            }
            Status.DONE -> open(ctx, t)
        }
    }

    /** Открыть готовый файл в приложении, которое выберет система. */
    fun open(ctx: Context, t: DownloadTask) {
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

    /**
     * «Удалить видео?» — подтверждение с названием и размером. Файл с телефона удалить
     * нельзя отменить, поэтому без вопроса не удаляем. onDone — после выбора (в т. ч. «Отмена»).
     */
    fun confirmDelete(ctx: Context, t: DownloadTask, onCancel: () -> Unit = {}) {
        val sheet = com.google.android.material.bottomsheet.BottomSheetDialog(ctx)
        val b = com.ytloader.app.databinding.SheetDeleteBinding.inflate(android.view.LayoutInflater.from(ctx))
        b.delThumb.load(com.ytloader.app.ThumbCache.model(t)) { crossfade(true) }
        b.delTitle.text = t.title
        b.delMeta.text = listOfNotNull(t.fileSize.takeIf { it > 0 }?.let { Formats.bytes(it) }, t.savedPath).joinToString(" · ")
        b.delPhone.text = t.fileSize.takeIf { it > 0 }?.let { str(R.string.del_s_telefona_razmer, Formats.bytes(it)) }
            ?: str(R.string.del_s_telefona)
        var chosen = false
        b.delPhone.setOnClickListener { chosen = true; sheet.dismiss(); deleteFile(ctx, t) }
        b.delList.setOnClickListener {
            chosen = true; sheet.dismiss()
            DownloadRepo.remove(t.id)
            toast(ctx, str(R.string.del_ubrano_fayl_ostalsya))
        }
        b.delCancel.setOnClickListener { sheet.dismiss() }
        sheet.setOnDismissListener { if (!chosen) onCancel() }
        sheet.setContentView(b.root)
        sheet.show()
    }

    /** Удалить с телефона все скачанные файлы из списка (одним подтверждением). */
    fun confirmDeleteAll(ctx: Context, list: List<DownloadTask>) {
        val done = list.filter { it.status == Status.DONE && it.resultUri != null }
        if (done.isEmpty()) return
        val size = done.sumOf { it.fileSize }
        com.google.android.material.dialog.MaterialAlertDialogBuilder(ctx)
            .setIcon(R.drawable.ic_delete)
            .setTitle(str(R.string.del_udalit_vse, done.size))
            .setMessage(str(R.string.del_udalit_vse_text, com.ytloader.app.Formats.bytes(size)))
            .setPositiveButton(str(R.string.dl_udalit)) { _, _ ->
                val app = ctx.applicationContext
                done.forEach { DownloadRepo.remove(it.id) }
                com.ytloader.app.App.scope.launch {
                    val n = done.count { deleteNow(app, it) }
                    AppLog.i("UI", "Удалено файлов: $n из ${done.size}")
                    withContext(kotlinx.coroutines.Dispatchers.Main) { toast(app, str(R.string.del_udaleno_n, n)) }
                }
            }
            .setNegativeButton(str(R.string.dl_otmena), null)
            .show()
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
