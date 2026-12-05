package com.ytloader.app

import android.util.AtomicFile
import com.ytloader.app.data.ArchiveEntity
import com.ytloader.app.data.QueueDao
import com.ytloader.app.data.QueueDatabase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.json.JSONArray
import java.io.File
import java.net.URI
import java.util.Collections
import java.util.Locale

/** Вспомогательные операции над очередью, дубликатами и архивом загрузок (вынесено из DownloadRepo). */
internal object QueueSupport {

    fun deduplicate(
        current: List<DownloadTask>,
        incoming: List<DownloadTask>,
        allowDuplicate: Boolean = false,
    ): DownloadRepo.AddResult {
        val keys = current.filter { it.isActive || it.status == Status.PAUSED }.mapTo(HashSet()) { duplicateKey(it) }
        val added = mutableListOf<DownloadTask>()
        val skipped = mutableListOf<DownloadTask>()
        incoming.forEach {
            val eligible = it.isActive || it.status == Status.PAUSED
            if (allowDuplicate || !eligible || keys.add(duplicateKey(it))) added += it else skipped += it
        }
        return DownloadRepo.AddResult(added, skipped)
    }

    fun duplicateKey(t: DownloadTask): List<Any?> = listOf(
        normalizedUrl(t.url), t.audioOnly, t.selector.trim(), t.quality.trim(), t.preferredHeight,
        t.section?.trim().orEmpty(), t.job.orEmpty(),
    )

    fun normalizedUrl(url: String): String = runCatching {
        val u = URI(url.trim()).normalize()
        val scheme = u.scheme?.lowercase(Locale.ROOT)
        val host = u.host?.lowercase(Locale.ROOT) ?: return@runCatching url.trim()
        val defaultPort = mapOf("https" to 443, "http" to 80)[scheme]
        val port = if (u.port == defaultPort) -1 else u.port
        "$scheme://${u.rawUserInfo?.let { "$it@" }.orEmpty()}$host${if (port < 0) "" else ":$port"}" +
            (u.rawPath?.ifEmpty { "/" } ?: "/") + (u.rawQuery?.let { "?$it" } ?: "")
    }.getOrDefault(url.trim())

    fun migrateJsonQueue(store: File?, dao: QueueDao, fromJson: (org.json.JSONObject) -> DownloadTask?) {
        val f = store?.takeIf { it.exists() } ?: return
        val list = runCatching {
            val arr = JSONArray(AtomicFile(f).readFully().toString(Charsets.UTF_8))
            (0 until arr.length()).mapNotNull { i -> arr.optJSONObject(i)?.let(fromJson) }
        }.onFailure { AppLog.e("Queue", "Не удалось прочитать downloads.json для миграции", it) }
            .getOrNull() ?: return
        if (list.isEmpty()) {
            f.renameTo(File(f.parentFile, f.name + ".empty"))
            return
        }
        dao.upsert(list.map { it.toEntity() })
        f.renameTo(File(f.parentFile, f.name + ".migrated"))
        AppLog.i("Queue", "Очередь перенесена в Room: ${list.size} шт.")
    }

    fun trimForSave(list: List<DownloadTask>, max: Int): List<DownloadTask> {
        if (list.size <= max) return list
        val drop = list.withIndex().filter { it.value.isFinished }
            .sortedBy { (_, t) -> if (t.finishedAt > 0) t.finishedAt else t.createdAt }
            .take(list.size - max).map { it.index }.toHashSet()
        return list.filterIndexed { i, _ -> i !in drop }
    }

    fun buildMovedToNext(list: List<DownloadTask>, id: String): Pair<List<DownloadTask>, Boolean> {
        val fromIdx = list.indexOfFirst { it.id == id }
        if (fromIdx < 0) return list to false
        val target = list[fromIdx]
        if (target.status != Status.QUEUED || target.isScheduled) return list to false
        val firstQueued = list.indexOfFirst { it.status == Status.QUEUED && !it.isScheduled }
        if (firstQueued < 0 || firstQueued == fromIdx) return list to false
        val next = list.toMutableList()
        val item = next.removeAt(fromIdx)
        next.add(firstQueued, item)
        return next to true
    }

    fun reloadArchive(archiveKeys: MutableSet<String>, db: QueueDatabase?) {
        synchronized(archiveKeys) {
            archiveKeys.clear()
            runCatching { db?.archive()?.allKeys() }.getOrNull()?.let { archiveKeys.addAll(it) }
        }
    }

    fun recordArchiveEntry(
        archiveKeys: MutableSet<String>,
        db: QueueDatabase?,
        scope: CoroutineScope?,
        key: String,
        url: String,
        title: String,
        nowMs: Long,
    ) {
        if (key.isBlank()) return
        archiveKeys += key
        val dao = db?.archive() ?: return
        val entry = ArchiveEntity(key, url, title, nowMs)
        if (scope != null) {
            scope.launch(Dispatchers.IO) { runCatching { dao.upsertAll(listOf(entry)) } }
        } else {
            runCatching { dao.upsertAll(listOf(entry)) }
        }
    }

    fun archiveSet(): MutableSet<String> = Collections.synchronizedSet(LinkedHashSet())

    private const val TEMP_MAX_AGE = 3 * 24 * 60 * 60 * 1000L

    /**
     * Удаляет недокачанные части, которые уже не понадобятся: от задач, которых нет в списке,
     * и от ошибок/пауз старше [TEMP_MAX_AGE]. Иначе кэш может разрастись до гигабайт.
     */
    fun cleanupTemp(
        root: File?,
        tasks: List<DownloadTask>,
        nowMs: Long,
        recentCookieRoots: Set<String>,
    ) {
        val dirs = root?.listFiles() ?: return
        val byId = tasks.associateBy { it.id }
        var freed = 0L
        for (f in dirs) {
            val id = DownloadRepo.idOfCacheEntry(f.name)
            if (id in recentCookieRoots) continue
            if (isStaleTempEntry(f, byId[id], nowMs)) {
                freed += f.walkTopDown().filter { it.isFile }.sumOf { it.length() }
                f.deleteRecursively()
            }
        }
        if (freed > 0) AppLog.i("Queue", "Очищены старые недокачанные файлы: ${Formats.bytes(freed)}")
    }

    private fun isStaleTempEntry(f: File, t: DownloadTask?, nowMs: Long): Boolean = when {
        f.isFile && f.extension == "cookie" -> !DownloadRepo.retainCookie(t?.status)
        f.isFile -> t == null || !t.isActive
        t == null || t.status == Status.DONE || t.status == Status.CANCELED -> true
        t.savingSource != null -> false
        t.status == Status.ERROR || t.status == Status.PAUSED ->
            nowMs - (f.walkTopDown().maxOfOrNull { it.lastModified() } ?: 0L) > TEMP_MAX_AGE
        else -> false
    }
}
