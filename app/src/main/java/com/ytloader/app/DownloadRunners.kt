package com.ytloader.app

import android.content.Context
import com.yausername.youtubedl_android.YoutubeDLRequest
import com.yausername.youtubedl_android.YoutubeDLResponse
import java.io.File

/**
 * A-01: адаптеры движков. Сервис не знает, как именно запускается yt-dlp, ffmpeg или
 * HTTP-загрузчик, — он описывает попытку, а адаптер выполняет блокирующий вызов.
 */

internal object YtDlpRunner {
    fun execute(
        req: YoutubeDLRequest,
        processId: String? = null,
        callback: ((Float, Long, String) -> Unit)? = null,
    ): YoutubeDLResponse = Engine.execute(req, processId, callback)
}

internal object FfmpegRunner {
    fun run(ctx: Context, id: String, args: List<String>, durationHint: Long, onProgress: (Float) -> Unit) =
        FFmpegTool.run(ctx, id, args, durationHint, onProgress)

    fun kill(id: String) = FFmpegTool.kill(id)

    fun isRunning(id: String) = FFmpegTool.isRunning(id)
}

/** Прямая загрузка файла: тот же [FileDownloader], но с регистрацией для паузы/отмены. */
internal class HttpRunner(
    private val id: String,
    out: File,
    headers: Map<String, String>,
    connections: Int,
    retries: Int,
    bufferSize: Int,
    rateBytesPerSec: Long,
    endpoint: NetProxy.Endpoint?,
    onProgress: (done: Long, total: Long, conns: Int) -> Unit,
) {
    private val downloader = FileDownloader(
        out, headers, connections,
        retries = retries,
        bufferSize = bufferSize,
        rateBytesPerSec = rateBytesPerSec,
        endpoint = endpoint,
        onProgress = onProgress,
    )

    fun run(file: RemoteFile) {
        FileTransfers.register(id, downloader)
        try {
            downloader.run(file)
        } finally {
            FileTransfers.unregister(id, downloader)
        }
    }
}
