package com.ytloader.app

import android.content.Context
import coil.imageLoader
import java.io.File

/**
 * Кэш приложения для кнопки «Очистить кэш» в настройках:
 * картинки, сохранённые превью, ответы о видео, кэш yt-dlp и недокачанные части
 * завершённых с ошибкой или отменённых загрузок. Загрузки на паузе и в работе не трогаются.
 */
object CacheCleaner {
    private fun dirs(ctx: Context) = listOf(
        File(ctx.cacheDir, "image_cache"),
        File(ctx.cacheDir, "info"),
        File(ctx.noBackupFilesDir, "yt-dlp-cache"),
    )

    private fun dirSize(f: File): Long =
        if (!f.exists()) 0L else f.walkTopDown().filter { it.isFile }.sumOf { it.length() }

    /** Сколько можно освободить. Не вызывать с главного потока. */
    fun size(ctx: Context): Long =
        dirs(ctx).sumOf(::dirSize) + ThumbCache.size() + DownloadRepo.staleTempDirs().sumOf(::dirSize)

    /** Очистить; возвращает освобождённые байты. Не вызывать с главного потока. */
    @OptIn(coil.annotation.ExperimentalCoilApi::class)
    fun clear(ctx: Context): Long {
        val before = size(ctx)
        val loader = ctx.imageLoader
        loader.memoryCache?.clear()
        loader.diskCache?.clear()
        dirs(ctx).drop(1).forEach { d -> d.listFiles()?.forEach { it.deleteRecursively() } }
        ThumbCache.clear()
        InfoFetcher.clearCaches()
        DownloadRepo.staleTempDirs().forEach { it.deleteRecursively() }
        val freed = (before - size(ctx)).coerceAtLeast(0)
        AppLog.i("Cache", "Кэш очищен: ${Formats.bytes(freed)}")
        return freed
    }
}
