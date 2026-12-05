package com.ytloader.app

import com.yausername.youtubedl_android.YoutubeDLRequest
import java.io.File
import java.net.Proxy

internal data class VideoRequestSpec(
    val task: DownloadTask,
    val dir: File,
    val useAria: Boolean,
    val conns: Int,
    val infoFile: File?,
    val client: String,
    val resultFile: File,
    val ipv4: Boolean,
    val proxy: NetProxy.Endpoint?,
)

internal data class SubsRequestSpec(
    val task: DownloadTask,
    val dir: File,
    val sel: Subtitles.Selector,
    val infoFile: File?,
    val client: String,
    val ipv4: Boolean,
    val proxy: NetProxy.Endpoint?,
)

/**
 * A-01/A-06: сборка запросов yt-dlp для видео/аудио и отдельных субтитров.
 */
internal class YtDlpRequestBuilder(
    private val repo: TaskRepository,
    private val config: DownloadConfig,
    private val engine: EngineRunner,
) {
    fun buildVideo(spec: VideoRequestSpec): YoutubeDLRequest {
        val req = baseRequest(spec.task.url, spec.infoFile)
        applyOutputAndSource(req, spec)
        applySpeedOptions(req, spec)
        applyPostProcessOptions(req, spec.task)
        engine.applyCommon(req, proxy = spec.proxy, url = spec.task.url)
        return req
    }

    fun buildSubtitles(spec: SubsRequestSpec): YoutubeDLRequest {
        val req = baseRequest(spec.task.url, spec.infoFile)
        req.addOption("--skip-download")
        req.addOption(if (spec.sel.auto) "--write-auto-subs" else "--write-subs")
        req.addOption("--sub-langs", Subtitles.langPattern(spec.sel.lang))
        req.addOption("--sub-format", "vtt/srt/best")
        req.addOption("-o", spec.dir.absolutePath + "/subs.%(ext)s")
        req.addOption("--no-playlist")
        req.addOption("--socket-timeout", "20")
        if (spec.task.platform == "YouTube") req.addOption("--extractor-args", engine.ytExtractorArgs(spec.client))
        if (spec.ipv4 && !config.forceIpv4) req.addOption("--force-ipv4")
        applyBrowserHeaders(req, spec.task)
        engine.applyCommon(req, proxy = spec.proxy, url = spec.task.url)
        return req
    }

    private fun baseRequest(url: String, infoFile: File?): YoutubeDLRequest =
        if (infoFile != null) YoutubeDLRequest(emptyList<String>()).apply { addOption("--load-info-json", infoFile.absolutePath) }
        else YoutubeDLRequest(url)

    private fun applyOutputAndSource(req: YoutubeDLRequest, spec: VideoRequestSpec) {
        val task = spec.task
        req.addCommands(listOf("--print-to-file", "after_move:filepath", spec.resultFile.absolutePath.replace("%", "%%")))
        req.addCommands(
            listOf(
                "--print-to-file",
                "after_move:%(height)s|%(vcodec)s|%(acodec)s",
                repo.formatInfoFile(task.id).absolutePath.replace("%", "%%"),
            ),
        )
        if (spec.ipv4 && !config.forceIpv4) req.addOption("--force-ipv4")
        if (task.platform == "YouTube") req.addOption("--extractor-args", engine.ytExtractorArgs(spec.client))
        req.addOption("-f", task.selector)
        applyBrowserHeaders(req, task)
        if (task.referer != null && task.url == task.referer) req.addOption("--playlist-items", "1")
        val prefix = task.prefix?.replace("%", "%%").orEmpty()
        req.addOption("-o", spec.dir.absolutePath + "/" + prefix + config.nameTemplate)
        req.addOption("--windows-filenames")
        req.addOption("--no-playlist")
        req.addOption("--no-mtime")
        req.addOption("--continue")
        req.addOption("--socket-timeout", "20")
        task.section?.let { section ->
            if (spec.proxy?.proxy?.type() == Proxy.Type.SOCKS) error(str(R.string.pref_proxy_socks_section))
            req.addOption("--download-sections", section)
            req.addOption("--downloader", "ffmpeg")
            if (task.preciseCut) req.addOption("--force-keyframes-at-cuts")
        }
        req.addOption("--newline")
        if (engine.versionAtLeast("2024.08.01")) req.addOption("--progress-delta", "0.5")
    }

    private fun applyBrowserHeaders(req: YoutubeDLRequest, task: DownloadTask) {
        val referer = task.referer ?: return
        req.addOption("--referer", referer)
        req.addOption("--add-header", "User-Agent:" + (task.userAgent ?: DownloadService.BROWSER_UA))
        repo.cookieHeader(task.id)?.let { req.addOption("--add-header", "Cookie:$it") }
    }

    private fun applySpeedOptions(req: YoutubeDLRequest, spec: VideoRequestSpec) {
        val task = spec.task
        req.addOption("-N", config.fragments.toString())
        req.addOption("--buffer-size", config.nativeBuffer)
        when {
            task.section != null -> Unit
            spec.useAria -> {
                req.addOption("--downloader", "libaria2c.so")
                req.addOption("--downloader", "dash,m3u8:native")
                val jobs = if (task.audioOnly) 1 else 2
                val piece = config.ariaPieceSize
                val maxTries = (config.retries.toLong() + 1).coerceAtMost(Int.MAX_VALUE.toLong())
                val args = "aria2c:-x ${spec.conns} -s ${spec.conns} -j $jobs -k $piece --min-split-size=$piece " +
                    "--file-allocation=none --summary-interval=1 --console-log-level=warn --max-tries=$maxTries " +
                    "--retry-wait=2 --connect-timeout=15 --timeout=30 --optimize-concurrent-downloads=true"
                req.addOption("--downloader-args", args)
            }
            else -> {
                req.addOption("--http-chunk-size", if (config.turbo) "16M" else "10M")
                req.addOption("--throttled-rate", "100K")
            }
        }
        val rate = effectiveRateLimit(task.speedLimitKbps, config.rateLimit)
        if (rate != "0") req.addOption("-r", rate)
    }

    private fun applyPostProcessOptions(req: YoutubeDLRequest, task: DownloadTask) {
        if (task.audioOnly) {
            req.addOption("-x")
            req.addOption("--audio-format", config.audioFormat)
            req.addOption("--audio-quality", "0")
        } else {
            req.addOption("--merge-output-format", config.container)
            if (config.subtitles && !task.noSubs) {
                req.addOption("--write-subs")
                req.addOption("--sub-langs", config.subLangs)
                req.addOption("--embed-subs")
                if (task.platform == "YouTube" && !config.turbo) req.addOption("--sleep-subtitles", "1")
            }
        }
        if (config.embedThumbnail && !(task.audioOnly && config.audioFormat == "opus")) {
            req.addOption("--embed-thumbnail")
            req.addOption("--convert-thumbnails", "jpg")
        }
        if (config.embedMetadata) req.addOption("--embed-metadata")
        if (config.sponsorBlock && task.platform == "YouTube") {
            val cats = config.sponsorBlockCategories.sorted()
                .ifEmpty { listOf("sponsor", "selfpromo") }
                .joinToString(",")
            val flag = if (config.sponsorBlockMode == "mark") "--sponsorblock-mark" else "--sponsorblock-remove"
            req.addOption(flag, cats)
        }
    }
}

internal fun effectiveRateLimit(taskKbps: Int, globalRate: String): String =
    if (taskKbps > 0) "${taskKbps}K" else globalRate
