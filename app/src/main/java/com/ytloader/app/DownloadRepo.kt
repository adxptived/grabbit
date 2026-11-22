package com.ytloader.app

import android.content.Context
import com.yausername.youtubedl_android.YoutubeDL
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.sample
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

enum class Status { QUEUED, RUNNING, PAUSED, DONE, ERROR, CANCELED }

/**
 * Почему задача в очереди ждёт (5.9). Интерфейс решает по причине, а не сравнивает текст
 * сообщения со строками «В очереди» / «Начнётся…» — это ломалось бы при переводе.
 */
enum class Wait { QUEUE, NO_NETWORK, CAPTIVE, WAIT_WIFI }

/** Этап загрузки — для подробного статуса. */
enum class Stage(val title: String) {
    WAITING(str(R.string.dl_v_ocheredi)),
    CONNECTING(str(R.string.xa_stage_connecting)),
    VIDEO(str(R.string.xa_stage_video)),
    AUDIO(str(R.string.xa_stage_audio)),
    MERGING(str(R.string.xa_stage_merging)),
    POSTPROCESS(str(R.string.adapter_obrabotka)),
    SAVING(str(R.string.adapter_sohranenie)),
    FINISHED(str(R.string.adapter_gotovo)),
}

data class DownloadTask(
    val id: String = UUID.randomUUID().toString(),
    val url: String,
    val title: String,
    val thumbnail: String?,
    val platform: String,
    val quality: String,
    val selector: String,
    val audioOnly: Boolean,
    /** Фрагмент видео для --download-sections, например «*1:00-2:30» */
    val section: String? = null,
    /** Готовый JSON от yt-dlp — чтобы не разбирать страницу второй раз */
    val infoJson: String? = null,
    /** Подпапка для серий одного сериала/плейлиста (внутри папки загрузок) */
    val folder: String? = null,
    /** Начало имени файла: «S01E05 - » или «05 - » */
    val prefix: String? = null,
    /** Страница, с которой взято видео (встроенный браузер) — для заголовка Referer */
    val referer: String? = null,
    /** Загрузка по расписанию: не раньше этого времени (0 — сразу) */
    val startAt: Long = 0,
    /** Обработка готового файла вместо загрузки: «mp3», «m4a», «trim». url — исходный файл */
    val job: String? = null,
    val status: Status = Status.QUEUED,
    val stage: Stage = Stage.WAITING,
    /** Общий прогресс 0..100 */
    val progress: Float = 0f,
    /** Прогресс текущего потока (видео или звук) 0..100 */
    val partProgress: Float = 0f,
    val part: Int = 0,
    val parts: Int = 1,
    val downloaded: Long = 0,
    val total: Long = 0,
    val speed: String = "",
    val speedBps: Long = 0,
    val eta: Long = 0,
    val fragment: String = "",
    /** Сколько соединений сейчас использует aria2c */
    val connections: Int = 0,
    val message: String = str(R.string.dl_v_ocheredi),
    val createdAt: Long = System.currentTimeMillis(),
    val startedAt: Long = 0,
    val finishedAt: Long = 0,
    val fileSize: Long = 0,
    val resultUri: String? = null,
    val mime: String? = null,
    val savedPath: String? = null,
    val error: String? = null,
    /** Субтитры не скачались (часто HTTP 429) — задача повторена и сохранена без них */
    val noSubs: Boolean = false,
    /** «Скачать по мобильной сети»: для этой задачи не действует «Только по Wi-Fi» (D5) */
    val allowMetered: Boolean = false,
    /** Ожидаемый размер файла по данным yt-dlp (0 — неизвестен) — для проверки места (D12) */
    val expectedSize: Long = 0,
    /** Что скачалось на самом деле: «1080p · H.264 · AAC» */
    val actual: String? = null,
    /** Обрезка фрагмента с перекодированием (точно, но долго); по умолчанию — по ключевым кадрам */
    val preciseCut: Boolean = false,
    /** UA встроенного браузера, с которым страница отдала ссылку (D14) */
    val userAgent: String? = null,
    /** Причина ожидания в очереди; текст — в [message] */
    val wait: Wait = Wait.QUEUE,
    val sequentialBatch: String? = null,
    val preferredHeight: Int = 0,
    val allowBestFallback: Boolean = false,
    val availableHeights: List<Int> = emptyList(),
) {
    val isActive get() = status == Status.QUEUED || status == Status.RUNNING
    /** Ждёт своего времени по расписанию */
    val isScheduled get() = status == Status.QUEUED && startAt > System.currentTimeMillis()
    val isFinished get() = status == Status.DONE || status == Status.ERROR || status == Status.CANCELED
    /** Загрузка файла по прямой ссылке (архив, документ, картинка…) — без yt-dlp (5.15) */
    val isFileJob get() = job == "file"
    /** Только субтитры видео: «.srt» или текст «.txt» (5.15) */
    val isSubsJob get() = job == "subs" || job == "text"
    /** Обработка файла, который уже на телефоне (MP3, обрезка, сжатие): сеть не нужна */
    val isLocalJob get() = job != null && !isFileJob && !isSubsJob
    /** Готовый файл — видео или звук (кнопка «▶»), а не архив, документ или субтитры (кнопка «Открыть») */
    val opensAsMedia get() = mime?.let { it.startsWith("video/") || it.startsWith("audio/") } ?: (!isFileJob && !isSubsJob)
    /** Название этапа с учётом вида задачи: у файла не «Загрузка видео», а «Загрузка файла» */
    val stageTitle: String get() = when {
        stage == Stage.VIDEO && isFileJob -> str(R.string.xa_stage_file)
        stage == Stage.VIDEO && isSubsJob -> str(R.string.xa_stage_subs)
        stage == Stage.POSTPROCESS && isLocalJob -> str(R.string.adapter_obrabotka)
        else -> stage.title
    }
}

/** Очередь и история загрузок, общая для экрана и сервиса. Сохраняется на диск. */
object DownloadRepo {
    private const val TAG = "Queue"
    private val _tasks = MutableStateFlow<List<DownloadTask>>(emptyList())
    val tasks = _tasks.asStateFlow()

    private val _loaded = MutableStateFlow(false)
    /** История прочитана с диска (до этого список пуст не потому, что загрузок нет) */
    val loaded = _loaded.asStateFlow()

    /** Загрузки, прерванные закрытием приложения (их можно продолжить автоматически) */
    private val interrupted = HashSet<String>()

    private var store: File? = null
    private var scope: CoroutineScope? = null

    /** Удаление файлов (бывают гигабайты) — не на главном потоке. */
    private fun deleteInBackground(vararg files: File) {
        val s = scope
        if (s == null) files.forEach { it.deleteRecursively() }
        else s.launch(kotlinx.coroutines.Dispatchers.IO) { files.forEach { it.deleteRecursively() } }
    }
    private var cacheRoot: File? = null

    @OptIn(FlowPreview::class)
    fun init(ctx: Context, scope: CoroutineScope) {
        store = File(ctx.filesDir, "downloads.json")
        this.scope = scope
        cacheRoot = File(ctx.cacheDir, "dl")
        scope.launch {
            // история читается в фоне — запуск приложения её не ждёт
            load()
            _loaded.value = true
            launch {
                cleanupTemp()
                // 5.15: копии присланных файлов, которые уже не понадобятся
                runCatching { LocalFiles.cleanup(ctx, _tasks.value) }
                // превью: сохраняем недостающие, удаляем от записей, которых больше нет
                ThumbCache.prune(_tasks.value.map { it.id }.toSet())
                ThumbCache.fetchMissing(_tasks.value)
            }
            // На диск: добавление, удаление и смена статуса (DONE, ERROR, PAUSED…) — сразу, чтобы
            // убитый сразу после загрузки процесс не скачал файл повторно; проценты идущей
            // загрузки — не чаще раза в 2 секунды и шагами по 5%.
            val structure = _tasks.map { l -> l.map { it.id to it.status } }.distinctUntilChanged()
            val progress = _tasks.map { l -> l.map(::persisted) }.distinctUntilChanged().sample(2000)
            // пишем всегда текущее состояние, а не значение из потока — порядок событий не важен
            merge(structure, progress).collect {
                repeat(3) { attempt ->
                    if (saveIfChanged()) return@collect
                    if (attempt < 2) kotlinx.coroutines.delay(250L * (attempt + 1))
                }
            }
        }
    }

    fun tempDir(id: String) = File(cacheRoot, id)

    /** Сюда yt-dlp записывает путь готового файла (вне папки загрузки, чтобы не путать с видео). */
    fun resultPathFile(id: String) = File(cacheRoot, "$id.path")

    /** Сюда yt-dlp пишет фактические высоту и кодеки скачанного файла (D13). */
    fun formatInfoFile(id: String) = File(cacheRoot, "$id.fmt")

    /**
     * Cookies страницы встроенного браузера для ссылки задачи (D14). Лежат в кэше, а не в
     * истории загрузок: не попадают в резервные копии и удаляются вместе с задачей.
     */
    fun cookieFile(id: String) = File(cacheRoot, "$id.cookie")

    fun saveCookie(id: String, header: String) {
        runCatching { cookieFile(id).writeText(header.trim()) }
            .onFailure { AppLog.w(TAG, "Cookies страницы не сохранены: ${it.message}") }
    }

    fun cookieHeader(id: String): String? =
        cookieFile(id).takeIf { it.exists() }?.let { runCatching { it.readText().trim() }.getOrNull() }?.ifEmpty { null }

    /** id задачи по имени файла/папки в кэше загрузок: «id», «id.path», «id.fmt», «id.cookie». */
    internal fun idOfCacheEntry(name: String) = name.removeSuffix(".path").removeSuffix(".fmt").removeSuffix(".cookie")

    // ---------- Изменение очереди ----------

    fun add(list: List<DownloadTask>) {
        _tasks.update { it + list }
        list.forEach { AppLog.i(TAG, "Добавлено: «${it.title}» [${it.quality}] ${it.url}") }
        ThumbCache.fetchMissing(list)
    }

    /** Вернуть удалённую запись (кнопка «Отменить» после свайпа). */
    fun restore(t: DownloadTask) {
        _tasks.update { l -> if (l.any { it.id == t.id }) l else l + t }
        ThumbCache.fetchMissing(listOf(t))
    }

    fun get(id: String) = _tasks.value.find { it.id == id }

    fun update(id: String, f: (DownloadTask) -> DownloadTask) {
        change(id) { f(it) }
    }

    /**
     * Атомарно меняет задачу: новое состояние строится от текущего значения (а не от копии,
     * прочитанной раньше), поэтому параллельная пауза или отмена не перезаписывается.
     * f возвращает null — «не менять». Результат: (было, стало) или null, если ничего не изменилось.
     */
    private fun change(id: String, f: (DownloadTask) -> DownloadTask?): Pair<DownloadTask, DownloadTask>? {
        var res: Pair<DownloadTask, DownloadTask>? = null
        _tasks.update { l ->
            res = null   // лямбда может выполниться повторно при гонке
            val i = l.indexOfFirst { it.id == id }
            if (i < 0) return@update l
            val old = l[i]
            val new = f(old)
            // ничего не поменялось — не будим экран, уведомление и запись на диск
            if (new == null || new == old) l
            else { res = old to new; l.toMutableList().also { it[i] = new } }
        }
        return res
    }

    /** То, что сохраняется на диск: без быстро меняющихся полей идущей загрузки. */
    private fun persisted(t: DownloadTask): DownloadTask {
        val base = t.copy(speed = "", speedBps = 0, eta = 0, connections = 0, fragment = "", partProgress = 0f)
        return if (t.status != Status.RUNNING) base
        else base.copy(progress = (t.progress / 5f).toInt() * 5f, downloaded = 0, total = 0, message = "")
    }

    /**
     * Атомарно берёт следующую задачу из очереди и помечает её как выполняющуюся.
     * Новое состояние строится внутри update от текущего значения: пауза, нажатая в этот же
     * момент, не затирается копией, прочитанной до обновления.
     */
    @Synchronized
    fun claimNext(filter: (DownloadTask) -> Boolean = { true }): DownloadTask? {
        var claimed: DownloadTask? = null
        _tasks.update { l ->
            claimed = null
            val now = System.currentTimeMillis()
            val busyBatches = l.filter { it.status == Status.RUNNING }.mapNotNull { it.sequentialBatch }.toMutableSet()
            val ready = l.withIndex().filter { (_, task) ->
                task.status == Status.QUEUED && task.startAt <= now &&
                    (task.sequentialBatch == null || busyBatches.add(task.sequentialBatch)) && filter(task)
            }
            // D14: ссылки со страниц встроенного браузера подписаны на минуты — их первыми
            val i = (ready.firstOrNull { it.value.referer != null && it.value.sequentialBatch == null }
                ?: ready.firstOrNull())?.index ?: -1
            if (i < 0) return@update l
            val next = l[i]
            val c = next.copy(
                status = Status.RUNNING, stage = Stage.CONNECTING, message = str(R.string.dl_podklyuchenie),
                startedAt = if (next.startedAt == 0L) now else next.startedAt,
                speed = "", speedBps = 0, eta = 0, error = null,
            )
            claimed = c
            l.toMutableList().also { it[i] = c }
        }
        return claimed
    }

    /** Есть что качать прямо сейчас (запланированные на потом не считаются). */
    fun hasQueued() = _tasks.value.any { it.status == Status.QUEUED && !it.isScheduled }

    /** Сколько задач можно начать прямо сейчас. */
    fun queuedNowCount() = _tasks.value.count { it.status == Status.QUEUED && !it.isScheduled }

    /** Ближайшее время запланированной загрузки или 0. */
    fun nextScheduled(): Long = _tasks.value.filter { it.isScheduled }.minOfOrNull { it.startAt } ?: 0L
    fun runningCount() = _tasks.value.count { it.status == Status.RUNNING }
    fun queuedCount() = _tasks.value.count { it.status == Status.QUEUED }

    fun pause(id: String, reason: String = str(R.string.adapter_pauza)) {
        val (old, _) = change(id) { t ->
            // файл уже скачан и копируется в «Загрузки» — пауза только потеряла бы готовый результат
            if (!t.isActive || t.stage == Stage.SAVING) null
            else t.copy(status = Status.PAUSED, message = reason, speed = "", speedBps = 0, eta = 0)
        } ?: return
        if (old.status == Status.RUNNING) killProcess(id)
        AppLog.i(TAG, "Пауза: «${old.title}»")
    }

    fun resume(id: String) {
        val (old, _) = change(id) { t ->
            if (t.availableHeights.isNotEmpty() || (t.status != Status.PAUSED && t.status != Status.ERROR && t.status != Status.CANCELED)) null
            // «Продолжить» вручную — значит сейчас, даже если загрузка была запланирована
            else t.copy(status = Status.QUEUED, stage = Stage.WAITING, message = str(R.string.dl_v_ocheredi), wait = Wait.QUEUE, error = null, startAt = 0)
        } ?: return
        AppLog.i(TAG, "Продолжить: «${old.title}»")
    }

    /** Запланированную загрузку — начать сейчас. */
    fun startNow(id: String) {
        update(id) { if (it.isScheduled) it.copy(startAt = 0, message = str(R.string.dl_v_ocheredi), wait = Wait.QUEUE) else it }
        AppLog.i(TAG, "Начать сейчас: «${get(id)?.title}»")
    }

    fun cancel(id: String) {
        val (old, _) = change(id) { t ->
            if (t.status == Status.DONE || t.status == Status.CANCELED) null
            else t.copy(status = Status.CANCELED, message = str(R.string.adapter_otmeneno), speed = "", speedBps = 0, eta = 0)
        } ?: return
        // папку удаляем только после того, как процессы задачи точно завершились (иначе aria2c
        // успеет пересоздать в ней файлы, и они переживут удаление до следующего запуска)
        if (old.status == Status.RUNNING) killProcess(id, deleteDir = true) else deleteInBackground(tempDir(id))
        AppLog.i(TAG, "Отменено: «${old.title}»")
    }

    fun remove(id: String) {
        val wasRunning = get(id)?.status == Status.RUNNING
        cancel(id)
        if (!wasRunning) deleteInBackground(tempDir(id))
        ThumbCache.delete(id)
        _tasks.update { l -> l.filterNot { it.id == id } }
    }

    fun pauseAll(reason: String = str(R.string.adapter_pauza), includeScheduled: Boolean = true) = _tasks.value
        .filter { it.isActive && (includeScheduled || !it.isScheduled) }
        .forEach { pause(it.id, reason) }
    /** Продолжить загрузки, прерванные закрытием приложения. Возвращает их число. */
    fun resumeInterrupted(): Int {
        val ids = synchronized(interrupted) { interrupted.toList().also { interrupted.clear() } }
        var n = 0
        ids.forEach { id -> if (get(id)?.status == Status.PAUSED) { resume(id); n++ } }
        if (n > 0) AppLog.i(TAG, "Продолжаю прерванные загрузки: $n")
        return n
    }

    /** Вернуть идущую загрузку в очередь (нет сети) — недокачанное сохраняется. */
    fun requeue(id: String, reason: String, wait: Wait = Wait.NO_NETWORK) {
        change(id) { t ->
            if (t.status != Status.RUNNING || t.stage == Stage.SAVING) null
            else t.copy(status = Status.QUEUED, stage = Stage.WAITING, message = reason, wait = wait, speed = "", speedBps = 0, eta = 0)
        } ?: return
        killProcess(id)
    }

    /** Подписать ожидающие в очереди (например, «Жду Wi-Fi»); [only] — какие именно. */
    fun markQueued(reason: String, wait: Wait, only: (DownloadTask) -> Boolean = { true }) {
        _tasks.value.filter { it.status == Status.QUEUED && !it.isScheduled && (it.message != reason || it.wait != wait) && only(it) }.forEach { t ->
            change(t.id) { if (it.status == Status.QUEUED && !it.isScheduled) it.copy(message = reason, wait = wait) else null }
        }
    }

    /** «Скачать по мобильной сети» (D5): задача больше не ждёт Wi-Fi. */
    fun allowMobile(id: String) {
        change(id) { if (it.allowMetered || it.isFinished) null else it.copy(allowMetered = true, message = str(R.string.dl_v_ocheredi), wait = Wait.QUEUE) } ?: return
        AppLog.i(TAG, "Разрешена мобильная сеть: «${get(id)?.title}»")
    }

    /** Задача ждёт только Wi-Fi — ей можно предложить «Скачать по мобильной сети». */
    fun waitsForWifi(t: DownloadTask): Boolean =
        t.status == Status.QUEUED && !t.isScheduled && !t.allowMetered && !t.isLocalJob &&
            NetworkGate.block() == NetworkGate.Block.WIFI_ONLY

    fun resumeAll() = _tasks.value.filter { it.status == Status.PAUSED }.forEach { resume(it.id) }
    fun cancelAll() = _tasks.value.filter { it.isActive || it.status == Status.PAUSED }.forEach { cancel(it.id) }
    fun retryFailed() = _tasks.value.filter { it.status == Status.ERROR }.forEach { resume(it.id) }

    fun clearFinished() {
        val removed = _tasks.value.filter { it.isFinished }
        deleteInBackground(*removed.map { tempDir(it.id) }.toTypedArray())
        removed.forEach { ThumbCache.delete(it.id) }
        _tasks.update { l -> l.filterNot { it.isFinished } }
    }

    /**
     * Удаляет недокачанные части, которые уже не понадобятся: от задач, которых нет в списке,
     * и от ошибок/пауз старше [TEMP_MAX_AGE]. Иначе кэш может разрастись до гигабайт.
     */
    private fun cleanupTemp() {
        val root = cacheRoot ?: return
        val dirs = root.listFiles() ?: return
        val now = System.currentTimeMillis()
        val byId = _tasks.value.associateBy { it.id }
        var freed = 0L
        for (f in dirs) {
            val id = idOfCacheEntry(f.name)
            val t = byId[id]
            val stale = when {
                f.isFile -> t == null || !t.isActive   // файлы «*.path»/«*.fmt» от прошлых запусков
                t == null -> true
                t.status == Status.DONE || t.status == Status.CANCELED -> true
                t.status == Status.ERROR || t.status == Status.PAUSED ->
                    now - (f.walkTopDown().maxOfOrNull { it.lastModified() } ?: 0L) > TEMP_MAX_AGE
                else -> false
            }
            if (stale) {
                freed += f.walkTopDown().filter { it.isFile }.sumOf { it.length() }
                f.deleteRecursively()
            }
        }
        if (freed > 0) AppLog.i(TAG, "Очищены старые недокачанные файлы: ${Formats.bytes(freed)}")
    }

    /** Недокачанные части, которые уже не продолжить: ошибки, отмены и записи не из списка. */
    fun staleTempDirs(): List<File> {
        val root = cacheRoot ?: return emptyList()
        val byId = _tasks.value.associateBy { it.id }
        return root.listFiles()?.filter { f ->
            val t = byId[idOfCacheEntry(f.name)]
            t == null || t.status == Status.ERROR || t.status == Status.CANCELED || t.status == Status.DONE
        }.orEmpty()
    }

    private const val TEMP_MAX_AGE = 3 * 24 * 60 * 60 * 1000L

    /**
     * Останавливает загрузку целиком (D1): python через библиотеку (так она бросит CanceledException),
     * затем все оставшиеся процессы задачи — aria2c и ffmpeg — по пути к её папке.
     * Повторный проход через полсекунды ловит процесс, запущенный в момент остановки.
     */
    private fun killProcess(id: String, deleteDir: Boolean = false) {
        FileTransfers.stop(id)
        runCatching { YoutubeDL.getInstance().destroyProcessById(id) }
        FFmpegTool.kill(id)
        val dir = tempDir(id)
        val work: suspend () -> Unit = {
            runCatching { TaskProcesses.kill(dir) }
            kotlinx.coroutines.delay(500)
            runCatching { TaskProcesses.kill(dir) }
            if (deleteDir) {
                runCatching { TaskProcesses.ensureGone(dir, 3000) }
                // задачу могли успеть продолжить — тогда папка снова нужна
                if (get(id)?.status != Status.RUNNING && get(id)?.status != Status.QUEUED) dir.deleteRecursively()
            }
        }
        val s = scope
        if (s != null) s.launch(kotlinx.coroutines.Dispatchers.IO) { work() }
        else kotlinx.coroutines.runBlocking { work() }
    }

    // ---------- Сохранение истории ----------

    private fun load() {
        val f = store ?: return
        try {
            val arr = JSONArray(android.util.AtomicFile(f).readFully().toString(Charsets.UTF_8))
            val list = (0 until arr.length()).mapNotNull { i -> arr.optJSONObject(i)?.let(::fromJson) }
                .map {
                    // процесс был убит — такие задачи ставим на паузу, их можно продолжить
                    if (it.isActive && !(it.status == Status.QUEUED && (it.startAt > 0 || it.sequentialBatch != null))) {
                        synchronized(interrupted) { interrupted += it.id }
                        it.copy(status = Status.PAUSED, message = str(R.string.xa_interrupted))
                    } else it
                }
            // пока читали, могли успеть добавить новые загрузки — они остаются в конце
            _tasks.update { cur -> list.filter { l -> cur.none { it.id == l.id } } + cur }
            AppLog.i(TAG, "История загружена: ${list.size} шт.")
        } catch (_: java.io.FileNotFoundException) {
            if (f.exists()) AppLog.w(TAG, "История недоступна: ${f.name}")
        } catch (e: Exception) {
            AppLog.e(TAG, "Не удалось прочитать историю", e)
        }
    }

    @Volatile private var lastSaved: List<DownloadTask>? = null

    private fun saveIfChanged(): Boolean {
        val snap = _tasks.value.map(::persisted)
        if (snap == lastSaved) return true
        if (!save(snap)) return false
        lastSaved = snap
        return true
    }

    /**
     * Не больше [max] записей на диске (D11). Убираются самые старые завершённые
     * (готовые, ошибки, отмены); ожидающие, приостановленные и идущие — никогда.
     */
    internal fun trimForSave(list: List<DownloadTask>, max: Int = MAX_SAVED): List<DownloadTask> {
        if (list.size <= max) return list
        val drop = list.withIndex().filter { it.value.isFinished }
            .sortedBy { (_, t) -> if (t.finishedAt > 0) t.finishedAt else t.createdAt }
            .take(list.size - max).map { it.index }.toHashSet()
        return list.filterIndexed { i, _ -> i !in drop }
    }

    private const val MAX_SAVED = 300

    private fun save(list: List<DownloadTask>): Boolean {
        val f = store ?: return false
        val atomic = android.util.AtomicFile(f)
        var output: java.io.FileOutputStream? = null
        return try {
            val arr = JSONArray()
            trimForSave(list).forEach { arr.put(toJson(it)) }
            val stream = atomic.startWrite()
            output = stream
            stream.write(arr.toString().toByteArray(Charsets.UTF_8))
            atomic.finishWrite(stream)
            true
        } catch (e: Exception) {
            output?.let(atomic::failWrite)
            AppLog.e(TAG, "Не удалось сохранить историю", e)
            false
        }
    }

    internal fun toJson(t: DownloadTask) = JSONObject().apply {
        put("id", t.id); put("url", t.url); put("title", t.title); put("thumbnail", t.thumbnail ?: "")
        put("platform", t.platform); put("quality", t.quality); put("selector", t.selector)
        put("audioOnly", t.audioOnly); put("section", t.section ?: ""); put("status", t.status.name); put("stage", t.stage.name)
        put("progress", t.progress.toDouble()); put("part", t.part); put("parts", t.parts)
        put("downloaded", t.downloaded); put("total", t.total); put("message", t.message)
        put("createdAt", t.createdAt); put("startedAt", t.startedAt); put("finishedAt", t.finishedAt)
        put("fileSize", t.fileSize); put("resultUri", t.resultUri ?: ""); put("mime", t.mime ?: "")
        put("savedPath", t.savedPath ?: ""); put("error", t.error ?: "")
        put("folder", t.folder ?: ""); put("prefix", t.prefix ?: "")
        put("referer", t.referer ?: ""); put("startAt", t.startAt); put("job", t.job ?: "")
        put("noSubs", t.noSubs); put("allowMetered", t.allowMetered); put("expectedSize", t.expectedSize)
        put("actual", t.actual ?: ""); put("preciseCut", t.preciseCut); put("userAgent", t.userAgent ?: ""); put("wait", t.wait.name)
        put("sequentialBatch", t.sequentialBatch.orEmpty())
        put("preferredHeight", t.preferredHeight); put("allowBestFallback", t.allowBestFallback)
        put("availableHeights", JSONArray(t.availableHeights))
    }

    internal fun fromJson(j: JSONObject): DownloadTask? {
        val url = j.optString("url").takeIf { it.isNotEmpty() } ?: return null
        fun s(k: String) = j.optString(k).takeIf { it.isNotEmpty() }
        return DownloadTask(
            id = j.optString("id", UUID.randomUUID().toString()), url = url,
            title = j.optString("title", url), thumbnail = s("thumbnail"),
            platform = j.optString("platform", str(R.string.home_video)), quality = j.optString("quality"),
            selector = j.optString("selector", "bv*+ba/b"), audioOnly = j.optBoolean("audioOnly"), section = s("section"),
            status = runCatching { Status.valueOf(j.optString("status")) }.getOrDefault(Status.ERROR),
            stage = runCatching { Stage.valueOf(j.optString("stage")) }.getOrDefault(Stage.WAITING),
            progress = j.optDouble("progress", 0.0).toFloat(), part = j.optInt("part"), parts = j.optInt("parts", 1),
            downloaded = j.optLong("downloaded"), total = j.optLong("total"), message = j.optString("message"),
            createdAt = j.optLong("createdAt"), startedAt = j.optLong("startedAt"), finishedAt = j.optLong("finishedAt"),
            fileSize = j.optLong("fileSize"), resultUri = s("resultUri"), mime = s("mime"),
            savedPath = s("savedPath"), error = s("error"),
            folder = s("folder"), prefix = s("prefix"),
            referer = s("referer"), startAt = j.optLong("startAt"), job = s("job"),
            noSubs = j.optBoolean("noSubs"), allowMetered = j.optBoolean("allowMetered"),
            expectedSize = j.optLong("expectedSize"), actual = s("actual"), preciseCut = j.optBoolean("preciseCut"),
            userAgent = s("userAgent"),
            wait = runCatching { Wait.valueOf(j.optString("wait")) }.getOrDefault(Wait.QUEUE),
            sequentialBatch = s("sequentialBatch"),
            preferredHeight = j.optInt("preferredHeight"),
            allowBestFallback = j.optBoolean("allowBestFallback"),
            availableHeights = j.optJSONArray("availableHeights")?.let { a ->
                (0 until a.length()).map { a.optInt(it) }.filter { it > 0 }
            }.orEmpty(),
        )
    }
}
