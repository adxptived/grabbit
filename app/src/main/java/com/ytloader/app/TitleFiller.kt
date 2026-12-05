package com.ytloader.app

import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Задачи из «Поделиться → Скачать сразу» и пакетной вставки появляются с сырым URL вместо названия.
 * Для YouTube и Vimeo название, автора и обложку берём сразу через oEmbed — без запуска yt-dlp и без ожидания конца загрузки.
 */
object TitleFiller {
    private const val TAG = "Titles"

    fun fill(tasks: List<DownloadTask>) {
        val todo = tasks.filter { it.title == it.url && InfoFetcher.supportsQuickPreview(it.url) }
        if (todo.isEmpty()) return
        App.scope.launch {
            val filled = AtomicInteger()
            var done = 0
            // по [PARALLEL] запросов сразу: пачка из сотни ссылок подписывается в разы быстрее
            todo.chunked(PARALLEL).forEach { chunk ->
                coroutineScope {
                    chunk.map { t ->
                        async {
                            val preview = InfoFetcher.quickPreview(t.url) ?: return@async
                            // пока ходили в сеть, задача могла получить название из файла или быть удалена
                            if (DownloadRepo.get(t.id)?.title != t.url) return@async
                            DownloadRepo.update(t.id) {
                                if (it.title != it.url) it else it.copy(
                                    title = preview.title,
                                    thumbnail = it.thumbnail ?: preview.thumbnail,
                                )
                            }
                            DownloadRepo.get(t.id)?.let { ThumbCache.fetchMissing(listOf(it)) }
                            filled.incrementAndGet()
                        }
                    }.awaitAll()
                }
                done += chunk.size
                // F-09: дозаполняем весь список, но после первых [FAST_BATCH] — не спеша,
                // чтобы сотни ссылок не превратились в шквал запросов к YouTube
                if (done >= FAST_BATCH) delay(1_500)
            }
            if (filled.get() > 0) AppLog.i(TAG, "Названия подставлены: ${filled.get()} из ${todo.size}")
        }
    }

    fun thumbUrl(id: String) = "https://i.ytimg.com/vi/$id/hqdefault.jpg"

    /** Первые столько ссылок подписываем без пауз; остальные — порциями в фоне. */
    private const val FAST_BATCH = 50

    /** Одновременных запросов oEmbed: больше — быстрее, но лишние параллельные запросы к YouTube ни к чему. */
    private const val PARALLEL = 4
}
