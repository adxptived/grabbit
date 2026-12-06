package com.ytloader.app

import android.content.Context
import com.ytloader.app.data.SubscriptionDao
import com.ytloader.app.data.SubscriptionEntity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import java.util.UUID

/** Репозиторий подписок на каналы/плейлисты и фильтрации архива скачанного (Фаза 6 P2). */
internal object SubscriptionsRepo {

    private const val MAX_SEEN_KEYS = 80
    private const val SHORT_MAX_SEC = 65L

    data class CheckResult(val addedCount: Int, val error: String? = null, val foundCount: Int = 0)

    data class NewDetection(val needsBaseline: Boolean, val newEntries: List<Entry>)

    data class ChannelSettings(
        val title: String,
        val enabled: Boolean,
        val autoDownload: Boolean,
        val intervalHours: Int,
        val qualityPreset: String,
        val maxPerCheck: Int,
        val skipShorts: Boolean,
        val useSubfolder: Boolean,
    )

    data class CheckInspection(
        val sub: SubscriptionEntity,
        val platform: String,
        val isFirstSync: Boolean,
        val newEntries: List<Entry>,
        val recentEntries: List<Entry>,
        val totalSeen: Int,
        val error: String? = null,
    )

    private val checking = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private val pendingInspections = java.util.concurrent.ConcurrentHashMap<String, CheckInspection>()

    internal fun pendingInspection(subId: String): CheckInspection? = pendingInspections[subId]

    internal fun setPendingInspection(inspection: CheckInspection) {
        pendingInspections[inspection.sub.id] = inspection
    }

    internal fun clearPendingInspection(subId: String) {
        pendingInspections.remove(subId)
    }

    internal fun validUrl(raw: String): Boolean {
        val uri = runCatching { java.net.URI(raw) }.getOrNull() ?: return false
        return uri.scheme?.lowercase() in setOf("http", "https") && !uri.host.isNullOrBlank()
    }

    internal fun feedUrl(raw: String): String {
        val uri = java.net.URI(raw)
        val host = uri.host?.lowercase()?.removePrefix("www.")?.removePrefix("m.")
        if (host != "youtube.com" || uri.rawQuery != null) return raw
        val path = uri.rawPath.trimEnd('/')
        val channel = Regex("/(?:@[^/]+|(?:channel|user|c)/[^/]+)")
        return if (channel.matches(path)) "https://www.youtube.com$path/videos" else raw
    }

    fun list(dao: SubscriptionDao? = DownloadRepo.database()?.subscriptions()): List<SubscriptionEntity> =
        checkNotNull(dao).all()

    fun addOrUpdate(
        url: String,
        title: String,
        extractor: String,
        autoDownload: Boolean = false,
        intervalHours: Int = 6,
        initialEntries: List<Entry> = emptyList(),
        dao: SubscriptionDao? = DownloadRepo.database()?.subscriptions(),
    ): SubscriptionEntity {
        require(validUrl(url.trim()))
        val feed = feedUrl(url.trim())
        val norm = QueueSupport.normalizedUrl(feed)
        val existing = list(dao).firstOrNull { QueueSupport.normalizedUrl(feedUrl(it.url)) == norm }
        val base = existing ?: defaultEntity(feed, title, extractor, autoDownload, intervalHours)
        val entity = applyInitialSeed(base, title, extractor, initialEntries).copy(
            url = feed,
            lastError = null,
        )
        checkNotNull(dao).upsert(entity)
        return entity
    }

    private fun defaultEntity(
        feed: String,
        title: String,
        extractor: String,
        autoDownload: Boolean,
        intervalHours: Int,
    ) = SubscriptionEntity(
        id = UUID.randomUUID().toString(),
        url = feed,
        title = title.trim().ifBlank { feed },
        extractor = extractor.ifBlank { "web" },
        autoDownload = autoDownload,
        enabled = true,
        intervalHours = intervalHours.coerceAtLeast(1),
        lastCheckedAt = 0L,
        lastAddedCount = 0,
        lastError = null,
    )

    private fun applyInitialSeed(
        base: SubscriptionEntity,
        title: String,
        extractor: String,
        initialEntries: List<Entry>,
    ): SubscriptionEntity {
        val updatedTitle = cleanTitle(base.title, title, base.url)
        val updatedExtractor = base.extractor.ifBlank { extractor.ifBlank { "web" } }
        if (hasBaseline(base) || initialEntries.isEmpty()) {
            return base.copy(title = updatedTitle, extractor = updatedExtractor)
        }
        val seedKeys = filterCandidates(initialEntries, base.skipShorts).map { BatchPrecheck.archiveKey(it.url) }
        if (seedKeys.isEmpty()) {
            return base.copy(title = updatedTitle, extractor = updatedExtractor)
        }
        val nowMs = System.currentTimeMillis()
        return base.copy(
            title = updatedTitle,
            extractor = updatedExtractor,
            lastCheckedAt = nowMs,
            feedCursor = seedKeys.firstOrNull(),
            baselineAt = nowMs,
            seenKeys = encodeSeenKeys(seedKeys),
        )
    }

    internal fun isPlaceholderTitle(title: String, url: String): Boolean =
        title.isBlank() ||
            title == url ||
            title.startsWith("http://", ignoreCase = true) ||
            title.startsWith("https://", ignoreCase = true)

    private fun cleanTitle(existingTitle: String?, rawTitle: String, feed: String): String {
        val candidate = rawTitle.trim()
        if (!existingTitle.isNullOrBlank() && !isPlaceholderTitle(existingTitle, feed)) return existingTitle
        if (candidate.isNotBlank() && !isPlaceholderTitle(candidate, feed)) return candidate
        return existingTitle?.takeIf { it.isNotBlank() } ?: candidate.ifBlank { feed }
    }

    fun toggleEnabled(
        id: String,
        enabled: Boolean,
        dao: SubscriptionDao? = DownloadRepo.database()?.subscriptions(),
    ) {
        checkNotNull(dao).setEnabled(id, enabled)
    }

    fun toggleAutoDownload(
        id: String,
        auto: Boolean,
        dao: SubscriptionDao? = DownloadRepo.database()?.subscriptions(),
    ) {
        checkNotNull(dao).setAutoDownload(id, auto)
    }

    fun saveChannelSettings(
        id: String,
        settings: ChannelSettings,
        dao: SubscriptionDao? = DownloadRepo.database()?.subscriptions(),
    ) {
        val storage = checkNotNull(dao)
        val current = storage.find(id) ?: return
        storage.upsert(
            current.copy(
                title = settings.title.trim().ifBlank { current.title },
                enabled = settings.enabled,
                autoDownload = settings.autoDownload,
                intervalHours = settings.intervalHours.coerceIn(1, 168),
                qualityPreset = settings.qualityPreset,
                maxPerCheck = settings.maxPerCheck.coerceIn(1, 10),
                skipShorts = settings.skipShorts,
                useSubfolder = settings.useSubfolder,
            ),
        )
    }

    fun delete(id: String, dao: SubscriptionDao? = DownloadRepo.database()?.subscriptions()) {
        pendingInspections.remove(id)
        checkNotNull(dao).delete(id)
    }

    fun dueSubscriptions(list: List<SubscriptionEntity>, nowMs: Long): List<SubscriptionEntity> =
        list.filter { s ->
            s.enabled && s.autoDownload &&
                (s.lastCheckedAt <= 0L || nowMs - s.lastCheckedAt >= s.intervalHours.coerceAtLeast(1) * 3_600_000L)
        }

    fun filterUnarchived(entries: List<Entry>, archivedKeys: Set<String>): List<Entry> =
        entries.filter { e -> !e.failedSeason && !e.nested && BatchPrecheck.archiveKey(e.url) !in archivedKeys }

    internal fun isShortEntry(e: Entry): Boolean =
        e.url.contains("/shorts/", ignoreCase = true) || e.duration in 1L..SHORT_MAX_SEC

    internal fun filterCandidates(entries: List<Entry>, skipShorts: Boolean): List<Entry> =
        entries.asSequence()
            .filterNot { it.failedSeason || it.nested || (skipShorts && isShortEntry(it)) }
            .distinctBy { BatchPrecheck.archiveKey(it.url) }
            .toList()

    internal fun parseSeenKeys(raw: String): LinkedHashSet<String> =
        raw.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toCollection(LinkedHashSet())

    internal fun encodeSeenKeys(keys: Collection<String>, limit: Int = MAX_SEEN_KEYS): String =
        keys.asSequence().filter { it.isNotBlank() }.distinct().take(limit).joinToString("\n")

    internal fun seenCount(sub: SubscriptionEntity): Int = when {
        sub.seenKeys.isNotBlank() -> parseSeenKeys(sub.seenKeys).size
        !sub.feedCursor.isNullOrBlank() -> 1
        else -> 0
    }

    internal fun hasBaseline(sub: SubscriptionEntity): Boolean =
        sub.baselineAt > 0L || sub.seenKeys.isNotBlank() || !sub.feedCursor.isNullOrBlank()

    // No baseline (including migrated subscriptions), or a missing anchor: do not
    // treat the current feed as new.
    internal fun newFeedKeys(keys: List<String>, cursor: String?): List<String> {
        if (cursor == null) return emptyList()
        val anchor = keys.indexOf(cursor)
        return if (anchor > 0) keys.take(anchor) else emptyList()
    }

    internal fun detectNewEntries(
        sub: SubscriptionEntity,
        ordered: List<Entry>,
        archivedKeys: Set<String>,
    ): NewDetection {
        if (!hasBaseline(sub)) return NewDetection(needsBaseline = true, newEntries = emptyList())
        if (ordered.isEmpty()) return NewDetection(needsBaseline = false, newEntries = emptyList())
        val candidateSlice = if (sub.seenKeys.isNotBlank()) {
            val seen = parseSeenKeys(sub.seenKeys)
            val anchor = ordered.indexOfFirst { BatchPrecheck.archiveKey(it.url) in seen }
            val prefix = if (anchor >= 0) ordered.take(anchor) else ordered.take(sub.maxPerCheck.coerceIn(1, 10))
            prefix.filterNot { BatchPrecheck.archiveKey(it.url) in seen }
        } else {
            val keys = ordered.map { BatchPrecheck.archiveKey(it.url) }
            val allowed = newFeedKeys(keys, sub.feedCursor).toSet()
            ordered.filter { BatchPrecheck.archiveKey(it.url) in allowed }
        }
        return NewDetection(needsBaseline = false, newEntries = filterUnarchived(candidateSlice, archivedKeys))
    }

    internal fun resolveQualityOption(preset: String): QualityOption {
        val presets = Formats.presets()
        return when (preset) {
            "best" -> presets.first()
            "audio" -> presets.firstOrNull { it.audioOnly } ?: presets.last()
            "2160", "1440", "1080", "720", "480", "360" -> {
                val h = preset.toInt()
                presets.firstOrNull { !it.audioOnly && it.height == h } ?: presets[Formats.defaultIndex(presets)]
            }
            else -> presets[Formats.defaultIndex(presets)]
        }
    }

    private fun mergeSeenKeys(newKeys: List<String>, existingRaw: String): String {
        val combined = LinkedHashSet<String>(newKeys.size + MAX_SEEN_KEYS)
        combined.addAll(newKeys)
        combined.addAll(parseSeenKeys(existingRaw))
        return encodeSeenKeys(combined)
    }

    private fun resolvedFeedTitle(current: SubscriptionEntity, info: MediaInfo): String =
        if (isPlaceholderTitle(current.title, current.url)) {
            info.uploader?.takeIf { it.isNotBlank() }
                ?: info.title.takeIf { it.isNotBlank() && !isPlaceholderTitle(it, current.url) }
                ?: current.title
        } else {
            current.title
        }

    private fun resolvedBaselineAt(current: SubscriptionEntity, nowMs: Long): Long =
        current.baselineAt.takeIf { it > 0L } ?: nowMs

    suspend fun inspectChannel(
        sub: SubscriptionEntity,
        nowMs: Long = System.currentTimeMillis(),
        dao: SubscriptionDao? = DownloadRepo.database()?.subscriptions(),
    ): CheckInspection = withContext(Dispatchers.IO) {
        if (!checking.add(sub.id)) {
            return@withContext CheckInspection(
                sub, sub.extractor, false, emptyList(), emptyList(),
                seenCount(sub), str(R.string.subs_check_busy),
            )
        }
        try {
            runInspection(sub, nowMs, dao)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val msg = shortError(e)
            AppLog.w("Subscriptions", "Inspect failed: $msg")
            runCatching { dao?.recordCheck(sub.id, nowMs, sub.lastAddedCount, msg) }
            CheckInspection(sub, sub.extractor, false, emptyList(), emptyList(), seenCount(sub), msg)
        } finally {
            checking.remove(sub.id)
        }
    }

    private suspend fun runInspection(
        sub: SubscriptionEntity,
        nowMs: Long,
        dao: SubscriptionDao?,
    ): CheckInspection {
        val storage = checkNotNull(dao)
        DownloadRepo.loaded.first { it }
        Engine.awaitReady()
        val info = InfoFetcher.fetch(feedUrl(sub.url), useCache = false)
        check(info.isPlaylist || info.entries.isNotEmpty()) { str(R.string.subs_not_playlist) }
        val current = storage.find(sub.id) ?: return CheckInspection(sub, info.platform, false, emptyList(), emptyList(), 0)
        val ordered = filterCandidates(info.entries, current.skipShorts)
        val keys = ordered.map { BatchPrecheck.archiveKey(it.url) }
        val title = resolvedFeedTitle(current, info)
        val detection = detectNewEntries(current, ordered, DownloadRepo.archiveKeys())
        if (detection.needsBaseline) {
            pendingInspections.remove(current.id)
            val encoded = encodeSeenKeys(keys)
            storage.updateBaseline(current.id, keys.firstOrNull(), encoded, nowMs, nowMs, title, info.platform)
            val updated = storage.find(current.id) ?: current
            return CheckInspection(
                updated, info.platform, isFirstSync = true,
                newEntries = emptyList(), recentEntries = ordered.take(6), totalSeen = parseSeenKeys(encoded).size,
            )
        }
        if (detection.newEntries.isEmpty()) {
            pendingInspections.remove(current.id)
            val encoded = mergeSeenKeys(keys, current.seenKeys)
            val bAt = resolvedBaselineAt(current, nowMs)
            storage.updateBaseline(current.id, keys.firstOrNull() ?: current.feedCursor, encoded, bAt, nowMs, title, info.platform)
            val updated = storage.find(current.id) ?: current
            return CheckInspection(
                updated, info.platform, isFirstSync = false,
                newEntries = emptyList(), recentEntries = ordered.take(6), totalSeen = parseSeenKeys(encoded).size,
            )
        }
        storage.recordCheck(current.id, nowMs, current.lastAddedCount, null)
        val updated = storage.find(current.id) ?: current
        val inspection = CheckInspection(
            updated, info.platform, isFirstSync = false,
            newEntries = detection.newEntries, recentEntries = ordered.take(6), totalSeen = seenCount(updated),
        )
        pendingInspections[updated.id] = inspection
        return inspection
    }

    suspend fun syncBaselineNow(
        sub: SubscriptionEntity,
        nowMs: Long = System.currentTimeMillis(),
        dao: SubscriptionDao? = DownloadRepo.database()?.subscriptions(),
    ): CheckInspection = withContext(Dispatchers.IO) {
        if (!checking.add(sub.id)) {
            return@withContext CheckInspection(
                sub, sub.extractor, false, emptyList(), emptyList(),
                seenCount(sub), str(R.string.subs_check_busy),
            )
        }
        try {
            val storage = checkNotNull(dao)
            DownloadRepo.loaded.first { it }
            Engine.awaitReady()
            val info = InfoFetcher.fetch(feedUrl(sub.url), useCache = false)
            check(info.isPlaylist || info.entries.isNotEmpty()) { str(R.string.subs_not_playlist) }
            val current = storage.find(sub.id) ?: return@withContext CheckInspection(sub, info.platform, false, emptyList(), emptyList(), 0)
            val ordered = filterCandidates(info.entries, current.skipShorts)
            val keys = ordered.map { BatchPrecheck.archiveKey(it.url) }
            val encoded = mergeSeenKeys(keys, current.seenKeys)
            val title = resolvedFeedTitle(current, info)
            pendingInspections.remove(current.id)
            storage.updateBaseline(current.id, keys.firstOrNull() ?: current.feedCursor, encoded, nowMs, nowMs, title, info.platform)
            val updated = storage.find(current.id) ?: current
            CheckInspection(
                updated, info.platform, isFirstSync = true,
                newEntries = emptyList(), recentEntries = ordered.take(6), totalSeen = parseSeenKeys(encoded).size,
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val msg = shortError(e)
            AppLog.w("Subscriptions", "Baseline sync failed: $msg")
            CheckInspection(sub, sub.extractor, false, emptyList(), emptyList(), seenCount(sub), msg)
        } finally {
            checking.remove(sub.id)
        }
    }

    fun markEntriesSeen(
        sub: SubscriptionEntity,
        entries: List<Entry>,
        nowMs: Long = System.currentTimeMillis(),
        addedCount: Int = 0,
        dao: SubscriptionDao? = DownloadRepo.database()?.subscriptions(),
    ) {
        val storage = checkNotNull(dao)
        val current = storage.find(sub.id) ?: sub
        val keys = entries.map { BatchPrecheck.archiveKey(it.url) }
        val encoded = mergeSeenKeys(keys, current.seenKeys)
        val cursor = keys.firstOrNull() ?: current.feedCursor
        val bAt = resolvedBaselineAt(current, nowMs)
        pendingInspections.remove(current.id)
        storage.upsert(
            current.copy(
                feedCursor = cursor,
                seenKeys = encoded,
                baselineAt = bAt,
                lastCheckedAt = nowMs,
                lastAddedCount = addedCount,
                lastError = null,
            ),
        )
    }

    fun enqueueEntries(
        ctx: Context,
        sub: SubscriptionEntity,
        platform: String,
        entries: List<Entry>,
        startService: Boolean = true,
    ): Int {
        if (entries.isEmpty()) return 0
        val opt = resolveQualityOption(sub.qualityPreset)
        val pendingKeys = DownloadRepo.tasks.value.asSequence()
            .filter { !it.isLocalJob && !it.isSubsJob && (it.isActive || it.status == Status.PAUSED) }
            .map { BatchPrecheck.archiveKey(it.url) }.toSet()
        val tasks = filterUnarchived(entries, pendingKeys)
            .distinctBy { BatchPrecheck.archiveKey(it.url) }
            .map { e ->
                DownloadTask(
                    url = e.url,
                    title = e.title.ifBlank { sub.title },
                    thumbnail = e.thumbnail,
                    platform = platform,
                    quality = opt.label,
                    selector = opt.selector,
                    audioOnly = opt.audioOnly,
                    folder = if (sub.useSubfolder) sub.title else null,
                )
            }
        val added = DownloadRepo.add(tasks).added.size
        if (added > 0 && startService) DownloadService.start(ctx.applicationContext)
        return added
    }

    suspend fun checkNow(
        ctx: Context,
        sub: SubscriptionEntity,
        nowMs: Long = System.currentTimeMillis(),
        dao: SubscriptionDao? = DownloadRepo.database()?.subscriptions(),
        startService: Boolean = true,
        previewOnly: Boolean = true,
    ): CheckResult = withContext(Dispatchers.IO) {
        if (!checking.add(sub.id)) return@withContext CheckResult(0, str(R.string.subs_check_busy))
        try {
            executeCheck(ctx, sub, nowMs, dao, startService, previewOnly)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val msg = shortError(e)
            AppLog.w("Subscriptions", "Check failed: $msg")
            if (!previewOnly) runCatching { dao?.recordCheck(sub.id, nowMs, 0, msg) }
            CheckResult(0, msg)
        } finally {
            checking.remove(sub.id)
        }
    }

    private suspend fun executeCheck(
        ctx: Context,
        sub: SubscriptionEntity,
        nowMs: Long,
        dao: SubscriptionDao?,
        startService: Boolean,
        previewOnly: Boolean,
    ): CheckResult {
        val storage = checkNotNull(dao)
        DownloadRepo.loaded.first { it }
        Engine.awaitReady()
        val info = InfoFetcher.fetch(feedUrl(sub.url), useCache = false)
        check(info.isPlaylist || info.entries.isNotEmpty()) { str(R.string.subs_not_playlist) }
        val current = storage.find(sub.id) ?: return CheckResult(0)
        val ordered = filterCandidates(info.entries, current.skipShorts)
        val detection = detectNewEntries(current, ordered, DownloadRepo.archiveKeys())
        if (previewOnly) return CheckResult(0, foundCount = detection.newEntries.size)

        val keys = ordered.map { BatchPrecheck.archiveKey(it.url) }
        val title = resolvedFeedTitle(current, info)
        return when {
            detection.needsBaseline -> {
                pendingInspections.remove(current.id)
                storage.updateBaseline(current.id, keys.firstOrNull(), encodeSeenKeys(keys), nowMs, nowMs, title, info.platform)
                CheckResult(0)
            }
            !current.enabled || !current.autoDownload -> {
                if (detection.newEntries.isNotEmpty()) {
                    pendingInspections[current.id] = CheckInspection(
                        current.copy(title = title, extractor = info.platform),
                        info.platform,
                        isFirstSync = false,
                        newEntries = detection.newEntries,
                        recentEntries = ordered.take(6),
                        totalSeen = seenCount(current),
                    )
                } else {
                    pendingInspections.remove(current.id)
                }
                storage.recordCheck(current.id, nowMs, current.lastAddedCount, null)
                CheckResult(0, foundCount = detection.newEntries.size)
            }
            else -> {
                val queued = enqueueEntries(
                    ctx,
                    current,
                    info.platform,
                    detection.newEntries.take(current.maxPerCheck.coerceIn(1, 10)),
                    startService,
                )
                pendingInspections.remove(current.id)
                val encoded = mergeSeenKeys(keys, current.seenKeys)
                val bAt = resolvedBaselineAt(current, nowMs)
                storage.updateBaseline(current.id, keys.firstOrNull() ?: current.feedCursor, encoded, bAt, nowMs, title, info.platform)
                storage.recordCheck(current.id, nowMs, queued, null)
                CheckResult(queued, foundCount = detection.newEntries.size)
            }
        }
    }

    private fun shortError(e: Exception): String =
        e.message?.lineSequence()?.firstOrNull()?.take(160)?.takeIf { it.isNotBlank() }
            ?: str(R.string.subs_error_generic)

    suspend fun checkDueSubscriptions(
        ctx: Context,
        nowMs: Long = System.currentTimeMillis(),
        dao: SubscriptionDao? = DownloadRepo.database()?.subscriptions(),
    ): Int {
        val due = withContext(Dispatchers.IO) { dueSubscriptions(list(dao), nowMs) }
        var added = 0
        for (s in due) {
            added += checkNow(ctx, s, nowMs, dao, startService = false, previewOnly = false).addedCount
        }
        return added
    }
}
