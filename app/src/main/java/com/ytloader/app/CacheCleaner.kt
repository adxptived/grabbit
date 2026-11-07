package com.ytloader.app

import android.content.Context
import coil.imageLoader
import java.io.File

/**
 * Кэш приложения для кнопки «Очистить кэш» в настройках: картинки, ответы о видео, недокачанные части
 * завершённых с ошибкой или отменённых загрузок, скачанные обновления и превью уже удалённых задач.
 *
 * Не трогаем: кэш yt-dlp (с ним анализ YouTube быстрее — подписи плеера не скачиваются заново)
 * и превью задач, которые есть в истории (их заново не скачать). Загрузки на паузе и в работе не трогаются.
 */
object CacheCleaner {
    private fun dirs(ctx: Context) = listOf(
        File(ctx.cacheDir, "image_cache"),
        File(ctx.cacheDir, "info"),
    )

    private fun updatesDir(ctx: Context) = File(ctx.cacheDir, "updates")

    /** Скачанное обновление ждёт установки (уведомление «Установить») — свежий файл не удаляем. */
    private fun staleUpdates(ctx: Context): List<File> =
        updatesDir(ctx).listFiles()?.filter { System.currentTimeMillis() - it.lastModified() > UPDATE_KEEP }.orEmpty()

    /** Превью задач, которых нет в истории. */
    private fun orphanThumbs(): List<File> {
        val keep = DownloadRepo.tasks.value.mapTo(HashSet()) { it.id }
        return ThumbCache.files().filter { it.name.removeSuffix(".tmp").removeSuffix(".jpg") !in keep }
    }

    private fun dirSize(f: File): Long =
        if (!f.exists()) 0L else f.walkTopDown().filter { it.isFile }.sumOf { it.length() }

    /** Сколько можно освободить. Не вызывать с главного потока. */
    fun size(ctx: Context): Long =
        dirs(ctx).sumOf(::dirSize) + orphanThumbs().sumOf { it.length() } + staleUpdates(ctx).sumOf(::dirSize) +
            DownloadRepo.staleTempDirs().sumOf(::dirSize)

    /** Очистить; возвращает освобождённые байты. Не вызывать с главного потока. */
    @OptIn(coil.annotation.ExperimentalCoilApi::class)
    fun clear(ctx: Context): Long {
        val before = size(ctx)
        val loader = ctx.imageLoader
        loader.memoryCache?.clear()
        loader.diskCache?.clear()
        dirs(ctx).drop(1).forEach { d -> d.listFiles()?.forEach { it.deleteRecursively() } }
        orphanThumbs().forEach { it.delete() }
        staleUpdates(ctx).forEach { it.deleteRecursively() }
        InfoFetcher.clearCaches()
        DownloadRepo.staleTempDirs().forEach { it.deleteRecursively() }
        val freed = (before - size(ctx)).coerceAtLeast(0)
        AppLog.i("Cache", "Кэш очищен: ${Formats.bytes(freed)}")
        return freed
    }

    private const val UPDATE_KEEP = 30 * 60 * 1000L
}
