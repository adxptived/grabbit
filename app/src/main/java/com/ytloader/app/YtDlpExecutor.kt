package com.ytloader.app

import java.io.File
import java.net.Proxy
import kotlinx.coroutines.CancellationException

internal data class YtDlpRunState(
    val forceNative: Boolean = false,
    val afterUpdate: Boolean = false,
    val noInfoJson: Boolean = false,
    val clientIdx: Int = 0,
    val ipv4: Boolean = false,
)

/**
 * A-01/A-06: загрузка видео и аудио через yt-dlp (включая fallback-цепочки форматов, клиентов и сетей).
 */
internal class YtDlpExecutor(
    private val env: AttemptEnv,
    private val requestBuilder: YtDlpRequestBuilder,
    private val progress: YtDlpProgressTracker,
    private val directFile: DirectFileExecutor,
) {
    private class ExecutionContext(
        val isYt: Boolean,
        val clients: List<String>,
        val client: String,
        val conns: Int,
        val useAria: Boolean,
        val infoFile: File?,
        val proxy: NetProxy.Endpoint?,
    )

    @Suppress("ReturnCount")
    suspend fun run(task: DownloadTask, dir: File, state: YtDlpRunState = YtDlpRunState()) {
        if (env.stoppedByUser(task)) return
        if (shouldTreatAsDirectFile(task)) {
            AppLog.i(TAG, "Ссылка на файл, а не на видео — качаю как файл")
            val file = env.toFileTask(task, name = FileProbe.nameFromUrl(task.url)) ?: return
            return directFile.run(file, dir)
        }
        val exec = prepareContext(task, state) ?: return
        executeRequest(task, dir, state, exec)
    }

    private fun shouldTreatAsDirectFile(task: DownloadTask): Boolean =
        task.platform != "YouTube" && task.section == null && task.infoJson == null && FileProbe.looksLikeFile(task.url)

    private suspend fun prepareContext(task: DownloadTask, state: YtDlpRunState): ExecutionContext? {
        val isYt = task.platform == "YouTube"
        val clients = env.engine.ytClientOrder(env.config.ytClient)
        val client = if (isYt) clients.getOrElse(state.clientIdx) { "" } else ""
        val conns = youtubeConns(isYt)
        val infoJson = resolveCardInfoJson(task, isYt, state)
        val proxy = try {
            env.engine.proxyForUrl(task.url)
        } catch (e: NetProxy.InvalidConfiguration) {
            env.publisher.fail(task, e.message.orEmpty(), e.toString())
            return null
        }
        val useAria = preferAria(task, isYt, state.forceNative) && proxy?.proxy?.type() != Proxy.Type.SOCKS
        val infoFile = if (shouldUseInfoFile(task, state)) env.engine.infoFile(infoJson, proxy) else null
        logStart(useAria, conns, isYt, client, infoFile)
        return ExecutionContext(isYt, clients, client, conns, useAria, infoFile, proxy)
    }

    private fun shouldUseInfoFile(task: DownloadTask, state: YtDlpRunState): Boolean =
        !state.noInfoJson && state.clientIdx == 0 && task.section == null

    @Suppress("TooGenericExceptionCaught")
    private suspend fun executeRequest(
        task: DownloadTask,
        dir: File,
        state: YtDlpRunState,
        exec: ExecutionContext,
    ) {
        val id = task.id
        val resultFile = env.repo.resultPathFile(id).apply { delete() }
        check(env.engine.ensureProcessesGone(dir)) { str(R.string.audit_previous_attempt_busy) }
        if (env.stoppedByUser(task)) return
        progress.start(id)
        try {
            val spec = VideoRequestSpec(
                task, dir, exec.useAria, exec.conns, exec.infoFile, exec.client, resultFile, state.ipv4, exec.proxy,
            )
            val req = requestBuilder.buildVideo(spec)
            if (!env.engineReadyOrFail(task)) return
            val resp = env.engine.executeYtDlp(req, processId = id) { p, eta, line -> progress.onLine(task, p, eta, line) }
            if (resp.err.isNotBlank()) AppLog.d(TAG, "stderr: ${resp.err.takeLast(4000)}")
            env.engine.logWarnings(TAG, resp.err)
            if (env.stoppedByUser(task)) return
            val file = finalFile(dir, resultFile) ?: error(str(R.string.xb_file_not_found))
            publishSuccess(task, dir, file, exec.isYt, exec.client)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFailure(task, dir, state, exec.useAria, exec.infoFile, exec.clients, exec.client, e)
        } finally {
            progress.clear(id)
            resultFile.delete()
            if (env.repo.get(id)?.status == Status.CANCELED) dir.deleteRecursively()
        }
    }

    private suspend fun resolveCardInfoJson(task: DownloadTask, isYt: Boolean, state: YtDlpRunState): String? {
        if (task.infoJson != null) return task.infoJson
        if (!isYt || !shouldUseInfoFile(task, state)) return null
        return cardInfo(task)
    }

    private suspend fun cardInfo(task: DownloadTask): String? {
        val t = env.clock.nowMs()
        if (env.engine.isCardInfoRunning(task.url)) {
            env.repo.transition(task.id, task.attempt) {
                if (it.stage == Stage.CONNECTING) it.copy(message = str(R.string.xb_getting_video_info)) else it
            }
        }
        val waitMs = if (env.config.turbo) TURBO_CARD_WAIT_MS else CARD_WAIT_MS
        val info = env.engine.cardInfoForDownload(task.url, waitMs) ?: return null
        val path = info.takeIf { !it.isPlaylist }?.infoJson ?: return null
        val waited = env.clock.nowMs() - t
        AppLog.i(TAG, "Данные о видео — из карточки" + if (waited > 300) " (ждал ${waited} мс)" else "")
        env.repo.transition(task.id, task.attempt) { if (it.infoJson == null) it.copy(infoJson = path) else it }
        return path
    }

    private fun preferAria(task: DownloadTask, isYt: Boolean, forceNative: Boolean): Boolean {
        if (forceNative || task.section != null || !env.engine.aria2Ready) return false
        return when (env.config.downloader) {
            "aria2c" -> true
            "native" -> false
            else -> !(isYt && env.engine.jsRuntime != null) || env.config.turbo
        }
    }

    private fun youtubeConns(isYt: Boolean): Int {
        if (!isYt) return env.config.connections
        val budget = if (env.config.turbo) 16 else 8
        return minOf(env.config.connections, maxOf(2, budget / env.config.parallel.coerceAtLeast(1)))
    }

    private fun logStart(useAria: Boolean, conns: Int, isYt: Boolean, client: String, infoFile: File?) {
        val dlText = if (useAria) "aria2c ×$conns" else "стандартный"
        val clientText = if (isYt) ", клиент YouTube: ${client.ifEmpty { "по умолчанию" }}" else ""
        val fastText = if (infoFile != null) ", быстрый старт (без повторного анализа)" else ""
        AppLog.i(TAG, "Загрузчик: $dlText$clientText$fastText")
    }

    private fun publishSuccess(task: DownloadTask, dir: File, file: File, isYt: Boolean, client: String) {
        val id = task.id
        env.repo.transition(id, task.attempt) {
            it.copy(
                stage = Stage.SAVING, message = str(R.string.xb_saving), partProgress = 0f,
                speed = "", speedBps = 0, eta = 0, connections = 0,
            )
        }
        val saved = env.publisher.save(task, file)
        val size = file.length()
        val actual = readActual(id, task.audioOnly)
        val sec = (env.clock.nowMs() - (env.repo.get(id)?.startedAt ?: env.clock.nowMs())) / 1000
        AppLog.i(TAG, "Готово за ${ProgressParser.durationText(sec)}: ${saved.path} (${Formats.sizeText(size)})")
        env.publisher.complete(task, saved) {
            it.copy(
                status = Status.DONE, stage = Stage.FINISHED, progress = 100f, partProgress = 100f,
                message = ProgressParser.doneMessage(it, actual), actual = actual ?: it.actual,
                fileSize = size, finishedAt = env.clock.nowMs(), resultUri = saved.uri.toString(),
                mime = saved.mime, savedPath = saved.path, speed = "", speedBps = 0, eta = 0,
                title = if (it.title == it.url) ProgressParser.titleFromFile(file) else it.title,
            )
        }
        dir.deleteRecursively()
        env.repo.cookieFile(id).delete()
        env.retry.reset(id)
        if (isYt && client != env.config.ytClient) {
            AppLog.i(TAG, "Запоминаю рабочий клиент YouTube: ${client.ifEmpty { "по умолчанию" }}")
            env.config.ytClient = client
        }
        env.repo.get(id)?.let { env.notifications.notifyDone(it, true) }
    }

    @Suppress("LongParameterList", "ReturnCount")
    private suspend fun handleFailure(
        task: DownloadTask,
        dir: File,
        state: YtDlpRunState,
        useAria: Boolean,
        infoFile: File?,
        clients: List<String>,
        client: String,
        e: Exception,
    ) {
        if (env.stoppedByUser(task)) return
        if (env.publisher.resultFailure(task, e)) return
        val raw = e.message ?: ""
        env.engine.logWarnings(TAG, raw)
        val errText = YtErrors.errorPart(raw)
        if (retryAlternativeMode(task, dir, state, useAria, infoFile, errText, e)) return
        if (retryDomainFallbacks(task, dir, state, clients, client, errText, raw)) return
        if (YtErrors.isNetworkError(raw) && env.networkRetry(task, raw, state.ipv4) { again, v4 ->
                run(again, dir, state.copy(noInfoJson = true, ipv4 = v4))
            }
        ) return
        env.retry.reset(task.id)
        AppLog.e(TAG, "Ошибка загрузки «${task.title}»: ${YtErrors.lastError(raw.ifEmpty { e.toString() })}", e)
        env.publisher.fail(task, ProgressParser.humanError(raw.ifEmpty { e.toString() }), raw.ifEmpty { e.toString() })
    }

    @Suppress("LongParameterList", "ReturnCount")
    private suspend fun retryAlternativeMode(
        task: DownloadTask,
        dir: File,
        state: YtDlpRunState,
        useAria: Boolean,
        infoFile: File?,
        errText: String,
        e: Exception,
    ): Boolean {
        val id = task.id
        if (useAria && errText.contains("aria2c", true)) {
            val tail = e.message?.lineSequence()?.lastOrNull { it.isNotBlank() }
            AppLog.w(TAG, "aria2c ошибся ($tail), повторяю стандартным загрузчиком")
            env.repo.transition(id, task.attempt) {
                it.copy(message = str(R.string.xb_retry_native), stage = Stage.CONNECTING, progress = 0f, partProgress = 0f)
            }
            progress.clear(id)
            dir.deleteRecursively()
            run(task, dir, state.copy(forceNative = true, ipv4 = false))
            return true
        }
        if (infoFile != null) {
            val tail = e.message?.lineSequence()?.lastOrNull { it.isNotBlank() }
            AppLog.w(TAG, "Быстрый старт не удался, повторяю с полным анализом: $tail")
            env.repo.transition(id, task.attempt) {
                it.copy(message = str(R.string.xb_retry), stage = Stage.CONNECTING, progress = 0f, partProgress = 0f)
            }
            progress.clear(id)
            run(task, dir, state.copy(noInfoJson = true, ipv4 = false))
            return true
        }
        val isYt = task.platform == "YouTube"
        if (!isYt && task.section == null && YtErrors.isNoVideo(errText)) {
            val alt = attemptResult { fileOrImage(task) }
                .onFailure { AppLog.w(TAG, "Не вышло проверить ссылку как файл: ${it.message}") }.getOrNull()
            if (alt != null) {
                progress.clear(id)
                dir.deleteRecursively()
                dir.mkdirs()
                directFile.run(alt, dir)
                return true
            }
        }
        return false
    }

    @Suppress("LongParameterList", "ReturnCount")
    private suspend fun retryDomainFallbacks(
        task: DownloadTask,
        dir: File,
        state: YtDlpRunState,
        clients: List<String>,
        client: String,
        errText: String,
        raw: String,
    ): Boolean {
        if ("unable to download video subtitles" in errText.lowercase() && !task.noSubs && !task.audioOnly) {
            AppLog.w(TAG, "Субтитры не скачались — повторяю без них: ${YtErrors.lastError(raw)}")
            env.repo.transition(task.id, task.attempt) {
                it.copy(noSubs = true, message = str(R.string.xb_no_subs_retry), stage = Stage.CONNECTING)
            }
            progress.clear(task.id)
            val again = activeTask(task) ?: return true
            run(again, dir, state.copy(ipv4 = false))
            return true
        }
        if ("requested format is not available" in errText.lowercase() && !task.audioOnly) {
            return handleFormatUnavailable(task, dir, state)
        }
        if (task.platform == "YouTube" && isForbiddenError(errText)) {
            return handleYoutube403(task, dir, state, clients, client)
        }
        return retryBrowserReferer(task, dir, state, errText, raw)
    }

    private suspend fun handleFormatUnavailable(task: DownloadTask, dir: File, state: YtDlpRunState): Boolean {
        val id = task.id
        val requested = Formats.requestedHeight(task)
        val resolved = env.resolvePreferredQuality(task.copy(preferredHeight = requested), fallback = true) ?: return true
        if (resolved.selector != task.selector) {
            env.repo.transition(id, task.attempt) { it.copy(availableHeights = emptyList()) }
            progress.clear(id)
            run(resolved.copy(availableHeights = emptyList()), dir, state.copy(noInfoJson = true))
            return true
        }
        env.repo.transition(id, task.attempt) {
            it.copy(
                status = Status.PAUSED,
                message = str(R.string.xb_choose_available_quality),
                availableHeights = resolved.availableHeights,
            )
        }
        return true
    }

    private suspend fun handleYoutube403(
        task: DownloadTask,
        dir: File,
        state: YtDlpRunState,
        clients: List<String>,
        client: String,
    ): Boolean {
        val id = task.id
        val stale = env.clock.nowMs() - env.config.lastUpdate > SIX_HOURS_MS
        if (!state.afterUpdate && stale) {
            AppLog.w(TAG, "403 от YouTube — пробую обновить yt-dlp (${env.config.ytdlpVersion})")
            env.repo.transition(id, task.attempt) {
                it.copy(message = str(R.string.xb_updating_ytdlp), stage = Stage.CONNECTING, progress = 0f, partProgress = 0f)
            }
            val updated = attemptResult { env.engine.updateYtDlp(waitMs = 0) }
                .onFailure { AppLog.w(TAG, "Обновить не удалось: ${it.message}") }.isSuccess
            if (updated) {
                progress.clear(id)
                run(task, dir, state.copy(afterUpdate = true, noInfoJson = true, ipv4 = false))
                return true
            }
        }
        if (state.clientIdx + 1 < clients.size) {
            val next = clients[state.clientIdx + 1]
            val curName = client.ifEmpty { "по умолчанию" }
            val nextName = next.ifEmpty { "по умолчанию" }
            AppLog.w(TAG, "403 с клиентом «$curName» — пробую «$nextName»")
            env.repo.transition(id, task.attempt) {
                it.copy(
                    message = str(R.string.xb_youtube_refused, state.clientIdx + 2, clients.size),
                    stage = Stage.CONNECTING, progress = 0f, partProgress = 0f,
                )
            }
            progress.clear(id)
            dir.deleteRecursively()
            dir.mkdirs()
            run(task, dir, state.copy(afterUpdate = true, noInfoJson = true, clientIdx = state.clientIdx + 1, ipv4 = false))
            return true
        }
        return false
    }

    private suspend fun retryBrowserReferer(
        task: DownloadTask,
        dir: File,
        state: YtDlpRunState,
        errText: String,
        raw: String,
    ): Boolean {
        val gone = "HTTP Error 403" in errText || "HTTP Error 410" in errText || "HTTP Error 401" in errText
        val referer = task.referer
        val eligible = gone && task.platform != "YouTube" && referer != null
        if (!eligible || task.url == referer) return false
        AppLog.w(TAG, "Ссылка со страницы отклонена (${YtErrors.lastError(raw).take(120)}) — пробую через адрес страницы")
        env.repo.transition(task.id, task.attempt) {
            it.copy(url = referer, message = str(R.string.xb_link_expired), stage = Stage.CONNECTING, progress = 0f, partProgress = 0f)
        }
        progress.clear(task.id)
        dir.deleteRecursively()
        dir.mkdirs()
        val again = activeTask(task) ?: return true
        run(again, dir, state.copy(noInfoJson = true))
        return true
    }

    private fun fileOrImage(task: DownloadTask): DownloadTask? {
        val rf = env.engine.probeFile(task.url, env.fileHeaders(task))
        return when (rf.kind) {
            FileKind.FILE -> {
                AppLog.i(TAG, "Ссылка — файл, а не видео: ${rf.name} (${rf.mime ?: "тип неизвестен"})")
                env.toFileTask(task, name = rf.name, mime = rf.mime)
            }
            FileKind.PAGE -> {
                val page = env.engine.fetchPageImages(task.url, task.userAgent, env.repo.cookieHeader(task.id))
                val img = page?.images?.firstOrNull() ?: return null
                AppLog.i(TAG, "На странице нет видео — качаю главную картинку: ${img.take(200)}")
                env.toFileTask(
                    task,
                    url = img,
                    referer = task.url,
                    thumb = img,
                    name = FileProbe.nameFromUrl(img),
                    title = page.title,
                )
            }
            FileKind.MEDIA -> null
        }
    }

    @Suppress("ReturnCount")
    private fun finalFile(dir: File, resultFile: File): File? {
        val printed = attemptResult { resultFile.readLines() }.getOrNull()
            ?.map { it.trim() }?.lastOrNull { it.isNotEmpty() }?.let { File(it) }
        if (printed != null && printed.isFile) return printed
        if (printed != null) AppLog.w(TAG, "yt-dlp сообщил путь, но файла нет: $printed")
        val candidates = dir.walkTopDown()
            .filter { it.isFile && it.extension.lowercase() !in ProgressParser.TEMP_EXT && !it.name.contains(".part") }
            .toList()
        val merged = candidates.filterNot { ProgressParser.INTERMEDIATE_RE.containsMatchIn(it.name) }
        if (merged.isEmpty() && candidates.isNotEmpty()) {
            AppLog.w(TAG, "Найдены только промежуточные потоки — склейка не удалась: ${candidates.map { it.name }}")
            return null
        }
        return merged.maxByOrNull { it.length() }
    }

    private fun readActual(id: String, audioOnly: Boolean): String? {
        val f = env.repo.formatInfoFile(id)
        val line = attemptResult { f.readLines() }.getOrNull()?.map { it.trim() }?.lastOrNull { it.isNotEmpty() }
        f.delete()
        return line?.let { ProgressParser.actualText(it, audioOnly) }
    }

    private fun activeTask(task: DownloadTask): DownloadTask? =
        env.repo.get(task.id)?.takeIf { it.status == Status.RUNNING && it.attempt == task.attempt }

    private fun isForbiddenError(errText: String): Boolean =
        "HTTP Error 403" in errText || "Sign in to confirm" in errText

    private companion object {
        const val TAG = "Download"
        const val CARD_WAIT_MS = 45_000L
        const val TURBO_CARD_WAIT_MS = 8_000L
        const val SIX_HOURS_MS = 6 * 60 * 60 * 1000L
    }
}
