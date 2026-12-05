package com.ytloader.app

import java.io.File
import java.io.IOException
import java.net.MalformedURLException
import javax.net.ssl.SSLHandshakeException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * A-01/A-06: загрузка файлов по прямой ссылке (архив, документ, картинка, APK) без yt-dlp.
 */
internal class DirectFileExecutor(private val env: AttemptEnv) {

    @Suppress("ReturnCount", "TooGenericExceptionCaught")
    suspend fun run(task: DownloadTask, dir: File, refreshProbe: Boolean = false) {
        val headers = env.fileHeaders(task)
        var redirected = false
        try {
            env.repo.transition(task.id, task.attempt) {
                it.copy(stage = Stage.CONNECTING, message = str(R.string.dl_podklyuchenie), part = 1, parts = 1)
            }
            val proxy = env.engine.proxyEndpoint()
            val rf = env.engine.probeFile(
                task.url,
                headers,
                refresh = refreshProbe || env.retry.count(task.id) > 0,
                endpoint = proxy,
            )
            if (env.stoppedByUser(task)) return
            if (rf.kind == FileKind.PAGE) {
                AppLog.w(TAG, "Вместо файла сайт отдал страницу: ${rf.mime} ${rf.url.take(200)}")
                env.publisher.fail(task, str(R.string.file_err_page), "Content-Type: ${rf.mime} ${rf.url}")
                return
            }
            val name = fileName(task, rf)
            val out = File(dir, name)
            val have = File(out.path + ".part").length()
            if (!env.publisher.reserveSpace(task, rf.size, have)) return
            val conns = env.config.connections.coerceIn(1, FileDownloader.MAX_CONNECTIONS)
            logFileSummary(name, rf, have, conns)
            markDownloading(task, name, rf)
            redirected = rf.url != FileProbe.normalize(task.url)
            transferFile(task, rf, out, FileProbe.headersFor(rf.url, task.url, headers), conns, proxy)
            if (env.stoppedByUser(task)) return
            publishCompletedFile(task, dir, out, rf)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFileError(task, dir, refreshProbe, redirected, e)
        }
    }

    private fun logFileSummary(name: String, rf: RemoteFile, have: Long, conns: Int) {
        val sizePart = if (rf.size > 0) Formats.sizeText(rf.size) else "размер неизвестен"
        val rangePart = if (rf.ranges) ", докачка есть" else ", без докачки"
        val havePart = if (have > 0) ", уже есть ${Formats.sizeText(have)}" else ""
        val connsPart = if (rf.ranges && rf.size >= FileDownloader.SPLIT_MIN && conns > 1) ", соединений до $conns" else ""
        AppLog.i(TAG, "Файл: $name, $sizePart$rangePart$havePart$connsPart")
    }

    private fun markDownloading(task: DownloadTask, name: String, rf: RemoteFile) {
        env.repo.transition(task.id, task.attempt) {
            it.copy(
                title = if (it.title == it.url || it.title.isBlank()) name else it.title,
                quality = if (it.quality.isBlank()) FileProbe.qualityLabel(name, rf.mime) else it.quality,
                expectedSize = if (rf.size > 0) rf.size else it.expectedSize,
                total = rf.size.coerceAtLeast(0),
                stage = Stage.VIDEO,
                message = str(R.string.xb_downloading_file),
            )
        }
    }

    private suspend fun transferFile(
        task: DownloadTask,
        rf: RemoteFile,
        out: File,
        headers: Map<String, String>,
        conns: Int,
        proxy: NetProxy.Endpoint?,
    ) {
        val meter = SpeedMeter()
        val spec = HttpDownloadSpec(
            id = task.id,
            out = out,
            headers = headers,
            connections = conns,
            retries = env.config.retries.coerceIn(1, 10),
            bufferSize = env.config.fileBufferBytes,
            rateBytesPerSec = RateLimit.parse(effectiveRateLimit(task.speedLimitKbps, env.config.rateLimit)),
            endpoint = proxy,
            onProgress = { done, total, used -> reportProgress(task, meter, done, total, used) },
        )
        coroutineScope {
            val idleProgress = launch {
                while (isActive) {
                    delay(1_000)
                    clearStalledSpeed(task, meter)
                }
            }
            try {
                if (env.stoppedByUser(task)) return@coroutineScope
                env.engine.runHttp(spec, rf)
            } finally {
                idleProgress.cancel()
            }
        }
    }

    private fun reportProgress(task: DownloadTask, meter: SpeedMeter, done: Long, total: Long, used: Int) {
        synchronized(meter) {
            val now = env.clock.elapsedMs()
            updateMeterSample(meter, done, now)
            val skipUi = used > 0 && now - meter.lastUi < UI_INTERVAL && (total <= 0 || done < total)
            if (skipUi) return
            meter.lastUi = now
            val pct = if (total > 0) (done * 100f / total).coerceIn(0f, 99f) else 0f
            val speed = if (used > 0) meter.bps.toLong().coerceAtLeast(0) else 0L
            val eta = if (speed > 0 && total > done) (total - done) / speed else 0
            env.repo.transition(task.id, task.attempt) {
                it.copy(
                    stage = Stage.VIDEO, part = 1, parts = 1, progress = pct, partProgress = pct,
                    downloaded = done, total = if (total > 0) total else 0, speedBps = speed,
                    speed = ProgressParser.speedText(speed), eta = eta, connections = used,
                    message = str(R.string.xb_downloading_file),
                )
            }
        }
    }

    private fun updateMeterSample(meter: SpeedMeter, done: Long, now: Long) {
        if (done != meter.lastBytes) {
            if (done < meter.lastBytes || now - meter.lastDataAt >= FILE_STALL_MS) {
                meter.mark = -1
                meter.bps = 0.0
                meter.lastUi = 0
            }
            meter.lastBytes = done
            meter.lastDataAt = now
        }
        if (meter.mark < 0) {
            meter.mark = done
            meter.markAt = now
        }
        if (now - meter.markAt >= 1_000) {
            val inst = (done - meter.mark) * 1000.0 / (now - meter.markAt)
            meter.bps = if (meter.bps <= 0.0) inst else meter.bps * 0.7 + inst * 0.3
            meter.mark = done
            meter.markAt = now
        }
    }

    private fun clearStalledSpeed(task: DownloadTask, meter: SpeedMeter) {
        synchronized(meter) {
            val now = env.clock.elapsedMs()
            if (now - meter.lastDataAt < FILE_STALL_MS || meter.bps <= 0) return
            meter.mark = -1
            meter.bps = 0.0
            env.repo.transition(task.id, task.attempt) {
                if (it.stage == Stage.VIDEO) it.copy(speed = "", speedBps = 0, eta = 0) else it
            }
        }
    }

    private fun publishCompletedFile(task: DownloadTask, dir: File, out: File, rf: RemoteFile) {
        val id = task.id
        env.repo.transition(id, task.attempt) {
            it.copy(
                stage = Stage.SAVING, message = str(R.string.xb_saving), partProgress = 0f,
                speed = "", speedBps = 0, eta = 0, connections = 0,
            )
        }
        if (rf.isImage) env.engine.cacheImageThumb(id, out)
        val saved = env.publisher.save(task, out)
        val size = out.length()
        val sec = (env.clock.nowMs() - (env.repo.get(id)?.startedAt ?: env.clock.nowMs())) / 1000
        AppLog.i(TAG, "Готово за ${ProgressParser.durationText(sec)}: ${saved.path} (${Formats.sizeText(size)})")
        env.publisher.complete(task, saved) {
            it.copy(
                status = Status.DONE, stage = Stage.FINISHED, progress = 100f, partProgress = 100f,
                message = str(R.string.adapter_gotovo), fileSize = size, downloaded = size, total = size,
                finishedAt = env.clock.nowMs(), resultUri = saved.uri.toString(), mime = saved.mime,
                savedPath = saved.path, speed = "", speedBps = 0, eta = 0, connections = 0,
            )
        }
        dir.deleteRecursively()
        env.repo.cookieFile(id).delete()
        env.retry.reset(id)
        env.repo.get(id)?.let { env.notifications.notifyDone(it, true) }
    }

    @Suppress("ReturnCount")
    private suspend fun handleFileError(
        task: DownloadTask,
        dir: File,
        refreshProbe: Boolean,
        redirected: Boolean,
        e: Exception,
    ) {
        if (env.stoppedByUser(task)) return
        if (env.publisher.resultFailure(task, e)) return
        val canRefreshProbe = !refreshProbe && redirected && e is HttpStatusException
        if (canRefreshProbe && e.code in RETRY_PROBE_CODES) {
            return run(task, dir, refreshProbe = true)
        }
        val raw = e.toString()
        if (env.budget.isNoSpace(e)) {
            AppLog.e(TAG, "Нет места для файла «${task.title}»", e)
            env.publisher.fail(task, str(R.string.file_err_space), raw)
            return
        }
        if (isRetryableIoError(e) && env.networkRetry(task, raw, ipv4 = false) { again, _ -> run(again, dir) }) return
        env.retry.reset(task.id)
        AppLog.e(TAG, "Файл «${task.title}» не скачался: $raw", e)
        val text = when (val res = FileErrors.textFor(e)) {
            null -> str(
                R.string.file_err_other,
                e.message.orEmpty().lineSequence().firstOrNull().orEmpty().ifEmpty { e.javaClass.simpleName },
            )
            R.string.file_err_http -> str(res, (e as? HttpStatusException)?.code ?: 0)
            else -> str(res)
        }
        env.publisher.fail(task, text, raw)
    }

    private fun isRetryableIoError(e: Exception): Boolean {
        if (e !is IOException) return false
        return when (e) {
            is NetProxy.InvalidConfiguration,
            is HttpStatusException,
            is FileDownloader.Incomplete,
            is SSLHandshakeException,
            is MalformedURLException, -> false
            else -> true
        }
    }

    private fun fileName(task: DownloadTask, rf: RemoteFile): String {
        val ext = rf.ext
        val title = task.title.trim()
        val raw = when {
            title.isEmpty() || title == task.url || title.startsWith("http://") || title.startsWith("https://") -> rf.name
            ext.isEmpty() || FileProbe.extOf(title) == ext -> title
            else -> "$title.$ext"
        }
        return (task.prefix.orEmpty() + raw).let { FileProbe.sanitize(it) }.ifEmpty { rf.name.ifEmpty { "file" } }
    }

    private inner class SpeedMeter {
        var lastUi = 0L
        var mark = -1L
        var markAt = 0L
        var bps = 0.0
        var lastBytes = -1L
        var lastDataAt = env.clock.elapsedMs()
    }

    private companion object {
        const val TAG = "Download"
        const val UI_INTERVAL = 350L
        const val FILE_STALL_MS = 2500L
        val RETRY_PROBE_CODES = setOf(401, 403, 404, 410)
    }
}
