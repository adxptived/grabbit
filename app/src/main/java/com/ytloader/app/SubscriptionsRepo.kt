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

    data class CheckResult(val addedCount: Int, val error: String? = null, val foundCount: Int = 0)

    private val checking = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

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
        dao: SubscriptionDao? = DownloadRepo.database()?.subscriptions(),
    ): SubscriptionEntity {
        require(validUrl(url.trim()))
        val feed = feedUrl(url.trim())
        val norm = QueueSupport.normalizedUrl(feed)
        val existing = list(dao).firstOrNull { QueueSupport.normalizedUrl(feedUrl(it.url)) == norm }
        val entity = SubscriptionEntity(
            id = existing?.id ?: UUID.randomUUID().toString(),
            url = feed,
            title = title.ifBlank { url.trim() },
            extractor = extractor.ifBlank { "web" },
            autoDownload = existing?.autoDownload ?: autoDownload,
            enabled = existing?.enabled ?: true,
            intervalHours = existing?.intervalHours ?: intervalHours.coerceAtLeast(1),
            lastCheckedAt = existing?.lastCheckedAt ?: 0L,
            lastAddedCount = existing?.lastAddedCount ?: 0,
            lastError = null,
            feedCursor = existing?.feedCursor,
        )
        checkNotNull(dao).upsert(entity)
        return entity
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

    fun delete(id: String, dao: SubscriptionDao? = DownloadRepo.database()?.subscriptions()) {
        checkNotNull(dao).delete(id)
    }

    fun dueSubscriptions(list: List<SubscriptionEntity>, nowMs: Long): List<SubscriptionEntity> =
        list.filter { s ->
            s.enabled && (s.lastCheckedAt <= 0L || nowMs - s.lastCheckedAt >= s.intervalHours.coerceAtLeast(1) * 3_600_000L)
        }

    fun filterUnarchived(entries: List<Entry>, archivedKeys: Set<String>): List<Entry> =
        entries.filter { e -> !e.failedSeason && !e.nested && BatchPrecheck.archiveKey(e.url) !in archivedKeys }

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
            val storage = checkNotNull(dao)
            DownloadRepo.loaded.first { it }
            Engine.awaitReady()
            val info = InfoFetcher.fetch(feedUrl(sub.url), useCache = false)
            check(info.isPlaylist || info.entries.isNotEmpty()) { str(R.string.subs_not_playlist) }
            val current = storage.find(sub.id) ?: return@withContext CheckResult(0)
            val fresh = filterUnarchived(info.entries, DownloadRepo.archiveKeys())
            if (previewOnly) return@withContext CheckResult(0, foundCount = fresh.size)
            val ordered = info.entries.filterNot { it.failedSeason || it.nested }
                .distinctBy { BatchPrecheck.archiveKey(it.url) }
            val keys = ordered.map { BatchPrecheck.archiveKey(it.url) }
            val next = keys.firstOrNull()
            val queued = if (current.enabled && current.autoDownload && next != null &&
                storage.advanceCursor(current.id, current.feedCursor, next) == 1) {
                val newKeys = newFeedKeys(keys, current.feedCursor).toSet()
                enqueue(current, info, fresh.filter { BatchPrecheck.archiveKey(it.url) in newKeys })
            } else 0
            storage.recordCheck(sub.id, nowMs, queued, null)
            if (queued > 0 && startService) DownloadService.start(ctx.applicationContext)
            CheckResult(queued)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val msg = e.message?.lineSequence()?.firstOrNull()?.take(160)?.takeIf { it.isNotBlank() }
                ?: str(R.string.subs_error_generic)
            AppLog.w("Subscriptions", "Check failed: $msg")
            if (!previewOnly) runCatching { dao?.recordCheck(sub.id, nowMs, 0, msg) }
            CheckResult(0, msg)
        } finally {
            checking.remove(sub.id)
        }
    }

    // No baseline (including migrated subscriptions), or a missing anchor: do not
    // treat the current feed as new. Also cap each automatic scan's output.
    internal fun newFeedKeys(keys: List<String>, cursor: String?): List<String> {
        if (cursor == null) return emptyList()
        val anchor = keys.indexOf(cursor)
        return if (anchor > 0) keys.take(anchor) else emptyList()
    }

    private fun enqueue(sub: SubscriptionEntity, info: MediaInfo, entries: List<Entry>): Int {
        if (entries.isEmpty()) return 0
        val presets = Formats.presets()
        val o = presets[Formats.defaultIndex(presets)]
        val pendingKeys = DownloadRepo.tasks.value.asSequence()
            .filter { !it.isLocalJob && !it.isSubsJob && (it.isActive || it.status == Status.PAUSED) }
            .map { BatchPrecheck.archiveKey(it.url) }.toSet()
        val tasks = filterUnarchived(entries, pendingKeys).distinctBy { BatchPrecheck.archiveKey(it.url) }.take(3).map { e ->
            DownloadTask(
                url = e.url,
                title = e.title.ifBlank { sub.title },
                thumbnail = e.thumbnail,
                platform = info.platform,
                quality = o.label,
                selector = o.selector,
                audioOnly = o.audioOnly,
                folder = if (Prefs.seriesFolder) sub.title else null,
            )
        }
        return DownloadRepo.add(tasks).added.size
    }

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
