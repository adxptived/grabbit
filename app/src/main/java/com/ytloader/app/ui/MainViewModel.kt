package com.ytloader.app.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.ytloader.app.AppLog
import com.ytloader.app.Engine
import com.ytloader.app.Entry
import com.ytloader.app.InfoFetcher
import com.ytloader.app.MediaInfo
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
 * Состояние главного экрана: карточка видео и поиск. Живёт дольше Activity,
 * поэтому поворот экрана не прерывает загрузку информации.
 */
class MainViewModel(private val saved: androidx.lifecycle.SavedStateHandle) : ViewModel() {

    internal var pendingDeleteConsent: android.os.Bundle?
        get() = saved["pending_delete_consent"]
        set(value) { saved["pending_delete_consent"] = value }


    sealed interface Screen {
        data object Idle : Screen
        /** Ждём ответ yt-dlp; для YouTube уже есть превью и, возможно, название */
        data class Loading(
            val url: String, val ytId: String?, val title: String? = null,
            val author: String? = null, val thumbnail: String? = null,
        ) : Screen
        data class Loaded(val info: MediaInfo) : Screen
        data class Searching(val query: String, val series: Boolean = false) : Screen
        data class Results(val query: String, val list: List<Entry>, val series: Boolean = false) : Screen
        data class NothingFound(val query: String, val series: Boolean = false) : Screen
        data class Failed(val raw: String) : Screen
    }

    private val _screen = MutableStateFlow<Screen>(Screen.Idle)
    val screen = _screen.asStateFlow()

    /** Ссылка пришла через «Поделиться» с включённой быстрой загрузкой */
    private var autoEnqueue = false

    private var job: Job? = null
    private var prefetchJob: Job? = null
    private val inflight = HashMap<String, Deferred<MediaInfo>>()

    fun fetch(url: String, autoEnqueue: Boolean = false) {
        saved[KEY_URL] = url
        saved.remove<String>(KEY_QUERY)
        this.autoEnqueue = autoEnqueue
        job?.cancel()
        // 1) кэш — мгновенно
        InfoFetcher.cached(url)?.let { _screen.value = Screen.Loaded(it); return }

        // 2) для YouTube — мгновенное превью, пока yt-dlp получает форматы;
        //    качества уже получены прямым запросом (предзагрузка из буфера обмена) — сразу карточка
        val ytId = InfoFetcher.youtubeId(url)
        val quick = ytId?.let { com.ytloader.app.YtQuick.cached(it) }
        _screen.value = if (quick != null) Screen.Loaded(quick) else Screen.Loading(url, ytId)
        val started = System.currentTimeMillis()
        job = viewModelScope.launch {
            if (quick == null && InfoFetcher.supportsQuickPreview(url)) launch {
                val p = withContext(Dispatchers.IO) { InfoFetcher.quickPreview(url) } ?: return@launch
                val cur = _screen.value
                if (cur is Screen.Loading && cur.url == url) {
                    _screen.value = cur.copy(title = p.title, author = p.author, thumbnail = p.thumbnail)
                }
            }
            // YouTube: качества одним прямым запросом — карточка готова, пока yt-dlp ещё думает;
            // его полный ответ потом тихо подменит данные (для быстрого старта загрузки)
            if (ytId != null && quick == null) launch {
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
            try {
                val info = obtain(url).await()
                AppLog.i("UI", "Карточка видео за ${System.currentTimeMillis() - started} мс")
                _screen.value = Screen.Loaded(info)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                val cur = _screen.value
                if (cur is Screen.Loaded && cur.info.url.contains(ytIdOrEmpty(url))) {
                    // карточка уже показана по быстрому ответу — оставляем её, загрузка проанализирует ссылку сама
                    AppLog.w("Info", "yt-dlp не получил данные, оставляю быстрые качества: ${e.message?.lineSequence()?.lastOrNull { it.isNotBlank() }}")
                } else {
                    AppLog.e("Info", "Не удалось получить информацию: $url", e)
                    _screen.value = Screen.Failed(e.message ?: e.toString())
                }
            }
        }
    }

    /**
     * Начать получение информации заранее (ссылка в буфере обмена или вставлена в поле),
     * не меняя экран. Когда пользователь нажмёт «Найти», ответ уже будет готов или в пути.
     */
    fun prefetch(url: String, delayMs: Long = 0) {
        if (InfoFetcher.cached(url) != null) return
        prefetchJob?.cancel()
        prefetchJob = viewModelScope.launch {
            if (delayMs > 0) delay(delayMs)
            AppLog.d("Info", "Предзагрузка: $url")
            // качества прямым запросом — к нажатию «Найти» карточка будет готова сразу
            InfoFetcher.youtubeId(url)?.let { id ->
                launch(Dispatchers.IO) { runCatching { com.ytloader.app.YtQuick.info(id) } }
            }
            obtain(url)
        }
    }

    /** Один запрос yt-dlp на ссылку: повторный вызов подхватывает уже идущий. */
    private fun obtain(url: String): Deferred<MediaInfo> = synchronized(inflight) {
        inflight[url]?.takeIf { it.isActive || (it.isCompleted && !it.isCancelled && it.getCompletionExceptionOrNull() == null) }
            ?: viewModelScope.async(Dispatchers.IO) {
                // 5.15: прямая ссылка на файл — карточка по ответу сервера, движок не нужен
                InfoFetcher.fileInfo(url) ?: run {
                    Engine.awaitReady()
                    InfoFetcher.fetch(url)
                }
            }.also { d ->
                inflight[url] = d
                d.invokeOnCompletion { synchronized(inflight) { if (inflight[url] === d) inflight.remove(url) } }
            }
    }

    /** Что ищем: видео или сериалы (плейлисты) */
    var searchSeries: Boolean
        get() = saved.get<Boolean>(KEY_SERIES) ?: false
        set(v) { saved[KEY_SERIES] = v }

    fun search(query: String, series: Boolean = searchSeries) {
        searchSeries = series
        saved[KEY_QUERY] = query
        saved.remove<String>(KEY_URL)
        autoEnqueue = false
        job?.cancel()
        _screen.value = Screen.Searching(query, series)
        job = viewModelScope.launch {
            try {
                // поиск ходит в сеть и может запустить yt-dlp — только в фоновом потоке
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
        saved.remove<String>(KEY_URL)
        saved.remove<String>(KEY_QUERY)
        autoEnqueue = false
        job?.cancel()
        _screen.value = Screen.Idle
    }

    /** true один раз после загрузки карточки, если её нужно сразу поставить в очередь. */
    fun consumeAutoEnqueue(): Boolean = autoEnqueue.also { autoEnqueue = false }

    init {
        // система выгрузила приложение из памяти — возвращаем открытое видео или поиск
        saved.get<String>(KEY_URL)?.let { fetch(it) }
            ?: saved.get<String>(KEY_QUERY)?.let { search(it) }
    }

    private fun ytIdOrEmpty(url: String) = InfoFetcher.youtubeId(url) ?: "\u0000"

    private companion object {
        const val KEY_URL = "url"
        const val KEY_QUERY = "query"
        const val KEY_SERIES = "search_series"
    }
}
