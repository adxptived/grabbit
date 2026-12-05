package com.ytloader.app

import android.content.Context
import android.os.Build
import android.system.Os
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
import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID

/**
 * Машина состояний: QUEUED → RUNNING(attempt) → SAVING (этап RUNNING) → DONE.
 * Боковые ветки: PAUSED / ERROR / CANCELED / QUEUED с причиной ожидания [Wait].
 * Только владелец текущей попытки вправе менять RUNNING через [DownloadRepo.transition].
 */
enum class Status { QUEUED, RUNNING, PAUSED, DONE, ERROR, CANCELED }

/**
 * Почему задача в очереди ждёт (5.9). Интерфейс решает по причине, а не сравнивает текст
 * сообщения со строками «В очереди» / «Начнётся…» — это ломалось бы при переводе.
 */
enum class Wait { QUEUE, NO_NETWORK, CAPTIVE, WAIT_WIFI, WAIT_CHARGING, WAIT_WINDOW }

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
    val attempt: Int = 0,
    /** Незавершённое назначение: URI или абсолютный путь, записывается до копирования. */
    val pendingDest: String? = null,
    /** Ошибка назначения: UI предлагает другую папку или внутреннюю память. */
    val destinationError: Boolean = false,
    /** Недоступные остатки при явной смене папки; не теряем URI для будущей очистки. */
    val deferredDestinations: List<String> = emptyList(),
    /** Готовый временный файл: после прерывания SAVING достаточно повторить копирование. */
    val savingSource: String? = null,
    val interruptedResume: Boolean = false,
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
    val createdAt: Long = DownloadRepo.clock.nowMs(),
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
    val speedLimitKbps: Int = 0,
    val requireWifi: Boolean = false,
    val requireCharging: Boolean = false,
    val windowStartHour: Int = -1,
    val windowEndHour: Int = -1,
    val fileMissing: Boolean = false,
    val targetSizeMb: Int = 0,
    val originalSizeBytes: Long = 0L,
) {
    val isActive get() = status == Status.QUEUED || status == Status.RUNNING
    /** Ждёт своего времени по расписанию */
    val isScheduled get() = status == Status.QUEUED && startAt > DownloadRepo.clock.nowMs()
    val isFinished get() = status == Status.DONE || status == Status.ERROR || status == Status.CANCELED
    /** Загрузка файла по прямой ссылке (архив, документ, картинка…) — без yt-dlp (5.15) */
    val isFileJob get() = job == "file"
    /** Только субтитры видео: «.srt» или текст «.txt» (5.15) */
    val isSubsJob get() = job == "subs" || job == "text"
    /** Обработка файла, который уже на телефоне (MP3, обрезка, сжатие): сеть не нужна */
    val isLocalJob get() = job != null && !isFileJob && !isSubsJob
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

    @Volatile internal var clock: Clock = SystemClock
    @Volatile internal var networkPolicy: NetworkPolicy = DefaultNetworkPolicy
    @Volatile internal var processKiller: (id: String, attempt: Int, dir: File) -> Unit = ::defaultKillProcess
    @Volatile internal var killRecheckDelayMs: Long = 500L
    @Volatile internal var isChargingProvider: () -> Boolean = { appContext?.let { BatteryState.isCharging(it) } ?: true }
    @Volatile private var autoSaveEnabled = true
    @Volatile private var syncAttemptsForTest = false
    private val archiveKeysMemory = QueueSupport.archiveSet()

    private val _loaded = MutableStateFlow(false)
    /** История прочитана с диска (до этого список пуст не потому, что загрузок нет) */
    val loaded = _loaded.asStateFlow()

    /** Загрузки, прерванные закрытием приложения (их можно продолжить автоматически) */
    private val interrupted = HashSet<String>()

    private var store: File? = null
    private var scope: CoroutineScope? = null
    /** A-03: очередь и история попыток в SQLite; старый downloads.json только переносится. */
    private var db: com.ytloader.app.data.QueueDatabase? = null

    /** Удаление файлов (бывают гигабайты) — не на главном потоке. */
    private fun deleteInBackground(vararg files: File) {
        val s = scope
        if (s == null) files.forEach { it.deleteRecursively() }
        else s.launch(kotlinx.coroutines.Dispatchers.IO) { files.forEach { it.deleteRecursively() } }
    }
    private var cacheRoot: File? = null
    private var appContext: Context? = null

    @OptIn(FlowPreview::class)
    fun init(ctx: Context, scope: CoroutineScope) {
        appContext = ctx.applicationContext
        store = File(ctx.filesDir, "downloads.json")
        this.scope = scope
        cacheRoot = File(ctx.cacheDir, "dl")
        db = androidx.room.Room.databaseBuilder(
            ctx.applicationContext,
            com.ytloader.app.data.QueueDatabase::class.java,
            com.ytloader.app.data.QueueDatabase.FILE_NAME,
        ).addMigrations(com.ytloader.app.data.QueueDatabase.MIGRATION_1_2, com.ytloader.app.data.QueueDatabase.MIGRATION_2_3).build()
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
            val structure = _tasks.map { l ->
                l.map { listOf(it.id, it.status, it.stage, it.attempt, it.pendingDest, it.interruptedResume, it.destinationError, it.deferredDestinations) }
            }.distinctUntilChanged()
            val progress = _tasks.map { l -> l.map(::persisted) }.distinctUntilChanged().sample(2000)
            // пишем всегда текущее состояние, а не значение из потока — порядок событий не важен
            merge(structure, progress).collect {
                if (!autoSaveEnabled) return@collect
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

    @Synchronized
    fun saveCookie(id: String, header: String): Boolean {
        val file = cookieFile(id)
        val temp = File(file.parentFile, "${file.name}.tmp")
        return runCatching {
            checkNotNull(file.parentFile).mkdirs()
            java.io.FileOutputStream(temp).use { out ->
                out.write(header.trim().toByteArray(Charsets.UTF_8))
                out.fd.sync()
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                Files.move(temp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } else {
                Os.rename(temp.absolutePath, file.absolutePath)
            }
            true
        }.onFailure {
            temp.delete()
            AppLog.w(TAG, "Cookies страницы не сохранены: ${it.message}")
        }.getOrDefault(false)
    }

    internal fun retainCookie(status: Status?): Boolean =
        status != null && status != Status.DONE && status != Status.CANCELED

    fun cookieHeader(id: String): String? =
        cookieFile(id).takeIf { it.exists() }?.let { runCatching { it.readText().trim() }.getOrNull() }?.ifEmpty { null }

    /** id задачи по имени файла/папки в кэше загрузок: «id», «id.path», «id.fmt», «id.cookie». */
    internal fun idOfCacheEntry(name: String) = name.removeSuffix(".path").removeSuffix(".fmt").removeSuffix(".cookie")

    // ---------- Изменение очереди ----------

    data class AddResult(val added: List<DownloadTask>, val skipped: List<DownloadTask>)

    /** Атомарно проверяем дубли, в том числе внутри одного пакета. */
    @Synchronized
    fun add(list: List<DownloadTask>, allowDuplicate: Boolean = false): AddResult {
        var result = AddResult(emptyList(), emptyList())
        _tasks.update { current ->
            result = deduplicate(current, list, allowDuplicate)
            // P-03: история в памяти ограничена тем же пределом, что и на диске (300 записей)
            trimForSave(current + result.added)
        }
        result.added.forEach { AppLog.i(TAG, "Добавлено: «${it.title}» [${it.quality}] ${it.url}") }
        ThumbCache.fetchMissing(result.added)
        return result
    }

    internal fun deduplicate(current: List<DownloadTask>, incoming: List<DownloadTask>, allowDuplicate: Boolean = false): AddResult =
        QueueSupport.deduplicate(current, incoming, allowDuplicate)

    internal fun duplicateKey(t: DownloadTask): List<Any?> = QueueSupport.duplicateKey(t)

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
        return res?.also { (old, new) ->
            // A-03: конец попытки фиксируется один раз — при выходе из RUNNING
            if (old.status == Status.RUNNING && new.status != Status.RUNNING) recordAttemptEnd(new)
            if (old.status != Status.DONE && new.status == Status.DONE) recordDoneArchive(new)
        }
    }

    private fun recordDoneArchive(t: DownloadTask) {
        if (!t.isLocalJob && !t.isSubsJob) recordArchiveEntry(BatchPrecheck.archiveKey(t.url), t.url, t.title)
    }

    /** Единственный атомарный вход для записей воркера; устаревшая попытка ничего не меняет. */
    fun transition(id: String, attempt: Int, f: (DownloadTask) -> DownloadTask?): Boolean =
        change(id) { if (it.status == Status.RUNNING && it.attempt == attempt) f(it) else null } != null

    /** Назначение должно попасть на диск до первого записанного байта. */
    fun flush(): Boolean = saveIfChanged()

    /** Остановка сервисом отличается от пользовательской паузы: её можно автоматически продолжить. */
    fun interrupt(id: String, attempt: Int) {
        if (!transition(id, attempt) {
            it.copy(status = Status.PAUSED, interruptedResume = true, message = str(R.string.xa_interrupted),
                speed = "", speedBps = 0, eta = 0)
        }) return
        synchronized(interrupted) { interrupted += id }
        killProcess(id, attempt)
    }

    private fun claimable(list: List<DownloadTask>, filter: (DownloadTask) -> Boolean): List<IndexedValue<DownloadTask>> {
        val now = clock.nowMs()
        val busy = list.filter { it.status == Status.RUNNING }.mapNotNull { it.sequentialBatch }.toMutableSet()
        return list.withIndex().filter { (_, t) ->
            t.status == Status.QUEUED && t.startAt <= now && filter(t) &&
                (t.sequentialBatch == null || busy.add(t.sequentialBatch))
        }
    }

    fun claimableNowCount(filter: (DownloadTask) -> Boolean = { true }): Int = claimable(_tasks.value, filter).size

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
            val now = clock.nowMs()
            val ready = claimable(l, filter)
            // D14: ссылки со страниц встроенного браузера подписаны на минуты — их первыми
            val i = (ready.firstOrNull { it.value.referer != null && it.value.sequentialBatch == null }
                ?: ready.firstOrNull())?.index ?: -1
            if (i < 0) return@update l
            val next = l[i]
            val c = next.copy(
                status = Status.RUNNING, attempt = Math.addExact(next.attempt, 1), interruptedResume = false,
                stage = Stage.CONNECTING, message = str(R.string.dl_podklyuchenie),
                startedAt = if (next.startedAt == 0L) now else next.startedAt,
                speed = "", speedBps = 0, eta = 0, error = null, destinationError = false,
            )
            claimed = c
            l.toMutableList().also { it[i] = c }
        }
        claimed?.let(::recordAttemptStart)
        return claimed
    }

    /** Есть что качать прямо сейчас (запланированные на потом не считаются). */
    fun hasQueued() = _tasks.value.any { it.status == Status.QUEUED && !it.isScheduled }

    /** Сколько задач можно начать прямо сейчас. */
    fun queuedNowCount() = _tasks.value.count { it.status == Status.QUEUED && !it.isScheduled }

    /** Проверяет условия расписания задачи (зарядка и часовое окно; сеть проверяет NetworkGate). */
    fun conditionsMet(t: DownloadTask): Boolean =
        ScheduleConditions.canRunNow(t, clock.nowMs(), isWifi = true, isCharging = isChargingProvider())

    /** Ближайшее время запланированной загрузки или открытия часового окна (0 — нет отложенных). */
    fun nextScheduled(): Long {
        val now = clock.nowMs()
        return _tasks.value
            .filter { it.status == Status.QUEUED }
            .mapNotNull { t -> ScheduleConditions.nextEligibleAt(t, now).takeIf { it > now } }
            .minOfOrNull { it } ?: 0L
    }
    fun runningCount() = _tasks.value.count { it.status == Status.RUNNING }
    fun queuedCount() = _tasks.value.count { it.status == Status.QUEUED }

    fun pause(id: String, reason: String = str(R.string.adapter_pauza)) {
        val (old, _) = change(id) { t ->
            // файл уже скачан и копируется в «Загрузки» — пауза только потеряла бы готовый результат
            if (!t.isActive || t.stage == Stage.SAVING) null
            else t.copy(status = Status.PAUSED, interruptedResume = false, message = reason, speed = "", speedBps = 0, eta = 0)
        } ?: return
        if (old.status == Status.RUNNING) killProcess(id, old.attempt)
        AppLog.i(TAG, "Пауза: «${old.title}»")
    }

    fun changeDestination(id: String) {
        change(id) { t ->
            if (t.status != Status.ERROR || !t.destinationError) null else t.copy(
                pendingDest = null,
                deferredDestinations = (t.deferredDestinations + listOfNotNull(t.pendingDest)).distinct(),
            )
        }
    }

    fun resume(id: String) {
        val (old, _) = change(id) { t ->
            if (t.availableHeights.isNotEmpty() || (t.status != Status.PAUSED && t.status != Status.ERROR && t.status != Status.CANCELED)) null
            // «Продолжить» вручную — значит сейчас, даже если загрузка была запланирована
            else t.copy(status = Status.QUEUED, interruptedResume = false, stage = Stage.WAITING,
                message = str(R.string.dl_v_ocheredi), wait = Wait.QUEUE, error = null, startAt = 0)
        } ?: return
        AppLog.i(TAG, "Продолжить: «${old.title}»")
    }

    /** Запланированную или условно отложенную загрузку — начать сейчас. */
    fun startNow(id: String) {
        update(id) {
            if (!it.isScheduled && it.wait != Wait.WAIT_CHARGING && it.wait != Wait.WAIT_WINDOW) it
            else it.copy(
                startAt = 0,
                requireWifi = false,
                requireCharging = false,
                windowStartHour = -1,
                windowEndHour = -1,
                message = str(R.string.dl_v_ocheredi),
                wait = Wait.QUEUE,
            )
        }
        AppLog.i(TAG, "Начать сейчас: «${get(id)?.title}»")
    }

    /** Изменить порядок ожидающих задач в очереди перетаскиванием (§8.4). */
    @Synchronized
    fun reorderQueued(fromId: String, toId: String): Boolean {
        if (fromId == toId) return false
        var moved = false
        _tasks.update { list ->
            val fromIdx = list.indexOfFirst { it.id == fromId }
            val toIdx = list.indexOfFirst { it.id == toId }
            if (fromIdx < 0 || toIdx < 0) return@update list
            val a = list[fromIdx]
            val b = list[toIdx]
            val bothQueued = (a.status == Status.QUEUED && !a.isScheduled) && (b.status == Status.QUEUED && !b.isScheduled)
            if (!bothQueued) return@update list
            val next = list.toMutableList()
            val item = next.removeAt(fromIdx)
            next.add(toIdx, item)
            moved = true
            next
        }
        return moved
    }

    @Synchronized
    fun moveToNext(id: String): Boolean {
        var moved = false
        _tasks.update { list ->
            val (next, changed) = QueueSupport.buildMovedToNext(list, id)
            moved = changed
            next
        }
        if (moved) AppLog.i(TAG, "Скачать следующей: «${get(id)?.title}»")
        return moved
    }

    fun setSpeedLimit(id: String, kbps: Int) {
        val v = kbps.coerceAtLeast(0)
        change(id) { if (it.speedLimitKbps == v) null else it.copy(speedLimitKbps = v) }
    }

    fun markFileMissing(ids: Collection<String>, missing: Boolean = true) {
        if (ids.isEmpty()) return
        val idSet = ids.toSet()
        _tasks.update { l -> l.map { if (it.id in idSet && it.fileMissing != missing) it.copy(fileMissing = missing) else it } }
    }

    fun relinkFile(id: String, newUri: String, newPath: String?, fileSize: Long) = change(id) {
        it.copy(resultUri = newUri, savedPath = newPath ?: it.savedPath, fileSize = if (fileSize > 0L) fileSize else it.fileSize, fileMissing = false)
    }

    fun removeMissingFiles(): Int {
        val missingIds = _tasks.value.filter { it.status == Status.DONE && it.fileMissing }.map { it.id }.toSet()
        if (missingIds.isEmpty()) return 0
        missingIds.forEach { ThumbCache.delete(it) }
        _tasks.update { list -> list.filterNot { it.id in missingIds } }
        return missingIds.size
    }

    internal fun database(): com.ytloader.app.data.QueueDatabase? = db
    fun isArchived(key: String): Boolean = key.isNotBlank() && archiveKeysMemory.contains(key)
    fun archiveKeys(): Set<String> = synchronized(archiveKeysMemory) { archiveKeysMemory.toSet() }
    fun recordArchiveEntry(key: String, url: String, title: String) =
        QueueSupport.recordArchiveEntry(archiveKeysMemory, db, scope, key, url, title, clock.nowMs())

    fun cancel(id: String) {
        val (old, _) = change(id) { t ->
            if (t.status == Status.DONE || t.status == Status.CANCELED) null
            else t.copy(status = Status.CANCELED, interruptedResume = false, message = str(R.string.adapter_otmeneno), speed = "", speedBps = 0, eta = 0)
        } ?: return
        // У RUNNING папку удалит сам воркер после выхода копирования/загрузчика.
        // SAVING может ещё закрывать назначение даже после перехода в PAUSED/CANCELED.
        if (old.status == Status.RUNNING) killProcess(id, old.attempt)
        else if (old.stage != Stage.SAVING) deleteInBackground(tempDir(id))
        AppLog.i(TAG, "Отменено: «${old.title}»")
    }

    fun remove(id: String) {
        val old = get(id)
        cancel(id)
        if (old?.status != Status.RUNNING && old?.stage != Stage.SAVING) deleteInBackground(tempDir(id))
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
    fun requeue(id: String, reason: String, wait: Wait = Wait.NO_NETWORK, attempt: Int = get(id)?.attempt ?: -1) {
        if (!transition(id, attempt) { t ->
            if (t.status != Status.RUNNING || t.stage == Stage.SAVING) null
            else t.copy(status = Status.QUEUED, stage = Stage.WAITING, message = reason, wait = wait, speed = "", speedBps = 0, eta = 0)
        }) return
        killProcess(id, attempt)
    }

    /** Подписать ожидающие в очереди (например, «Жду Wi-Fi»); [only] — какие именно. */
    fun markQueued(reason: String, wait: Wait, only: (DownloadTask) -> Boolean = { true }) {
        _tasks.value.filter { it.status == Status.QUEUED && !it.isScheduled && (it.message != reason || it.wait != wait) && only(it) }.forEach { t ->
            change(t.id) { if (it.status == Status.QUEUED && !it.isScheduled) it.copy(message = reason, wait = wait) else null }
        }
    }

    /** Проставляет статус ожидания для задач, заблокированных индивидуальным Wi-Fi, зарядкой или часовым окном. */
    fun markQueuedConditions(allowedNetwork: (DownloadTask) -> Boolean) {
        val now = clock.nowMs()
        val charging = isChargingProvider()
        _tasks.value.filter { it.status == Status.QUEUED && it.startAt <= now }.forEach { t ->
            val targetWait: Pair<Wait, String>? = if (!allowedNetwork(t)) {
                Wait.WAIT_WIFI to (NetworkGate.waitReason(NetworkGate.state.value, wifiOnly = true) ?: str(R.string.xa_wait_wifi_off))
            } else {
                ScheduleConditions.conditionBlockedWait(t, now, charging)
            }
            val nextWait = targetWait?.first ?: Wait.QUEUE
            val nextMsg = targetWait?.second ?: str(R.string.dl_v_ocheredi)
            if (t.wait != nextWait || t.message != nextMsg) {
                change(t.id) {
                    if (it.status == Status.QUEUED && it.startAt <= now) it.copy(wait = nextWait, message = nextMsg) else null
                }
            }
        }
    }

    /** «Скачать по мобильной сети» (D5): задача больше не ждёт Wi-Fi. */
    fun allowMobile(id: String) {
        change(id) { if (it.allowMetered || it.isFinished) null else it.copy(allowMetered = true, message = str(R.string.dl_v_ocheredi), wait = Wait.QUEUE) } ?: return
        AppLog.i(TAG, "Разрешена мобильная сеть: «${get(id)?.title}»")
    }

    /** Задача ждёт только Wi-Fi — ей можно предложить «Скачать по мобильной сети». */
    fun waitsForWifi(t: DownloadTask): Boolean {
        val blk = networkPolicy.block()
        if (blk == NetworkGate.Block.NO_NETWORK || blk == NetworkGate.Block.CAPTIVE) return false
        return t.status == Status.QUEUED && !t.isScheduled && !t.allowMetered && !t.isLocalJob &&
            (t.wait == Wait.WAIT_WIFI || blk == NetworkGate.Block.WIFI_ONLY)
    }

    fun resumeAll() = _tasks.value.filter { it.status == Status.PAUSED }.forEach { resume(it.id) }
    fun cancelAll() = _tasks.value.filter { it.isActive || it.status == Status.PAUSED }.forEach { cancel(it.id) }
    fun retryFailed() = _tasks.value.filter { it.status == Status.ERROR }.forEach { resume(it.id) }

    fun clearFinished() {
        val removed = _tasks.value.filter { it.isFinished }
        removed.filter { it.stage != Stage.SAVING }.forEach { deleteInBackground(tempDir(it.id)) }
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
        val now = clock.nowMs()
        val byId = _tasks.value.associateBy { it.id }
        var freed = 0L
        for (f in dirs) {
            val id = idOfCacheEntry(f.name)
            val t = byId[id]
            val stale = when {
                f.isFile && f.extension == "cookie" -> !retainCookie(t?.status)
                f.isFile -> t == null || !t.isActive   // файлы «*.path»/«*.fmt» от прошлых запусков
                t == null -> true
                t.status == Status.DONE || t.status == Status.CANCELED -> true
                t.savingSource != null -> false // готовый результат ждёт свободного места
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
            t == null || (t.status == Status.ERROR && t.savingSource == null && f.extension != "cookie") ||
                t.status == Status.CANCELED || t.status == Status.DONE
        }.orEmpty()
    }

    private const val TEMP_MAX_AGE = 3 * 24 * 60 * 60 * 1000L

    /**
     * Останавливает загрузку целиком (D1): python через библиотеку (так она бросит CanceledException),
     * затем все оставшиеся процессы задачи — aria2c и ffmpeg — по пути к её папке.
     * Повторный проход через полсекунды ловит процесс, запущенный в момент остановки.
     */
    private fun defaultKillProcess(id: String, @Suppress("UNUSED_PARAMETER") attempt: Int, dir: File) {
        FileTransfers.stop(id)
        runCatching { YoutubeDL.getInstance().destroyProcessById(id) }
        FFmpegTool.kill(id)
        runCatching { TaskProcesses.kill(dir) }
    }

    private fun killProcess(id: String, attempt: Int) {
        fun stopOwned() = synchronized(this) {
            if (get(id)?.attempt != attempt) return@synchronized
            processKiller(id, attempt, tempDir(id))
        }
        stopOwned()
        val delayMs = killRecheckDelayMs
        val work: suspend () -> Unit = {
            if (delayMs > 0) kotlinx.coroutines.delay(delayMs)
            // Проверка и kill под тем же замком, что claimNext: новую попытку не заденем.
            stopOwned()
        }
        val s = scope
        if (s != null) s.launch(kotlinx.coroutines.Dispatchers.IO) { work() }
        else kotlinx.coroutines.runBlocking { work() }
    }

    /** Чистая часть восстановления; удаление назначения выполняется вызывающим кодом до resume. */
    internal fun recover(t: DownloadTask): DownloadTask {
        val wasInterrupted = (t.interruptedResume && t.status == Status.PAUSED) || (t.isActive &&
            !(t.status == Status.QUEUED && (t.startAt > 0 || t.sequentialBatch != null)))
        return if (wasInterrupted) t.copy(status = Status.PAUSED, pendingDest = null,
            interruptedResume = true, message = str(R.string.xa_interrupted))
        else t.copy(pendingDest = null, interruptedResume = false)
    }

    // ---------- Сохранение истории (A-03: Room) ----------

    private fun load() {
        val dao = db?.queue() ?: return
        try {
            if (dao.count() == 0) QueueSupport.migrateJsonQueue(store, dao, ::fromJson)
            val list = loadFrom(
                dao,
                deleteDestination = { dest -> appContext?.let { Saver.deleteDestination(it, dest) } != false },
                replaceAll = false,
            )
            QueueSupport.reloadArchive(archiveKeysMemory, db)
            AppLog.i(TAG, "История загружена: ${list.size} шт. (Room)")
        } catch (e: Exception) {
            AppLog.e(TAG, "Не удалось прочитать историю", e)
        }
    }

    internal fun loadFrom(
        dao: com.ytloader.app.data.QueueDao,
        deleteDestination: (String) -> Boolean,
        replaceAll: Boolean,
    ): List<DownloadTask> {
        if (replaceAll) synchronized(interrupted) { interrupted.clear() }
        val list = dao.tasks().map { entity ->
            val task = entity.toTask()
            val cleaned = task.pendingDest?.let(deleteDestination) != false
            val recovered = recover(task).let { if (cleaned) it else it.copy(pendingDest = task.pendingDest) }
            if (recovered.interruptedResume) synchronized(interrupted) { interrupted += task.id }
            recovered
        }
        if (replaceAll) {
            _tasks.value = list
        } else {
            // пока читали, могли успеть добавить новые загрузки — они остаются в конце
            _tasks.update { cur -> list.filter { l -> cur.none { it.id == l.id } } + cur }
        }
        lastSaved = _tasks.value.map(::persisted)
        return list
    }

    internal class TestEnvSnapshot(
        val db: com.ytloader.app.data.QueueDatabase?,
        val cacheRoot: File?,
        val store: File?,
        val tasks: List<DownloadTask>,
        val lastSaved: List<DownloadTask>?,
        val interrupted: Set<String>,
        val clock: Clock,
        val networkPolicy: NetworkPolicy,
        val processKiller: (String, Int, File) -> Unit,
        val killRecheckDelayMs: Long,
        val autoSaveEnabled: Boolean,
        val syncAttemptsForTest: Boolean,
        val isChargingProvider: () -> Boolean,
        val archiveKeys: Set<String>,
    )

    @Synchronized
    internal fun installTestEnvironment(
        database: com.ytloader.app.data.QueueDatabase,
        cacheDir: File,
        clock: Clock = SystemClock,
        networkPolicy: NetworkPolicy = DefaultNetworkPolicy,
        processKiller: (String, Int, File) -> Unit = ::defaultKillProcess,
        killRecheckDelayMs: Long = 500L,
    ): TestEnvSnapshot {
        val snap = TestEnvSnapshot(
            db = db,
            cacheRoot = cacheRoot,
            store = store,
            tasks = _tasks.value,
            lastSaved = lastSaved,
            interrupted = synchronized(interrupted) { interrupted.toSet() },
            clock = this.clock,
            networkPolicy = this.networkPolicy,
            processKiller = this.processKiller,
            killRecheckDelayMs = this.killRecheckDelayMs,
            autoSaveEnabled = autoSaveEnabled,
            syncAttemptsForTest = syncAttemptsForTest,
            isChargingProvider = isChargingProvider,
            archiveKeys = archiveKeys(),
        )
        autoSaveEnabled = false
        syncAttemptsForTest = true
        db = database
        cacheRoot = File(cacheDir, "dl").apply { mkdirs() }
        store = File(cacheDir, "downloads.json")
        this.clock = clock
        this.networkPolicy = networkPolicy
        this.processKiller = processKiller
        this.killRecheckDelayMs = killRecheckDelayMs
        synchronized(interrupted) { interrupted.clear() }
        QueueSupport.reloadArchive(archiveKeysMemory, database)
        _tasks.value = emptyList()
        lastSaved = null
        return snap
    }

    @Synchronized
    internal fun simulateProcessRestart(
        reopenedDb: com.ytloader.app.data.QueueDatabase,
        deleteDestination: (String) -> Boolean,
    ): List<DownloadTask> {
        db = reopenedDb
        QueueSupport.reloadArchive(archiveKeysMemory, reopenedDb)
        return loadFrom(reopenedDb.queue(), deleteDestination, replaceAll = true)
    }

    @Synchronized
    internal fun restoreTestEnvironment(snap: TestEnvSnapshot) {
        db = snap.db
        cacheRoot = snap.cacheRoot
        store = snap.store
        clock = snap.clock
        networkPolicy = snap.networkPolicy
        processKiller = snap.processKiller
        killRecheckDelayMs = snap.killRecheckDelayMs
        isChargingProvider = snap.isChargingProvider
        syncAttemptsForTest = snap.syncAttemptsForTest
        synchronized(interrupted) {
            interrupted.clear()
            interrupted.addAll(snap.interrupted)
        }
        synchronized(archiveKeysMemory) {
            archiveKeysMemory.clear()
            archiveKeysMemory.addAll(snap.archiveKeys)
        }
        _tasks.value = snap.tasks
        lastSaved = snap.lastSaved
        autoSaveEnabled = snap.autoSaveEnabled
    }

    @Volatile private var lastSaved: List<DownloadTask>? = null

    /** Пишет только изменившиеся строки: прогресс в памяти, на диск — чекпойнты. */
    @Synchronized
    private fun saveIfChanged(): Boolean {
        val dao = db?.queue() ?: return false
        val snap = trimForSave(_tasks.value.map(::persisted))
        val prev = lastSaved
        if (snap == prev) return true
        return try {
            val before = prev.orEmpty().associateBy { it.id }
            val changed = snap.filter { before[it.id] != it }
            val keep = snap.mapTo(HashSet()) { it.id }
            val removed = before.keys - keep
            if (changed.isNotEmpty()) dao.upsert(changed.map { it.toEntity() })
            if (removed.isNotEmpty()) dao.delete(removed.toList())
            lastSaved = snap
            true
        } catch (e: Exception) {
            AppLog.e(TAG, "Не удалось сохранить историю", e)
            false
        }
    }

    internal fun trimForSave(list: List<DownloadTask>, max: Int = MAX_SAVED): List<DownloadTask> =
        QueueSupport.trimForSave(list, max)

    private const val MAX_SAVED = 300

    // ---------- История попыток (A-03) ----------

    /** Попытка началась: пишется в фоне, чтобы не задерживать воркер под gate. */
    private fun recordAttemptStart(t: DownloadTask) {
        val dao = db?.queue() ?: return
        val write = {
            saveIfChanged()
            runCatching {
                dao.upsertAttempt(
                    com.ytloader.app.data.AttemptEntity(
                        taskId = t.id, attempt = t.attempt, startedAt = t.startedAt,
                        endedAt = 0, status = t.status.name, error = null,
                    ),
                )
            }.onFailure { AppLog.w(TAG, "Попытка не записана: ${it.message}") }
            Unit
        }
        val s = scope
        if (syncAttemptsForTest || s == null) write()
        else s.launch(kotlinx.coroutines.Dispatchers.IO) { write() }
    }

    /** Попытка закончилась (пауза, отмена, ошибка, готово). */
    private fun recordAttemptEnd(t: DownloadTask) {
        val dao = db?.queue() ?: return
        val endedAt = clock.nowMs()
        val write = {
            runCatching {
                dao.finishAttempt(t.id, t.attempt, endedAt, t.status.name, t.error)
            }
            Unit
        }
        val s = scope
        if (syncAttemptsForTest || s == null) write()
        else s.launch(kotlinx.coroutines.Dispatchers.IO) { write() }
    }


    internal fun toJson(t: DownloadTask): JSONObject = QueueJson.toJson(t)

    internal fun fromJson(j: JSONObject): DownloadTask? = QueueJson.fromJson(j)
}
