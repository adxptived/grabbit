package com.ytloader.app

import java.io.File
import kotlinx.coroutines.CancellationException

/**
 * A-01/A-06: загрузка и преобразование отдельных дорожек субтитров в `.srt` или `.txt`.
 */
internal class SubtitlesExecutor(
    private val env: AttemptEnv,
    private val requestBuilder: YtDlpRequestBuilder,
) {
    @Suppress("ReturnCount", "TooGenericExceptionCaught")
    suspend fun run(
        task: DownloadTask,
        dir: File,
        clientIdx: Int = 0,
        ipv4: Boolean = false,
        fresh: Boolean = false,
    ) {
        val id = task.id
        val sel = Subtitles.parseSelector(task.selector)
        if (sel == null) {
            env.publisher.fail(task, str(R.string.subs_err_none), "selector=${task.selector}")
            return
        }
        val isYt = task.platform == "YouTube"
        val clients = env.engine.ytClientOrder(env.config.ytClient)
        val client = if (isYt) clients.getOrElse(clientIdx) { "" } else ""
        var usedInfoFile = false
        try {
            env.repo.transition(id, task.attempt) {
                it.copy(stage = Stage.VIDEO, part = 1, parts = 1, progress = 0f, partProgress = 0f, message = str(R.string.xb_downloading_subs))
            }
            dir.listFiles()?.forEach { it.deleteRecursively() }
            val proxy = env.engine.proxyEndpoint()
            val infoFile = if (clientIdx == 0 && !fresh) env.engine.infoFile(task.infoJson, proxy) else null
            usedInfoFile = infoFile != null
            val req = requestBuilder.buildSubtitles(SubsRequestSpec(task, dir, sel, infoFile, client, ipv4, proxy))
            if (!env.engineReadyOrFail(task)) return
            val resp = env.engine.executeYtDlp(req, processId = id)
            env.engine.logWarnings(TAG, resp.err)
            if (env.stoppedByUser(task)) return
            val got = dir.listFiles()?.filter { it.isFile && it.name.startsWith("subs.") && !it.name.endsWith(".part") }
                ?.maxByOrNull { it.length() }
            if (got == null) {
                AppLog.w(TAG, "Субтитров «${sel.lang}» нет: ${YtErrors.warnings(resp.err).lastOrNull().orEmpty()}")
                val busy = "429" in resp.err
                env.publisher.fail(task, str(if (busy) R.string.subs_err_429 else R.string.subs_err_none), resp.err.ifEmpty { "no subtitle file" })
                return
            }
            saveParsedSubtitles(task, dir, got, sel)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleError(task, dir, clientIdx, ipv4, fresh, usedInfoFile, isYt, clients, client, e)
        }
    }

    private fun saveParsedSubtitles(task: DownloadTask, dir: File, got: File, sel: Subtitles.Selector) {
        val id = task.id
        env.repo.transition(id, task.attempt) {
            it.copy(stage = Stage.POSTPROCESS, progress = 60f, message = str(R.string.adapter_obrabotka))
        }
        val ext = got.extension.lowercase()
        env.publisher.validateResult(got)
        val text = if (ext == "vtt" || ext == "srt") got.readText() else convertWithFfmpeg(id, dir, got)
        var cues = Subtitles.parse(text)
        if (sel.auto) cues = Subtitles.dedupeRolling(cues)
        if (cues.isEmpty()) {
            env.publisher.fail(task, str(R.string.subs_err_empty), "empty: ${got.name}")
            return
        }
        val base = FileProbe.sanitize(task.title.ifBlank { "subtitles" }, 150)
        val code = sel.lang.removeSuffix("-orig")
        val content = if (task.job == "text") Subtitles.toText(cues) else Subtitles.toSrt(cues)
        val fileExt = if (task.job == "text") "txt" else "srt"
        val outFile = File(dir, SaverNames.candidate("$base.$code.$fileExt")).apply { writeText(content) }
        env.repo.transition(id, task.attempt) { it.copy(stage = Stage.SAVING, message = str(R.string.xb_saving), partProgress = 0f) }
        val saved = env.publisher.save(task, outFile)
        AppLog.i(TAG, "Субтитры готовы: ${saved.path} (${cues.size} реплик)")
        env.publisher.complete(task, saved) {
            it.copy(
                status = Status.DONE, stage = Stage.FINISHED, progress = 100f, partProgress = 100f,
                message = str(R.string.adapter_gotovo), fileSize = outFile.length(), finishedAt = env.clock.nowMs(),
                resultUri = saved.uri.toString(), mime = saved.mime, savedPath = saved.path,
            )
        }
        dir.deleteRecursively()
        env.repo.cookieFile(id).delete()
        env.retry.reset(id)
        env.repo.get(id)?.let { env.notifications.notifyDone(it, true) }
    }

    private fun convertWithFfmpeg(id: String, dir: File, got: File): String {
        val conv = File(dir, "conv.srt")
        env.engine.runFfmpeg(id, listOf("-hide_banner", "-y", "-i", got.absolutePath, conv.absolutePath), 0) { }
        return conv.readText()
    }

    @Suppress("LongParameterList", "ReturnCount")
    private suspend fun handleError(
        task: DownloadTask,
        dir: File,
        clientIdx: Int,
        ipv4: Boolean,
        fresh: Boolean,
        usedInfoFile: Boolean,
        isYt: Boolean,
        clients: List<String>,
        client: String,
        e: Exception,
    ) {
        val id = task.id
        if (env.stoppedByUser(task)) return
        if (env.publisher.resultFailure(task, e)) return
        val raw = e.message ?: e.toString()
        env.engine.logWarnings(TAG, raw)
        val errText = YtErrors.errorPart(raw)
        if (isYt && isForbiddenError(errText) && clientIdx + 1 < clients.size) {
            AppLog.w(TAG, "Субтитры: 403 с клиентом «${client.ifEmpty { "по умолчанию" }}» — пробую следующий")
            val next = activeTask(task) ?: return
            return run(next, dir, clientIdx + 1, ipv4, fresh)
        }
        if (usedInfoFile && isStaleLinkError(errText)) {
            AppLog.w(TAG, "Субтитры: сохранённый JSON устарел — повторяю с анализом страницы")
            val next = activeTask(task) ?: return
            return run(next, dir, clientIdx, ipv4, fresh = true)
        }
        if (YtErrors.isNetworkError(raw) && env.networkRetry(task, raw, ipv4) { again, v4 ->
                run(again, dir, clientIdx, v4, fresh)
            }
        ) return
        env.retry.reset(id)
        AppLog.e(TAG, "Субтитры «${task.title}» не скачались: ${YtErrors.lastError(raw)}", e)
        env.publisher.fail(task, if ("429" in errText) str(R.string.subs_err_429) else ProgressParser.humanError(raw), raw)
    }

    private fun activeTask(task: DownloadTask): DownloadTask? =
        env.repo.get(task.id)?.takeIf { it.status == Status.RUNNING && it.attempt == task.attempt }

    private fun isForbiddenError(errText: String): Boolean =
        "HTTP Error 403" in errText || "Sign in to confirm" in errText

    private fun isStaleLinkError(errText: String): Boolean =
        "HTTP Error 403" in errText || "HTTP Error 410" in errText || "HTTP Error 401" in errText

    private companion object {
        const val TAG = "Download"
    }
}
