package com.ytloader.app.ui

import android.content.Intent
import android.net.Uri
import android.os.Build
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

// 5.15: «Файл с телефона» — видео и звук из галереи, файлов или «Поделиться»: в MP3/M4A,
// сжатие для мессенджеров, фрагмент. Всё без интернета, отдельной строкой в «Загрузках».

/** Файлы, выбранные в системном окне: доступ к ним сохраняется, пока идёт обработка. */
internal fun MainActivity.onLocalPicked(uris: List<Uri>) {
    if (uris.isEmpty()) return
    val items = uris.map { u ->
        runCatching { contentResolver.takePersistableUriPermission(u, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
        LocalFiles.describe(this, u)
    }
    askLocalAction(items)
}

/** Видео или звук из «Поделиться»; null — в намерении нет файлов. */
internal fun sharedStreams(intent: Intent): List<Uri> {
    val type = intent.type.orEmpty()
    if (!type.startsWith("video/") && !type.startsWith("audio/")) return emptyList()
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

/** Присланные файлы: копия у себя (доступ из «Поделиться» временный), затем выбор действия. */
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
        if (items.isEmpty()) { snack(str(R.string.local_err_read)); return@launch }
        askLocalAction(items, copies = true)
    }
}

/** Что сделать с файлами: MP3, M4A, сжать (только видео), вырезать фрагмент (один файл). */
internal fun MainActivity.askLocalAction(items: List<LocalFiles.Item>, copies: Boolean = false) {
    val video = items.any { !it.audio }
    val actions = buildList {
        add(str(R.string.local_mp3) to { addLocalTasks(items, "mp3") })
        add(str(R.string.local_m4a) to { addLocalTasks(items, "m4a") })
        if (video) {
            add(str(R.string.local_compress_720) to { addLocalTasks(items.filter { !it.audio }, "compress", "720") })
            add(str(R.string.local_compress_480) to { addLocalTasks(items.filter { !it.audio }, "compress", "480") })
        }
        if (items.size == 1) add(str(R.string.local_trim) to { askTrim(localTask(items[0])) })
    }
    var chosen = false
    val title = if (items.size == 1) items[0].name else str(R.string.local_title_n, items.size,
        plural(items.size, str(R.string.xc_plural_fayl), str(R.string.xc_plural_fayla), str(R.string.xc_plural_faylov)))
    MaterialAlertDialogBuilder(this)
        .setCustomTitle(dialogTitleWithHint(title, str(R.string.local_hint)))
        .setItems(actions.map { it.first }.toTypedArray()) { _, w -> chosen = true; actions[w].second() }
        .setNegativeButton(str(R.string.dl_otmena), null)
        .setOnDismissListener {
            // ничего не выбрали — копии присланных файлов не нужны
            if (!chosen && copies) items.forEach { i -> i.uri.path?.let { java.io.File(it).delete() } }
        }
        .show()
}

/** Задача-основа для «Вырезать фрагмент…»: файл с телефона как готовая загрузка. */
private fun MainActivity.localTask(i: LocalFiles.Item) = DownloadTask(
    url = i.uri.toString(), title = LocalFiles.title(i.name), thumbnail = null, platform = str(R.string.local_platform),
    quality = "", selector = "", audioOnly = i.audio, resultUri = i.uri.toString(),
)

private fun MainActivity.addLocalTasks(items: List<LocalFiles.Item>, job: String, selector: String = "") {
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
    snackbar(if (tasks.size == 1) str(R.string.conv_v_ocheredi) else str(R.string.home_v_ochered_dobavleno, tasks.size), Snackbar.LENGTH_LONG)
        .setAction(str(R.string.home_smotret)) { openTab(R.id.nav_downloads) }
        .show()
    askNotificationsOnce()
}

/** Превью для строк без картинки: кадр видео или обложка звука из самого файла. */
internal fun MainActivity.localPreviews(tasks: List<DownloadTask>) {
    val todo = tasks.filter { it.thumbnail == null }
    if (todo.isEmpty()) return
    val app = applicationContext
    com.ytloader.app.App.scope.launch(Dispatchers.IO) {
        // строка покажет картинку при следующем обновлении (обработка начинается сразу)
        for (t in todo) ThumbCache.saveLocalPreview(app, t.id, Uri.parse(t.url))
    }
}

/** Подпись обработки в списке: «MP3», «Сжатие · 720p», «Фрагмент 1:00–2:00». */
internal fun jobQuality(job: String, selector: String): String = when (job) {
    "mp3" -> "MP3"
    "m4a" -> "M4A"
    "compress" -> str(R.string.conv_compress_q, selector.ifEmpty { "720" })
    else -> job.uppercase()
}

/** «Сжать видео…»: для мессенджеров (720p) или как можно меньше (480p). */
internal fun MainActivity.askCompress(t: DownloadTask) {
    val opts = listOf("720" to str(R.string.local_compress_720), "480" to str(R.string.local_compress_480))
    MaterialAlertDialogBuilder(this)
        .setTitle(str(R.string.conv_compress).removeSuffix("…"))
        .setItems(opts.map { it.second }.toTypedArray()) { _, w -> addJob(t, "compress", null, opts[w].first) }
        .setNegativeButton(str(R.string.dl_otmena), null)
        .show()
}
