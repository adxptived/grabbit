package com.ytloader.app

import java.net.URI
import java.util.Locale

/** Предварительная проверка пакетного списка URL перед постановкой в очередь (Фаза 6 P1). */
internal object BatchPrecheck {

    enum class ItemStatus { READY, DUPLICATE_IN_BATCH, ALREADY_QUEUED, ARCHIVED, INVALID }

    data class Candidate(
        val rawUrl: String,
        val normalizedUrl: String,
        val status: ItemStatus,
        val host: String = "",
        val estBytes: Long = 0L,
        val isDirectFile: Boolean = false,
    )

    data class Report(val candidates: List<Candidate>) {
        val readyCount: Int get() = candidates.count { it.status == ItemStatus.READY }
        val duplicateBatchCount: Int get() = candidates.count { it.status == ItemStatus.DUPLICATE_IN_BATCH }
        val queuedCount: Int get() = candidates.count { it.status == ItemStatus.ALREADY_QUEUED }
        val archivedCount: Int get() = candidates.count { it.status == ItemStatus.ARCHIVED }
        val invalidCount: Int get() = candidates.count { it.status == ItemStatus.INVALID }
        val totalEstimatedBytes: Long get() = candidates.sumOf { it.estBytes.coerceAtLeast(0L) }

        fun filteredUrls(skipQueued: Boolean = true, skipArchived: Boolean = true): List<String> =
            candidates.filter { c ->
                when (c.status) {
                    ItemStatus.READY -> true
                    ItemStatus.ALREADY_QUEUED -> !skipQueued
                    ItemStatus.ARCHIVED -> !skipArchived
                    ItemStatus.DUPLICATE_IN_BATCH, ItemStatus.INVALID -> false
                }
            }.map { it.normalizedUrl }
    }

    fun analyze(
        rawLines: List<String>,
        existingTasks: List<DownloadTask> = DownloadRepo.tasks.value,
        archivedKeys: Set<String> = DownloadRepo.archiveKeys(),
    ): Report {
        val queuedUrls = existingTasks
            .filter { it.isActive || it.status == Status.PAUSED }
            .mapTo(HashSet()) { QueueSupport.normalizedUrl(it.url) }
        val seenInBatch = HashSet<String>()
        val items = rawLines.map { it.trim() }.filter { it.isNotEmpty() }.map { raw ->
            val extracted = extractHttpUrl(raw)
            if (extracted == null) {
                Candidate(raw, raw, ItemStatus.INVALID)
            } else {
                val norm = QueueSupport.normalizedUrl(extracted)
                val host = runCatching { URI(norm).host.orEmpty() }.getOrDefault("")
                val st = when {
                    !seenInBatch.add(norm) -> ItemStatus.DUPLICATE_IN_BATCH
                    norm in queuedUrls -> ItemStatus.ALREADY_QUEUED
                    archiveKey(norm) in archivedKeys -> ItemStatus.ARCHIVED
                    else -> ItemStatus.READY
                }
                Candidate(raw, norm, st, host = host, isDirectFile = FileProbe.looksLikeFile(norm))
            }
        }
        return Report(items)
    }

    fun withSizes(report: Report, probes: Map<String, Pair<Boolean, Long>>): Report {
        if (probes.isEmpty()) return report
        val updated = report.candidates.map { c ->
            val p = probes[c.normalizedUrl] ?: return@map c
            c.copy(isDirectFile = p.first, estBytes = p.second)
        }
        return Report(updated)
    }

    fun archiveKey(url: String): String =
        InfoFetcher.youtubeId(url)?.let { "yt:$it" } ?: QueueSupport.normalizedUrl(url)

    private fun extractHttpUrl(raw: String): String? {
        val trimmed = raw.trim()
        val u = runCatching { URI(trimmed) }.getOrNull() ?: return null
        val scheme = u.scheme?.lowercase(Locale.ROOT)
        if (scheme != "http" && scheme != "https") return null
        if (u.host.isNullOrBlank()) return null
        return trimmed
    }

    suspend fun probeDirectSizes(candidates: List<Candidate>): Map<String, Pair<Boolean, Long>> =
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            val targets = candidates.filter { it.status == ItemStatus.READY && it.isDirectFile }.take(10)
            if (targets.isEmpty()) return@withContext emptyMap()
            val out = LinkedHashMap<String, Pair<Boolean, Long>>()
            targets.forEach { c ->
                runCatching { FileProbe.probe(c.normalizedUrl, timeoutMs = 5_000) }.getOrNull()?.let { rf ->
                    out[c.normalizedUrl] = true to rf.size.coerceAtLeast(0L)
                }
            }
            out
        }
}
