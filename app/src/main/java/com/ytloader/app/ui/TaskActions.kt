package com.ytloader.app.ui

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentSender
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import android.view.View
import android.widget.Toast
import androidx.activity.result.IntentSenderRequest
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.lifecycleScope
import com.google.android.material.snackbar.Snackbar
import com.ytloader.app.AppLog
import com.ytloader.app.DownloadRepo
import com.ytloader.app.DownloadService
import com.ytloader.app.DownloadTask
import com.ytloader.app.Formats
import com.ytloader.app.R
import com.ytloader.app.Scheduler
import com.ytloader.app.Stage
import com.ytloader.app.Status
import com.ytloader.app.TaskOps
import com.ytloader.app.Wait
import com.ytloader.app.str
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/** Действия над загрузкой — общие для списка и экрана подробностей (U-10, U-11, U-25). */
object TaskActions {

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
                            it.copy(
                                preferredHeight = height,
                                quality = "${height}p",
                                selector = Formats.videoSelector(height, exact = true),
                                allowBestFallback = false,
                                availableHeights = emptyList(),
                            )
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

    /** Единая отмена с Undo как для шторки подробностей, так и для кнопки в строке (U-25). */
    fun cancelWithUndo(
        ctx: Context,
        anchorContainer: View?,
        task: DownloadTask,
        anchorView: View? = null,
        bottomInsetPx: Int = 0,
    ) {
        val app = ctx.applicationContext
        DownloadRepo.cancel(task.id)
        if (anchorContainer == null) return
        SnackbarHost.make(
            ctx,
            anchorContainer,
            str(R.string.sheet_otmeneno),
            Snackbar.LENGTH_LONG,
            anchor = anchorView,
            bottomInsetPx = bottomInsetPx,
        )
            .setAction(str(R.string.sheet_vernut)) {
                if (task.isScheduled) {
                    DownloadRepo.update(task.id) {
                        if (it.status != Status.CANCELED) it
                        else it.copy(status = Status.QUEUED, stage = Stage.WAITING, message = str(R.string.dl_v_ocheredi), wait = Wait.QUEUE)
                    }
                    Scheduler.arm(app)
                    if (task.startAt <= System.currentTimeMillis()) DownloadService.start(app)
                } else {
                    DownloadRepo.resume(task.id)
                    DownloadService.start(app)
                }
            }
            .show()
    }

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

    fun shareMultiple(ctx: Context, tasks: List<DownloadTask>) {
        val withUri = tasks.mapNotNull { t -> t.savedContentUri?.let { t to it } }
        if (withUri.isEmpty()) {
            toast(ctx, str(R.string.task_fayl_ne_nayden_vozmozhno))
            return
        }
        if (withUri.size == 1) {
            share(ctx, withUri[0].first)
            return
        }
        val uris = ArrayList(withUri.map { it.second })
        val mimes = withUri.map { resultMime(it.first) }.distinct()
        val commonMime = mimes.singleOrNull() ?: when {
            mimes.all { it.startsWith("video/") } -> "video/*"
            mimes.all { it.startsWith("audio/") } -> "audio/*"
            else -> "*/*"
        }
        val send = Intent(Intent.ACTION_SEND_MULTIPLE)
            .setType(commonMime)
            .putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        runCatching { ctx.startActivity(Intent.createChooser(send, str(R.string.dl_podelitsya))) }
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
            } catch (_: ActivityNotFoundException) {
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

    fun confirmDelete(ctx: Context, t: DownloadTask) {
        val fa = ctx.findActivity() as? FragmentActivity
        if (fa != null && !fa.supportFragmentManager.isStateSaved) {
            DeleteConfirmSheet.newInstance(t.id).show(fa.supportFragmentManager, "delete_confirm")
            return
        }
        TaskOps.deleteTasks(ctx.applicationContext, listOf(t))
    }

    /**
     * Подтверждение после свайпа: строку временно прячут из списка, чтобы ItemTouchHelper
     * не оставил её сдвинутой. Если шторку закрыть, задача вернётся в список.
     */
    fun confirmDeleteSwiped(ctx: Context, t: DownloadTask) {
        val fa = ctx.findActivity() as? FragmentActivity
        if (fa != null && !fa.supportFragmentManager.isStateSaved) {
            DeleteConfirmSheet.newInstanceSwiped(t).show(fa.supportFragmentManager, "delete_confirm")
            return
        }
        // Без шторки удалять файл молча нельзя — возвращаем строку на место.
        (ctx as? MainActivity)?.finishSwipeDelete()
        toast(ctx, str(R.string.del_nuzhno_podtverzhdenie))
    }

    fun confirmDeleteAll(ctx: Context, list: List<DownloadTask>) {
        val done = list.filter { it.hasSavedFile }
        if (done.isEmpty()) return
        val size = done.sumOf { it.fileSize }
        com.google.android.material.dialog.MaterialAlertDialogBuilder(ctx)
            .setIcon(R.drawable.ic_delete)
            .setTitle(str(R.string.del_udalit_vse, done.size))
            .setMessage(str(R.string.del_udalit_vse_text, Formats.bytes(size)))
            .setPositiveButton(str(R.string.dl_udalit)) { _, _ ->
                TaskOps.deleteTasks(ctx.applicationContext, done)
            }
            .setNegativeButton(str(R.string.dl_otmena), null)
            .show()
    }

    fun deleteFile(ctx: Context, t: DownloadTask) {
        TaskOps.deleteTasks(ctx.applicationContext, listOf(t))
    }

    internal fun handleConsentEvent(activity: MainActivity, event: TaskOps.Event.NeedDeleteConsent) {
        if (activity.isFinishing || activity.isDestroyed) {
            toast(activity.applicationContext, str(R.string.del_nuzhno_podtverzhdenie))
            return
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val sender = runCatching {
                MediaStore.createDeleteRequest(activity.contentResolver, event.uris).intentSender
            }.onFailure { AppLog.e("UI", "Запрос на удаление не создан", it) }.getOrNull()
            if (sender == null) toast(activity.applicationContext, str(R.string.del_failed))
            else launchDeleteConsent(activity, sender, event.ids)
        } else {
            val senders = event.senders
            if (senders.isEmpty()) toast(activity.applicationContext, str(R.string.del_failed))
            else launchDeleteConsent(activity, senders.first(), event.ids, senders.drop(1))
        }
    }

    private fun launchDeleteConsent(
        activity: MainActivity,
        sender: IntentSender,
        ids: List<String>,
        remaining: List<IntentSender> = emptyList(),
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
        else TaskOps.finishConsentDeletion(app, ids)
        @Suppress("DEPRECATION")
        val remaining = request.getParcelableArrayList<IntentSender>("remaining").orEmpty()
        if (remaining.isNotEmpty()) launchDeleteConsent(activity, remaining.first(), ids.drop(1), remaining.drop(1))
    }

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
