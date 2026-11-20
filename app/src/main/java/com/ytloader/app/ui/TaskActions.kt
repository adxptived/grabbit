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
        if (t.status == Status.PAUSED && t.availableHeights.isNotEmpty()) {
            val heights = t.availableHeights
            com.google.android.material.dialog.MaterialAlertDialogBuilder(ctx)
                .setTitle(R.string.home_vyberite_kachestvo)
                .setItems(heights.map { "${it}p" }.toTypedArray()) { _, index ->
                    val height = heights[index]
                    val current = DownloadRepo.get(t.id)
                    if (current?.status == Status.PAUSED && height in current.availableHeights) {
                        DownloadRepo.update(t.id) {
                            it.copy(preferredHeight = height, quality = "${height}p", selector = Formats.videoSelector(height, exact = true),
                                allowBestFallback = false, availableHeights = emptyList())
                        }
                        DownloadRepo.resume(t.id)
                        DownloadService.start(ctx)
                    }
                }
                .setNegativeButton(R.string.dl_otmena, null)
                .show()
            return
        }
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
                val activity = ctx.findActivity()
                done.forEach { DownloadRepo.remove(it.id) }
                com.ytloader.app.App.scope.launch {
                    val results = done.map { it to deleteNow(app, it) }
                    val n = results.count { it.second.ok }
                    val needConsent = results.filter { it.second.consentUri != null }
                    AppLog.i("UI", "Удалено файлов: $n из ${done.size}" +
                        if (needConsent.isNotEmpty()) ", ждут подтверждения: ${needConsent.size}" else "")
                    withContext(kotlinx.coroutines.Dispatchers.Main) {
                        if (n > 0 || needConsent.isEmpty()) toast(app, str(R.string.del_udaleno_n, n))
                        if (needConsent.isNotEmpty()) askConsent(activity, app, needConsent)
                    }
                }
            }
            .setNegativeButton(str(R.string.dl_otmena), null)
            .show()
    }

    /** Удаляет файл с телефона и запись из списка. */
    fun deleteFile(ctx: Context, t: DownloadTask) {
        val app = ctx.applicationContext
        val activity = ctx.findActivity()
        DownloadRepo.remove(t.id)
        // удаление файла (обращение к медиатеке) — в фоне, интерфейс не ждёт
        com.ytloader.app.App.scope.launch {
            val r = deleteNow(app, t)
            AppLog.i("UI", "Удалён файл «${t.title}»: " + when {
                r.ok -> "да"
                r.consentUri != null -> "нужно подтверждение"
                else -> "не найден"
            })
            withContext(kotlinx.coroutines.Dispatchers.Main) {
                when {
                    r.ok -> toast(app, str(R.string.task_fayl_udalen))
                    r.consentUri != null -> askConsent(activity, app, listOf(t to r))
                    else -> toast(app, str(R.string.task_zapis_ubrana_fayl_ne))
                }
            }
        }
    }

    /**
     * Итог попытки удаления. [consentUri] — файл «чужой» для Android (создан до переустановки
     * приложения), удалить его можно только с подтверждением пользователя (B1).
     * [sender] — готовый запрос подтверждения от Android 10 (RecoverableSecurityException).
     */
    private class Deletion(
        val ok: Boolean,
        val consentUri: Uri? = null,
        val sender: android.content.IntentSender? = null,
    )

    private fun deleteNow(ctx: Context, t: DownloadTask): Deletion {
        var ok = false
        try {
            val uri = t.resultUri?.let(Uri::parse)
            if (uri != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && uri.authority == "media") {
                try {
                    ok = ctx.contentResolver.delete(uri, null, null) > 0
                } catch (e: SecurityException) {
                    // B1: на Android 10+ файл, созданный до переустановки, принадлежит «другому» приложению
                    val sender = if (Build.VERSION.SDK_INT == Build.VERSION_CODES.Q)
                        (e as? android.app.RecoverableSecurityException)?.userAction?.actionIntent?.intentSender
                    else null
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R || sender != null) return Deletion(false, uri, sender)
                    throw e
                }
            }
            // файл в папке, выбранной через системный диалог
            if (!ok && uri != null && android.provider.DocumentsContract.isDocumentUri(ctx, uri)) {
                ok = android.provider.DocumentsContract.deleteDocument(ctx.contentResolver, uri)
            }
            if (!ok) t.savedPath?.let { p ->
                File(p).takeIf { it.isAbsolute }?.let { f ->
                    ok = f.delete()
                    // Android 9 и ниже: после File.delete() запись медиатеки остаётся «призраком» в галерее
                    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) forgetMediaRow(ctx, f)
                }
            }
        } catch (e: Exception) {
            AppLog.e("UI", "Не удалось удалить файл", e)
        }
        return Deletion(ok)
    }

    /** Убирает запись удалённого файла из медиатеки (Android 9 и ниже). */
    private fun forgetMediaRow(ctx: Context, f: File) {
        runCatching {
            @Suppress("DEPRECATION")
            ctx.contentResolver.delete(
                android.provider.MediaStore.Files.getContentUri("external"),
                android.provider.MediaStore.MediaColumns.DATA + "=?", arrayOf(f.absolutePath),
            )
        }.onFailure { AppLog.w("UI", "Запись медиатеки не удалена: ${it.message}") }
        // на случай, если запись не удалилась: сканер увидит, что файла нет, и уберёт её сам
        runCatching { android.media.MediaScannerConnection.scanFile(ctx, arrayOf(f.absolutePath), null, null) }
    }

    /**
     * B1: системное подтверждение удаления «чужих» файлов. Android 11+ — один запрос на все
     * файлы (MediaStore.createDeleteRequest), Android 10 — по одному. Отказ — записи возвращаются.
     */
    private fun askConsent(activity: androidx.activity.ComponentActivity?, app: Context, items: List<Pair<DownloadTask, Deletion>>) {
        if (items.isEmpty()) return
        fun giveUp(list: List<Pair<DownloadTask, Deletion>>, msg: String) {
            list.forEach { DownloadRepo.restore(it.first) }
            toast(app, msg)
        }
        if (activity == null || activity.isFinishing || activity.isDestroyed) {
            giveUp(items, str(R.string.del_nuzhno_podtverzhdenie)); return
        }
        val batch = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R
        val now = if (batch) items else items.take(1)
        val rest = if (batch) emptyList() else items.drop(1)
        val sender = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) runCatching {
            android.provider.MediaStore.createDeleteRequest(app.contentResolver, now.mapNotNull { it.second.consentUri }).intentSender
        }.onFailure { AppLog.e("UI", "Запрос на удаление не создан", it) }.getOrNull()
        else now.first().second.sender
        if (sender == null) { giveUp(items, str(R.string.task_zapis_ubrana_fayl_ne)); return }

        val key = "grabbit-delete-" + System.nanoTime()
        var launcher: androidx.activity.result.ActivityResultLauncher<androidx.activity.result.IntentSenderRequest>? = null
        launcher = activity.activityResultRegistry.register(
            key, androidx.activity.result.contract.ActivityResultContracts.StartIntentSenderForResult(),
        ) { res ->
            launcher?.unregister()
            if (res.resultCode == android.app.Activity.RESULT_OK) {
                if (batch) {
                    AppLog.i("UI", "Удалено с подтверждением: ${now.size}")
                    toast(app, if (now.size == 1) str(R.string.task_fayl_udalen) else str(R.string.del_udaleno_n, now.size))
                } else {
                    // Android 10: разрешение выдано — удаляем ещё раз сами
                    com.ytloader.app.App.scope.launch {
                        val ok = deleteNow(app, now.first().first).ok
                        withContext(kotlinx.coroutines.Dispatchers.Main) {
                            if (ok) toast(app, str(R.string.task_fayl_udalen)) else giveUp(now, str(R.string.task_zapis_ubrana_fayl_ne))
                            askConsent(activity, app, rest)
                        }
                    }
                    return@register
                }
            } else giveUp(now, str(R.string.del_ne_podtverzhdeno))
            askConsent(activity, app, rest)
        }
        runCatching { launcher.launch(androidx.activity.result.IntentSenderRequest.Builder(sender).build()) }
            .onFailure {
                launcher.unregister()
                AppLog.e("UI", "Не удалось запросить подтверждение удаления", it)
                giveUp(items, str(R.string.del_nuzhno_podtverzhdenie))
            }
    }

    /** Activity под контекстом (контекст диалога — обёртка над ней). */
    private fun Context.findActivity(): androidx.activity.ComponentActivity? {
        var c: Context? = this
        while (c is android.content.ContextWrapper) {
            if (c is androidx.activity.ComponentActivity) return c
            c = c.baseContext
        }
        return null
    }

    private fun toast(ctx: Context, s: String) = Toast.makeText(ctx, s, Toast.LENGTH_SHORT).show()
}
