package com.ytloader.app.ui

import com.ytloader.app.R

import com.ytloader.app.str

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentSender
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.result.IntentSenderRequest
import androidx.lifecycle.lifecycleScope
import com.ytloader.app.AppLog
import com.ytloader.app.DownloadRepo
import com.ytloader.app.DownloadService
import com.ytloader.app.DownloadTask
import com.ytloader.app.Status
import com.ytloader.app.Formats
import coil.load
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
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
    fun open(ctx: Context, t: DownloadTask) = withReadableFile(ctx, t) { uri ->
        Intent(Intent.ACTION_VIEW).setDataAndType(uri, resultMime(t))
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }

    fun share(ctx: Context, t: DownloadTask) = withReadableFile(ctx, t) { uri ->
        val send = Intent(Intent.ACTION_SEND).setType(resultMime(t))
            .putExtra(Intent.EXTRA_STREAM, uri)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        send.clipData = ClipData.newRawUri(t.title, uri)
        Intent.createChooser(send, str(R.string.dl_podelitsya))
    }

    internal fun resultMime(t: DownloadTask): String =
        downloadMime(t) ?: com.ytloader.app.Saver.mimeOf(File(t.savedPath.orEmpty()))
            .takeUnless { it == "application/octet-stream" } ?: when (downloadKind(t)) {
                1 -> "video/*"
                2 -> "audio/*"
                else -> "application/octet-stream"
            }

    private fun withReadableFile(ctx: Context, task: DownloadTask, intent: (Uri) -> Intent) {
        val uri = task.savedContentUri
        if (uri == null) {
            toast(ctx, str(R.string.task_fayl_ne_nayden_vozmozhno))
            return
        }
        val activity = ctx.findActivity()
        val scope = activity?.lifecycleScope ?: com.ytloader.app.App.scope
        scope.launch(Dispatchers.Main) {
            val readable = withContext(Dispatchers.IO) {
                runCatching { ctx.contentResolver.openAssetFileDescriptor(uri, "r")?.use { true } == true }
                    .getOrDefault(false)
            }
            if (activity?.isFinishing == true) return@launch
            if (!readable) {
                toast(ctx, str(R.string.task_fayl_ne_nayden_vozmozhno))
                return@launch
            }
            try {
                ctx.startActivity(intent(uri).apply { if (activity == null) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) })
            } catch (e: ActivityNotFoundException) {
                toast(ctx, str(R.string.task_net_prilozheniya_dlya_otkrytiya, task.savedPath ?: task.title))
            } catch (e: Exception) {
                AppLog.e("UI", "Не удалось открыть файл", e)
                toast(ctx, str(R.string.task_fayl_ne_nayden_vozmozhno))
            }
        }
    }

    fun copyLink(ctx: Context, t: DownloadTask) {
        (ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager)
            .setPrimaryClip(ClipData.newPlainText("url", t.url))
        toast(ctx, str(R.string.task_ssylka_skopirovana))
    }

    /**
     * «Удалить видео?» — подтверждение с названием и размером. Файл с телефона удалить
     * нельзя отменить, поэтому без вопроса не удаляем.
     */
    fun confirmDelete(ctx: Context, t: DownloadTask) {
        val sheet = com.google.android.material.bottomsheet.BottomSheetDialog(ctx)
        val b = com.ytloader.app.databinding.SheetDeleteBinding.inflate(android.view.LayoutInflater.from(ctx))
        b.delThumb.load(com.ytloader.app.ThumbCache.model(t)) { crossfade(true) }
        b.delTitle.text = t.title
        b.delMeta.text = listOfNotNull(t.fileSize.takeIf { it > 0 }?.let { Formats.bytes(it) }, t.savedPath).joinToString(" · ")
        b.delPhone.text = t.fileSize.takeIf { it > 0 }?.let { str(R.string.del_s_telefona_razmer, Formats.bytes(it)) }
            ?: str(R.string.del_s_telefona)
        b.delPhone.setOnClickListener { sheet.dismiss(); deleteFile(ctx, t) }
        b.delList.setOnClickListener {
            sheet.dismiss()
            DownloadRepo.remove(t.id)
            toast(ctx, str(R.string.del_ubrano_fayl_ostalsya))
        }
        b.delCancel.setOnClickListener { sheet.dismiss() }
        sheet.setContentView(b.root)
        sheet.show()
    }

    /** Удалить с телефона все скачанные файлы из списка (одним подтверждением). */
    fun confirmDeleteAll(ctx: Context, list: List<DownloadTask>) {
        val done = list.filter { it.hasSavedFile }
        if (done.isEmpty()) return
        val size = done.sumOf { it.fileSize }
        com.google.android.material.dialog.MaterialAlertDialogBuilder(ctx)
            .setIcon(R.drawable.ic_delete)
            .setTitle(str(R.string.del_udalit_vse, done.size))
            .setMessage(str(R.string.del_udalit_vse_text, com.ytloader.app.Formats.bytes(size)))
            .setPositiveButton(str(R.string.dl_udalit)) { _, _ ->
                val app = ctx.applicationContext
                val activity = ctx.findActivity() as? MainActivity
                com.ytloader.app.App.scope.launch {
                    val results = done.map { it to deleteNow(app, it) }
                    results.filter { it.second.ok }.forEach { DownloadRepo.remove(it.first.id) }
                    val n = results.count { it.second.ok }
                    val needConsent = results.filter { it.second.consentUri != null }
                    val failed = done.size - n - needConsent.size
                    AppLog.i("UI", "Удалено файлов: $n из ${done.size}" +
                        if (needConsent.isNotEmpty()) ", ждут подтверждения: ${needConsent.size}" else "")
                    withContext(kotlinx.coroutines.Dispatchers.Main) {
                        if (failed > 0) toast(app, str(R.string.del_partial, n, failed))
                        else if (n > 0) toast(app, str(R.string.del_udaleno_n, n))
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
        val activity = ctx.findActivity() as? MainActivity
        // удаление файла (обращение к медиатеке) — в фоне, интерфейс не ждёт
        com.ytloader.app.App.scope.launch {
            val r = deleteNow(app, t)
            if (r.ok) DownloadRepo.remove(t.id)
            AppLog.i("UI", "Удалён файл «${t.title}»: " + when {
                r.ok -> "да"
                r.consentUri != null -> "нужно подтверждение"
                else -> "не найден"
            })
            withContext(kotlinx.coroutines.Dispatchers.Main) {
                when {
                    r.ok -> toast(app, str(R.string.task_fayl_udalen))
                    r.consentUri != null -> askConsent(activity, app, listOf(t to r))
                    else -> toast(app, str(R.string.del_failed))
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
        val sender: IntentSender? = null,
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
                    if (ok && Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) forgetMediaRow(ctx, f)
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
     * файлы (MediaStore.createDeleteRequest), Android 10 — по одному. Записи убираются после удаления.
     */
    private fun askConsent(activity: MainActivity?, app: Context, items: List<Pair<DownloadTask, Deletion>>) {
        if (items.isEmpty()) return
        if (activity == null || activity.isFinishing || activity.isDestroyed) {
            toast(app, str(R.string.del_nuzhno_podtverzhdenie))
            return
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val sender = runCatching {
                android.provider.MediaStore.createDeleteRequest(
                    app.contentResolver, items.mapNotNull { it.second.consentUri }.distinct(),
                ).intentSender
            }.onFailure { AppLog.e("UI", "Запрос на удаление не создан", it) }.getOrNull()
            if (sender == null) toast(app, str(R.string.del_failed))
            else launchDeleteConsent(activity, sender, items.map { it.first.id })
        } else {
            val requests = items.mapNotNull { (task, deletion) -> deletion.sender?.let { task.id to it } }
            if (requests.isEmpty()) toast(app, str(R.string.del_failed))
            else launchDeleteConsent(activity, requests.first().second, requests.map { it.first }, requests.drop(1).map { it.second })
        }
    }

    private fun launchDeleteConsent(
        activity: MainActivity, sender: IntentSender, ids: List<String>, remaining: List<IntentSender> = emptyList(),
    ) {
        if (activity.vm.pendingDeleteConsent != null) {
            toast(activity, str(R.string.del_nuzhno_podtverzhdenie))
            return
        }
        activity.vm.pendingDeleteConsent = Bundle().apply {
            putStringArrayList("ids", ArrayList(ids))
            putParcelableArrayList("remaining", ArrayList(remaining))
        }
        runCatching { activity.deleteConsentLauncher.launch(IntentSenderRequest.Builder(sender).build()) }
            .onFailure {
                activity.vm.pendingDeleteConsent = null
                AppLog.e("UI", "Не удалось запросить подтверждение удаления", it)
                toast(activity, str(R.string.del_nuzhno_podtverzhdenie))
            }
    }

    internal fun finishDeleteConsent(activity: MainActivity, approved: Boolean) {
        val request = activity.vm.pendingDeleteConsent ?: return
        activity.vm.pendingDeleteConsent = null
        val ids = request.getStringArrayList("ids").orEmpty()
        if (ids.isEmpty()) return
        val app = activity.applicationContext
        if (!approved) toast(app, str(R.string.del_ne_podtverzhdeno))
        else com.ytloader.app.App.scope.launch {
            DownloadRepo.loaded.first { it }
            val deleted = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) ids else {
                val task = DownloadRepo.get(ids.first())
                if (task != null && deleteNow(app, task).ok) ids.take(1) else emptyList()
            }
            deleted.forEach(DownloadRepo::remove)
            withContext(Dispatchers.Main) {
                toast(app, when (deleted.size) {
                    0 -> str(R.string.del_failed)
                    1 -> str(R.string.task_fayl_udalen)
                    else -> str(R.string.del_udaleno_n, deleted.size)
                })
            }
        }
        @Suppress("DEPRECATION")
        val remaining = request.getParcelableArrayList<IntentSender>("remaining").orEmpty()
        if (remaining.isNotEmpty()) launchDeleteConsent(activity, remaining.first(), ids.drop(1), remaining.drop(1))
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
