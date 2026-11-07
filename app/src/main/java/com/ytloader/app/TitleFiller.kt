package com.ytloader.app

import kotlinx.coroutines.launch

/**
 * Задачи из «Поделиться → Скачать сразу» и пакетной вставки появляются с сырым URL вместо названия.
 * Для YouTube название, автора и обложку берём сразу через oEmbed — без запуска yt-dlp и без ожидания конца загрузки.
 */
object TitleFiller {
    private const val TAG = "Titles"

    fun fill(tasks: List<DownloadTask>) {
        val todo = tasks.filter { it.title == it.url && InfoFetcher.youtubeId(it.url) != null }
        if (todo.isEmpty()) return
        App.scope.launch {
            var filled = 0
            for (t in todo.take(MAX)) {
                val id = InfoFetcher.youtubeId(t.url) ?: continue
                val title = InfoFetcher.quickPreview(t.url)?.first?.trim().orEmpty()
                if (title.isBlank()) continue
                // пока ходили в сеть, задача могла получить название из файла или быть удалена
                if (DownloadRepo.get(t.id)?.title != t.url) continue
                DownloadRepo.update(t.id) {
                    if (it.title != it.url) it else it.copy(title = title, thumbnail = it.thumbnail ?: thumbUrl(id))
                }
                DownloadRepo.get(t.id)?.let { ThumbCache.fetchMissing(listOf(it)) }
                filled++
            }
            if (filled > 0) AppLog.i(TAG, "Названия подставлены: $filled из ${todo.size}")
        }
    }

    fun thumbUrl(id: String) = "https://i.ytimg.com/vi/$id/hqdefault.jpg"

    /** Длинный список ссылок — подписываем первые, остальные получат название из файла. */
    private const val MAX = 50
}
