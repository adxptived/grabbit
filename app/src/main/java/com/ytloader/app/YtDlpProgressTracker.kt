package com.ytloader.app

import java.util.concurrent.ConcurrentHashMap

/**
 * A-01/A-06: диспетчеризация строк вывода yt-dlp/aria2c/ffmpeg в атомарные обновления прогресса.
 */
internal class YtDlpProgressTracker(
    private val repo: TaskRepository,
    private val config: DownloadConfig,
    private val clock: Clock,
    private val stopped: (DownloadTask) -> Boolean,
) {
    private val tracks = ConcurrentHashMap<String, ProgressParser.Track>()

    fun start(taskId: String) {
        tracks[taskId] = ProgressParser.Track()
    }

    fun clear(taskId: String) {
        tracks.remove(taskId)
    }

    @Suppress("ReturnCount")
    fun onLine(owner: DownloadTask, libProgress: Float, libEta: Long, line: String) {
        val id = owner.id
        if (stopped(owner)) return
        val tr = tracks[id] ?: return
        val l = line.trim()
        if (l.isEmpty() || l == tr.lastLine) return
        tr.lastLine = l
        logDebugLine(l)
        val task = repo.get(id) ?: return
        if (task.status != Status.RUNNING) return
        if (handleMetadataOrStageLine(owner, task, tr, l)) return
        handleProgressLine(owner, task, tr, l, libProgress, libEta)
    }

    private fun logDebugLine(l: String) {
        if (l.startsWith("[download]") && !config.verboseLogs) return
        if (!ProgressParser.PROGRESS_RE.containsMatchIn(l) && !ProgressParser.ARIA_RE.containsMatchIn(l)) {
            AppLog.d(TAG, l)
        }
    }

    private fun handleMetadataOrStageLine(
        owner: DownloadTask,
        task: DownloadTask,
        tr: ProgressParser.Track,
        l: String,
    ): Boolean {
        val handled = handleFormats(owner, task, tr, l) ||
            handleDestination(owner, task, tr, l) ||
            handleAlreadyDownloaded(owner, task, tr, l) ||
            handlePostStage(owner, l)
        return handled
    }

    private fun handleFormats(owner: DownloadTask, task: DownloadTask, tr: ProgressParser.Track, l: String): Boolean {
        val m = ProgressParser.FORMATS_RE.find(l) ?: return false
        val ids = m.groupValues[1].split('+')
        tr.parts = if (task.audioOnly) 1 else ids.size.coerceIn(1, 2)
        if (tr.parts == 2) ProgressParser.formatSizes(task.infoJson, ids).take(2).forEachIndexed { i, v -> tr.sizes[i] = v }
        repo.transition(owner.id, owner.attempt) { it.copy(parts = tr.parts) }
        return true
    }

    private fun handleDestination(owner: DownloadTask, task: DownloadTask, tr: ProgressParser.Track, l: String): Boolean {
        if (!l.startsWith("[download] Destination:") && !l.contains("[download] Resuming download")) return false
        val name = l.substringAfter("Destination:").trim().lowercase()
        if (ProgressParser.TEMP_EXT.any { name.endsWith(".$it") }) return true
        if (l.startsWith("[download] Destination:") && name != tr.destination) {
            tr.part = if (tr.destination.isEmpty()) tr.part.coerceAtLeast(1) else (tr.part + 1).coerceAtMost(tr.parts)
            tr.destination = name
            tr.lastPct = 0f
        }
        val stage = ProgressParser.stageFor(task, tr)
        repo.transition(owner.id, owner.attempt) {
            it.copy(
                stage = stage, part = tr.part, parts = tr.parts, partProgress = 0f, message = stage.title,
                downloaded = tr.received.sum(), total = ProgressParser.transferTotal(tr), speed = "", speedBps = 0, eta = 0,
            )
        }
        return true
    }

    private fun handleAlreadyDownloaded(owner: DownloadTask, task: DownloadTask, tr: ProgressParser.Track, l: String): Boolean {
        if (!l.startsWith("[download]") || !l.endsWith("has already been downloaded")) return false
        val name = l.removePrefix("[download]").removeSuffix("has already been downloaded").trim().lowercase()
        if (ProgressParser.TEMP_EXT.any { name.endsWith(".$it") }) return true
        if (name != tr.destination) {
            tr.part = if (tr.destination.isEmpty()) tr.part.coerceAtLeast(1) else (tr.part + 1).coerceAtMost(tr.parts)
            tr.destination = name
        }
        tr.received[tr.part - 1] = tr.sizes[tr.part - 1]
        tr.lastPct = 100f
        repo.transition(owner.id, owner.attempt) {
            it.copy(
                stage = ProgressParser.stageFor(task, tr), part = tr.part, partProgress = 100f,
                progress = ProgressParser.overall(tr, 100f), downloaded = tr.received.sum(),
                total = ProgressParser.transferTotal(tr), speed = "", speedBps = 0, eta = 0,
            )
        }
        return true
    }

    private fun handlePostStage(owner: DownloadTask, l: String): Boolean {
        val match = ProgressParser.POST_STAGES.entries.firstOrNull { l.startsWith(it.key) } ?: return false
        val stage = if (l.startsWith("[Merger]")) Stage.MERGING else Stage.POSTPROCESS
        repo.transition(owner.id, owner.attempt) {
            it.copy(stage = stage, message = str(match.value), speed = "", speedBps = 0, eta = 0, connections = 0)
        }
        return true
    }

    private fun handleProgressLine(
        owner: DownloadTask,
        task: DownloadTask,
        tr: ProgressParser.Track,
        l: String,
        libProgress: Float,
        libEta: Long,
    ) {
        if (handleSectionTime(owner, task, tr, l)) return
        if (handleAria(owner, task, tr, l)) return
        handleStandardProgress(owner, task, tr, l, libProgress, libEta)
    }

    private fun handleSectionTime(owner: DownloadTask, task: DownloadTask, tr: ProgressParser.Track, l: String): Boolean {
        val section = task.section ?: return false
        val m = ProgressParser.FFMPEG_TIME_RE.find(l) ?: return false
        val (a, b) = ProgressParser.sectionBounds(section)
        val len = (b - a).coerceAtLeast(1)
        val t = m.groupValues[1].toLong() * 3600 + m.groupValues[2].toLong() * 60 + m.groupValues[3].toDouble().toLong()
        val pct = (t * 100f / len).coerceIn(0f, 99f)
        val bps = ProgressParser.SIZE_RE.find(l)?.let { ProgressParser.parseSize(it.groupValues[1], it.groupValues[2]) } ?: 0L
        if (tr.part == 0) tr.part = 1
        repo.transition(owner.id, owner.attempt) {
            it.copy(
                stage = ProgressParser.stageFor(task, tr), progress = pct, partProgress = pct, downloaded = bps,
                message = str(R.string.xb_fragment_progress, ProgressParser.durationText(t), ProgressParser.durationText(len)),
            )
        }
        return true
    }

    @Suppress("ReturnCount")
    private fun handleAria(owner: DownloadTask, task: DownloadTask, tr: ProgressParser.Track, l: String): Boolean {
        val a = ProgressParser.ARIA_RE.find(l) ?: return false
        val done = ProgressParser.parseSize(a.groupValues[1], a.groupValues[2])
        val total = ProgressParser.parseSize(a.groupValues[3], a.groupValues[4])
        val pct = a.groupValues[5].toFloatOrNull() ?: 0f
        val conn = a.groupValues[6].toIntOrNull() ?: 0
        val bps = if (a.groupValues[7].isNotEmpty()) ProgressParser.parseSize(a.groupValues[7], a.groupValues[8]) else 0L
        val eta = ProgressParser.parseAriaEta(a.groupValues[9])
        if (tr.part == 0) tr.part = 1
        else if (pct + 50f < tr.lastPct && tr.part < tr.parts) tr.part++
        tr.lastPct = pct
        ProgressParser.noteSize(tr, total)
        tr.received[tr.part - 1] = done
        val now = clock.nowMs()
        if (now - tr.lastUi < UI_INTERVAL) return true
        tr.lastUi = now
        val stage = ProgressParser.stageFor(task, tr)
        val allEta = ProgressParser.overallEta(tr, pct, bps, eta)
        repo.transition(owner.id, owner.attempt) {
            it.copy(
                stage = stage, part = tr.part, parts = tr.parts, partProgress = pct,
                progress = ProgressParser.overall(tr, pct), total = ProgressParser.transferTotal(tr),
                downloaded = tr.received.sum(), speedBps = bps, speed = ProgressParser.speedText(bps),
                eta = allEta, connections = conn, fragment = "", message = stage.title,
            )
        }
        return true
    }

    private fun handleStandardProgress(
        owner: DownloadTask,
        task: DownloadTask,
        tr: ProgressParser.Track,
        l: String,
        libProgress: Float,
        libEta: Long,
    ) {
        val m = ProgressParser.PROGRESS_RE.find(l)
        val now = clock.nowMs()
        val pctPreview = m?.groupValues?.get(1)?.toFloatOrNull() ?: 0f
        if (now - tr.lastUi < UI_INTERVAL && pctPreview < 100f) return
        tr.lastUi = now
        if (m != null) applyParsedStandardProgress(owner, task, tr, l, m, libProgress, libEta)
        else if (libProgress > 0f) {
            if (tr.part == 0) tr.part = 1
            repo.transition(owner.id, owner.attempt) {
                it.copy(
                    partProgress = libProgress,
                    progress = ProgressParser.overall(tr, libProgress),
                    eta = ProgressParser.overallEta(tr, libProgress, it.speedBps, libEta),
                    stage = ProgressParser.stageFor(task, tr),
                )
            }
        }
    }

    private fun applyParsedStandardProgress(
        owner: DownloadTask,
        task: DownloadTask,
        tr: ProgressParser.Track,
        l: String,
        m: MatchResult,
        libProgress: Float,
        libEta: Long,
    ) {
        val pct = m.groupValues[1].toFloatOrNull() ?: libProgress
        val total = ProgressParser.parseSize(m.groupValues[2], m.groupValues[3])
        val speedTxt = m.groupValues[4]
        val eta = ProgressParser.parseEta(m.groupValues[5]).takeIf { it > 0 } ?: libEta
        val frag = if (m.groupValues[6].isNotEmpty()) "${m.groupValues[6]}/${m.groupValues[7]}" else ""
        if (tr.part == 0) tr.part = 1
        tr.lastPct = pct
        if (!l.contains(" of ~")) {
            ProgressParser.noteSize(tr, total)
            tr.received[tr.part - 1] = (total * pct / 100).toLong()
        }
        val stage = ProgressParser.stageFor(task, tr)
        val bps = ProgressParser.parseSpeed(speedTxt)
        val allEta = ProgressParser.overallEta(tr, pct, bps, eta)
        repo.transition(owner.id, owner.attempt) {
            it.copy(
                stage = stage, part = tr.part, parts = tr.parts, connections = 0,
                partProgress = pct, progress = ProgressParser.overall(tr, pct),
                total = ProgressParser.transferTotal(tr), downloaded = tr.received.sum(),
                speed = speedTxt.replace("iB", str(R.string.xb_unit_b)).replace("B/s", str(R.string.xb_unit_bs)),
                speedBps = bps, eta = allEta, fragment = frag, message = stage.title,
            )
        }
    }

    private companion object {
        const val TAG = "Download"
        const val UI_INTERVAL = 350L
    }
}
