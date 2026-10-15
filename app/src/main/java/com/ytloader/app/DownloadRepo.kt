package com.ytloader.app

import android.content.Context
import com.yausername.youtubedl_android.YoutubeDL
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.sample
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

enum class Status { QUEUED, RUNNING, PAUSED, DONE, ERROR, CANCELED }

/** Этап загрузки — для подробного статуса. */
enum class Stage(val title: String) {
    WAITING("В очереди"),
    CONNECTING("Подключение"),
    VIDEO("Загрузка видео"),
    AUDIO("Загрузка звука"),
    MERGING("Склейка видео и звука"),
    POSTPROCESS("Обработка"),
    SAVING("Сохранение"),
    FINISHED("Готово"),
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
    val message: String = "В очереди",
    val createdAt: Long = System.currentTimeMillis(),
    val startedAt: Long = 0,
    val finishedAt: Long = 0,
    val fileSize: Long = 0,
    val resultUri: String? = null,
    val mime: String? = null,
    val savedPath: String? = null,
    val error: String? = null,
) {
    val isActive get() = status == Status.QUEUED || status == Status.RUNNING
    /** Ждёт своего времени по расписанию */
    val isScheduled get() = status == Status.QUEUED && startAt > System.currentTimeMillis()
    val isFinished get() = status == Status.DONE || status == Status.ERROR || status == Status.CANCELED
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
                // превью: сохраняем недостающие, удаляем от записей, которых больше нет
                ThumbCache.prune(_tasks.value.map { it.id }.toSet())
                ThumbCache.fetchMissing(_tasks.value)
            }
            // на диск — не чаще раза в 2 секунды и только когда изменилось что-то, что
            // переживёт перезапуск: проценты идущей загрузки пишутся шагами по 5%
            _tasks.sample(2000)
                .map { list -> list.map(::persisted) }
                .distinctUntilChanged()
                .collect { save(it) }
        }
    }

    fun tempDir(id: String) = File(cacheRoot, id)

    /** Сюда yt-dlp записывает путь готового файла (вне папки загрузки, чтобы не путать с видео). */
    fun resultPathFile(id: String) = File(cacheRoot, "$id.path")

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
        _tasks.update { l ->
            val i = l.indexOfFirst { it.id == id }
            if (i < 0) return@update l
            val old = l[i]
            val new = f(old)
            // ничего не поменялось — не будим экран, уведомление и запись на диск
            if (new == old) l else l.toMutableList().also { it[i] = new }
        }
    }

    /** То, что сохраняется на диск: без быстро меняющихся полей идущей загрузки. */
    private fun persisted(t: DownloadTask): DownloadTask {
        val base = t.copy(speed = "", speedBps = 0, eta = 0, connections = 0, fragment = "", partProgress = 0f)
        return if (t.status != Status.RUNNING) base
        else base.copy(progress = (t.progress / 5f).toInt() * 5f, downloaded = 0, total = 0, message = "")
    }

    /** Атомарно берёт следующую задачу из очереди и помечает её как выполняющуюся. */
    @Synchronized
    fun claimNext(): DownloadTask? {
        val next = _tasks.value.firstOrNull { it.status == Status.QUEUED && !it.isScheduled } ?: return null
        val claimed = next.copy(
            status = Status.RUNNING, stage = Stage.CONNECTING, message = "Подключение…",
            startedAt = if (next.startedAt == 0L) System.currentTimeMillis() else next.startedAt,
            speed = "", speedBps = 0, eta = 0, error = null,
        )
        update(next.id) { claimed }
        return claimed
    }

    /** Есть что качать прямо сейчас (запланированные на потом не считаются). */
    fun hasQueued() = _tasks.value.any { it.status == Status.QUEUED && !it.isScheduled }

    /** Ближайшее время запланированной загрузки или 0. */
    fun nextScheduled(): Long = _tasks.value.filter { it.isScheduled }.minOfOrNull { it.startAt } ?: 0L
    fun runningCount() = _tasks.value.count { it.status == Status.RUNNING }
    fun queuedCount() = _tasks.value.count { it.status == Status.QUEUED }

    fun pause(id: String, reason: String = "Пауза") {
        val t = get(id) ?: return
        if (!t.isActive) return
        // файл уже скачан и копируется в «Загрузки» — пауза только потеряла бы готовый результат
        if (t.stage == Stage.SAVING) return
        update(id) { it.copy(status = Status.PAUSED, message = reason, speed = "", speedBps = 0, eta = 0) }
        if (t.status == Status.RUNNING) killProcess(id)
        AppLog.i(TAG, "Пауза: «${t.title}»")
    }

    fun resume(id: String) {
        val t = get(id) ?: return
        if (t.status == Status.PAUSED || t.status == Status.ERROR || t.status == Status.CANCELED) {
            // «Продолжить» вручную — значит сейчас, даже если загрузка была запланирована
            update(id) { it.copy(status = Status.QUEUED, stage = Stage.WAITING, message = "В очереди", error = null, startAt = 0) }
            AppLog.i(TAG, "Продолжить: «${t.title}»")
        }
    }

    /** Запланированную загрузку — начать сейчас. */
    fun startNow(id: String) {
        update(id) { if (it.isScheduled) it.copy(startAt = 0, message = "В очереди") else it }
        AppLog.i(TAG, "Начать сейчас: «${get(id)?.title}»")
    }

    fun cancel(id: String) {
        val t = get(id) ?: return
        if (t.status == Status.DONE || t.status == Status.CANCELED) return
        update(id) { it.copy(status = Status.CANCELED, message = "Отменено", speed = "", speedBps = 0, eta = 0) }
        if (t.status == Status.RUNNING) killProcess(id) else deleteInBackground(tempDir(id))
        AppLog.i(TAG, "Отменено: «${t.title}»")
    }

    fun remove(id: String) {
        cancel(id)
        deleteInBackground(tempDir(id))
        ThumbCache.delete(id)
        _tasks.update { l -> l.filterNot { it.id == id } }
    }

    fun pauseAll(reason: String = "Пауза") = _tasks.value.filter { it.isActive }.forEach { pause(it.id, reason) }
    /** Продолжить загрузки, прерванные закрытием приложения. Возвращает их число. */
    fun resumeInterrupted(): Int {
        val ids = synchronized(interrupted) { interrupted.toList().also { interrupted.clear() } }
        var n = 0
        ids.forEach { id -> if (get(id)?.status == Status.PAUSED) { resume(id); n++ } }
        if (n > 0) AppLog.i(TAG, "Продолжаю прерванные загрузки: $n")
        return n
    }

    /** Вернуть идущую загрузку в очередь (нет сети) — недокачанное сохраняется. */
    fun requeue(id: String, reason: String) {
        val t = get(id) ?: return
        if (t.status != Status.RUNNING) return
        update(id) { it.copy(status = Status.QUEUED, stage = Stage.WAITING, message = reason, speed = "", speedBps = 0, eta = 0) }
        killProcess(id)
    }

    /** Подписать ожидающие в очереди (например, «Жду Wi-Fi»). */
    fun markQueued(reason: String) {
        _tasks.value.filter { it.status == Status.QUEUED && !it.isScheduled && it.message != reason }.forEach { t ->
            update(t.id) { it.copy(message = reason) }
        }
    }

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
            val id = f.name.removeSuffix(".path")
            val t = byId[id]
            val stale = when {
                f.isFile -> t == null || !t.isActive   // файлы «*.path» от прошлых запусков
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
            val t = byId[f.name.removeSuffix(".path")]
            t == null || t.status == Status.ERROR || t.status == Status.CANCELED || t.status == Status.DONE
        }.orEmpty()
    }

    private const val TEMP_MAX_AGE = 3 * 24 * 60 * 60 * 1000L

    private fun killProcess(id: String) {
        runCatching { YoutubeDL.getInstance().destroyProcessById(id) }
        FFmpegTool.kill(id)
    }

    // ---------- Сохранение истории ----------

    private fun load() {
        val f = store ?: return
        if (!f.exists()) return
        try {
            val arr = JSONArray(f.readText())
            val list = (0 until arr.length()).mapNotNull { i -> arr.optJSONObject(i)?.let(::fromJson) }
                .map {
                    // процесс был убит — такие задачи ставим на паузу, их можно продолжить
                    if (it.isActive) {
                        synchronized(interrupted) { interrupted += it.id }
                        it.copy(status = Status.PAUSED, message = "Прервано — нажмите «Продолжить»")
                    } else it
                }
            // пока читали, могли успеть добавить новые загрузки — они остаются в конце
            _tasks.update { cur -> list.filter { l -> cur.none { it.id == l.id } } + cur }
            AppLog.i(TAG, "История загружена: ${list.size} шт.")
        } catch (e: Exception) {
            AppLog.e(TAG, "Не удалось прочитать историю", e)
        }
    }

    private fun save(list: List<DownloadTask>) {
        val f = store ?: return
        try {
            val arr = JSONArray()
            list.takeLast(300).forEach { arr.put(toJson(it)) }
            val tmp = File(f.parentFile, f.name + ".tmp")
            tmp.writeText(arr.toString())
            if (!tmp.renameTo(f)) {
                // на некоторых ФС rename поверх существующего файла не срабатывает
                f.delete()
                if (!tmp.renameTo(f)) error("не удалось переименовать ${tmp.name}")
            }
        } catch (e: Exception) {
            AppLog.e(TAG, "Не удалось сохранить историю", e)
        }
    }

    private fun toJson(t: DownloadTask) = JSONObject().apply {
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
    }

    private fun fromJson(j: JSONObject): DownloadTask? {
        val url = j.optString("url").takeIf { it.isNotEmpty() } ?: return null
        fun s(k: String) = j.optString(k).takeIf { it.isNotEmpty() }
        return DownloadTask(
            id = j.optString("id", UUID.randomUUID().toString()), url = url,
            title = j.optString("title", url), thumbnail = s("thumbnail"),
            platform = j.optString("platform", "Видео"), quality = j.optString("quality"),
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
        )
    }
}
