package com.ytloader.app

import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch

/**
 * Задачи из «Поделиться → Скачать сразу» и пакетной вставки появляются с сырым URL вместо названия.
 * Для YouTube название, автора и обложку берём сразу через oEmbed — без запуска yt-dlp и без ожидания конца загрузки.
 */
object TitleFiller {
    private const val TAG = "Titles"

    fun fill(tasks: List<DownloadTask>) {
        val todo = tasks.filter { it.title == it.url && InfoFetcher.youtubeId(it.url) != null }.take(MAX)
        if (todo.isEmpty()) return
        App.scope.launch {
            val filled = AtomicInteger()
            // по [PARALLEL] запросов сразу: пачка из сотни ссылок подписывается в разы быстрее
            todo.chunked(PARALLEL).forEach { chunk ->
                coroutineScope {
                    chunk.map { t ->
                        async {
                            val id = InfoFetcher.youtubeId(t.url) ?: return@async
                            val title = InfoFetcher.quickPreview(t.url)?.first?.trim().orEmpty()
                            if (title.isBlank()) return@async
                            // пока ходили в сеть, задача могла получить название из файла или быть удалена
                            if (DownloadRepo.get(t.id)?.title != t.url) return@async
                            DownloadRepo.update(t.id) {
                                if (it.title != it.url) it else it.copy(title = title, thumbnail = it.thumbnail ?: thumbUrl(id))
                            }
                            DownloadRepo.get(t.id)?.let { ThumbCache.fetchMissing(listOf(it)) }
                            filled.incrementAndGet()
                        }
                    }.awaitAll()
                }
            }
            if (filled.get() > 0) AppLog.i(TAG, "Названия подставлены: ${filled.get()} из ${todo.size}")
        }
    }

    fun thumbUrl(id: String) = "https://i.ytimg.com/vi/$id/hqdefault.jpg"

    /** Длинный список ссылок — подписываем первые, остальные получат название из файла. */
    private const val MAX = 50

    /** Одновременных запросов oEmbed: больше — быстрее, но лишние параллельные запросы к YouTube ни к чему. */
    private const val PARALLEL = 4
}
