package com.ytloader.app

/** Расчёт статистики загрузок, экономии от сжатия и частых ошибок (Фаза 6 P3). */
internal object StatsCalculator {

    data class PlatformStat(val platform: String, val count: Int, val bytes: Long)
    data class ErrorStat(val reason: String, val count: Int)

    data class Summary(
        val completedCount: Int,
        val totalBytes: Long,
        val avgSpeedBps: Long,
        val compressionSavedBytes: Long,
        val errorCount: Int,
        val errorRatePct: Int,
        val topPlatforms: List<PlatformStat>,
        val topErrors: List<ErrorStat>,
    )

    fun compute(tasks: List<DownloadTask>): Summary {
        val done = tasks.filter { it.status == Status.DONE }
        val errors = tasks.filter { it.status == Status.ERROR }
        val totalBytes = done.sumOf { it.fileSize.coerceAtLeast(0L) }
        val timedDone = done.filter { it.startedAt > 0L && it.finishedAt > it.startedAt && it.fileSize > 0L }
        val totalTimeSec = timedDone.sumOf { ((it.finishedAt - it.startedAt) / 1000L).coerceAtLeast(1L) }
        val avgSpeed = if (totalTimeSec > 0L) timedDone.sumOf { it.fileSize } / totalTimeSec else 0L
        val savedCompress = done.sumOf(::savedByCompress)
        val totalTerminal = done.size + errors.size
        val errorRatePct = if (totalTerminal > 0) (errors.size * 100) / totalTerminal else 0
        val platforms = done
            .groupBy { it.platform.ifBlank { "Other" } }
            .map { (p, list) -> PlatformStat(p, list.size, list.sumOf { it.fileSize.coerceAtLeast(0L) }) }
            .sortedByDescending { it.count }
            .take(5)
        val topErrors = errors
            .map { it.message.ifBlank { it.error.orEmpty().lineSequence().firstOrNull().orEmpty() }.take(80) }
            .filter { it.isNotBlank() }
            .groupingBy { it }
            .eachCount()
            .entries
            .sortedByDescending { it.value }
            .take(5)
            .map { ErrorStat(it.key, it.value) }
        return Summary(
            completedCount = done.size,
            totalBytes = totalBytes,
            avgSpeedBps = avgSpeed,
            compressionSavedBytes = savedCompress,
            errorCount = errors.size,
            errorRatePct = errorRatePct,
            topPlatforms = platforms,
            topErrors = topErrors,
        )
    }

    private fun savedByCompress(t: DownloadTask): Long {
        val isCompress = t.job == "compress" || t.job == "compress_size"
        val validSizes = t.fileSize > 0L && t.originalSizeBytes > t.fileSize
        return if (isCompress && validSizes) t.originalSizeBytes - t.fileSize else 0L
    }
}
