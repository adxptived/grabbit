package com.ytloader.app

import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.net.Uri
import android.os.IBinder
import android.os.PowerManager
import android.os.StatFs
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.yausername.youtubedl_android.YoutubeDLRequest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * Фоновый сервис загрузок: несколько воркеров берут задачи из очереди,
 * разбирают вывод yt-dlp в подробный статус и обновляют уведомление.
 */
class DownloadService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + App.crashGuard)
    private val workers = AtomicInteger(0)
    private var ticker: Job? = null
    private var wakeLock: PowerManager.WakeLock? = null
    @Volatile private var lastStartId = 0

    /** Промежуточное состояние разбора вывода для каждой задачи. */
    private class Track {
        var part = 0
        var parts = 1
        var lastUi = 0L
        var lastLine = ""
        var lastPct = 0f
    }
    private val tracks = ConcurrentHashMap<String, Track>()

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStartId = startId
        when (intent?.action) {
            ACTION_PAUSE_ALL -> DownloadRepo.pauseAll()
            ACTION_CANCEL_ALL -> DownloadRepo.cancelAll()
            ACTION_RESUME_ALL -> DownloadRepo.resumeAll()
            ACTION_RETRY -> intent.getStringExtra(EXTRA_ID)?.let { id ->
                DownloadRepo.resume(id)
                NotificationManagerCompat.from(this).cancel(id.hashCode())
            }
        }
        startForegroundCompat()
        if (DownloadRepo.hasQueued()) {
            acquireWakeLock()
            startTicker()
            watchNetwork()
            val want = Prefs.parallel
            while (workers.get() < want) {
                workers.incrementAndGet()
                scope.launch { workerLoop() }
            }
        } else if (workers.get() == 0) {
            finish()
        }
        return START_NOT_STICKY
    }

    private fun startForegroundCompat() {
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC else 0
        try {
            ServiceCompat.startForeground(this, Notifications.ID_PROGRESS, Notifications.summary(this), type)
        } catch (e: Exception) {
            // Android 12+ запрещает запуск из фона, Android 15 — после исчерпания лимита:
            // не падаем, загрузки остаются в очереди до следующего открытия приложения
            AppLog.e(TAG, "Система не разрешила фоновую работу", e)
        }
    }

    private suspend fun workerLoop() {
        try { workerLoopInner() } finally { Scheduler.arm(this) }
    }

    private suspend fun workerLoopInner() {
        try {
            try {
                Engine.awaitReady()
            } catch (e: Exception) {
                AppLog.e(TAG, "Движок не готов", e)
                while (true) {
                    val t = DownloadRepo.claimNext() ?: break
                    DownloadRepo.update(t.id) { it.copy(status = Status.ERROR, message = "Движок не запустился", error = e.message) }
                }
                return
            }
            while (true) {
                // нет сети или включено «Только по Wi-Fi» — очередь ждёт, а не падает с ошибкой
                NetworkGate.waitReason()?.let { reason ->
                    if (!DownloadRepo.hasQueued()) return
                    DownloadRepo.markQueued(reason)
                    AppLog.i(TAG, reason)
                    NetworkGate.awaitAllowed()
                    DownloadRepo.markQueued("В очереди")
                    AppLog.i(TAG, "Сеть появилась — продолжаю")
                }
                val task = DownloadRepo.claimNext() ?: break
                runTask(task)
            }
        } finally {
            if (workers.decrementAndGet() == 0) finish()
        }
    }

    private fun finish() {
        ticker?.cancel()
        releaseWakeLock()
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelfResult(lastStartId)
    }

    // ---------- Одна загрузка ----------

    private fun runTask(
        task: DownloadTask, forceNative: Boolean = false, afterUpdate: Boolean = false,
        noInfoJson: Boolean = false, clientIdx: Int = 0,
    ) {
        val isYt = task.platform == "YouTube"
        val clients = Engine.ytClientOrder()
        val client = if (isYt) clients.getOrElse(clientIdx) { "" } else ""
        val id = task.id
        val dir = DownloadRepo.tempDir(id).apply { mkdirs() }
        val resumed = dir.listFiles()?.isNotEmpty() == true
        tracks[id] = Track()
        AppLog.i(TAG, (if (resumed) "Продолжение" else "Старт") + ": «${task.title}» [${task.quality}] ${task.url}")
        AppLog.d(TAG, "Формат: ${task.selector}")

        val free = runCatching { StatFs(cacheDir.absolutePath).availableBytes }.getOrDefault(Long.MAX_VALUE)
        if (free < MIN_FREE) {
            fail(task, "Мало места на телефоне: свободно ${Formats.sizeText(free)}", "free=$free")
            return
        }

        // конвертация / обрезка уже скачанного файла — ffmpeg, без сети
        if (task.job != null) {
            try { runJob(task, dir) } finally { tracks.remove(id) }
            return
        }

        val useAria = !forceNative && task.section == null && Engine.aria2Ready && when (Prefs.downloader) {
            "aria2c" -> true
            "native" -> false
            else -> true   // YouTube — с меньшим числом соединений, при отказе — стандартный
        }
        val conns = if (task.platform == "YouTube" && Prefs.downloader == "auto") minOf(Prefs.connections, 8) else Prefs.connections
        // готовый JSON из карточки видео: загрузка стартует без повторного анализа страницы
        val infoFile = task.infoJson?.let { File(it) }?.takeIf {
            !noInfoJson && clientIdx == 0 && task.section == null && it.exists() &&
                System.currentTimeMillis() - it.lastModified() < InfoFetcher.INFO_TTL
        }
        AppLog.i(TAG, "Загрузчик: " + (if (useAria) "aria2c ×$conns" else "стандартный") +
            (if (isYt) ", клиент YouTube: ${client.ifEmpty { "по умолчанию" }}" else "") +
            (if (infoFile != null) ", быстрый старт (без повторного анализа)" else ""))

        val resultFile = DownloadRepo.resultPathFile(id).apply { delete() }
        try {
            val resp = Engine.execute(buildRequest(task, dir, useAria, conns, infoFile, client, resultFile), processId = id, callback = { p: Float, eta: Long, line: String ->
                onLine(id, p, eta, line)
            })
            if (resp.err.isNotBlank()) AppLog.d(TAG, "stderr: ${resp.err.takeLast(4000)}")
            if (stoppedByUser(id)) return

            val file = finalFile(dir, resultFile) ?: error("Файл не найден после загрузки")

            DownloadRepo.update(id) {
                it.copy(stage = Stage.SAVING, message = "Сохраняю в «Загрузки»…", progress = 100f, speed = "", speedBps = 0, eta = 0)
            }
            val saved = Saver.save(this, file, task.folder)
            val size = file.length()
            val sec = (System.currentTimeMillis() - (DownloadRepo.get(id)?.startedAt ?: System.currentTimeMillis())) / 1000
            AppLog.i(TAG, "Готово за ${DownloadService.durationText(sec)}: ${saved.path} (${Formats.sizeText(size)})")

            DownloadRepo.update(id) {
                it.copy(
                    status = Status.DONE, stage = Stage.FINISHED, progress = 100f, partProgress = 100f,
                    message = "Готово", fileSize = size, finishedAt = System.currentTimeMillis(),
                    resultUri = saved.uri.toString(), mime = saved.mime, savedPath = saved.path,
                    speed = "", speedBps = 0, eta = 0,
                    // добавлено списком ссылок — название узнаём только из готового файла
                    title = if (it.title == it.url) titleFromFile(file) else it.title,
                )
            }
            dir.deleteRecursively()
            netRetries.remove(id)
            if (isYt && client != Prefs.ytClient) {
                AppLog.i(TAG, "Запоминаю рабочий клиент YouTube: ${client.ifEmpty { "по умолчанию" }}")
                Prefs.ytClient = client
            }
            DownloadRepo.get(id)?.let { Notifications.done(this, it, true) }
        } catch (e: Throwable) {
            if (stoppedByUser(id)) return
            if (useAria && (e.message ?: "").contains("aria2c", true)) {
                // aria2c не справился — повторяем тем же заданием через стандартный загрузчик
                AppLog.w(TAG, "aria2c ошибся (${e.message?.lineSequence()?.lastOrNull { it.isNotBlank() }}), повторяю стандартным загрузчиком")
                DownloadRepo.update(id) { it.copy(message = "Повтор стандартным загрузчиком…", stage = Stage.CONNECTING, progress = 0f, partProgress = 0f) }
                tracks.remove(id)
                dir.deleteRecursively()
                return runTask(task, forceNative = true, afterUpdate = afterUpdate, noInfoJson = noInfoJson, clientIdx = clientIdx)
            }
            if (infoFile != null) {
                // ссылки в сохранённом JSON могли устареть — пробуем с полным анализом
                AppLog.w(TAG, "Быстрый старт не удался, повторяю с полным анализом: ${e.message?.lineSequence()?.lastOrNull { it.isNotBlank() }}")
                DownloadRepo.update(id) { it.copy(message = "Повтор…", stage = Stage.CONNECTING, progress = 0f, partProgress = 0f) }
                tracks.remove(id)
                return runTask(task, forceNative = forceNative, afterUpdate = afterUpdate, noInfoJson = true, clientIdx = clientIdx)
            }
            val raw = e.message ?: ""
            val is403 = "HTTP Error 403" in raw || "Sign in to confirm" in raw || "Requested format is not available" in raw
            if (is403 && isYt) {
                // 1) yt-dlp давно не обновлялся — обновляем и повторяем тем же клиентом
                val stale = System.currentTimeMillis() - Prefs.lastUpdate > 6 * 60 * 60 * 1000L
                if (!afterUpdate && stale) {
                    AppLog.w(TAG, "403 от YouTube — пробую обновить yt-dlp (${Prefs.ytdlpVersion})")
                    DownloadRepo.update(id) { it.copy(message = "Обновляю yt-dlp…", stage = Stage.CONNECTING, progress = 0f, partProgress = 0f) }
                    if (runCatching { Engine.update(applicationContext) }.onFailure { AppLog.w(TAG, "Обновить не удалось: ${it.message}") }.isSuccess) {
                        tracks.remove(id)
                        return runTask(task, forceNative, afterUpdate = true, noInfoJson = true, clientIdx = clientIdx)
                    }
                }
                // 2) YouTube блокирует этот клиент (SABR / PO-token) — пробуем следующий
                if (clientIdx + 1 < clients.size) {
                    val next = clients[clientIdx + 1]
                    AppLog.w(TAG, "403 с клиентом «${client.ifEmpty { "по умолчанию" }}» — пробую «${next.ifEmpty { "по умолчанию" }}»")
                    DownloadRepo.update(id) {
                        it.copy(message = "YouTube отказал, пробую другой способ (${clientIdx + 2}/${clients.size})…",
                            stage = Stage.CONNECTING, progress = 0f, partProgress = 0f)
                    }
                    tracks.remove(id)
                    dir.deleteRecursively(); dir.mkdirs()
                    return runTask(task, forceNative, afterUpdate = true, noInfoJson = true, clientIdx = clientIdx + 1)
                }
            }
            // обрыв сети: недокачанное сохраняется, загрузка ждёт сеть и продолжается сама
            if (isNetworkError(raw)) {
                val n = (netRetries[id] ?: 0) + 1
                if (n <= 5 || !NetworkGate.allowed()) {
                    netRetries[id] = n
                    val reason = NetworkGate.waitReason() ?: "Обрыв связи — повторяю…"
                    AppLog.w(TAG, "Сетевая ошибка ($n): ${raw.lineSequence().lastOrNull { it.isNotBlank() }?.take(200)} — $reason")
                    DownloadRepo.update(id) {
                        it.copy(status = Status.QUEUED, stage = Stage.WAITING, message = reason, speed = "", speedBps = 0, eta = 0)
                    }
                    // пауза перед повтором при живой сети, чтобы не долбить сайт
                    if (NetworkGate.allowed()) Thread.sleep(n * 3000L)
                    return
                }
            }
            netRetries.remove(id)
            AppLog.e(TAG, "Ошибка загрузки «${task.title}»: ${e.message}", e)
            fail(task, humanError(e.message ?: e.toString()), e.message ?: e.toString())
        } finally {
            tracks.remove(id)
            resultFile.delete()
            if (DownloadRepo.get(id)?.status == Status.CANCELED) dir.deleteRecursively()
        }
    }

    /** Конвертация в MP3/M4A или обрезка готового файла через ffmpeg. */
    private fun runJob(task: DownloadTask, dir: File) {
        val id = task.id
        try {
            DownloadRepo.update(id) { it.copy(stage = Stage.CONNECTING, message = "Готовлю файл…", progress = 0f) }
            val src = Uri.parse(task.url)
            val name = (task.title.ifBlank { "file" }).replace(Regex("[\\\\/:*?\"<>|%]"), "_").take(100)
            val srcExt = sourceName(src).substringAfterLast('.', "").lowercase().takeIf { it.length in 2..4 } ?: "mp4"
            val input = File(dir, "input.$srcExt")
            if (!input.exists() || input.length() == 0L) {
                (if (src.scheme == "file" || src.scheme == null) java.io.FileInputStream(File(src.path ?: task.url))
                else contentResolver.openInputStream(src) ?: error("Нет доступа к файлу"))
                    .use { inp -> input.outputStream().use { inp.copyTo(it, 1 shl 20) } }
            }
            val job = task.job!!
            val trim = task.section?.let { sectionBounds(it) }
            val suffix = if (trim != null) " (${durationText(trim.first).ifEmpty { "0:00" }}–${durationText(trim.second)})" else ""
            val out = File(dir, "$name$suffix.${FFmpegTool.outExt(job, input.name)}")
            if (out.absolutePath == input.absolutePath) error("Имя результата совпало с исходным")
            DownloadRepo.update(id) {
                it.copy(stage = Stage.POSTPROCESS, message = if (job == "trim") "Вырезаю фрагмент…" else "Конвертирую в ${job.uppercase()}…")
            }
            val hint = trim?.let { it.second - it.first } ?: 0L
            var lastUi = 0L
            FFmpegTool.run(this, id, FFmpegTool.args(job, input, out, trim), hint) { pct ->
                val now = System.currentTimeMillis()
                if (now - lastUi > 400) {
                    lastUi = now
                    DownloadRepo.update(id) { it.copy(progress = pct, partProgress = pct) }
                }
            }
            if (stoppedByUser(id)) return
            if (!out.exists() || out.length() == 0L) error("ffmpeg не создал файл")
            DownloadRepo.update(id) { it.copy(stage = Stage.SAVING, message = "Сохраняю в «Загрузки»…", progress = 100f) }
            val saved = Saver.save(this, out, task.folder)
            AppLog.i(TAG, "Готово: ${saved.path} (${Formats.sizeText(out.length())})")
            DownloadRepo.update(id) {
                it.copy(
                    status = Status.DONE, stage = Stage.FINISHED, progress = 100f, partProgress = 100f,
                    message = "Готово", fileSize = out.length(), finishedAt = System.currentTimeMillis(),
                    resultUri = saved.uri.toString(), mime = saved.mime, savedPath = saved.path,
                )
            }
            dir.deleteRecursively()
            DownloadRepo.get(id)?.let { Notifications.done(this, it, true) }
        } catch (e: Throwable) {
            if (stoppedByUser(id)) return
            AppLog.e(TAG, "Обработка «${task.title}» не удалась", e)
            fail(task, "Не удалось обработать файл: " + (e.message?.lineSequence()?.firstOrNull() ?: e.toString()), e.message ?: e.toString())
        }
    }

    /** Имя исходного файла: из медиатеки/папки или из пути. */
    private fun sourceName(src: Uri): String =
        if (src.scheme == "content") runCatching {
            contentResolver.query(src, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0) else null
            }
        }.getOrNull().orEmpty()
        else src.lastPathSegment.orEmpty()

    /**
     * Итоговый файл: путь, который yt-dlp записал после всех обработок.
     * Если его нет (старая версия yt-dlp) — самый большой не временный файл,
     * но не промежуточный поток «*.f137.mp4», оставшийся после неудачной склейки.
     */
    private fun finalFile(dir: File, resultFile: File): File? {
        val printed = runCatching { resultFile.readLines() }.getOrNull()
            ?.map { it.trim() }?.lastOrNull { it.isNotEmpty() }
            ?.let { File(it) }
        if (printed != null && printed.isFile) return printed
        if (printed != null) AppLog.w(TAG, "yt-dlp сообщил путь, но файла нет: $printed")
        val candidates = dir.walkTopDown()
            .filter { it.isFile && it.extension.lowercase() !in TEMP_EXT && !it.name.contains(".part") }
            .toList()
        val merged = candidates.filterNot { INTERMEDIATE_RE.containsMatchIn(it.name) }
        if (merged.isEmpty() && candidates.isNotEmpty()) {
            AppLog.w(TAG, "Найдены только промежуточные потоки — склейка не удалась: ${candidates.map { it.name }}")
            return null
        }
        return merged.maxByOrNull { it.length() }
    }

    /** Загрузку остановили снаружи: пауза, отмена или возврат в очередь из-за сети. */
    private fun stoppedByUser(id: String): Boolean {
        val st = DownloadRepo.get(id)?.status
        if (st == Status.PAUSED) AppLog.i(TAG, "Поставлено на паузу")
        if (st == Status.CANCELED) AppLog.i(TAG, "Прервано пользователем")
        if (st == Status.QUEUED) AppLog.i(TAG, "Возвращено в очередь: ${DownloadRepo.get(id)?.message}")
        return st == Status.PAUSED || st == Status.CANCELED || st == Status.QUEUED || st == null
    }

    private var netWatcher: Job? = null

    /** Пропала сеть (или осталась только мобильная при «Только по Wi-Fi») — идущие загрузки встают в очередь. */
    private fun watchNetwork() {
        if (netWatcher?.isActive == true) return
        netWatcher = scope.launch {
            NetworkGate.state.collect { n ->
                val reason = NetworkGate.waitReason(n) ?: return@collect
                DownloadRepo.tasks.value.filter { it.status == Status.RUNNING && it.stage != Stage.SAVING }.forEach {
                    AppLog.w(TAG, "$reason: «${it.title}» ждёт")
                    DownloadRepo.requeue(it.id, reason)
                }
            }
        }
    }

    /** Сколько раз загрузка уже вставала в очередь из-за сетевой ошибки. */
    private val netRetries = ConcurrentHashMap<String, Int>()

    private fun isNetworkError(raw: String): Boolean {
        val r = raw.lowercase()
        return listOf(
            "unable to resolve host", "network is unreachable", "timed out", "connection reset",
            "connection refused", "connection aborted", "temporary failure in name resolution",
            "failed to resolve", "no address associated", "software caused connection abort",
            "remote end closed connection", "incompleteread", "errno 101", "errno 104", "errno 110",
        ).any { it in r }
    }

    private fun fail(task: DownloadTask, msg: String, raw: String) {
        DownloadRepo.update(task.id) {
            it.copy(status = Status.ERROR, message = msg, error = raw, speed = "", speedBps = 0, eta = 0,
                finishedAt = System.currentTimeMillis())
        }
        DownloadRepo.get(task.id)?.let { Notifications.done(this, it, false) }
    }

    private fun buildRequest(
        task: DownloadTask, dir: File, useAria: Boolean, conns: Int, infoFile: File?, client: String, resultFile: File,
    ) = (if (infoFile != null) YoutubeDLRequest(emptyList<String>()) else YoutubeDLRequest(task.url)).apply {
        if (infoFile != null) addOption("--load-info-json", infoFile.absolutePath)
        // точный путь готового файла (после склейки и всех обработок); в отличие от --print
        // не включает тихий режим, поэтому строки прогресса продолжают приходить
        // у опции два аргумента, поэтому она передаётся целиком как отдельные команды
        addCommands(listOf("--print-to-file", "after_move:filepath", resultFile.absolutePath.replace("%", "%%")))
        if (task.platform == "YouTube") addOption("--extractor-args", Engine.ytExtractorArgs(client))
        addOption("-f", task.selector)
        // видео со страницы во встроенном браузере: сайт отдаёт поток только «своим»
        task.referer?.let {
            addOption("--referer", it)
            addOption("--add-header", "User-Agent:" + BROWSER_UA)
        }
        // номер серии — обычный текст в начале шаблона (знак % в нём экранирован)
        addOption("-o", dir.absolutePath + "/" + (task.prefix?.replace("%", "%%") ?: "") + Prefs.nameTemplate)
        // имена без символов, которые не любят SD-карты и Windows (: ? * " < > |)
        addOption("--windows-filenames")
        addOption("--no-playlist")
        addOption("--no-mtime")
        addOption("--continue")
        addOption("--socket-timeout", "20")
        task.section?.let {
            // фрагмент вырезает только ffmpeg — никаких других загрузчиков, иначе скачается всё видео
            addOption("--download-sections", it)
            addOption("--downloader", "ffmpeg")
            addOption("--force-keyframes-at-cuts")
        }
        addOption("--newline")
        // строка прогресса не чаще двух раз в секунду: меньше работы Python и разбора вывода
        if (Engine.atLeast("2024.08.01")) addOption("--progress-delta", "0.5")
        // --- скорость ---
        addOption("-N", Prefs.fragments.toString())          // параллельные фрагменты (HLS/DASH: Twitch и др.)
        addOption("--buffer-size", "1M")
        if (task.section != null) {
            // для фрагмента скорость задаёт ffmpeg
        } else if (useAria) {
            // обычные файлы (YouTube и т.п.) — aria2c в N соединений; потоки HLS/DASH — встроенный загрузчик с -N
            addOption("--downloader", "libaria2c.so")
            addOption("--downloader", "dash,m3u8:native")
            val n = conns
            addOption(
                "--downloader-args",
                "aria2c:-x $n -s $n -j $n -k 1M --min-split-size=1M --file-allocation=none " +
                    "--summary-interval=1 --console-log-level=warn --max-tries=10 --retry-wait=2 " +
                    "--connect-timeout=15 --timeout=30 --optimize-concurrent-downloads=true"
            )
        } else {
            // кусками по 10 МБ — YouTube не режет скорость одиночному соединению
            addOption("--http-chunk-size", "10M")
            // сайт «придушил» скорость — yt-dlp заново получит ссылки и продолжит быстрее
            addOption("--throttled-rate", "100K")
        }
        if (Prefs.rateLimit != "0") addOption("-r", Prefs.rateLimit)

        if (task.audioOnly) {
            addOption("-x")
            addOption("--audio-format", Prefs.audioFormat)
            addOption("--audio-quality", "0")
        } else {
            addOption("--merge-output-format", Prefs.container)
            if (Prefs.subtitles) {
                addOption("--write-subs")
                addOption("--sub-langs", Prefs.subLangs)
                addOption("--embed-subs")
            }
        }
        if (Prefs.embedThumbnail && !(task.audioOnly && Prefs.audioFormat == "opus")) {
            addOption("--embed-thumbnail")
            addOption("--convert-thumbnails", "jpg")
        }
        if (Prefs.embedMetadata) addOption("--embed-metadata")
        if (Prefs.sponsorBlock && task.platform == "YouTube") addOption("--sponsorblock-remove", "sponsor,selfpromo")
        Engine.applyCommon(this)
    }

    // ---------- Разбор вывода yt-dlp ----------

    private fun onLine(id: String, libProgress: Float, libEta: Long, line: String) {
        val tr = tracks[id] ?: return
        val l = line.trim()
        if (l.isEmpty() || l == tr.lastLine) return
        tr.lastLine = l
        if (!l.startsWith("[download]") || Prefs.verboseLogs) {
            if (!PROGRESS_RE.containsMatchIn(l) && !ARIA_RE.containsMatchIn(l)) AppLog.d(TAG, l)
        }
        val task = DownloadRepo.get(id) ?: return
        if (task.status != Status.RUNNING) return

        FORMATS_RE.find(l)?.let { m ->
            tr.parts = if (task.audioOnly) 1 else m.groupValues[1].split('+').size.coerceIn(1, 2)
            DownloadRepo.update(id) { it.copy(parts = tr.parts) }
            return
        }

        if (l.startsWith("[download] Destination:") || l.contains("[download] Resuming download")) {
            val name = l.substringAfter("Destination:").trim().lowercase()
            if (TEMP_EXT.any { name.endsWith(".$it") }) return  // субтитры/обложка
            if (l.startsWith("[download] Destination:")) { tr.part++; tr.lastPct = 0f }
            val stage = stageFor(task, tr)
            DownloadRepo.update(id) {
                it.copy(stage = stage, part = tr.part, parts = tr.parts, partProgress = 0f, message = stage.title)
            }
            return
        }

        if (l.contains("has already been downloaded")) {
            tr.part++
            DownloadRepo.update(id) { it.copy(part = tr.part, partProgress = 100f, progress = overall(tr, 100f)) }
            return
        }

        POST_STAGES.entries.firstOrNull { l.startsWith(it.key) }?.let { (_, text) ->
            val stage = if (l.startsWith("[Merger]")) Stage.MERGING else Stage.POSTPROCESS
            DownloadRepo.update(id) {
                it.copy(stage = stage, message = text, progress = 100f, partProgress = 100f, speed = "", speedBps = 0, eta = 0)
            }
            return
        }

        // прогресс ffmpeg при загрузке фрагмента: time=00:01:23.45
        if (task.section != null) FFMPEG_TIME_RE.find(l)?.let { m ->
            val (a, b) = sectionBounds(task.section)
            val len = (b - a).coerceAtLeast(1)
            val t = m.groupValues[1].toLong() * 3600 + m.groupValues[2].toLong() * 60 + m.groupValues[3].toDouble().toLong()
            val pct = (t * 100f / len).coerceIn(0f, 99f)
            val bps = SIZE_RE.find(l)?.let { parseSize(it.groupValues[1], it.groupValues[2]) } ?: 0L
            if (tr.part == 0) tr.part = 1
            DownloadRepo.update(id) {
                it.copy(stage = stageFor(task, tr), progress = pct, partProgress = pct, downloaded = bps,
                    message = "Фрагмент: ${DownloadService.durationText(t)} из ${DownloadService.durationText(len)}")
            }
            return
        }

        ARIA_RE.find(l)?.let { a ->
            val done = parseSize(a.groupValues[1], a.groupValues[2])
            val total = parseSize(a.groupValues[3], a.groupValues[4])
            val pct = a.groupValues[5].toFloatOrNull() ?: 0f
            val conn = a.groupValues[6].toIntOrNull() ?: 0
            val bps = if (a.groupValues[7].isNotEmpty()) parseSize(a.groupValues[7], a.groupValues[8]) else 0L
            val eta = parseAriaEta(a.groupValues[9])
            // новый файл (видео → звук) у aria2c виден по сбросу процента
            if (tr.part == 0) tr.part = 1
            else if (pct + 50f < tr.lastPct && tr.part < tr.parts) tr.part++
            tr.lastPct = pct
            val now2 = System.currentTimeMillis()
            if (now2 - tr.lastUi < UI_INTERVAL) return
            tr.lastUi = now2
            val stage = stageFor(task, tr)
            DownloadRepo.update(id) {
                it.copy(
                    stage = stage, part = tr.part, parts = tr.parts, partProgress = pct, progress = overall(tr, pct),
                    total = total, downloaded = done, speedBps = bps, speed = speedText(bps), eta = eta,
                    connections = conn, fragment = "", message = stage.title,
                )
            }
            return
        }

        val m = PROGRESS_RE.find(l)
        val now = System.currentTimeMillis()
        if (now - tr.lastUi < UI_INTERVAL && (m?.groupValues?.get(1)?.toFloatOrNull() ?: 0f) < 100f) return
        tr.lastUi = now

        if (m != null) {
            val pct = m.groupValues[1].toFloatOrNull() ?: libProgress
            val total = parseSize(m.groupValues[2], m.groupValues[3])
            val speedTxt = m.groupValues[4]
            val eta = parseEta(m.groupValues[5]).takeIf { it > 0 } ?: libEta
            val frag = if (m.groupValues[6].isNotEmpty()) "${m.groupValues[6]}/${m.groupValues[7]}" else ""
            if (tr.part == 0) tr.part = 1
            tr.lastPct = pct
            val stage = stageFor(task, tr)
            DownloadRepo.update(id) {
                it.copy(
                    stage = stage, part = tr.part, parts = tr.parts, connections = 0,
                    partProgress = pct, progress = overall(tr, pct),
                    total = total, downloaded = (total * pct / 100).toLong(),
                    speed = speedTxt.replace("iB", "Б").replace("B/s", "Б/с"),
                    speedBps = parseSpeed(speedTxt), eta = eta, fragment = frag,
                    message = stage.title,
                )
            }
        } else if (libProgress > 0f) {
            if (tr.part == 0) tr.part = 1
            DownloadRepo.update(id) {
                it.copy(partProgress = libProgress, progress = overall(tr, libProgress), eta = libEta, stage = stageFor(task, tr))
            }
        }
    }

    private fun stageFor(task: DownloadTask, tr: Track): Stage = when {
        task.audioOnly -> Stage.AUDIO
        tr.parts >= 2 && tr.part >= 2 -> Stage.AUDIO
        else -> Stage.VIDEO
    }

    /** Видео обычно ~90% объёма, звук ~10%. */
    private fun overall(tr: Track, pct: Float): Float = when {
        tr.parts < 2 -> pct
        tr.part <= 1 -> pct * 0.9f
        else -> 90f + pct * 0.1f
    }.coerceIn(0f, 100f)

    // ---------- Уведомление ----------

    private fun startTicker() {
        if (ticker?.isActive == true) return
        ticker = scope.launch {
            var last: String? = null
            while (isActive) {
                // пауза, склейка, ожидание — содержимое не меняется, системе не пишем
                val key = Notifications.summaryKey()
                if (key != last) {
                    last = key
                    try {
                        NotificationManagerCompat.from(this@DownloadService)
                            .notify(Notifications.ID_PROGRESS, Notifications.summary(this@DownloadService))
                    } catch (_: SecurityException) {
                    }
                }
                delay(1000)
            }
        }
    }

    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        val pm = getSystemService(POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Grabbit:download").apply {
            setReferenceCounted(false)
            acquire(6 * 60 * 60 * 1000L)
        }
    }

    private fun releaseWakeLock() {
        runCatching { wakeLock?.takeIf { it.isHeld }?.release() }
    }

    /**
     * Android 15+: у фоновой синхронизации лимит 6 часов в сутки. Когда он вышел,
     * ставим загрузки на паузу (их можно продолжить) и обязательно останавливаемся.
     */
    override fun onTimeout(startId: Int, fgsType: Int) {
        AppLog.w(TAG, "Система остановила фоновые загрузки (лимит Android на 6 часов) — ставлю на паузу")
        DownloadRepo.pauseAll(reason = "Лимит Android на фоновую работу — нажмите «Продолжить»")
        finish()
    }

    override fun onDestroy() {
        scope.cancel()
        releaseWakeLock()
        super.onDestroy()
    }

    companion object {
        private const val TAG = "Download"
        const val ACTION_PAUSE_ALL = "com.ytloader.PAUSE_ALL"
        const val ACTION_CANCEL_ALL = "com.ytloader.CANCEL_ALL"
        const val ACTION_RETRY = "com.ytloader.RETRY"
        const val ACTION_RESUME_ALL = "com.ytloader.RESUME_ALL"
        const val EXTRA_ID = "id"
        private const val UI_INTERVAL = 350L
        private const val MIN_FREE = 200L * 1024 * 1024

        /** «Песня [dQw4w9WgXcQ].mp4» → «Песня» */
        fun titleFromFile(f: File): String =
            f.nameWithoutExtension.replace(Regex("\\s*\\[[\\w-]{6,}]$"), "").trim().ifEmpty { f.nameWithoutExtension }

        /** Промежуточный поток перед склейкой: «… [id].f137.mp4» */
        private val INTERMEDIATE_RE = Regex("\\.f\\d+[\\w-]*\\.\\w+$")

        const val BROWSER_UA = "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/129.0 Mobile Safari/537.36"
        private val TEMP_EXT = setOf("part", "ytdl", "jpg", "jpeg", "webp", "png", "vtt", "srt", "ass", "json", "temp", "lrc", "aria2")

        private val FORMATS_RE = Regex("Downloading \\d+ format\\(s\\):\\s*(\\S+)")
        private val PROGRESS_RE = Regex(
            "\\[download]\\s+([\\d.]+)%\\s+of\\s+~?\\s*([\\d.]+)\\s*([KMGT]?i?B)" +
                "(?:\\s+at\\s+~?\\s*([\\d.]+\\s*[KMGT]?i?B/s|Unknown B/s))?" +
                "(?:\\s+ETA\\s+([\\d:]+|Unknown))?" +
                "(?:\\s+\\(frag\\s+(\\d+)/(\\d+)\\))?"
        )
        /** Строка сводки aria2c: [#2089b0 40.0MiB/332.2MiB(12%) CN:16 DL:8.1MiB ETA:36s] */
        private val ARIA_RE = Regex(
            "\\[#\\w+\\s+([\\d.]+)([KMGT]?i?B)/([\\d.]+)([KMGT]?i?B)\\((\\d+)%\\)\\s+CN:(\\d+)" +
                "(?:\\s+DL:([\\d.]+)([KMGT]?i?B))?(?:\\s+ETA:(\\w+))?"
        )

        private val FFMPEG_TIME_RE = Regex("time=(\\d+):(\\d+):([\\d.]+)")
        private val SIZE_RE = Regex("size=\\s*([\\d.]+)\\s*([kKMG]i?B)")

        /** «*60-120» → (60, 120) */
        fun sectionBounds(s: String): Pair<Long, Long> {
            val p = s.removePrefix("*").split('-')
            return (p.getOrNull(0)?.toDoubleOrNull()?.toLong() ?: 0L) to (p.getOrNull(1)?.toDoubleOrNull()?.toLong() ?: 0L)
        }

        private fun parseAriaEta(s: String): Long {
            if (s.isEmpty()) return 0
            var total = 0L
            Regex("(\\d+)([hms])").findAll(s).forEach { m ->
                val v = m.groupValues[1].toLong()
                total += when (m.groupValues[2]) { "h" -> v * 3600; "m" -> v * 60; else -> v }
            }
            return total
        }

        private val POST_STAGES = linkedMapOf(
            "[Merger]" to "Склеиваю видео и звук…",
            "[ExtractAudio]" to "Конвертирую звук…",
            "[VideoConvertor]" to "Конвертирую видео…",
            "[FixupM3u8]" to "Исправляю поток…",
            "[FixupM4a]" to "Исправляю звук…",
            "[ThumbnailsConvertor]" to "Готовлю обложку…",
            "[EmbedThumbnail]" to "Добавляю обложку…",
            "[EmbedSubtitle]" to "Добавляю субтитры…",
            "[SponsorBlock]" to "Ищу рекламные вставки…",
            "[ModifyChapters]" to "Вырезаю рекламу…",
            "[Metadata]" to "Записываю метаданные…",
        )

        fun start(ctx: Context) {
            ContextCompat.startForegroundService(ctx, Intent(ctx, DownloadService::class.java))
        }

        private fun unitMul(unit: String): Double = when (unit.uppercase().replace("I", "")) {
            "KB" -> 1024.0; "MB" -> 1024.0 * 1024; "GB" -> 1024.0 * 1024 * 1024; "TB" -> 1024.0 * 1024 * 1024 * 1024
            else -> 1.0
        }

        private fun parseSize(num: String, unit: String): Long =
            ((num.toDoubleOrNull() ?: 0.0) * unitMul(unit)).toLong()

        fun parseSpeed(s: String): Long {
            val m = Regex("([\\d.]+)\\s*([KMGT]?i?B)/s").find(s) ?: return 0
            return parseSize(m.groupValues[1], m.groupValues[2])
        }

        private fun parseEta(s: String): Long {
            if (s.isEmpty() || s == "Unknown") return 0
            return s.split(':').fold(0L) { acc, p -> acc * 60 + (p.toLongOrNull() ?: 0) }
        }

        fun etaText(sec: Long): String = when {
            sec <= 0 -> ""
            sec < 60 -> "${sec} с"
            sec < 3600 -> "${sec / 60} мин ${sec % 60} с"
            else -> "${sec / 3600} ч ${(sec % 3600) / 60} мин"
        }

        fun durationText(sec: Long): String = when {
            sec < 60 -> "${sec} с"
            sec < 3600 -> "%d:%02d".format(sec / 60, sec % 60)
            else -> "%d:%02d:%02d".format(sec / 3600, (sec % 3600) / 60, sec % 60)
        }

        fun speedText(bps: Long): String = when {
            bps <= 0 -> ""
            bps >= 1024 * 1024 -> "%.1f МБ/с".format(bps / 1048576.0)
            else -> "%.0f КБ/с".format(bps / 1024.0)
        }

        /** Понятное объяснение частых ошибок yt-dlp. */
        fun humanError(raw: String): String {
            val r = raw.lowercase()
            return when {
                "sign in to confirm" in r || "not a bot" in r ->
                    "YouTube просит вход: Настройки → Аккаунт → «Войти в YouTube»"
                "private video" in r -> "Видео приватное"
                "subscriber" in r && "only" in r -> "Только для подписчиков — войдите в аккаунт: Настройки → Аккаунт"
                "members-only" in r || "join this channel" in r -> "Только для спонсоров канала"
                "age" in r && ("restricted" in r || "confirm your age" in r) -> "Ограничение по возрасту — войдите в YouTube: Настройки → Аккаунт"
                "aria2c exited" in r -> "Сайт отклонил многопоточную загрузку. В настройках выберите загрузчик «Стандартный»"
                "drm" in r -> "Видео защищено DRM, скачать нельзя"
                "unsupported url" in r -> "Сайт не поддерживается"
                "http error 403" in r && "older than" in r -> "YouTube отклонил запрос: yt-dlp устарел. Обновите движок (нужен интернет без обрывов)"
                "http error 403" in r -> "Доступ запрещён (403). Обновите движок yt-dlp или загрузите cookies"
                "failed to update" in r -> "Не удалось обновить yt-dlp: обрыв соединения. Попробуйте без VPN или позже"
                "http error 429" in r || "too many requests" in r -> "Слишком много запросов. Подождите и повторите"
                "http error 404" in r || "not found" in r -> "Видео не найдено (404)"
                "unable to resolve host" in r || "network is unreachable" in r || "timed out" in r ||
                    "connection reset" in r -> "Проблема с интернетом"
                "no space left" in r -> "Недостаточно места на телефоне"
                "requested format is not available" in r -> "Выбранное качество недоступно"
                "is offline" in r -> "Стрим сейчас не идёт"
                else -> "Ошибка: " + raw.lineSequence().lastOrNull { it.contains("ERROR", true) }
                    ?.substringAfter("ERROR:")?.trim()?.take(160).orEmpty().ifEmpty { raw.take(160) }
            }
        }
    }
}
