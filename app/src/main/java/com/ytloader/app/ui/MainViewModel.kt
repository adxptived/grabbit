package com.ytloader.app.ui

import android.os.Bundle
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.ytloader.app.AppLog
import com.ytloader.app.Engine
import com.ytloader.app.Entry
import com.ytloader.app.InfoFetcher
import com.ytloader.app.MediaInfo
import com.ytloader.app.QualityOption
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Состояние главного экрана и вкладок в SavedStateHandle (U-02, U-03, U-04, N-06, P-20, X-08, X-09):
 * выбор качества, обрезка, выбранные серии и выделение задач переживают поворот и пересоздание.
 */
@Suppress("TooManyFunctions")
class MainViewModel(private val saved: SavedStateHandle) : ViewModel() {

    data class QualityChoice(
        val url: String,
        val audioOnly: Boolean,
        val height: Int,
        val selector: String,
    )

    data class TrimDraft(
        val url: String,
        val enabled: Boolean,
        val start: String,
        val end: String,
        val precise: Boolean,
    )

    internal var pendingDeleteConsent: Bundle?
        get() = saved["pending_delete_consent"]
        set(value) { saved["pending_delete_consent"] = value }

    var downloadsSection: String
        get() = saved.get<String>(KEY_DL_SECTION) ?: DL_SECTION_AUTO
        set(value) { saved[KEY_DL_SECTION] = value }

    var selectedDetailTaskId: String?
        get() = saved.get<String>(KEY_DETAIL_TASK)
        set(value) { saved[KEY_DETAIL_TASK] = value }

    internal var appliedQualityRuleText: String? = null
    internal var lastRequestedUrl: String? = null

    private val _selectedTaskIds = MutableStateFlow(saved.get<ArrayList<String>>(KEY_SELECTED_TASKS)?.toSet().orEmpty())
    val selectedTaskIds = _selectedTaskIds.asStateFlow()

    val isSelectionMode: Boolean get() = _selectedTaskIds.value.isNotEmpty()

    fun toggleTaskSelection(id: String) {
        val next = _selectedTaskIds.value.toMutableSet()
        if (!next.add(id)) next.remove(id)
        setSelectedTasks(next)
    }

    fun setSelectedTasks(ids: Set<String>) {
        _selectedTaskIds.value = ids
        saved[KEY_SELECTED_TASKS] = ArrayList(ids)
    }

    fun clearTaskSelection() = setSelectedTasks(emptySet())

    sealed interface Screen {
        data object Idle : Screen
        data class Loading(
            val url: String,
            val ytId: String?,
            val title: String? = null,
            val author: String? = null,
            val thumbnail: String? = null,
        ) : Screen
        data class Loaded(val info: MediaInfo) : Screen
        data class Searching(val query: String, val series: Boolean = false) : Screen
        data class Results(val query: String, val list: List<Entry>, val series: Boolean = false) : Screen
        data class NothingFound(val query: String, val series: Boolean = false) : Screen
        data class Failed(val raw: String) : Screen
    }

    private val _screen = MutableStateFlow<Screen>(Screen.Idle)
    val screen = _screen.asStateFlow()

    private var autoEnqueue = false
    private var job: Job? = null
    private var prefetchJob: Job? = null
    private var playlistExtraJob: Job? = null
    private val inflight = HashMap<String, Deferred<MediaInfo>>()

    // ---------- Состояние карточки в SavedStateHandle (U-02, U-03, U-04) ----------

    fun savedQuality(url: String): QualityChoice? {
        if (saved.get<String>(KEY_SEL_URL) != url) return null
        val selector = saved.get<String>(KEY_SEL_SELECTOR) ?: return null
        return QualityChoice(
            url = url,
            audioOnly = saved.get<Boolean>(KEY_SEL_AUDIO) ?: false,
            height = saved.get<Int>(KEY_SEL_HEIGHT) ?: 0,
            selector = selector,
        )
    }

    fun saveQuality(url: String, option: QualityOption) {
        saved[KEY_SEL_URL] = url
        saved[KEY_SEL_AUDIO] = option.audioOnly
        saved[KEY_SEL_HEIGHT] = option.height
        saved[KEY_SEL_SELECTOR] = option.selector
    }

    fun savedTrim(url: String): TrimDraft? {
        if (saved.get<String>(KEY_TRIM_URL) != url) return null
        return TrimDraft(
            url = url,
            enabled = saved.get<Boolean>(KEY_TRIM_ENABLED) ?: false,
            start = saved.get<String>(KEY_TRIM_START) ?: "0:00",
            end = saved.get<String>(KEY_TRIM_END) ?: "",
            precise = saved.get<Boolean>(KEY_TRIM_PRECISE) ?: false,
        )
    }

    fun saveTrim(url: String, enabled: Boolean, start: String, end: String, precise: Boolean) {
        saved[KEY_TRIM_URL] = url
        saved[KEY_TRIM_ENABLED] = enabled
        saved[KEY_TRIM_START] = start
        saved[KEY_TRIM_END] = end
        saved[KEY_TRIM_PRECISE] = precise
    }

    fun selectedEntries(info: MediaInfo): Set<String> {
        if (!info.isPlaylist) return emptySet()
        if (saved.get<String>(KEY_ENTRIES_URL) == info.url) {
            return saved.get<ArrayList<String>>(KEY_ENTRY_URLS)?.toSet().orEmpty()
        }
        val initial = info.entries.filter { it.checked && !it.failedSeason }.mapTo(LinkedHashSet()) { it.url }
        saveSelectedEntries(info.url, initial)
        return initial
    }

    fun toggleEntrySelected(info: MediaInfo, entryUrl: String): Set<String> {
        val next = selectedEntries(info).toMutableSet()
        if (!next.add(entryUrl)) next.remove(entryUrl)
        saveSelectedEntries(info.url, next)
        return next
    }

    fun saveSelectedEntries(url: String, urls: Set<String>) {
        saved[KEY_ENTRIES_URL] = url
        saved[KEY_ENTRY_URLS] = ArrayList(urls)
    }

    // ---------- Анализ и поиск ----------

    fun fetch(url: String, autoEnqueue: Boolean = false) {
        lastRequestedUrl = url
        saved[KEY_URL] = url
        saved.remove<String>(KEY_QUERY)
        this.autoEnqueue = autoEnqueue
        job?.cancel()
        prefetchJob?.cancel()
        InfoFetcher.cached(url)?.let { _screen.value = Screen.Loaded(it); return }

        val ytId = InfoFetcher.youtubeId(url)
        val quick = ytId?.let { com.ytloader.app.YtQuick.cached(it) }
        _screen.value = if (quick != null) Screen.Loaded(quick) else Screen.Loading(url, ytId)
        val started = System.currentTimeMillis()
        job = viewModelScope.launch {
            launchFastHints(url, ytId, quick, started)
            try {
                val info = obtain(url).await()
                AppLog.i("UI", "Карточка видео за ${System.currentTimeMillis() - started} мс")
                _screen.value = Screen.Loaded(info)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                handleFetchFailure(url, e)
            }
        }
    }

    private fun kotlinx.coroutines.CoroutineScope.launchFastHints(
        url: String,
        ytId: String?,
        quick: MediaInfo?,
        started: Long,
    ) {
        if (quick == null && InfoFetcher.supportsQuickPreview(url)) {
            launch {
                val p = withContext(Dispatchers.IO) { InfoFetcher.quickPreview(url) } ?: return@launch
                val cur = _screen.value
                if (cur is Screen.Loading && cur.url == url) {
                    _screen.value = cur.copy(title = p.title, author = p.author, thumbnail = p.thumbnail)
                }
            }
        }
        if (ytId != null && quick == null) {
            launch {
                val q = withContext(Dispatchers.IO) {
                    runCatching { com.ytloader.app.YtQuick.info(ytId) }
                        .onFailure { AppLog.w("Info", "Быстрые качества не получены: ${it.message}") }
                        .getOrNull()
                } ?: return@launch
                val cur = _screen.value
                if (cur is Screen.Loading && cur.url == url) {
                    AppLog.i("UI", "Качества напрямую за ${System.currentTimeMillis() - started} мс")
                    _screen.value = Screen.Loaded(q)
                }
            }
        }
    }

    private fun handleFetchFailure(url: String, e: Throwable) {
        val cur = _screen.value
        if (cur is Screen.Loaded && cur.info.url.contains(ytIdOrEmpty(url))) {
            AppLog.w("Info", "yt-dlp не получил данные, оставляю быстрые качества: ${e.message?.lineSequence()?.lastOrNull { it.isNotBlank() }}")
        } else {
            AppLog.e("Info", "Не удалось получить информацию: $url", e)
            _screen.value = Screen.Failed(e.message ?: e.toString())
        }
    }

    /** N-19: догрузить следующую порцию записей обрезанного плейлиста. */
    fun loadMorePlaylist(onDone: (Boolean, Int) -> Unit = { _, _ -> }) {
        val cur = (_screen.value as? Screen.Loaded)?.info ?: return
        if (!cur.isPlaylist || !cur.truncated || playlistExtraJob?.isActive == true) return
        val startIdx = cur.entries.size + 1
        playlistExtraJob = viewModelScope.launch {
            val extra = withContext(Dispatchers.IO) {
                runCatching {
                    Engine.awaitReady()
                    InfoFetcher.fetchPlaylistPage(cur.url, startIdx)
                }.getOrElse { emptyList() }
            }
            if (extra.isEmpty()) {
                onDone(false, 0)
                return@launch
            }
            val latest = (_screen.value as? Screen.Loaded)?.info ?: cur
            val existingUrls = latest.entries.mapTo(HashSet()) { it.url }
            val fresh = extra.filter { existingUrls.add(it.url) }
            val combined = latest.entries + fresh
            val selected = selectedEntries(latest).toMutableSet().apply {
                fresh.filter { it.checked && !it.failedSeason }.forEach { add(it.url) }
            }
            saveSelectedEntries(latest.url, selected)
            val newTotal = maxOf(latest.total, combined.size)
            _screen.value = Screen.Loaded(
                latest.copy(entries = combined, total = newTotal, truncated = extra.size >= 200 && combined.size < newTotal),
            )
            onDone(true, fresh.size)
        }
    }

    /** N-20: повторить загрузку сезона, который не удалось получить при открытии сериала. */
    fun retryFailedSeason(failed: Entry, onResult: (Boolean) -> Unit = {}) {
        val cur = (_screen.value as? Screen.Loaded)?.info ?: return
        if (!failed.failedSeason || playlistExtraJob?.isActive == true) return
        playlistExtraJob = viewModelScope.launch {
            val loaded = withContext(Dispatchers.IO) {
                runCatching {
                    Engine.awaitReady()
                    InfoFetcher.retrySeason(failed.url, failed.title, failed.seasonNo)
                }.getOrNull()
            }
            if (loaded.isNullOrEmpty()) {
                onResult(false)
                return@launch
            }
            val latest = (_screen.value as? Screen.Loaded)?.info ?: cur
            val nextEntries = latest.entries.flatMap { e ->
                if (e.failedSeason && e.url == failed.url) loaded else listOf(e)
            }
            val nextSelected = selectedEntries(latest).toMutableSet().apply {
                loaded.filter { it.checked }.forEach { add(it.url) }
            }
            saveSelectedEntries(latest.url, nextSelected)
            _screen.value = Screen.Loaded(latest.copy(entries = nextEntries, total = maxOf(latest.total, nextEntries.size)))
            onResult(true)
        }
    }

    fun prefetch(url: String, delayMs: Long = 0) {
        if (InfoFetcher.cached(url) != null) return
        prefetchJob?.cancel()
        prefetchJob = viewModelScope.launch {
            if (delayMs > 0) delay(delayMs)
            AppLog.d("Info", "Предзагрузка: $url")
            InfoFetcher.youtubeId(url)?.let { id ->
                launch(Dispatchers.IO) { runCatching { com.ytloader.app.YtQuick.info(id) } }
            }
            obtain(url)
        }
    }

    /** P-20: отмена предзагрузки и активного анализа при очистке поля ввода. */
    fun cancelPrefetch() {
        prefetchJob?.cancel()
        prefetchJob = null
    }

    private fun obtain(url: String): Deferred<MediaInfo> = synchronized(inflight) {
        inflight[url]?.takeIf { it.isActive || (it.isCompleted && !it.isCancelled && it.getCompletionExceptionOrNull() == null) }
            ?: viewModelScope.async(Dispatchers.IO) {
                InfoFetcher.fileInfo(url) ?: run {
                    Engine.awaitReady()
                    InfoFetcher.fetch(url)
                }
            }.also { d ->
                inflight[url] = d
                d.invokeOnCompletion { synchronized(inflight) { if (inflight[url] === d) inflight.remove(url) } }
            }
    }

    var searchSeries: Boolean
        get() = saved.get<Boolean>(KEY_SERIES) ?: false
        set(v) { saved[KEY_SERIES] = v }

    fun search(query: String, series: Boolean = searchSeries) {
        lastRequestedUrl = null
        searchSeries = series
        saved[KEY_QUERY] = query
        saved.remove<String>(KEY_URL)
        autoEnqueue = false
        job?.cancel()
        prefetchJob?.cancel()
        _screen.value = Screen.Searching(query, series)
        job = viewModelScope.launch {
            try {
                val list = withContext(Dispatchers.IO) { InfoFetcher.search(query, series = series) }
                _screen.value = if (list.isEmpty()) Screen.NothingFound(query, series) else Screen.Results(query, list, series)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                AppLog.e("Info", "Ошибка поиска «$query»", e)
                _screen.value = Screen.Failed(e.message ?: e.toString())
            }
        }
    }

    fun clear() {
        lastRequestedUrl = null
        saved.remove<String>(KEY_URL)
        saved.remove<String>(KEY_QUERY)
        autoEnqueue = false
        job?.cancel()
        cancelPrefetch()
        playlistExtraJob?.cancel()
        _screen.value = Screen.Idle
    }

    fun consumeAutoEnqueue(): Boolean = autoEnqueue.also { autoEnqueue = false }

    init {
        saved.get<String>(KEY_URL)?.let { fetch(it) }
            ?: saved.get<String>(KEY_QUERY)?.let { search(it) }
    }

    private fun ytIdOrEmpty(url: String) = InfoFetcher.youtubeId(url) ?: "\u0000"

    internal companion object {
        const val DL_SECTION_AUTO = "auto"
        const val DL_SECTION_QUEUE = "queue"
        const val DL_SECTION_LIBRARY = "library"

        private const val KEY_URL = "url"
        private const val KEY_QUERY = "query"
        private const val KEY_SERIES = "search_series"
        private const val KEY_SEL_URL = "sel_url"
        private const val KEY_SEL_AUDIO = "sel_audio"
        private const val KEY_SEL_HEIGHT = "sel_height"
        private const val KEY_SEL_SELECTOR = "sel_selector"
        private const val KEY_TRIM_URL = "trim_url"
        private const val KEY_TRIM_ENABLED = "trim_enabled"
        private const val KEY_TRIM_START = "trim_start"
        private const val KEY_TRIM_END = "trim_end"
        private const val KEY_TRIM_PRECISE = "trim_precise"
        private const val KEY_ENTRIES_URL = "entries_url"
        private const val KEY_ENTRY_URLS = "entry_urls"
        private const val KEY_SELECTED_TASKS = "selected_tasks"
        private const val KEY_DL_SECTION = "dl_section"
        private const val KEY_DETAIL_TASK = "detail_task"
    }
}
