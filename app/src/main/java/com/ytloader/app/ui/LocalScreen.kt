package com.ytloader.app.ui

import android.app.Dialog
import android.content.DialogInterface
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import androidx.fragment.app.DialogFragment
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.snackbar.Snackbar
import com.ytloader.app.AppLog
import com.ytloader.app.DownloadRepo
import com.ytloader.app.DownloadService
import com.ytloader.app.DownloadTask
import com.ytloader.app.LocalFiles
import com.ytloader.app.R
import com.ytloader.app.ThumbCache
import com.ytloader.app.str
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * «Файл с телефона»: видео и звук из галереи, файлов или «Поделиться» (P-18, U-10):
 * разбор выбранных URI перенесён в Dispatchers.IO, выбор действия — в DialogFragment.
 */
internal fun MainActivity.onLocalPicked(uris: List<Uri>) {
    if (uris.isEmpty()) return
    snack(str(R.string.local_receiving))
    lifecycleScope.launch {
        val items = withContext(Dispatchers.IO) {
            uris.distinct().mapNotNull { uri ->
                runCatching { LocalFiles.prepareDocument(applicationContext, uri) }
                    .onFailure { AppLog.w("Local", "Cannot import document: ${it.message}") }.getOrNull()
            }
        }
        if (isFinishing || isDestroyed) return@launch
        if (items.isEmpty()) {
            snack(str(R.string.local_err_media))
            return@launch
        }
        if (items.size < uris.distinct().size) snack(str(R.string.local_err_partial))
        askLocalAction(items, copies = true)
    }
}

internal fun sharedStreams(intent: Intent): List<Uri> {
    // Share targets frequently send */* or application/octet-stream even for a
    // real media document. Let LocalFiles inspect the URI/name instead of
    // rejecting the file before it reaches the local-file flow.
    val list = ArrayList<Uri>()
    if (intent.action == Intent.ACTION_SEND_MULTIPLE) {
        val l = if (Build.VERSION.SDK_INT >= 33) intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java)
        else @Suppress("DEPRECATION") intent.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM)
        l?.let { list += it }
    } else {
        val u = if (Build.VERSION.SDK_INT >= 33) intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
        else @Suppress("DEPRECATION") intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)
        u?.let { list += it }
    }
    if (list.isEmpty()) intent.clipData?.let { c -> for (i in 0 until c.itemCount) c.getItemAt(i).uri?.let { list += it } }
    return list.distinct()
}

internal fun MainActivity.receiveShared(uris: List<Uri>) {
    openTab(R.id.nav_downloads)
    snack(str(R.string.local_receiving))
    lifecycleScope.launch {
        val items = withContext(Dispatchers.IO) {
            uris.mapNotNull { u ->
                runCatching { LocalFiles.copyIncoming(this@receiveShared, u) }
                    .onFailure { AppLog.e("Local", "Не удалось получить файл $u", it) }.getOrNull()
            }
        }
        if (isFinishing || isDestroyed) return@launch
        if (items.isEmpty()) { snack(str(R.string.local_err_read)); return@launch }
        askLocalAction(items, copies = true)
    }
}

internal fun MainActivity.askLocalAction(items: List<LocalFiles.Item>, copies: Boolean = false) {
    if (items.isEmpty() || supportFragmentManager.isStateSaved) return
    if (supportFragmentManager.findFragmentByTag("local_action") == null) {
        LocalActionDialogFragment.newInstance(items, copies).show(supportFragmentManager, "local_action")
    }
}

class LocalActionDialogFragment : DialogFragment() {

    private var chosen = false

    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog {
        val act = activity as? MainActivity ?: return super.onCreateDialog(savedInstanceState)
        val args = requireArguments()
        val uris = args.getStringArrayList(ARG_URIS).orEmpty()
        val names = args.getStringArrayList(ARG_NAMES).orEmpty()
        val audios = args.getBooleanArray(ARG_AUDIOS) ?: BooleanArray(uris.size)
        val sizes = args.getLongArray(ARG_SIZES) ?: LongArray(uris.size)
        val items = uris.indices.map { idx ->
            LocalFiles.Item(
                Uri.parse(uris[idx]),
                names.getOrElse(idx) { "file" },
                audios.getOrElse(idx) { false },
                sizes.getOrElse(idx) { -1L },
            )
        }
        val actions = buildList {
            add(str(R.string.local_mp3) to { act.addLocalTasks(items, "mp3") })
            add(str(R.string.local_m4a) to { act.addLocalTasks(items, "m4a") })
            if (items.any { !it.audio }) {
                val vids = items.filter { !it.audio }
                add(str(R.string.local_compress_720) to { act.addLocalTasks(vids, "compress", "720") })
                add(str(R.string.local_compress_480) to { act.addLocalTasks(vids, "compress", "480") })
                add(str(R.string.compress_target_25) to { act.addLocalTargetCompressTasks(vids, 25) })
                add(str(R.string.compress_target_50) to { act.addLocalTargetCompressTasks(vids, 50) })
            }
            if (items.size == 1) add(str(R.string.local_trim) to { act.askTrim(act.localTask(items[0])) })
        }
        val title = if (items.size == 1) items[0].name else str(
            R.string.local_title_n, items.size,
            act.plural(items.size, str(R.string.xc_plural_fayl), str(R.string.xc_plural_fayla), str(R.string.xc_plural_faylov)),
        )
        return MaterialAlertDialogBuilder(act)
            .setCustomTitle(act.dialogTitleWithHint(title, str(R.string.local_hint)))
            .setItems(actions.map { it.first }.toTypedArray()) { _, w -> chosen = true; actions[w].second() }
            .setNegativeButton(str(R.string.dl_otmena), null)
            .create()
    }

    override fun onDismiss(dialog: DialogInterface) {
        val copies = arguments?.getBoolean(ARG_COPIES) == true
        if (!chosen && copies && activity?.isChangingConfigurations != true) {
            arguments?.getStringArrayList(ARG_URIS).orEmpty().forEach { uriStr ->
                val ctx = context ?: return@forEach
                val uri = Uri.parse(uriStr)
                val file = uri.path?.takeIf { uri.scheme == "file" }?.let { java.io.File(it) }
                if (file != null && LocalFiles.isIncoming(ctx, file)) file.delete()
            }
        }
        super.onDismiss(dialog)
    }

    companion object {
        private const val ARG_URIS = "uris"
        private const val ARG_NAMES = "names"
        private const val ARG_AUDIOS = "audios"
        private const val ARG_SIZES = "sizes"
        private const val ARG_COPIES = "copies"

        fun newInstance(items: List<LocalFiles.Item>, copies: Boolean) = LocalActionDialogFragment().apply {
            arguments = Bundle().apply {
                putStringArrayList(ARG_URIS, ArrayList(items.map { it.uri.toString() }))
                putStringArrayList(ARG_NAMES, ArrayList(items.map { it.name }))
                putBooleanArray(ARG_AUDIOS, items.map { it.audio }.toBooleanArray())
                putLongArray(ARG_SIZES, items.map { it.size }.toLongArray())
                putBoolean(ARG_COPIES, copies)
            }
        }
    }
}

internal fun MainActivity.localTask(i: LocalFiles.Item) = DownloadTask(
    url = i.uri.toString(), title = LocalFiles.title(i.name), thumbnail = null, platform = str(R.string.local_platform),
    quality = "", selector = "", audioOnly = i.audio, resultUri = i.uri.toString(),
    job = "trim", mime = if (i.audio) "audio/*" else "video/*",
)

internal fun MainActivity.addLocalTasks(items: List<LocalFiles.Item>, job: String, selector: String = "") {
    if (items.isEmpty()) return
    val tasks = items.map { i ->
        DownloadTask(
            url = i.uri.toString(), title = LocalFiles.title(i.name), thumbnail = null, platform = str(R.string.local_platform),
            quality = jobQuality(job, selector), selector = selector, audioOnly = job == "mp3" || job == "m4a",
            job = job, expectedSize = 0,
        )
    }
    DownloadRepo.add(tasks)
    localPreviews(tasks)
    DownloadService.start(this)
    renderMiniBar(DownloadRepo.tasks.value)
    snackbar(if (tasks.size == 1) str(R.string.conv_v_ocheredi) else str(R.string.home_v_ochered_dobavleno, tasks.size), Snackbar.LENGTH_LONG)
        .setAction(str(R.string.home_smotret)) { openTab(R.id.nav_downloads) }
        .show()
    notifCoordinator.requestIfNeeded()
}

internal fun MainActivity.localPreviews(tasks: List<DownloadTask>) {
    val todo = tasks.filter { it.thumbnail == null }
    if (todo.isEmpty()) return
    val app = applicationContext
    com.ytloader.app.App.scope.launch(Dispatchers.IO) {
        for (t in todo) ThumbCache.saveLocalPreview(app, t.id, Uri.parse(t.url))
    }
}

internal fun jobQuality(job: String, selector: String): String = when (job) {
    "mp3" -> "MP3"
    "m4a" -> "M4A"
    "compress" -> str(R.string.conv_compress_q, selector.ifEmpty { "720" })
    "compress_size" -> str(R.string.compress_size_short, selector.toIntOrNull() ?: 50)
    else -> job.uppercase()
}

internal fun MainActivity.addLocalTargetCompressTasks(items: List<LocalFiles.Item>, targetMb: Int) {
    if (items.isEmpty()) return
    val tasks = items.map { i ->
        DownloadTask(
            url = i.uri.toString(),
            title = LocalFiles.title(i.name),
            thumbnail = null,
            platform = str(R.string.local_platform),
            quality = str(R.string.compress_size_short, targetMb),
            selector = targetMb.toString(),
            audioOnly = false,
            job = "compress_size",
            targetSizeMb = targetMb,
            expectedSize = 0,
        )
    }
    DownloadRepo.add(tasks)
    localPreviews(tasks)
    DownloadService.start(this)
    renderMiniBar(DownloadRepo.tasks.value)
    snackbar(if (tasks.size == 1) str(R.string.conv_v_ocheredi) else str(R.string.home_v_ochered_dobavleno, tasks.size), Snackbar.LENGTH_LONG)
        .setAction(str(R.string.home_smotret)) { openTab(R.id.nav_downloads) }
        .show()
    notifCoordinator.requestIfNeeded()
}

internal fun MainActivity.askCompress(t: DownloadTask) {
    val items = listOf(
        str(R.string.local_compress_720) to { addJob(t, "compress", null, "720") },
        str(R.string.local_compress_480) to { addJob(t, "compress", null, "480") },
        str(R.string.compress_target_25) to { addTargetCompressJob(t, 25) },
        str(R.string.compress_target_50) to { addTargetCompressJob(t, 50) },
        str(R.string.compress_target_100) to { addTargetCompressJob(t, 100) },
    )
    MaterialAlertDialogBuilder(this)
        .setTitle(str(R.string.conv_compress).removeSuffix("…"))
        .setItems(items.map { it.first }.toTypedArray()) { _, w -> items[w].second() }
        .setNegativeButton(str(R.string.dl_otmena), null)
        .show()
}

internal fun MainActivity.addTargetCompressJob(t: DownloadTask, targetMb: Int) {
    val uri = t.resultUri ?: return
    val task = DownloadTask(
        url = uri,
        title = t.title,
        thumbnail = t.thumbnail,
        platform = t.platform,
        quality = str(R.string.compress_size_short, targetMb),
        selector = targetMb.toString(),
        audioOnly = false,
        job = "compress_size",
        targetSizeMb = targetMb,
        folder = t.folder,
    )
    DownloadRepo.add(listOf(task))
    localPreviews(listOf(task))
    DownloadService.start(this)
    snack(str(R.string.conv_v_ocheredi))
}
