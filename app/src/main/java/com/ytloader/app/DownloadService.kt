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
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * Фоновый сервис загрузок: несколько воркеров берут задачи из очереди,
 * разбирают вывод yt-dlp в подробный статус и обновляют уведомление.
 */
class DownloadService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + App.crashGuard)

    /**
     * Под этим замком принимаются оба решения — «запустить воркер» и «остановиться» (D3).
     * Иначе воркер, уже решивший выйти, мог остановить сервис с id нового запуска,
     * и только что добавленная задача висела «В очереди».
     */
    private val gate = Any()
    private var workers = 0          // только под gate
    private var lastStartId = 0      // только под gate
    private var destroyed = false    // только под gate
    /** Android ≤ 11: очередь ждёт сеть без сервиса — его поднимет JobScheduler (D6). Только под gate. */
    private var parked = false
    private var ticker: Job? = null
    private var wakeLock: PowerManager.WakeLock? = null

    /** Промежуточное состояние разбора вывода для каждой задачи. */
    private class Track {
        var part = 0
        var parts = 1
        var lastUi = 0L
        var lastLine = ""
        var lastPct = 0f
        var destination = ""
        /** Размеры частей (видео, звук) в байтах: из info.json, затем — по факту загрузки. 0 — неизвестно. */
        val sizes = LongArray(2)
        val received = LongArray(2)
        /** Общий прогресс не идёт назад, даже когда уточнились размеры частей. */
        var lastOverall = 0f
    }
    private val tracks = ConcurrentHashMap<String, Track>()

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_PAUSE_ALL -> DownloadRepo.pauseAll()
            ACTION_CANCEL_ALL -> DownloadRepo.cancelAll()
            ACTION_RESUME_ALL -> DownloadRepo.resumeAll()
            ACTION_RETRY -> intent.getStringExtra(EXTRA_ID)?.let { id ->
                DownloadRepo.resume(id)
                NotificationManagerCompat.from(this).cancel(id.hashCode())
            }
            ACTION_PAUSE -> intent.getStringExtra(EXTRA_ID)?.let { DownloadRepo.pause(it) }
            ACTION_CANCEL -> intent.getStringExtra(EXTRA_ID)?.let { DownloadRepo.cancel(it) }
            // без id — все, кто ждёт Wi-Fi
            ACTION_ALLOW_MOBILE -> (intent.getStringExtra(EXTRA_ID)?.let { listOf(it) }
                ?: DownloadRepo.tasks.value.filter { DownloadRepo.waitsForWifi(it) }.map { it.id })
                .forEach { DownloadRepo.allowMobile(it) }
        }
        startForegroundCompat()
        synchronized(gate) {
            lastStartId = startId
            parked = false
            if (DownloadRepo.hasQueued()) {
                watchWakeLock()
                startTicker()
                watchNetwork()
                ensureWorkersLocked()
            } else if (workers == 0) {
                // делать нечего: остановка; ресурсы освобождает onDestroy
                stopSelfResult(startId)
            }
        }
        return START_NOT_STICKY
    }

    /** Доводит число воркеров до настройки «Параллельно», но не больше, чем есть задач. Только под gate. */
    private fun ensureWorkersLocked() {
        if (destroyed) return
        val want = Prefs.parallel.coerceAtLeast(1)
        val add = minOf(want - workers, DownloadRepo.queuedNowCount())
        repeat(add.coerceAtLeast(0)) {
            workers++
            scope.launch { workerLoop() }
        }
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
        try {
            workerLoopInner()
        } finally {
            Scheduler.arm(this)
            synchronized(gate) {
                workers--
                when {
                    // очередь ждёт сеть через JobScheduler — сервис и wakelock не нужны
                    parked -> if (workers == 0) stopSelfResult(lastStartId)
                    // задачу добавили, пока воркер выходил, — новый воркер вместо остановки
                    DownloadRepo.hasQueued() -> ensureWorkersLocked()
                    // вернёт false, если уже пришёл новый startService: тогда сервис продолжит работу
                    workers == 0 -> stopSelfResult(lastStartId)
                }
            }
        }
    }

    private suspend fun workerLoopInner() {
        try {
            Engine.awaitReady()
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLog.e(TAG, "Движок не готов", e)
            while (true) {
                val t = DownloadRepo.claimNext() ?: break
                DownloadRepo.update(t.id) { it.copy(status = Status.ERROR, message = str(R.string.xb_engine_not_started), error = e.message) }
            }
            return
        }
        while (true) {
            // нет сети или включено «Только по Wi-Fi» — очередь ждёт, а не падает с ошибкой;
            // конвертация и обрезка готовых файлов сеть не используют и идут сразу, а задачи
            // с «Скачать по мобильной сети» не ждут Wi-Fi (D5)
            val reason = NetworkGate.waitReason()
            val task = if (reason == null) DownloadRepo.claimNext() else DownloadRepo.claimNext { NetworkGate.allowedFor(it) }
            if (task != null) {
                resolvePreferredQuality(task)?.let { runTask(it) }
                continue
            }
            if (reason == null || !DownloadRepo.hasQueued()) break
            DownloadRepo.markQueued(reason, NetworkGate.waitKind()) { !NetworkGate.allowedFor(it) }
            AppLog.i(TAG, reason)
            // Android ≤ 11: не держим сервис и wakelock, пока нет сети, — JobScheduler запустит
            // загрузки, когда появится подходящая сеть (D6). На 12+ запуск сервиса из фона запрещён.
            if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.R && DownloadRepo.runningCount() == 0 &&
                NetworkJob.schedule(this, unmetered = NetworkGate.block() == NetworkGate.Block.WIFI_ONLY)
            ) {
                synchronized(gate) { parked = true }
                AppLog.i(TAG, "Жду сеть без фоновой службы — продолжу, когда она появится")
                break
            }
            awaitClaimable()
            DownloadRepo.markQueued(str(R.string.dl_v_ocheredi), Wait.QUEUE) { NetworkGate.allowedFor(it) }
            AppLog.i(TAG, "Сеть появилась — продолжаю")
        }
    }

    /**
     * Ждёт, пока какую-нибудь задачу можно будет начать: сеть появилась, разрешили мобильную сеть
     * для задачи или очередь опустела. Настройку «Только по Wi-Fi» перечитывает раз в 5 секунд.
     */
    private suspend fun awaitClaimable() {
        while (true) {
            val ok = withTimeoutOrNull(5_000) {
                combine(NetworkGate.state, DownloadRepo.tasks) { n, l ->
                    val waiting = l.filter { it.status == Status.QUEUED && !it.isScheduled }
                    waiting.isEmpty() || waiting.any { NetworkGate.allowedFor(it, n) }
                }.first { it }
            }
            if (ok == true) return
        }
    }

    // ---------- Одна загрузка ----------

    /** JSON о видео от карточки: готовый или из идущего сейчас анализа (не дольше [CARD_WAIT_MS]). */
    private suspend fun cardInfo(task: DownloadTask): String? {
        val t = System.currentTimeMillis()
        if (InfoFetcher.isRunning(task.url)) DownloadRepo.update(task.id) {
            if (it.status == Status.RUNNING && it.stage == Stage.CONNECTING) it.copy(message = str(R.string.xb_getting_video_info)) else it
        }
        val info = InfoFetcher.forDownload(task.url, if (Prefs.turbo) TURBO_CARD_WAIT_MS else CARD_WAIT_MS) ?: return null
        val path = info.takeIf { !it.isPlaylist }?.infoJson ?: return null
        val waited = System.currentTimeMillis() - t
        AppLog.i(TAG, "Данные о видео — из карточки" + if (waited > 300) " (ждал ${waited} мс)" else "")
        DownloadRepo.update(task.id) { if (it.infoJson == null) it.copy(infoJson = path) else it }
        return path
    }

    private fun resolvePreferredQuality(task: DownloadTask): DownloadTask? {
        if (task.preferredHeight <= 0 || task.job != null || FileProbe.looksLikeFile(task.url)) return task
        val info = try {
            InfoFetcher.fetch(task.url)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            if (!stoppedByUser(task.id)) fail(task, str(R.string.xb_quality_check_failed), e.message.orEmpty())
            return null
        }
        if (info.file != null) return task
        val options = Formats.forVideo(info).filter { it.height > 0 }
        val chosen = options.firstOrNull { it.height == task.preferredHeight }
            ?: options.firstOrNull()?.takeIf { task.allowBestFallback }
        if (chosen == null && options.isEmpty() && !task.allowBestFallback) {
            if (!stoppedByUser(task.id)) fail(task, str(R.string.xb_video_resolution_failed), str(R.string.xb_no_format_data))
            return null
        }
        DownloadRepo.update(task.id) { current ->
            if (current.status != Status.RUNNING) current
            else if (chosen == null && options.isNotEmpty()) current.copy(
                status = Status.PAUSED, message = str(R.string.xb_choose_available_quality), availableHeights = options.map { it.height },
            )
            else current.copy(
                title = info.title, quality = chosen?.label ?: str(R.string.ui_main_luchshee),
                selector = chosen?.let { Formats.videoSelector(it.height, exact = true) } ?: Formats.bestSelector(),
                preferredHeight = 0, availableHeights = emptyList(),
                infoJson = info.infoJson, expectedSize = chosen?.size ?: 0,
            )
        }
        return DownloadRepo.get(task.id)?.takeIf { it.status == Status.RUNNING }
    }

    private suspend fun runTask(
        task: DownloadTask, forceNative: Boolean = false, afterUpdate: Boolean = false,
        noInfoJson: Boolean = false, clientIdx: Int = 0, ipv4: Boolean = false,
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

        // D12: в пике нужно около двух размеров файла (части + склейка, кэш + копия в «Загрузки»)
        val free = runCatching { StatFs(cacheDir.absolutePath).availableBytes }.getOrDefault(Long.MAX_VALUE)
        val have = if (resumed) dir.walkTopDown().filter { it.isFile }.sumOf { it.length() } else 0L
        val need = requiredSpace(task.expectedSize, have)
        if (free < need) {
            AppLog.w(TAG, "Мало места: нужно ${Formats.bytes(need)}, свободно ${Formats.bytes(free)}")
            fail(task, noSpaceText(need, free), "free=$free need=$need expected=${task.expectedSize}")
            return
        }

        // 5.15: файл по прямой ссылке и субтитры — свои загрузчики; конвертация, обрезка и сжатие — ffmpeg без сети
        if (task.job != null) {
            try {
                when {
                    task.isFileJob -> runFile(task, dir)
                    task.isSubsJob -> runSubs(task, dir, clientIdx, ipv4)
                    else -> runJob(task, dir)
                }
            } finally { tracks.remove(id) }
            return
        }
        // 5.15: по ссылке видно, что это файл (архив, документ, картинка…), — yt-dlp тут не нужен
        if (!isYt && task.section == null && task.infoJson == null && FileProbe.looksLikeFile(task.url)) {
            AppLog.i(TAG, "Ссылка на файл, а не на видео — качаю как файл")
            tracks.remove(id)
            val file = toFileTask(task, name = FileProbe.nameFromUrl(task.url)) ?: return
            return runTask(file)
        }

        val preferAria = !forceNative && task.section == null && Engine.aria2Ready && when (Prefs.downloader) {
            "aria2c" -> true
            "native" -> false
            // «Авто»: с решёнными JS-задачами (D2) YouTube быстрее и стабильнее отдаёт поток одному
            // соединению кусками по 10 МБ — много параллельных запросов к googlevideo чаще ловят 403;
            // aria2c — для остальных сайтов и прямых файлов. При отказе aria2c — стандартный.
            // Турбо-профиль явно включает многопоточность и для YouTube (fallback на 403 уже есть ниже).
            else -> !(isYt && Engine.jsRuntime != null) || Prefs.turbo
        }
        // YouTube: общее число соединений (параллельно × на файл) не больше 8 — иначе ловим 429/403.
        // В турбо-профиле потолок 16 соединений.
        val conns = if (isYt) {
            val budget = if (Prefs.turbo) 16 else 8
            minOf(Prefs.connections, maxOf(2, budget / Prefs.parallel.coerceAtLeast(1)))
        } else Prefs.connections
        // 5.14: «Скачать» нажали, пока карточка ещё анализирует ссылку (качества уже показаны прямым
        // запросом), — ждём её ответ: обычно это секунды, а второй такой же анализ параллельно лишь мешает
        val infoJson = task.infoJson
            ?: if (isYt && !noInfoJson && clientIdx == 0 && task.section == null) cardInfo(task) else null
        val proxy = try {
            NetProxy.endpoint()
        } catch (e: NetProxy.InvalidConfiguration) {
            tracks.remove(id)
            fail(task, e.message.orEmpty(), e.toString())
            return
        }
        val useAria = preferAria && proxy?.proxy?.type() != java.net.Proxy.Type.SOCKS
        // готовый JSON из карточки видео: загрузка стартует без повторного анализа страницы
        val infoFile = if (!noInfoJson && clientIdx == 0 && task.section == null) InfoFetcher.infoFile(infoJson, proxy) else null
        AppLog.i(TAG, "Загрузчик: " + (if (useAria) "aria2c ×$conns" else "стандартный") +
            (if (isYt) ", клиент YouTube: ${client.ifEmpty { "по умолчанию" }}" else "") +
            (if (infoFile != null) ", быстрый старт (без повторного анализа)" else ""))

        val resultFile = DownloadRepo.resultPathFile(id).apply { delete() }
        // aria2c/ffmpeg прошлой попытки (пауза, обрыв сети) не должны писать в те же файлы (D1)
        if (!TaskProcesses.ensureGone(dir)) AppLog.w(TAG, "Процессы прошлой попытки не завершились за 3 с")
        if (stoppedByUser(id)) { tracks.remove(id); return }
        try {
            val req = buildRequest(task, dir, useAria, conns, infoFile, client, resultFile, ipv4, proxy)
            val resp = Engine.execute(req, processId = id, callback = { p: Float, eta: Long, line: String ->
                onLine(id, p, eta, line)
            })
            if (resp.err.isNotBlank()) AppLog.d(TAG, "stderr: ${resp.err.takeLast(4000)}")
            Engine.logWarnings(TAG, resp.err)
            if (stoppedByUser(id)) return

            val file = finalFile(dir, resultFile) ?: error(str(R.string.xb_file_not_found))

            DownloadRepo.update(id) {
                it.copy(stage = Stage.SAVING, message = str(R.string.xb_saving), partProgress = 0f,
                    speed = "", speedBps = 0, eta = 0, connections = 0)
            }
            val saved = Saver.save(this, file, task.folder, saveProgress(id))
            val size = file.length()
            val actual = readActual(id, task.audioOnly)
            val sec = (System.currentTimeMillis() - (DownloadRepo.get(id)?.startedAt ?: System.currentTimeMillis())) / 1000
            AppLog.i(TAG, "Готово за ${DownloadService.durationText(sec)}: ${saved.path} (${Formats.sizeText(size)})")

            DownloadRepo.update(id) {
                it.copy(
                    status = Status.DONE, stage = Stage.FINISHED, progress = 100f, partProgress = 100f,
                    message = doneMessage(it, actual),
                    actual = actual ?: it.actual,
                    fileSize = size, finishedAt = System.currentTimeMillis(),
                    resultUri = saved.uri.toString(), mime = saved.mime, savedPath = saved.path,
                    speed = "", speedBps = 0, eta = 0,
                    // добавлено списком ссылок — название узнаём только из готового файла
                    title = if (it.title == it.url) titleFromFile(file) else it.title,
                )
            }
            dir.deleteRecursively()
            DownloadRepo.cookieFile(id).delete()
            netRetries.remove(id)
            if (isYt && client != Prefs.ytClient) {
                AppLog.i(TAG, "Запоминаю рабочий клиент YouTube: ${client.ifEmpty { "по умолчанию" }}")
                Prefs.ytClient = client
            }
            DownloadRepo.get(id)?.let { Notifications.done(this, it, true) }
        } catch (e: Throwable) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            if (stoppedByUser(id)) return
            val raw = e.message ?: ""
            Engine.logWarnings(TAG, raw)
            val errText = YtErrors.errorPart(raw)
            if (useAria && errText.contains("aria2c", true)) {
                // aria2c не справился — повторяем тем же заданием через стандартный загрузчик
                AppLog.w(TAG, "aria2c ошибся (${e.message?.lineSequence()?.lastOrNull { it.isNotBlank() }}), повторяю стандартным загрузчиком")
                DownloadRepo.update(id) { it.copy(message = str(R.string.xb_retry_native), stage = Stage.CONNECTING, progress = 0f, partProgress = 0f) }
                tracks.remove(id)
                dir.deleteRecursively()
                return runTask(task, forceNative = true, afterUpdate = afterUpdate, noInfoJson = noInfoJson, clientIdx = clientIdx)
            }
            if (infoFile != null) {
                // ссылки в сохранённом JSON могли устареть — пробуем с полным анализом
                AppLog.w(TAG, "Быстрый старт не удался, повторяю с полным анализом: ${e.message?.lineSequence()?.lastOrNull { it.isNotBlank() }}")
                DownloadRepo.update(id) { it.copy(message = str(R.string.xb_retry), stage = Stage.CONNECTING, progress = 0f, partProgress = 0f) }
                tracks.remove(id)
                return runTask(task, forceNative = forceNative, afterUpdate = afterUpdate, noInfoJson = true, clientIdx = clientIdx)
            }
            // 5.15: видео по ссылке нет — может, это файл (по заголовкам ответа) или страница с картинкой
            if (!isYt && task.section == null && YtErrors.isNoVideo(errText)) {
                val alt = runCatching { fileOrImage(task) }
                    .onFailure { AppLog.w(TAG, "Не вышло проверить ссылку как файл: ${it.message}") }.getOrNull()
                if (alt != null) {
                    tracks.remove(id)
                    dir.deleteRecursively(); dir.mkdirs()
                    return runTask(alt)
                }
            }
            // субтитры не скачались (чаще всего HTTP 429) — видео важнее: повтор без них (D7)
            if ("unable to download video subtitles" in errText.lowercase() && !task.noSubs && !task.audioOnly) {
                AppLog.w(TAG, "Субтитры не скачались — повторяю без них: ${YtErrors.lastError(raw)}")
                DownloadRepo.update(id) {
                    if (it.status != Status.RUNNING) it
                    else it.copy(noSubs = true, message = str(R.string.xb_no_subs_retry), stage = Stage.CONNECTING)
                }
                tracks.remove(id)
                val again = DownloadRepo.get(id)?.takeIf { it.status == Status.RUNNING } ?: return
                return runTask(again, forceNative, afterUpdate, noInfoJson, clientIdx)
            }
            // «Формат недоступен» — не блокировка, а неподходящий селектор (D8): смена клиента и
            // обновление движка не помогут. Повтор с мягким селектором, итоговое качество — в карточке
            if ("requested format is not available" in errText.lowercase()) {
                val soft = if (task.audioOnly) "ba/b" else "bv*+ba/b"
                if (task.selector != soft) {
                    AppLog.w(TAG, "Выбранного формата нет — повторяю с лучшим доступным ($soft)")
                    DownloadRepo.update(id) {
                        if (it.status != Status.RUNNING) it
                        else it.copy(selector = soft, quality = it.quality + str(R.string.xb_quality_fallback),
                            message = str(R.string.xb_best_available_retry), stage = Stage.CONNECTING,
                            progress = 0f, partProgress = 0f)
                    }
                    tracks.remove(id)
                    val again = DownloadRepo.get(id)?.takeIf { it.status == Status.RUNNING } ?: return
                    return runTask(again, forceNative, afterUpdate, noInfoJson, clientIdx, ipv4)
                }
            }
            val is403 = "HTTP Error 403" in errText || "Sign in to confirm" in errText
            if (is403 && isYt) {
                // 1) yt-dlp давно не обновлялся — обновляем и повторяем тем же клиентом
                val stale = System.currentTimeMillis() - Prefs.lastUpdate > 6 * 60 * 60 * 1000L
                if (!afterUpdate && stale) {
                    AppLog.w(TAG, "403 от YouTube — пробую обновить yt-dlp (${Prefs.ytdlpVersion})")
                    DownloadRepo.update(id) { it.copy(message = str(R.string.xb_updating_ytdlp), stage = Stage.CONNECTING, progress = 0f, partProgress = 0f) }
                    // только если yt-dlp больше ничем не занят: ожидание блокировало бы остальные загрузки
                    if (runCatching { Engine.update(applicationContext, waitMs = 0) }.onFailure { AppLog.w(TAG, "Обновить не удалось: ${it.message}") }.isSuccess) {
                        tracks.remove(id)
                        return runTask(task, forceNative, afterUpdate = true, noInfoJson = true, clientIdx = clientIdx)
                    }
                }
                // 2) YouTube блокирует этот клиент (SABR / PO-token) — пробуем следующий
                if (clientIdx + 1 < clients.size) {
                    val next = clients[clientIdx + 1]
                    AppLog.w(TAG, "403 с клиентом «${client.ifEmpty { "по умолчанию" }}» — пробую «${next.ifEmpty { "по умолчанию" }}»")
                    DownloadRepo.update(id) {
                        it.copy(message = str(R.string.xb_youtube_refused, clientIdx + 2, clients.size),
                            stage = Stage.CONNECTING, progress = 0f, partProgress = 0f)
                    }
                    tracks.remove(id)
                    dir.deleteRecursively(); dir.mkdirs()
                    return runTask(task, forceNative, afterUpdate = true, noInfoJson = true, clientIdx = clientIdx + 1)
                }
            }
            // D14: ссылка со страницы встроенного браузера устарела или привязана к сессии —
            // повтор через адрес самой страницы: yt-dlp найдёт видео заново и возьмёт свежую ссылку
            val gone = "HTTP Error 403" in errText || "HTTP Error 410" in errText || "HTTP Error 401" in errText
            if (gone && !isYt && task.referer != null && task.url != task.referer) {
                AppLog.w(TAG, "Ссылка со страницы отклонена (${YtErrors.lastError(raw).take(120)}) — пробую через адрес страницы")
                DownloadRepo.update(id) {
                    if (it.status != Status.RUNNING) it
                    else it.copy(url = task.referer, message = str(R.string.xb_link_expired),
                        stage = Stage.CONNECTING, progress = 0f, partProgress = 0f)
                }
                tracks.remove(id)
                dir.deleteRecursively(); dir.mkdirs()
                val again = DownloadRepo.get(id)?.takeIf { it.status == Status.RUNNING } ?: return
                return runTask(again, forceNative, afterUpdate, noInfoJson = true, clientIdx = clientIdx, ipv4 = ipv4)
            }
            // обрыв сети: недокачанное сохраняется, загрузка ждёт сеть и продолжается сама
            if (isNetworkError(raw) && networkRetry(task, raw, ipv4) { again, v4 ->
                    runTask(again, forceNative, afterUpdate, noInfoJson = true, clientIdx = clientIdx, ipv4 = v4)
                }) return
            netRetries.remove(id)
            AppLog.e(TAG, "Ошибка загрузки «${task.title}»: ${YtErrors.lastError(raw.ifEmpty { e.toString() })}", e)
            fail(task, humanError(raw.ifEmpty { e.toString() }), raw.ifEmpty { e.toString() })
        } finally {
            tracks.remove(id)
            resultFile.delete()
            if (DownloadRepo.get(id)?.status == Status.CANCELED) dir.deleteRecursively()
        }
    }

    /**
     * Обрыв сети (общий для yt-dlp, файлов и субтитров): сети нет — задача ждёт её в очереди,
     * сеть есть — повтор через паузу 3, 6, 9… с. Повторные таймауты — дальше через IPv4.
     * false — повторы кончились, пора показать ошибку.
     */
    private suspend fun networkRetry(
        task: DownloadTask, raw: String, ipv4: Boolean, again: suspend (DownloadTask, Boolean) -> Unit,
    ): Boolean {
        val id = task.id
        val n = (netRetries[id] ?: 0) + 1
        if (n > 5 && NetworkGate.allowed()) return false
        netRetries[id] = n
        val last = YtErrors.lastError(raw).take(200)
        val reason = NetworkGate.waitReason()
        if (reason != null) {
            // сети нет — в очередь; воркер дождётся сети и продолжит с того же места
            AppLog.w(TAG, "Сетевая ошибка ($n): $last — $reason")
            DownloadRepo.update(id) {
                if (it.status != Status.RUNNING) it
                else it.copy(status = Status.QUEUED, stage = Stage.WAITING, message = reason,
                    wait = NetworkGate.waitKind(), speed = "", speedBps = 0, eta = 0)
            }
            return true
        }
        // сеть есть — пауза перед повтором, чтобы не долбить сайт; поток воркера не блокируется,
        // а пауза или отмена во время ожидания срабатывают сразу
        val waitSec = n * 3
        val hint = if (NetworkGate.noInternet()) str(R.string.xb_net_no_internet) else str(R.string.xb_net_disconnected)
        val useIpv4 = ipv4 || (n >= 2 && !Prefs.forceIpv4 && "timed out" in YtErrors.errorPart(raw).lowercase())
        if (useIpv4 && !ipv4) AppLog.i(TAG, "Повторные таймауты — следующая попытка через IPv4")
        AppLog.w(TAG, "Сетевая ошибка ($n): $last — повтор через $waitSec с")
        DownloadRepo.update(id) {
            if (it.status != Status.RUNNING) it
            else it.copy(stage = Stage.WAITING, message = str(R.string.xb_retry_in, waitSec, hint), speed = "", speedBps = 0, eta = 0)
        }
        tracks.remove(id)
        if (!stillRunningAfter(id, waitSec * 1000L)) return true
        val t = DownloadRepo.get(id)?.takeIf { it.status == Status.RUNNING } ?: return true
        DownloadRepo.update(id) { if (it.status == Status.RUNNING) it.copy(stage = Stage.CONNECTING, message = str(R.string.dl_podklyuchenie)) else it }
        again(t, useIpv4)
        return true
    }

    // ---------- 5.15: файлы по прямой ссылке ----------

    /** Заголовки, с которыми сайт отдаёт файл: UA и cookies встроенного браузера, страница-источник. */
    private fun fileHeaders(task: DownloadTask): Map<String, String> = buildMap {
        put("User-Agent", task.userAgent ?: BROWSER_UA)
        task.referer?.takeIf { it != task.url }?.let { put("Referer", it) }
        DownloadRepo.cookieHeader(task.id)?.let { put("Cookie", it) }
    }

    /** Задача становится загрузкой файла: ссылка оказалась файлом или картинкой со страницы. */
    private fun toFileTask(
        task: DownloadTask, url: String = task.url, referer: String? = task.referer, thumb: String? = task.thumbnail,
        name: String, mime: String? = null, title: String? = null,
    ): DownloadTask? {
        DownloadRepo.update(task.id) {
            if (it.status != Status.RUNNING) it
            else it.copy(
                job = "file", url = url, referer = referer, thumbnail = thumb ?: it.thumbnail, selector = "", audioOnly = false,
                quality = FileProbe.qualityLabel(name, mime), section = null,
                // добавлено списком ссылок — названия ещё нет: имя файла или заголовок страницы
                title = if (it.title == it.url || it.title.isBlank()) title ?: name else it.title,
                stage = Stage.CONNECTING, message = str(R.string.dl_podklyuchenie), progress = 0f, partProgress = 0f,
            )
        }
        return DownloadRepo.get(task.id)?.takeIf { it.status == Status.RUNNING }
    }

    /** Ссылка без видео: файл (по заголовкам ответа) или главная картинка страницы; null — ни то ни другое. */
    private fun fileOrImage(task: DownloadTask): DownloadTask? {
        val rf = FileProbe.probeCached(task.url, fileHeaders(task))
        if (rf.kind == FileKind.FILE) {
            AppLog.i(TAG, "Ссылка — файл, а не видео: ${rf.name} (${rf.mime ?: "тип неизвестен"})")
            return toFileTask(task, name = rf.name, mime = rf.mime)
        }
        if (rf.kind != FileKind.PAGE) return null
        val page = PageImages.fetch(task.url, task.userAgent) ?: return null
        val img = page.images.firstOrNull() ?: return null
        AppLog.i(TAG, "На странице нет видео — качаю главную картинку: ${img.take(200)}")
        return toFileTask(task, url = img, referer = task.url, thumb = img, name = FileProbe.nameFromUrl(img), title = page.title)
    }

    /**
     * Файл по прямой ссылке (архив, документ, картинка, APK…): без yt-dlp, с докачкой после паузы
     * и обрыва; большие файлы — в несколько соединений (как aria2c у видео).
     */
    private suspend fun runFile(task: DownloadTask, dir: File, refreshProbe: Boolean = false) {
        val id = task.id
        val headers = fileHeaders(task)
        var redirected = false
        try {
            DownloadRepo.update(id) {
                if (it.status == Status.RUNNING) it.copy(stage = Stage.CONNECTING, message = str(R.string.dl_podklyuchenie), part = 1, parts = 1) else it
            }
            val proxy = NetProxy.endpoint()
            val rf = FileProbe.probeCached(task.url, headers, refresh = refreshProbe || id in netRetries.keys, endpoint = proxy)
            if (stoppedByUser(id)) return
            if (rf.kind == FileKind.PAGE) {
                AppLog.w(TAG, "Вместо файла сайт отдал страницу: ${rf.mime} ${rf.url.take(200)}")
                fail(task, str(R.string.file_err_page), "Content-Type: ${rf.mime} ${rf.url}")
                return
            }
            val name = fileName(task, rf)
            val out = File(dir, name)
            val have = File(out.path + ".part").length()
            val free = runCatching { StatFs(cacheDir.absolutePath).availableBytes }.getOrDefault(Long.MAX_VALUE)
            val need = requiredSpace(rf.size, have)
            if (rf.size > 0 && free < need) {
                AppLog.w(TAG, "Мало места для файла: нужно ${Formats.bytes(need)}, свободно ${Formats.bytes(free)}")
                fail(task, noSpaceText(need, free), "free=$free need=$need size=${rf.size}")
                return
            }
            val conns = Prefs.connections.coerceIn(1, FileDownloader.MAX_CONNECTIONS)
            AppLog.i(TAG, "Файл: $name, " + (if (rf.size > 0) Formats.sizeText(rf.size) else "размер неизвестен") +
                (if (rf.ranges) ", докачка есть" else ", без докачки") + (if (have > 0) ", уже есть ${Formats.sizeText(have)}" else "") +
                (if (rf.ranges && rf.size >= FileDownloader.SPLIT_MIN && conns > 1) ", соединений до $conns" else ""))
            DownloadRepo.update(id) {
                if (it.status != Status.RUNNING) it
                else it.copy(
                    title = if (it.title == it.url || it.title.isBlank()) name else it.title,
                    quality = if (it.quality.isBlank()) FileProbe.qualityLabel(name, rf.mime) else it.quality,
                    expectedSize = if (rf.size > 0) rf.size else it.expectedSize, total = rf.size.coerceAtLeast(0),
                    stage = Stage.VIDEO, message = str(R.string.xb_downloading_file),
                )
            }
            var lastUi = 0L
            var mark = -1L
            var markAt = 0L
            var bps = 0.0
            val progressLock = Any()
            var lastBytes = -1L
            var lastDataAt = android.os.SystemClock.elapsedRealtime()
            val d = FileDownloader(
                out, FileProbe.headersFor(rf.url, task.url, headers), conns,
                bufferSize = Prefs.fileBufferBytes, endpoint = proxy,
            ) progress@{ done, total, used ->
                synchronized(progressLock) {
                    val now = android.os.SystemClock.elapsedRealtime()
                    if (done != lastBytes) {
                        if (done < lastBytes || now - lastDataAt >= FILE_STALL_MS) {
                            mark = -1
                            bps = 0.0
                            lastUi = 0
                        }
                        lastBytes = done
                        lastDataAt = now
                    }
                    if (mark < 0) { mark = done; markAt = now }
                    if (now - markAt >= 1000) {
                        val inst = (done - mark) * 1000.0 / (now - markAt)
                        bps = if (bps <= 0.0) inst else bps * 0.7 + inst * 0.3
                        mark = done; markAt = now
                    }
                    if (used > 0 && now - lastUi < UI_INTERVAL && (total <= 0 || done < total)) return@progress
                    lastUi = now
                    val pct = if (total > 0) (done * 100f / total).coerceIn(0f, 99f) else 0f
                    val speed = if (used > 0) bps.toLong().coerceAtLeast(0) else 0L
                    DownloadRepo.update(id) {
                        if (it.status != Status.RUNNING) it
                        else it.copy(
                            stage = Stage.VIDEO, part = 1, parts = 1, progress = pct, partProgress = pct,
                            downloaded = done, total = if (total > 0) total else 0, speedBps = speed, speed = speedText(speed),
                            eta = if (speed > 0 && total > done) (total - done) / speed else 0, connections = used,
                            message = str(R.string.xb_downloading_file),
                        )
                    }
                }
            }
            FileTransfers.register(id, d)
            val idleProgress = scope.launch {
                while (isActive) {
                    delay(1000)
                    synchronized(progressLock) {
                        val now = android.os.SystemClock.elapsedRealtime()
                        if (now - lastDataAt >= FILE_STALL_MS && bps > 0) {
                            mark = -1
                            bps = 0.0
                            DownloadRepo.update(id) {
                                if (it.status == Status.RUNNING && it.stage == Stage.VIDEO)
                                    it.copy(speed = "", speedBps = 0, eta = 0) else it
                            }
                        }
                    }
                }
            }
            try {
                // пауза или отмена между проверкой и регистрацией — не начинаем
                if (stoppedByUser(id)) return
                redirected = rf.url != FileProbe.normalize(task.url)
                d.run(rf)
            } finally {
                idleProgress.cancel()
                FileTransfers.unregister(id, d)
            }
            if (stoppedByUser(id)) return
            DownloadRepo.update(id) {
                it.copy(stage = Stage.SAVING, message = str(R.string.xb_saving), partProgress = 0f,
                    speed = "", speedBps = 0, eta = 0, connections = 0)
            }
            if (rf.isImage) ThumbCache.fromImageFile(id, out)
            val saved = Saver.save(this, out, task.folder, saveProgress(id))
            val size = out.length()
            val sec = (System.currentTimeMillis() - (DownloadRepo.get(id)?.startedAt ?: System.currentTimeMillis())) / 1000
            AppLog.i(TAG, "Готово за ${durationText(sec)}: ${saved.path} (${Formats.sizeText(size)})")
            DownloadRepo.update(id) {
                it.copy(
                    status = Status.DONE, stage = Stage.FINISHED, progress = 100f, partProgress = 100f, message = str(R.string.adapter_gotovo),
                    fileSize = size, downloaded = size, total = size, finishedAt = System.currentTimeMillis(),
                    resultUri = saved.uri.toString(), mime = saved.mime, savedPath = saved.path,
                    speed = "", speedBps = 0, eta = 0, connections = 0,
                )
            }
            dir.deleteRecursively()
            DownloadRepo.cookieFile(id).delete()
            netRetries.remove(id)
            DownloadRepo.get(id)?.let { Notifications.done(this, it, true) }
        } catch (e: Throwable) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            if (stoppedByUser(id)) return
            if (!refreshProbe && redirected && e is HttpStatusException && e.code in setOf(401, 403, 404, 410)) {
                return runFile(task, dir, refreshProbe = true)
            }
            val raw = e.toString()
            val msg = e.message.orEmpty()
            if ("ENOSPC" in msg || "No space left" in msg) {
                AppLog.e(TAG, "Нет места для файла «${task.title}»", e)
                fail(task, str(R.string.file_err_space), raw)
                return
            }
            val net = e is java.io.IOException && e !is NetProxy.InvalidConfiguration &&
                e !is HttpStatusException && e !is FileDownloader.Incomplete &&
                e !is javax.net.ssl.SSLHandshakeException && e !is java.net.MalformedURLException
            if (net && networkRetry(task, raw, ipv4 = false) { again, _ -> runFile(again, dir) }) return
            netRetries.remove(id)
            AppLog.e(TAG, "Файл «${task.title}» не скачался: $raw", e)
            val text = when (val res = FileErrors.textFor(e)) {
                null -> str(R.string.file_err_other, msg.lineSequence().firstOrNull().orEmpty().ifEmpty { e.javaClass.simpleName })
                R.string.file_err_http -> str(res, (e as? HttpStatusException)?.code ?: 0)
                else -> str(res)
            }
            fail(task, text, raw)
        }
    }

    /** Имя файла: название задачи с расширением файла, иначе имя от сайта. */
    private fun fileName(task: DownloadTask, rf: RemoteFile): String {
        val ext = rf.ext
        val title = task.title.trim()
        val raw = when {
            title.isEmpty() || title == task.url || title.startsWith("http://") || title.startsWith("https://") -> rf.name
            ext.isEmpty() || FileProbe.extOf(title) == ext -> title
            else -> "$title.$ext"
        }
        return (task.prefix.orEmpty() + raw).let { FileProbe.sanitize(it) }.ifEmpty { rf.name.ifEmpty { "file" } }
    }

    // ---------- 5.15: субтитры отдельно от видео ----------

    /** Субтитры видео — файлом .srt или сплошным текстом .txt; само видео не качается. */
    private suspend fun runSubs(task: DownloadTask, dir: File, clientIdx: Int, ipv4: Boolean) {
        val id = task.id
        val sel = Subtitles.parseSelector(task.selector)
        if (sel == null) { fail(task, str(R.string.subs_err_none), "selector=${task.selector}"); return }
        val isYt = task.platform == "YouTube"
        val clients = Engine.ytClientOrder()
        val client = if (isYt) clients.getOrElse(clientIdx) { "" } else ""
        try {
            DownloadRepo.update(id) {
                if (it.status != Status.RUNNING) it
                else it.copy(stage = Stage.VIDEO, part = 1, parts = 1, progress = 0f, partProgress = 0f, message = str(R.string.xb_downloading_subs))
            }
            dir.listFiles()?.forEach { it.deleteRecursively() }
            val proxy = NetProxy.endpoint()
            val infoFile = if (clientIdx == 0) InfoFetcher.infoFile(task.infoJson, proxy) else null
            val req = (if (infoFile != null) YoutubeDLRequest(emptyList<String>()) else YoutubeDLRequest(task.url)).apply {
                if (infoFile != null) addOption("--load-info-json", infoFile.absolutePath)
                addOption("--skip-download")
                addOption(if (sel.auto) "--write-auto-subs" else "--write-subs")
                addOption("--sub-langs", Subtitles.langPattern(sel.lang))
                addOption("--sub-format", "vtt/srt/best")
                addOption("-o", dir.absolutePath + "/subs.%(ext)s")
                addOption("--no-playlist")
                addOption("--socket-timeout", "20")
                if (isYt) addOption("--extractor-args", Engine.ytExtractorArgs(client))
                if (ipv4 && !Prefs.forceIpv4) addOption("--force-ipv4")
                task.referer?.let { addOption("--referer", it) }
                Engine.applyCommon(this, proxy = proxy)
            }
            val resp = Engine.execute(req, processId = id)
            Engine.logWarnings(TAG, resp.err)
            if (stoppedByUser(id)) return
            val got = dir.listFiles()?.filter { it.isFile && it.name.startsWith("subs.") && it.length() > 0 && !it.name.endsWith(".part") }
                ?.maxByOrNull { it.length() }
            if (got == null) {
                AppLog.w(TAG, "Субтитров «${sel.lang}» нет: ${YtErrors.warnings(resp.err).lastOrNull().orEmpty()}")
                val busy = "429" in resp.err
                fail(task, str(if (busy) R.string.subs_err_429 else R.string.subs_err_none), resp.err.ifEmpty { "no subtitle file" })
                return
            }
            DownloadRepo.update(id) { if (it.status == Status.RUNNING) it.copy(stage = Stage.POSTPROCESS, progress = 60f, message = str(R.string.adapter_obrabotka)) else it }
            val ext = got.extension.lowercase()
            val text = if (ext == "vtt" || ext == "srt") got.readText()
            else {
                // ttml, srv3, ass… — ffmpeg переводит в SRT
                val conv = File(dir, "conv.srt")
                FFmpegTool.run(this, id, listOf("-hide_banner", "-y", "-i", got.absolutePath, conv.absolutePath), 0) { }
                conv.readText()
            }
            var cues = Subtitles.parse(text)
            if (sel.auto) cues = Subtitles.dedupeRolling(cues)
            if (cues.isEmpty()) { fail(task, str(R.string.subs_err_empty), "empty: ${got.name}"); return }
            val base = FileProbe.sanitize(task.title.ifBlank { "subtitles" }, 150)
            val code = sel.lang.removeSuffix("-orig")
            val outFile = if (task.job == "text") File(dir, "$base.$code.txt").apply { writeText(Subtitles.toText(cues)) }
            else File(dir, "$base.$code.srt").apply { writeText(Subtitles.toSrt(cues)) }
            DownloadRepo.update(id) { it.copy(stage = Stage.SAVING, message = str(R.string.xb_saving), partProgress = 0f) }
            val saved = Saver.save(this, outFile, task.folder, saveProgress(id))
            AppLog.i(TAG, "Субтитры готовы: ${saved.path} (${cues.size} реплик)")
            DownloadRepo.update(id) {
                it.copy(
                    status = Status.DONE, stage = Stage.FINISHED, progress = 100f, partProgress = 100f, message = str(R.string.adapter_gotovo),
                    fileSize = outFile.length(), finishedAt = System.currentTimeMillis(),
                    resultUri = saved.uri.toString(), mime = saved.mime, savedPath = saved.path,
                )
            }
            dir.deleteRecursively()
            DownloadRepo.cookieFile(id).delete()
            netRetries.remove(id)
            DownloadRepo.get(id)?.let { Notifications.done(this, it, true) }
        } catch (e: Throwable) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            if (stoppedByUser(id)) return
            val raw = e.message ?: e.toString()
            Engine.logWarnings(TAG, raw)
            val errText = YtErrors.errorPart(raw)
            // YouTube отказал этому клиенту — следующий, как у видео
            if (isYt && ("HTTP Error 403" in errText || "Sign in to confirm" in errText) && clientIdx + 1 < clients.size) {
                AppLog.w(TAG, "Субтитры: 403 с клиентом «${client.ifEmpty { "по умолчанию" }}» — пробую следующий")
                return runSubs(DownloadRepo.get(id)?.takeIf { it.status == Status.RUNNING } ?: return, dir, clientIdx + 1, ipv4)
            }
            if (isNetworkError(raw) && networkRetry(task, raw, ipv4) { again, v4 -> runSubs(again, dir, clientIdx, v4) }) return
            netRetries.remove(id)
            AppLog.e(TAG, "Субтитры «${task.title}» не скачались: ${YtErrors.lastError(raw)}", e)
            fail(task, if ("429" in errText) str(R.string.subs_err_429) else humanError(raw), raw)
        }
    }

    /** Конвертация в MP3/M4A или обрезка готового файла через ffmpeg. */
    private fun runJob(task: DownloadTask, dir: File) {
        val id = task.id
        try {
            DownloadRepo.update(id) { it.copy(stage = Stage.CONNECTING, message = str(R.string.xb_preparing_file), progress = 0f) }
            val src = Uri.parse(task.url)
            val name = (task.title.ifBlank { "file" }).replace(Regex("[\\\\/:*?\"<>|%]"), "_").take(100)
            val srcExt = sourceName(src).substringAfterLast('.', "").lowercase().takeIf { it.length in 2..4 } ?: "mp4"
            // 5.15: файл, присланный в приложение («Поделиться»), уже лежит у нас — без второй копии
            val local = if (src.scheme == "file" || src.scheme == null) File(src.path ?: task.url) else null
            if (local != null && !local.isFile) { fail(task, str(R.string.job_err_source), "missing: $local"); return }
            val input = local ?: File(dir, "source.$srcExt")
            if (local == null && (!input.exists() || input.length() == 0L)) {
                val inp = try {
                    contentResolver.openInputStream(src)
                } catch (e: Exception) {
                    // файл удалили, переместили или доступ к нему отозван
                    AppLog.w(TAG, "Исходный файл недоступен: ${e.message}")
                    null
                }
                if (inp == null) { fail(task, str(R.string.job_err_source), "no access: $src"); return }
                val pending = File(dir, "input.$srcExt.copying")
                try {
                    inp.use { i -> pending.outputStream().use { i.copyTo(it, 4 shl 20) } }
                    if (!pending.renameTo(input)) error(str(R.string.xb_source_prepare_failed))
                } finally {
                    pending.delete()
                }
            }
            val job = task.job!!
            val trim = task.section?.let { sectionBounds(it) }
            val height = if (job == "compress") task.selector.toIntOrNull()?.takeIf { it in 144..2160 } ?: 720 else 0
            val suffix = when {
                trim != null -> " (${durationText(trim.first).ifEmpty { "0:00" }}–${durationText(trim.second)})"
                job == "compress" -> " (${height}p)"
                else -> ""
            }
            val out = File(dir, "$name$suffix.${FFmpegTool.outExt(job, input.name)}")
            if (out.absolutePath == input.absolutePath) error(str(R.string.xb_same_result_name))
            DownloadRepo.update(id) {
                it.copy(stage = Stage.POSTPROCESS, message = when (job) {
                    "trim" -> str(R.string.xb_trimming)
                    "compress" -> str(R.string.xb_compressing, height)
                    else -> str(R.string.xb_converting, job.uppercase())
                })
            }
            val hint = trim?.let { it.second - it.first } ?: 0L
            var lastUi = 0L
            // обложку переносим, только если она есть в исходнике как картинка, а не кадр видео
            val cover = if (job == "mp3" || job == "m4a") FFmpegTool.coverStream(this, input) else null
            val onPct: (Float) -> Unit = { pct ->
                val now = System.currentTimeMillis()
                if (now - lastUi > 400) {
                    lastUi = now
                    DownloadRepo.update(id) { it.copy(progress = pct, partProgress = pct) }
                }
            }
            try {
                FFmpegTool.run(this, id, FFmpegTool.args(job, input, out, trim, cover, height), hint, onPct)
            } catch (e: Exception) {
                if (job != "compress" || stoppedByUser(id) || "libx264" !in e.message.orEmpty()) throw e
                AppLog.w(TAG, "В ffmpeg нет x264 — сжимаю кодером MPEG-4")
                FFmpegTool.run(this, id, FFmpegTool.args(job, input, out, trim, cover, height, encoder = "mpeg4"), hint, onPct)
            }
            if (stoppedByUser(id)) return
            if (!out.exists() || out.length() == 0L) error(str(R.string.xb_ffmpeg_no_output))
            DownloadRepo.update(id) { it.copy(stage = Stage.SAVING, message = str(R.string.xb_saving), partProgress = 0f) }
            val saved = Saver.save(this, out, task.folder, saveProgress(id))
            AppLog.i(TAG, "Готово: ${saved.path} (${Formats.sizeText(out.length())})")
            // сжатие, которое не уменьшило файл (видео и так маленькое), — честно об этом
            val notSmaller = job == "compress" && out.length() >= input.length()
            if (job == "compress") AppLog.i(TAG, "Сжатие: ${Formats.sizeText(input.length())} → ${Formats.sizeText(out.length())}")
            DownloadRepo.update(id) {
                it.copy(
                    status = Status.DONE, stage = Stage.FINISHED, progress = 100f, partProgress = 100f,
                    message = if (notSmaller) str(R.string.xb_done_not_smaller) else str(R.string.adapter_gotovo),
                    fileSize = out.length(), finishedAt = System.currentTimeMillis(),
                    resultUri = saved.uri.toString(), mime = saved.mime, savedPath = saved.path,
                )
            }
            dir.deleteRecursively()
            // копия присланного файла больше не нужна
            if (local != null && LocalFiles.isIncoming(this, local)) local.delete()
            DownloadRepo.get(id)?.let { Notifications.done(this, it, true) }
        } catch (e: Throwable) {
            if (stoppedByUser(id)) return
            AppLog.e(TAG, "Обработка «${task.title}» не удалась", e)
            fail(task, str(R.string.xb_process_failed, e.message?.lineSequence()?.firstOrNull() ?: e.toString()), e.message ?: e.toString())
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

    /** Ждёт [ms]; false — задачу за это время остановили (пауза, отмена, возврат в очередь). */
    private suspend fun stillRunningAfter(id: String, ms: Long): Boolean =
        withTimeoutOrNull(ms) {
            DownloadRepo.tasks.first { l -> l.find { it.id == id }?.status != Status.RUNNING }
        } == null

    private var netWatcher: Job? = null

    /**
     * Пропала сеть (или осталась только мобильная при «Только по Wi-Fi») — идущие загрузки встают
     * в очередь. Не сразу (D4): если сеть вернулась за несколько секунд, ничего не трогаем —
     * yt-dlp и aria2c сами переживают короткий обрыв (--retries, --max-tries).
     */
    @OptIn(FlowPreview::class)
    private fun watchNetwork() {
        if (netWatcher?.isActive == true) return
        netWatcher = scope.launch {
            NetworkGate.state
                .debounce { n -> NetworkGate.stopDelay(n) }
                .collect { n ->
                    val reason = NetworkGate.waitReason(n) ?: return@collect
                    // конвертация и обрезка готового файла сеть не используют
                    DownloadRepo.tasks.value.filter {
                        it.status == Status.RUNNING && it.stage != Stage.SAVING && !NetworkGate.allowedFor(it, n)
                    }.forEach {
                        AppLog.w(TAG, "$reason: «${it.title}» ждёт")
                        DownloadRepo.requeue(it.id, reason, NetworkGate.waitKind(n))
                    }
                }
        }
    }

    /** Сколько раз загрузка уже вставала в очередь из-за сетевой ошибки. */
    private val netRetries = ConcurrentHashMap<String, Int>()

    private fun isNetworkError(raw: String): Boolean = YtErrors.isNetworkError(raw)

    private fun fail(task: DownloadTask, msg: String, raw: String) {
        DownloadRepo.update(task.id) {
            it.copy(status = Status.ERROR, message = msg, error = raw, speed = "", speedBps = 0, eta = 0,
                finishedAt = System.currentTimeMillis())
        }
        DownloadRepo.get(task.id)?.let { Notifications.done(this, it, false) }
    }

    private fun buildRequest(
        task: DownloadTask, dir: File, useAria: Boolean, conns: Int, infoFile: File?, client: String, resultFile: File,
        ipv4: Boolean, proxy: NetProxy.Endpoint?,
    ) = (if (infoFile != null) YoutubeDLRequest(emptyList<String>()) else YoutubeDLRequest(task.url)).apply {
        if (infoFile != null) addOption("--load-info-json", infoFile.absolutePath)
        // точный путь готового файла (после склейки и всех обработок); в отличие от --print
        // не включает тихий режим, поэтому строки прогресса продолжают приходить
        // у опции два аргумента, поэтому она передаётся целиком как отдельные команды
        addCommands(listOf("--print-to-file", "after_move:filepath", resultFile.absolutePath.replace("%", "%%")))
        // что скачалось на самом деле — для карточки («1080p · H.264 · AAC»)
        addCommands(listOf("--print-to-file", "after_move:%(height)s|%(vcodec)s|%(acodec)s",
            DownloadRepo.formatInfoFile(task.id).absolutePath.replace("%", "%%")))
        if (ipv4 && !Prefs.forceIpv4) addOption("--force-ipv4")
        if (task.platform == "YouTube") addOption("--extractor-args", Engine.ytExtractorArgs(client))
        addOption("-f", task.selector)
        // видео со страницы во встроенном браузере: сайт отдаёт поток только «своим»
        task.referer?.let {
            addOption("--referer", it)
            // D14: тот же UA и cookies, что у WebView, — CDN часто привязывает ссылку к сессии
            addOption("--add-header", "User-Agent:" + (task.userAgent ?: BROWSER_UA))
            DownloadRepo.cookieHeader(task.id)?.let { c -> addOption("--add-header", "Cookie:$c") }
            // повтор через адрес страницы: на ней может быть несколько роликов — берём первый
            if (task.url == it) addOption("--playlist-items", "1")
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
            if (proxy?.proxy?.type() == java.net.Proxy.Type.SOCKS) {
                error(str(R.string.pref_proxy_socks_section))
            }
            // фрагмент вырезает только ffmpeg — никаких других загрузчиков, иначе скачается всё видео
            addOption("--download-sections", it)
            addOption("--downloader", "ffmpeg")
            // «Точно» — с перекодированием (долго, греет телефон); по умолчанию — по ключевым кадрам
            if (task.preciseCut) addOption("--force-keyframes-at-cuts")
        }
        addOption("--newline")
        // строка прогресса не чаще двух раз в секунду: меньше работы Python и разбора вывода
        if (Engine.atLeast("2024.08.01")) addOption("--progress-delta", "0.5")
        // --- скорость ---
        addOption("-N", Prefs.fragments.toString())          // параллельные фрагменты (HLS/DASH: Twitch и др.)
        addOption("--buffer-size", Prefs.nativeBuffer)
        if (task.section != null) {
            // для фрагмента скорость задаёт ffmpeg
        } else if (useAria) {
            // обычные файлы (YouTube и т.п.) — aria2c в N соединений; потоки HLS/DASH — встроенный загрузчик с -N
            addOption("--downloader", "libaria2c.so")
            addOption("--downloader", "dash,m3u8:native")
            val n = conns
            // -j — число ОДНОВРЕМЕННЫХ ФАЙЛОВ в одном вызове (видео+звук), а не число сплитов.
            // Раньше -j = conns давало до 16×16 соединений и лишнюю конкуренцию за канал.
            val jobs = if (task.audioOnly) 1 else 2
            val piece = Prefs.ariaPieceSize
            addOption(
                "--downloader-args",
                "aria2c:-x $n -s $n -j $jobs -k $piece --min-split-size=$piece --file-allocation=none " +
                    "--summary-interval=1 --console-log-level=warn --max-tries=${(Prefs.retries.toLong() + 1).coerceAtMost(Int.MAX_VALUE.toLong())} --retry-wait=2 " +
                    "--connect-timeout=15 --timeout=30 --optimize-concurrent-downloads=true"
            )
        } else {
            // кусками по 10 МБ — YouTube не режет скорость одиночному соединению
            addOption("--http-chunk-size", if (Prefs.turbo) "16M" else "10M")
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
            if (Prefs.subtitles && !task.noSubs) {
                addOption("--write-subs")
                addOption("--sub-langs", Prefs.subLangs)
                addOption("--embed-subs")
                // YouTube отвечает 429 на частые запросы субтитров — пауза в секунду между языками (D7)
                if (task.platform == "YouTube" && !Prefs.turbo) addOption("--sleep-subtitles", "1")
            }
        }
        if (Prefs.embedThumbnail && !(task.audioOnly && Prefs.audioFormat == "opus")) {
            addOption("--embed-thumbnail")
            addOption("--convert-thumbnails", "jpg")
        }
        if (Prefs.embedMetadata) addOption("--embed-metadata")
        if (Prefs.sponsorBlock && task.platform == "YouTube") addOption("--sponsorblock-remove", "sponsor,selfpromo")
        Engine.applyCommon(this, proxy = proxy)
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
            val ids = m.groupValues[1].split('+')
            tr.parts = if (task.audioOnly) 1 else ids.size.coerceIn(1, 2)
            // настоящие доли видео и звука вместо «90 / 10»: размеры форматов из info.json карточки
            if (tr.parts == 2) formatSizes(task.infoJson, ids).take(2).forEachIndexed { i, v -> tr.sizes[i] = v }
            DownloadRepo.update(id) { it.copy(parts = tr.parts) }
            return
        }

        if (l.startsWith("[download] Destination:") || l.contains("[download] Resuming download")) {
            val name = l.substringAfter("Destination:").trim().lowercase()
            if (TEMP_EXT.any { name.endsWith(".$it") }) return  // субтитры/обложка
            if (l.startsWith("[download] Destination:") && name != tr.destination) {
                tr.part = if (tr.destination.isEmpty()) tr.part.coerceAtLeast(1) else (tr.part + 1).coerceAtMost(tr.parts)
                tr.destination = name
                tr.lastPct = 0f
            }
            val stage = stageFor(task, tr)
            DownloadRepo.update(id) {
                it.copy(stage = stage, part = tr.part, parts = tr.parts, partProgress = 0f, message = stage.title,
                    downloaded = tr.received.sum(), total = transferTotal(tr), speed = "", speedBps = 0, eta = 0)
            }
            return
        }

        if (l.startsWith("[download]") && l.endsWith("has already been downloaded")) {
            val name = l.removePrefix("[download]").removeSuffix("has already been downloaded").trim().lowercase()
            if (TEMP_EXT.any { name.endsWith(".$it") }) return
            if (name != tr.destination) {
                tr.part = if (tr.destination.isEmpty()) tr.part.coerceAtLeast(1) else (tr.part + 1).coerceAtMost(tr.parts)
                tr.destination = name
            }
            tr.received[tr.part - 1] = tr.sizes[tr.part - 1]
            tr.lastPct = 100f
            DownloadRepo.update(id) { it.copy(stage = stageFor(task, tr), part = tr.part, partProgress = 100f,
                progress = overall(tr, 100f), downloaded = tr.received.sum(), total = transferTotal(tr),
                speed = "", speedBps = 0, eta = 0) }
            return
        }

        POST_STAGES.entries.firstOrNull { l.startsWith(it.key) }?.let { (_, text) ->
            val stage = if (l.startsWith("[Merger]")) Stage.MERGING else Stage.POSTPROCESS
            DownloadRepo.update(id) {
                it.copy(stage = stage, message = str(text), speed = "", speedBps = 0, eta = 0, connections = 0)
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
                    message = str(R.string.xb_fragment_progress, DownloadService.durationText(t), DownloadService.durationText(len)))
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
            noteSize(tr, total)
            tr.received[tr.part - 1] = done
            val now2 = System.currentTimeMillis()
            if (now2 - tr.lastUi < UI_INTERVAL) return
            tr.lastUi = now2
            val stage = stageFor(task, tr)
            val allEta = overallEta(tr, pct, bps, eta)
            DownloadRepo.update(id) {
                it.copy(
                    stage = stage, part = tr.part, parts = tr.parts, partProgress = pct, progress = overall(tr, pct),
                    total = transferTotal(tr), downloaded = tr.received.sum(), speedBps = bps, speed = speedText(bps), eta = allEta,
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
            // у фрагментных потоков (HLS/DASH) «~» — оценка, она плавает; верим только точному размеру
            if (!l.contains(" of ~")) {
                noteSize(tr, total)
                tr.received[tr.part - 1] = (total * pct / 100).toLong()
            }
            val stage = stageFor(task, tr)
            val bps = parseSpeed(speedTxt)
            val allEta = overallEta(tr, pct, bps, eta)
            DownloadRepo.update(id) {
                it.copy(
                    stage = stage, part = tr.part, parts = tr.parts, connections = 0,
                    partProgress = pct, progress = overall(tr, pct),
                    total = transferTotal(tr), downloaded = tr.received.sum(),
                    speed = speedTxt.replace("iB", str(R.string.xb_unit_b)).replace("B/s", str(R.string.xb_unit_bs)),
                    speedBps = bps, eta = allEta, fragment = frag,
                    message = stage.title,
                )
            }
        } else if (libProgress > 0f) {
            if (tr.part == 0) tr.part = 1
            DownloadRepo.update(id) {
                it.copy(partProgress = libProgress, progress = overall(tr, libProgress),
                    eta = overallEta(tr, libProgress, it.speedBps, libEta), stage = stageFor(task, tr))
            }
        }
    }

    private fun stageFor(task: DownloadTask, tr: Track): Stage = when {
        task.audioOnly -> Stage.AUDIO
        tr.parts >= 2 && tr.part >= 2 -> Stage.AUDIO
        else -> Stage.VIDEO
    }

    /** Общий прогресс по долям частей в байтах; не убывает в пределах попытки. */
    private fun overall(tr: Track, pct: Float): Float {
        val v = overallProgress(tr.parts, tr.part, pct, tr.sizes)
        tr.lastOverall = maxOf(tr.lastOverall, v.coerceAtMost(99f))
        return tr.lastOverall
    }

    /** Точный размер текущей части — из строки прогресса (он надёжнее оценки из info.json). */
    private fun noteSize(tr: Track, total: Long) {
        if (total > 0 && tr.part in 1..tr.parts) tr.sizes[tr.part - 1] = total
    }

    private fun transferTotal(tr: Track): Long =
        if ((0 until tr.parts).all { tr.sizes[it] > 0 }) tr.sizes.sum() else 0

    /** Время до конца всей задачи (видео + звук), а не только текущей части. */
    private fun overallEta(tr: Track, pct: Float, bps: Long, partEta: Long): Long {
        if (tr.parts < 2 || tr.part >= 2) return partEta.coerceAtLeast(0)
        if (bps <= 0 || (pct < 100f && partEta <= 0)) return 0
        val audio = tr.sizes[1].takeIf { it > 0 } ?: return 0
        return partEta.coerceAtLeast(0) + audio / bps
    }

    /** Прогресс копирования в «Загрузки» — для файлов в несколько ГБ это десятки секунд. */
    private fun saveProgress(id: String): (Float) -> Unit {
        var last = 0L
        return { f ->
            val now = System.currentTimeMillis()
            if (now - last >= UI_INTERVAL || f >= 1f) {
                last = now
                val pct = (f * 100).toInt().coerceIn(0, 99)
                DownloadRepo.update(id) { it.copy(message = str(R.string.xb_saving_progress, pct), partProgress = pct.toFloat()) }
            }
        }
    }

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
                    val n = Notifications.summary(this@DownloadService)
                    // после onDestroy уведомление не публикуем — иначе оно «зависло» бы после остановки
                    synchronized(gate) {
                        if (!destroyed) try {
                            NotificationManagerCompat.from(this@DownloadService).notify(Notifications.ID_PROGRESS, n)
                        } catch (_: SecurityException) {
                        }
                    }
                }
                delay(1000)
            }
        }
    }

    private var lockWatcher: Job? = null

    /**
     * D6: wakelock держится, только пока что-то качается. Ожидание сети или Wi-Fi батарею не тратит —
     * процесс разбудит NetworkCallback. Отпускаем через 3 с, чтобы не дёргать его между задачами.
     */
    private fun watchWakeLock() {
        if (lockWatcher?.isActive == true) return
        lockWatcher = scope.launch {
            DownloadRepo.tasks.map { l -> l.any { it.status == Status.RUNNING } }.distinctUntilChanged().collectLatest { running ->
                if (running) acquireWakeLock() else { delay(3_000); releaseWakeLock() }
            }
        }
    }

    @Synchronized
    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        val pm = getSystemService(POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Grabbit:download").apply {
            setReferenceCounted(false)
            acquire(6 * 60 * 60 * 1000L)
        }
    }

    @Synchronized
    private fun releaseWakeLock() {
        runCatching { wakeLock?.takeIf { it.isHeld }?.release() }
    }

    /** Что скачалось на самом деле: «1080p · H.264 · AAC» (из --print-to-file). */
    private fun readActual(id: String, audioOnly: Boolean): String? {
        val f = DownloadRepo.formatInfoFile(id)
        val line = runCatching { f.readLines() }.getOrNull()?.map { it.trim() }?.lastOrNull { it.isNotEmpty() }
        f.delete()
        return line?.let { actualText(it, audioOnly) }
    }

    /**
     * Android 15+: у фоновой синхронизации лимит 6 часов в сутки. Когда он вышел,
     * ставим загрузки на паузу (их можно продолжить) и обязательно останавливаемся.
     */
    override fun onTimeout(startId: Int, fgsType: Int) {
        AppLog.w(TAG, "Система остановила фоновые загрузки (лимит Android на 6 часов) — ставлю на паузу")
        DownloadRepo.pauseAll(reason = str(R.string.xb_background_limit), includeScheduled = false)
        // остановиться нужно за несколько секунд, иначе система завершит приложение с ошибкой
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    /** Единственное место освобождения ресурсов (D3): сюда приходят все пути остановки. */
    override fun onDestroy() {
        synchronized(gate) { destroyed = true }
        ticker?.cancel()
        netWatcher?.cancel()
        lockWatcher?.cancel()
        scope.cancel()
        releaseWakeLock()
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        // если что-то ещё в очереди (сервис убила система) — расписание подхватит
        Scheduler.arm(this)
        super.onDestroy()
    }

    companion object {
        private const val TAG = "Download"
        const val ACTION_PAUSE_ALL = "com.ytloader.PAUSE_ALL"
        const val ACTION_CANCEL_ALL = "com.ytloader.CANCEL_ALL"
        const val ACTION_RETRY = "com.ytloader.RETRY"
        const val ACTION_RESUME_ALL = "com.ytloader.RESUME_ALL"
        const val ACTION_PAUSE = "com.ytloader.PAUSE"
        const val ACTION_CANCEL = "com.ytloader.CANCEL"
        const val ACTION_ALLOW_MOBILE = "com.ytloader.ALLOW_MOBILE"
        const val EXTRA_ID = "id"
        private const val UI_INTERVAL = 350L
        private const val FILE_STALL_MS = 2500L
        private const val MIN_FREE = 200L * 1024 * 1024
        /** Сколько ждать ответа карточки видео, прежде чем анализировать ссылку самой загрузке. */
        private const val CARD_WAIT_MS = 45_000L
        private const val TURBO_CARD_WAIT_MS = 8_000L

        /** Размеры форматов из info.json: файл до 32 МБ, а строка «Downloading N formats» приходит на каждый кусок. */
        private val formatSizeCache = java.util.concurrent.ConcurrentHashMap<String, Pair<Long, List<Long>>>()

        /** Части и склейка или файл и его копия на внутреннем накопителе занимают место одновременно. */
        fun requiredSpace(expected: Long, alreadyHave: Long = 0): Long =
            if (expected <= 0) MIN_FREE else maxOf(
                MIN_FREE,
                (expected * 2.1).toLong().coerceAtMost(Long.MAX_VALUE - MIN_FREE) + MIN_FREE - alreadyHave.coerceAtLeast(0),
            )

        fun noSpaceText(need: Long, free: Long): String =
            str(R.string.xb_no_space, Formats.bytes(need), Formats.bytes(free))

        /** Одновременно показываем только совместимые этапы. Для одного сохранения доступен процент копии. */
        internal fun summaryProgress(running: List<DownloadTask>): Float? {
            val single = running.singleOrNull()
            if (single?.stage == Stage.SAVING) return single.partProgress
            if (single?.isLocalJob == true && single.stage == Stage.POSTPROCESS) return single.progress
            if (running.isEmpty() || running.any {
                    it.stage !in listOf(Stage.VIDEO, Stage.AUDIO) || it.progress <= 0f
                }) return null
            return running.map { it.progress }.average().toFloat()
        }

        /** «1080|avc1.640028|mp4a.40.2» → «1080p · H.264 · AAC» */
        fun actualText(line: String, audioOnly: Boolean): String? {
            val p = line.split('|')
            val h = p.getOrNull(0)?.toIntOrNull()
            val v = p.getOrNull(1).orEmpty().takeUnless { it == "none" || it == "NA" }.orEmpty()
            val a = p.getOrNull(2).orEmpty().lowercase()
            val audio = when {
                a.startsWith("mp4a") || a == "aac" -> "AAC"
                a.startsWith("opus") -> "Opus"
                a.startsWith("mp3") -> "MP3"
                a.startsWith("vorbis") -> "Vorbis"
                a.startsWith("flac") -> "FLAC"
                a.isEmpty() || a == "none" || a == "na" -> null
                else -> a.substringBefore('.')
            }
            val parts = if (audioOnly || v.isEmpty()) listOfNotNull(audio)
                else listOfNotNull(h?.let { "${it}p" }, Engine.codecName(v).takeIf { it != "—" }, audio)
            return parts.joinToString(" · ").ifEmpty { null }
        }

        /** «Готово», «Готово · без субтитров», «Готово · 720p — выбранного качества не было». */
        fun doneMessage(t: DownloadTask, actual: String?): String = buildString {
            append(str(R.string.adapter_gotovo))
            if (t.quality.endsWith(str(R.string.xb_quality_fallback)) && actual != null)
                append(str(R.string.xb_no_quality_suffix, actual.substringBefore(" · ")))
            if (t.noSubs) append(str(R.string.xb_no_subs_suffix))
        }

        /**
         * Общий прогресс задачи из видео и звука. Доли — по размерам частей [sizes] (байты),
         * если оба известны; иначе прежнее приближение «видео ≈ 90%, звук ≈ 10%».
         */
        fun overallProgress(parts: Int, part: Int, pct: Float, sizes: LongArray): Float {
            if (parts < 2) return pct.coerceIn(0f, 100f)
            val v = sizes.getOrElse(0) { 0L }
            val a = sizes.getOrElse(1) { 0L }
            val wv = if (v > 0 && a > 0) (v.toDouble() / (v + a)).toFloat().coerceIn(0.05f, 0.995f) else 0.9f
            val r = if (part <= 1) pct * wv else wv * 100f + pct * (1 - wv)
            return r.coerceIn(0f, 100f)
        }

        /** Размеры форматов «137», «140» из info.json карточки (filesize или filesize_approx); 0 — неизвестно. */
        fun formatSizes(infoJson: String?, ids: List<String>): List<Long> {
            val f = infoJson?.let { File(it) }?.takeIf { it.isFile && it.length() < 32L shl 20 } ?: return emptyList()
            // ключ включает ids: один и тот же info.json спрашивают для разных пар форматов
            val key = f.absolutePath + "\n" + ids.joinToString(",")
            val stamp = f.lastModified()
            formatSizeCache[key]?.let { if (it.first == stamp) return it.second }
            val sizes = try {
                val formats = org.json.JSONObject(f.readText()).optJSONArray("formats") ?: return emptyList()
                ids.map { want ->
                    var size = 0L
                    for (i in 0 until formats.length()) {
                        val o = formats.optJSONObject(i) ?: continue
                        if (o.optString("format_id") != want) continue
                        size = o.optLong("filesize").takeIf { it > 0 } ?: o.optDouble("filesize_approx", 0.0).toLong()
                        break
                    }
                    size
                }
            } catch (e: Exception) {
                emptyList()
            }
            if (formatSizeCache.size > 32) formatSizeCache.clear()
            formatSizeCache[key] = stamp to sizes
            return sizes
        }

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
            "[Merger]" to R.string.xb_post_merger,
            "[ExtractAudio]" to R.string.xb_post_extract_audio,
            "[VideoConvertor]" to R.string.xb_post_video_convert,
            "[FixupM3u8]" to R.string.xb_post_fixup_m3u8,
            "[FixupM4a]" to R.string.xb_post_fixup_m4a,
            "[ThumbnailsConvertor]" to R.string.xb_post_thumbnails,
            "[EmbedThumbnail]" to R.string.xb_post_embed_thumbnail,
            "[EmbedSubtitle]" to R.string.xb_post_embed_subtitle,
            "[SponsorBlock]" to R.string.xb_post_sponsorblock,
            "[ModifyChapters]" to R.string.xb_post_modify_chapters,
            "[Metadata]" to R.string.xb_post_metadata,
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
            sec < 60 -> str(R.string.xb_sec_short, sec)
            sec < 3600 -> str(R.string.xb_min_sec, sec / 60, sec % 60)
            else -> str(R.string.xb_hour_min, sec / 3600, (sec % 3600) / 60)
        }

        fun durationText(sec: Long): String = when {
            sec < 60 -> str(R.string.xb_sec_short, sec)
            sec < 3600 -> "%d:%02d".format(sec / 60, sec % 60)
            else -> "%d:%02d:%02d".format(sec / 3600, (sec % 3600) / 60, sec % 60)
        }

        fun speedText(bps: Long): String = when {
            bps <= 0 -> ""
            bps >= 1024 * 1024 -> str(R.string.xb_speed_mb).format(bps / 1048576.0)
            else -> str(R.string.xb_speed_kb).format(bps / 1024.0)
        }

        /** Понятное объяснение частых ошибок yt-dlp (D10: по строкам «ERROR:» и целым фразам). */
        fun humanError(raw: String): String = YtErrors.human(raw)
    }
}
