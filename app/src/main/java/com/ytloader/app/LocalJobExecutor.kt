package com.ytloader.app

import android.net.Uri
import java.io.File
import kotlinx.coroutines.CancellationException

/**
 * A-01/A-06: конвертация, сжатие и обрезка готовых локальных файлов через ffmpeg без сети.
 */
internal class LocalJobExecutor(private val env: AttemptEnv) {

    fun run(task: DownloadTask, dir: File) {
        attemptResult { executeLocalJob(task, dir) }.onFailure { e ->
            if (!env.stoppedByUser(task) && !env.publisher.resultFailure(task, e as Exception)) {
                AppLog.e(TAG, "Обработка «${task.title}» не удалась", e)
                val firstLine = e.message?.lineSequence()?.firstOrNull() ?: e.toString()
                env.publisher.fail(task, str(R.string.xb_process_failed, firstLine), e.message ?: e.toString())
            }
        }
    }

    private fun executeLocalJob(task: DownloadTask, dir: File) {
        env.repo.transition(task.id, task.attempt) {
            it.copy(stage = Stage.CONNECTING, message = str(R.string.xb_preparing_file), progress = 0f)
        }
        val src = Uri.parse(task.url)
        val local = if (src.scheme == "file" || src.scheme == null) File(src.path ?: task.url) else null
        if (local != null && !local.isFile) {
            env.publisher.fail(task, str(R.string.job_err_source), "missing: $local")
            return
        }
        val input = resolveInputFile(task, src, local, dir) ?: return
        val job = task.job!!
        val trim = task.section?.let { ProgressParser.sectionBounds(it) }
        val durationSec = if (job == "compress_size") env.engine.probeDurationSec(input) else 0L
        val targetBitrateKbps = if (job == "compress_size") {
            FFmpegTool.targetBitrateKbps(task.targetSizeMb.coerceAtLeast(10), durationSec)
        } else 0
        val height = resolveHeight(task, job, targetBitrateKbps)
        val out = outputFile(task, job, input, trim, height, dir)
        if (out.absolutePath == input.absolutePath) error(str(R.string.xb_same_result_name))
        markProcessing(task, job, height)
        encodeWithFallback(EncodeSpec(task, job, input, out, trim, height, targetBitrateKbps, durationSec))
        if (!env.stoppedByUser(task)) finishLocalJob(task, dir, input, out, local, job)
    }

    private fun resolveHeight(task: DownloadTask, job: String, targetBitrateKbps: Int = 0): Int = when (job) {
        "compress" -> task.selector.toIntOrNull()?.takeIf { it in 144..2160 } ?: 720
        "compress_size" -> FFmpegTool.recommendedHeightForTarget(targetBitrateKbps)
        else -> 0
    }

    private fun resolveInputFile(task: DownloadTask, src: Uri, local: File?, dir: File): File? {
        if (local != null) return local
        val srcExt = sourceName(src).substringAfterLast('.', "").lowercase().takeIf { it.length in 2..4 } ?: "mp4"
        val input = File(dir, "source.$srcExt")
        if (input.exists() && input.length() > 0L) return input
        val stream = attemptResult { env.engine.openContentStream(src) }
            .onFailure { AppLog.w(TAG, "Исходный файл недоступен: ${it.message}") }
            .getOrNull()
        if (stream == null) {
            env.publisher.fail(task, str(R.string.job_err_source), "no access: $src")
            return null
        }
        val pending = File(dir, "input.$srcExt.copying")
        try {
            stream.use { i -> pending.outputStream().use { i.copyTo(it, 4 shl 20) } }
            if (!pending.renameTo(input)) error(str(R.string.xb_source_prepare_failed))
        } finally {
            pending.delete()
        }
        return input
    }

    private fun outputFile(
        task: DownloadTask,
        job: String,
        input: File,
        trim: Pair<Long, Long>?,
        height: Int,
        dir: File,
    ): File {
        val name = (task.title.ifBlank { "file" }).replace(INVALID_CHARS, "_")
        val suffix = when {
            trim != null -> " (${ProgressParser.durationText(trim.first).ifEmpty { "0:00" }}–" +
                "${ProgressParser.durationText(trim.second)})"
            job == "compress" -> " (${height}p)"
            job == "compress_size" -> " (${task.targetSizeMb.coerceAtLeast(10)}MB)"
            else -> ""
        }
        return File(dir, SaverNames.candidate("$name$suffix.${FFmpegTool.outExt(job, input.name)}"))
    }

    private fun markProcessing(task: DownloadTask, job: String, height: Int) {
        env.repo.transition(task.id, task.attempt) {
            it.copy(
                stage = Stage.POSTPROCESS,
                message = when (job) {
                    "trim", "split_chapter" -> str(R.string.xb_trimming)
                    "compress" -> str(R.string.xb_compressing, height)
                    "compress_size" -> str(R.string.xb_compress_size_title, task.targetSizeMb.coerceAtLeast(10), height)
                    else -> str(R.string.xb_converting, job.uppercase())
                },
            )
        }
    }

    private data class EncodeSpec(
        val task: DownloadTask,
        val job: String,
        val input: File,
        val out: File,
        val trim: Pair<Long, Long>?,
        val height: Int,
        val targetBitrateKbps: Int = 0,
        val durationSec: Long = 0L,
    )

    private fun isCompressJob(job: String): Boolean = job == "compress" || job == "compress_size"

    private fun encodeArgs(spec: EncodeSpec, cover: FFmpegTool.Cover?, encoder: String): List<String> =
        if (spec.job == "compress_size") {
            FFmpegTool.compressSizeArgs(spec.input, spec.out, spec.height, spec.targetBitrateKbps, encoder)
        } else {
            FFmpegTool.args(spec.job, spec.input, spec.out, spec.trim, cover, spec.height, encoder)
        }

    private fun canFallbackToMpeg4(spec: EncodeSpec, e: Throwable): Boolean =
        isCompressJob(spec.job) && !env.stoppedByUser(spec.task) && "libx264" in e.message.orEmpty()

    private fun encodeWithFallback(spec: EncodeSpec) {
        val task = spec.task
        val id = task.id
        val hint = spec.trim?.let { it.second - it.first } ?: spec.durationSec
        var lastUi = 0L
        val cover = if (spec.job == "mp3" || spec.job == "m4a") env.engine.coverStream(spec.input) else null
        val onPct: (Float) -> Unit = { pct ->
            val now = env.clock.nowMs()
            if (now - lastUi > 400) {
                lastUi = now
                env.repo.transition(id, task.attempt) { it.copy(progress = pct, partProgress = pct) }
            }
        }
        val firstRun = attemptResult {
            env.engine.runFfmpeg(id, encodeArgs(spec, cover, "libx264"), hint, onPct)
        }
        firstRun.onFailure { e ->
            if (!canFallbackToMpeg4(spec, e)) throw e
            AppLog.w(TAG, "В ffmpeg нет x264 — сжимаю кодером MPEG-4")
            env.engine.runFfmpeg(id, encodeArgs(spec, cover, "mpeg4"), hint, onPct)
        }
    }

    private fun buildDoneMessage(job: String, inBytes: Long, outBytes: Long): String {
        val notSmaller = isCompressJob(job) && outBytes >= inBytes
        val savedPct = if (inBytes > 0L) (((inBytes - outBytes).coerceAtLeast(0L) * 100L) / inBytes).toInt() else 0
        return when {
            job == "compress_size" && !notSmaller ->
                str(R.string.xb_compress_target_done, Formats.sizeText(inBytes), Formats.sizeText(outBytes), savedPct)
            notSmaller -> str(R.string.xb_done_not_smaller)
            else -> str(R.string.adapter_gotovo)
        }
    }

    private fun finishLocalJob(task: DownloadTask, dir: File, input: File, out: File, local: File?, job: String) {
        val id = task.id
        env.publisher.validateResult(out)
        env.repo.transition(id, task.attempt) { it.copy(stage = Stage.SAVING, message = str(R.string.xb_saving), partProgress = 0f) }
        val saved = env.publisher.save(task, out)
        AppLog.i(TAG, "Готово: ${saved.path} (${Formats.sizeText(out.length())})")
        val inBytes = input.length()
        val outBytes = out.length()
        if (isCompressJob(job)) AppLog.i(TAG, "Сжатие: ${Formats.sizeText(inBytes)} → ${Formats.sizeText(outBytes)}")
        env.publisher.complete(task, saved) {
            it.copy(
                status = Status.DONE, stage = Stage.FINISHED, progress = 100f, partProgress = 100f,
                message = buildDoneMessage(job, inBytes, outBytes),
                fileSize = outBytes,
                originalSizeBytes = if (isCompressJob(job)) inBytes else it.originalSizeBytes,
                finishedAt = env.clock.nowMs(),
                resultUri = saved.uri.toString(), mime = saved.mime, savedPath = saved.path,
            )
        }
        dir.deleteRecursively()
        if (local != null && env.engine.isIncomingLocalFile(local)) local.delete()
        env.repo.get(id)?.let { env.notifications.notifyDone(it, true) }
    }

    private fun sourceName(src: Uri): String =
        if (src.scheme == "content") env.engine.queryDisplayName(src).orEmpty() else src.lastPathSegment.orEmpty()

    private companion object {
        const val TAG = "Download"
        val INVALID_CHARS = Regex("[\\\\/:*?\"<>|%]")
    }
}
