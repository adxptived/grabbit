package com.ytloader.app

import android.content.Context
import android.net.Uri
import android.os.Environment
import android.os.StatFs
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import android.system.Os
import androidx.core.app.NotificationManagerCompat
import com.yausername.youtubedl_android.YoutubeDLRequest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.StateFlow
import java.io.File
import java.io.InputStream

/** A-06: интерфейсы зависимостей ядра загрузок для внедрения и детерминированного тестирования. */

internal interface Clock {
    fun nowMs(): Long
    fun elapsedMs(): Long
}

internal object SystemClock : Clock {
    override fun nowMs(): Long = System.currentTimeMillis()
    override fun elapsedMs(): Long = android.os.SystemClock.elapsedRealtime()
}

internal interface NetworkPolicy {
    val state: StateFlow<NetworkGate.Net>
    val wifiOnlyChanges: StateFlow<Boolean>
    val wifiOnly: Boolean

    fun block(n: NetworkGate.Net = state.value, wifiOnly: Boolean = this.wifiOnly): NetworkGate.Block
    fun allowedFor(task: DownloadTask, n: NetworkGate.Net = state.value, wifiOnly: Boolean = this.wifiOnly): Boolean
    fun retryDecision(
        task: DownloadTask,
        attempt: Int,
        net: NetworkGate.Net = state.value,
        wifiOnly: Boolean = this.wifiOnly,
    ): NetworkGate.RetryDecision

    fun waitKind(n: NetworkGate.Net = state.value, wifiOnly: Boolean = this.wifiOnly): Wait
    fun waitReason(n: NetworkGate.Net = state.value, wifiOnly: Boolean = this.wifiOnly): String?
    fun stopDelay(n: NetworkGate.Net, wifiOnly: Boolean = this.wifiOnly): Long
    fun noInternet(n: NetworkGate.Net = state.value): Boolean
}

internal object DefaultNetworkPolicy : NetworkPolicy {
    override val state: StateFlow<NetworkGate.Net> get() = NetworkGate.state
    override val wifiOnlyChanges: StateFlow<Boolean> get() = Prefs.wifiOnlyChanges
    override val wifiOnly: Boolean get() = Prefs.wifiOnly

    override fun block(n: NetworkGate.Net, wifiOnly: Boolean): NetworkGate.Block = NetworkGate.block(n, wifiOnly)

    override fun allowedFor(task: DownloadTask, n: NetworkGate.Net, wifiOnly: Boolean): Boolean =
        NetworkGate.allowedFor(task, n, wifiOnly)

    override fun retryDecision(
        task: DownloadTask,
        attempt: Int,
        net: NetworkGate.Net,
        wifiOnly: Boolean,
    ): NetworkGate.RetryDecision = NetworkGate.retryDecision(task, attempt, net, wifiOnly)

    override fun waitKind(n: NetworkGate.Net, wifiOnly: Boolean): Wait = NetworkGate.waitKind(n, wifiOnly)

    override fun waitReason(n: NetworkGate.Net, wifiOnly: Boolean): String? = NetworkGate.waitReason(n, wifiOnly)

    override fun stopDelay(n: NetworkGate.Net, wifiOnly: Boolean): Long = NetworkGate.stopDelay(n, wifiOnly)

    override fun noInternet(n: NetworkGate.Net): Boolean = NetworkGate.noInternet(n)
}

internal interface StorageBudget {
    fun reserve(attemptKey: String, requests: List<SpaceBudget.Request>): Boolean
    fun reserveForTask(task: DownloadTask, size: Long, have: Long, saving: Boolean = false): Boolean
    fun release(attemptKey: String)
    fun isNoSpace(error: Throwable): Boolean
}

internal class DefaultStorageBudget(
    private val ctx: Context,
    private val treeUri: () -> String = { Prefs.treeUri },
) : StorageBudget {
    override fun reserve(attemptKey: String, requests: List<SpaceBudget.Request>): Boolean =
        SpaceBudget.reserve(attemptKey, requests)

    /** Резервация на томах, а не на путях: cache и Downloads могут быть на одном устройстве. */
    override fun reserveForTask(task: DownloadTask, size: Long, have: Long, saving: Boolean): Boolean {
        val cacheNeed = if (saving) 0L else ProgressParser.requiredSpace(size, have)
        val destNeed = if (size > 0) size else MIN_FREE
        val paths = listOfNotNull(ctx.cacheDir to cacheNeed, destinationVolume()?.let { it to destNeed })
        val volumes = paths.mapNotNull { (path, need) ->
            runCatching {
                val key = Os.stat(path.absolutePath).st_dev.toString()
                SpaceBudget.Request(key, need, StatFs(path.absolutePath).availableBytes)
            }.getOrNull()
        }
        return reserve("${task.id}:${task.attempt}", volumes)
    }

    override fun release(attemptKey: String) = SpaceBudget.release(attemptKey)

    override fun isNoSpace(error: Throwable): Boolean = SpaceBudget.isNoSpace(error)

    /** Для неизвестных SAF-провайдеров не гадаем; externalstorage позволяет определить том. */
    @Suppress("ReturnCount")
    private fun destinationVolume(): File? {
        val uriStr = treeUri()
        if (uriStr.isEmpty()) return Environment.getExternalStorageDirectory().takeIf { it.exists() }
        val uri = Uri.parse(uriStr)
        if (uri.authority != "com.android.externalstorage.documents") return null
        val id = runCatching { DocumentsContract.getTreeDocumentId(uri) }.getOrNull() ?: return null
        val volume = id.substringBefore(':')
        val base = if (volume == "primary") Environment.getExternalStorageDirectory() else File("/storage/$volume")
        return base.takeIf { it.exists() }
    }

    private companion object {
        const val MIN_FREE = 200L * 1024 * 1024
    }
}

internal interface NotificationSink {
    fun notifyDone(task: DownloadTask, ok: Boolean)
    fun notifyScheduledReady(count: Int)
    fun cancelTask(taskId: String)
    fun summaryKey(): String
    fun updateSummary()
}

internal class AndroidNotificationSink(
    private val ctx: Context,
    private val isActive: () -> Boolean = { true },
) : NotificationSink {
    override fun notifyDone(task: DownloadTask, ok: Boolean) = Notifications.done(ctx, task, ok)

    override fun notifyScheduledReady(count: Int) = Notifications.scheduledReady(ctx, count)

    override fun cancelTask(taskId: String) {
        NotificationManagerCompat.from(ctx).cancel(taskId.hashCode())
    }

    override fun summaryKey(): String = Notifications.summaryKey()

    override fun updateSummary() {
        val n = Notifications.summary(ctx)
        if (!isActive()) return
        try {
            NotificationManagerCompat.from(ctx).notify(Notifications.ID_PROGRESS, n)
        } catch (_: SecurityException) {
        }
    }
}

internal interface DestinationStore {
    fun needsStoragePermission(): Boolean
    fun save(
        src: File,
        subfolder: String?,
        onProgress: (Float) -> Unit,
        isCancelled: () -> Boolean,
        onDestination: (String) -> Unit,
    ): SavedFile

    fun deleteDestination(destination: String): Boolean
}

internal class AndroidDestinationStore(private val ctx: Context) : DestinationStore {
    override fun needsStoragePermission(): Boolean = Saver.needsStoragePermission(ctx)

    override fun save(
        src: File,
        subfolder: String?,
        onProgress: (Float) -> Unit,
        isCancelled: () -> Boolean,
        onDestination: (String) -> Unit,
    ): SavedFile = Saver.save(ctx, src, subfolder, onProgress, isCancelled, onDestination)

    override fun deleteDestination(destination: String): Boolean = Saver.deleteDestination(ctx, destination)
}

internal interface DownloadConfig {
    val parallel: Int
    val autoResume: Boolean
    val downloader: String
    val turbo: Boolean
    val connections: Int
    val retries: Int
    val fileBufferBytes: Int
    val rateLimit: String
    val forceIpv4: Boolean
    val nameTemplate: String
    val fragments: Int
    val nativeBuffer: String
    val ariaPieceSize: String
    val audioFormat: String
    val container: String
    val preferH264: Boolean
    val subtitles: Boolean
    val subLangs: String
    val embedThumbnail: Boolean
    val embedMetadata: Boolean
    val sponsorBlock: Boolean
    val sponsorBlockMode: String
    val sponsorBlockCategories: Set<String>
    val verboseLogs: Boolean
    var ytClient: String
    val lastUpdate: Long
    val ytdlpVersion: String
}

internal object PrefsDownloadConfig : DownloadConfig {
    override val parallel: Int get() = Prefs.parallel
    override val autoResume: Boolean get() = Prefs.autoResume
    override val downloader: String get() = Prefs.downloader
    override val turbo: Boolean get() = Prefs.turbo
    override val connections: Int get() = Prefs.connections
    override val retries: Int get() = Prefs.retries
    override val fileBufferBytes: Int get() = Prefs.fileBufferBytes
    override val rateLimit: String get() = Prefs.rateLimit
    override val forceIpv4: Boolean get() = Prefs.forceIpv4
    override val nameTemplate: String get() = Prefs.nameTemplate
    override val fragments: Int get() = Prefs.fragments
    override val nativeBuffer: String get() = Prefs.nativeBuffer
    override val ariaPieceSize: String get() = Prefs.ariaPieceSize
    override val audioFormat: String get() = Prefs.audioFormat
    override val container: String get() = Prefs.container
    override val preferH264: Boolean get() = Prefs.preferH264
    override val subtitles: Boolean get() = Prefs.subtitles
    override val subLangs: String get() = Prefs.subLangs
    override val embedThumbnail: Boolean get() = Prefs.embedThumbnail
    override val embedMetadata: Boolean get() = Prefs.embedMetadata
    override val sponsorBlock: Boolean get() = Prefs.sponsorBlock
    override val sponsorBlockMode: String get() = Prefs.sponsorBlockMode
    override val sponsorBlockCategories: Set<String> get() = Prefs.sponsorBlockCategories
    override val verboseLogs: Boolean get() = Prefs.verboseLogs
    override var ytClient: String
        get() = Prefs.ytClient
        set(value) { Prefs.ytClient = value }
    override val lastUpdate: Long get() = Prefs.lastUpdate
    override val ytdlpVersion: String get() = Prefs.ytdlpVersionOrEmpty()
}

internal data class EngineResult(val out: String = "", val err: String = "")

internal data class HttpDownloadSpec(
    val id: String,
    val out: File,
    val headers: Map<String, String>,
    val connections: Int,
    val retries: Int,
    val bufferSize: Int,
    val rateBytesPerSec: Long,
    val endpoint: NetProxy.Endpoint?,
    val onProgress: (done: Long, total: Long, conns: Int) -> Unit,
)

@Suppress("TooManyFunctions")
internal interface EngineRunner {
    val aria2Ready: Boolean
    val jsRuntime: String?

    suspend fun awaitReady()
    fun versionAtLeast(min: String): Boolean
    fun ytClientOrder(savedClient: String): List<String>
    fun ytExtractorArgs(client: String): String
    fun applyCommon(req: YoutubeDLRequest, cookies: Boolean = true, proxy: NetProxy.Endpoint? = null)
    fun applyCommon(req: YoutubeDLRequest, cookies: Boolean = true, proxy: NetProxy.Endpoint? = null, url: String?) =
        applyCommon(req, cookies, proxy)
    fun executeYtDlp(
        req: YoutubeDLRequest,
        processId: String? = null,
        callback: ((Float, Long, String) -> Unit)? = null,
    ): EngineResult

    fun updateYtDlp(waitMs: Long = 0, background: Boolean = false): String
    fun logWarnings(tag: String, stderr: String)
    fun runFfmpeg(id: String, args: List<String>, durationHint: Long, onProgress: (Float) -> Unit)
    fun coverStream(input: File): FFmpegTool.Cover?
    fun probeDurationSec(input: File): Long = 0L
    fun runHttp(spec: HttpDownloadSpec, file: RemoteFile)
    fun proxyEndpoint(): NetProxy.Endpoint?
    fun proxyForUrl(url: String): NetProxy.Endpoint? = proxyEndpoint()
    fun probeFile(
        url: String,
        headers: Map<String, String>,
        refresh: Boolean = false,
        endpoint: NetProxy.Endpoint? = null,
    ): RemoteFile

    fun fetchPageImages(url: String, userAgent: String?, cookieHeader: String?): PageImages.Page?
    fun isCardInfoRunning(url: String): Boolean
    suspend fun cardInfoForDownload(url: String, timeoutMs: Long): MediaInfo?
    fun fetchMediaInfo(url: String): MediaInfo
    fun infoFile(infoJson: String?, proxy: NetProxy.Endpoint?): File?
    fun ensureProcessesGone(dir: File): Boolean
    fun openContentStream(uri: Uri): InputStream?
    fun queryDisplayName(uri: Uri): String?
    fun isIncomingLocalFile(file: File): Boolean
    fun cacheImageThumb(taskId: String, file: File)
}

internal class AndroidEngineRunner(private val ctx: Context) : EngineRunner {
    override val aria2Ready: Boolean get() = Engine.aria2Ready
    override val jsRuntime: String? get() = Engine.jsRuntime

    override suspend fun awaitReady() = Engine.awaitReady()

    override fun versionAtLeast(min: String): Boolean = Engine.atLeast(min)

    override fun ytClientOrder(savedClient: String): List<String> = Engine.ytClientOrder(savedClient)

    override fun ytExtractorArgs(client: String): String = Engine.ytExtractorArgs(client)

    override fun applyCommon(req: YoutubeDLRequest, cookies: Boolean, proxy: NetProxy.Endpoint?) =
        Engine.applyCommon(req, cookies = cookies, proxy = proxy)

    override fun applyCommon(req: YoutubeDLRequest, cookies: Boolean, proxy: NetProxy.Endpoint?, url: String?) =
        Engine.applyCommon(req, cookies = cookies, proxy = proxy, url = url)

    override fun executeYtDlp(
        req: YoutubeDLRequest,
        processId: String?,
        callback: ((Float, Long, String) -> Unit)?,
    ): EngineResult = YtDlpRunner.execute(req, processId, callback).let { EngineResult(it.out, it.err) }

    override fun updateYtDlp(waitMs: Long, background: Boolean): String = Engine.update(ctx, waitMs, background)

    override fun logWarnings(tag: String, stderr: String) = Engine.logWarnings(tag, stderr)

    override fun runFfmpeg(id: String, args: List<String>, durationHint: Long, onProgress: (Float) -> Unit) =
        FfmpegRunner.run(ctx, id, args, durationHint, onProgress)

    override fun coverStream(input: File): FFmpegTool.Cover? = FFmpegTool.coverStream(ctx, input)
    override fun probeDurationSec(input: File): Long = FFmpegTool.probeDurationSec(ctx, input)

    override fun runHttp(spec: HttpDownloadSpec, file: RemoteFile) {
        HttpRunner(
            spec.id,
            spec.out,
            spec.headers,
            spec.connections,
            spec.retries,
            spec.bufferSize,
            spec.rateBytesPerSec,
            spec.endpoint,
            spec.onProgress,
        ).run(file)
    }

    override fun proxyEndpoint(): NetProxy.Endpoint? = NetProxy.endpoint()
    override fun proxyForUrl(url: String): NetProxy.Endpoint? = Engine.proxyForUrl(url)

    override fun probeFile(
        url: String,
        headers: Map<String, String>,
        refresh: Boolean,
        endpoint: NetProxy.Endpoint?,
    ): RemoteFile = FileProbe.probeCached(url, headers, refresh = refresh, endpoint = endpoint)

    override fun fetchPageImages(url: String, userAgent: String?, cookieHeader: String?): PageImages.Page? =
        PageImages.fetch(url, userAgent, cookieHeader)

    override fun isCardInfoRunning(url: String): Boolean = InfoFetcher.isRunning(url)

    override suspend fun cardInfoForDownload(url: String, timeoutMs: Long): MediaInfo? =
        InfoFetcher.forDownload(url, timeoutMs)

    override fun fetchMediaInfo(url: String): MediaInfo = InfoFetcher.fetch(url)

    override fun infoFile(infoJson: String?, proxy: NetProxy.Endpoint?): File? =
        InfoFetcher.infoFile(infoJson, proxy)

    override fun ensureProcessesGone(dir: File): Boolean = TaskProcesses.ensureGone(dir)

    override fun openContentStream(uri: Uri): InputStream? = ctx.contentResolver.openInputStream(uri)

    override fun queryDisplayName(uri: Uri): String? =
        attemptResult {
            ctx.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0) else null
            }
        }.getOrNull()

    override fun isIncomingLocalFile(file: File): Boolean = LocalFiles.isIncoming(ctx, file)

    override fun cacheImageThumb(taskId: String, file: File) = ThumbCache.fromImageFile(taskId, file)
}

@Suppress("TooManyFunctions")
internal interface TaskRepository {
    val tasks: StateFlow<List<DownloadTask>>

    fun get(id: String): DownloadTask?
    fun transition(id: String, attempt: Int, f: (DownloadTask) -> DownloadTask?): Boolean
    fun claimNext(filter: (DownloadTask) -> Boolean = { true }): DownloadTask?
    fun claimableNowCount(filter: (DownloadTask) -> Boolean = { true }): Int
    fun runningCount(): Int
    fun markQueued(reason: String, wait: Wait, only: (DownloadTask) -> Boolean = { true })
    fun requeue(id: String, reason: String, wait: Wait = Wait.NO_NETWORK, attempt: Int = get(id)?.attempt ?: -1)
    fun interrupt(id: String, attempt: Int)
    fun flush(): Boolean
    fun tempDir(id: String): File
    fun resultPathFile(id: String): File
    fun formatInfoFile(id: String): File
    fun cookieFile(id: String): File
    fun cookieHeader(id: String): String?
    fun pause(id: String, reason: String = str(R.string.adapter_pauza))
    fun pauseAll(reason: String = str(R.string.adapter_pauza), includeScheduled: Boolean = true)
    fun resume(id: String)
    fun resumeAll()
    fun cancel(id: String)
    fun cancelAll()
    fun waitsForWifi(t: DownloadTask): Boolean
    fun allowMobile(id: String)
    fun resumeInterrupted(): Int
    fun conditionsMet(t: DownloadTask): Boolean = true
    fun markQueuedConditions(allowedNetwork: (DownloadTask) -> Boolean) {}
}

internal object AndroidTaskRepository : TaskRepository {
    override val tasks: StateFlow<List<DownloadTask>> get() = DownloadRepo.tasks
    override fun get(id: String): DownloadTask? = DownloadRepo.get(id)
    override fun transition(id: String, attempt: Int, f: (DownloadTask) -> DownloadTask?): Boolean =
        DownloadRepo.transition(id, attempt, f)
    override fun claimNext(filter: (DownloadTask) -> Boolean): DownloadTask? = DownloadRepo.claimNext(filter)
    override fun claimableNowCount(filter: (DownloadTask) -> Boolean): Int = DownloadRepo.claimableNowCount(filter)
    override fun runningCount(): Int = DownloadRepo.runningCount()
    override fun markQueued(reason: String, wait: Wait, only: (DownloadTask) -> Boolean) =
        DownloadRepo.markQueued(reason, wait, only)
    override fun requeue(id: String, reason: String, wait: Wait, attempt: Int) =
        DownloadRepo.requeue(id, reason, wait, attempt)
    override fun interrupt(id: String, attempt: Int) = DownloadRepo.interrupt(id, attempt)
    override fun flush(): Boolean = DownloadRepo.flush()
    override fun tempDir(id: String): File = DownloadRepo.tempDir(id)
    override fun resultPathFile(id: String): File = DownloadRepo.resultPathFile(id)
    override fun formatInfoFile(id: String): File = DownloadRepo.formatInfoFile(id)
    override fun cookieFile(id: String): File = DownloadRepo.cookieFile(id)
    override fun cookieHeader(id: String): String? = DownloadRepo.cookieHeader(id)
    override fun pause(id: String, reason: String) = DownloadRepo.pause(id, reason)
    override fun pauseAll(reason: String, includeScheduled: Boolean) = DownloadRepo.pauseAll(reason, includeScheduled)
    override fun resume(id: String) = DownloadRepo.resume(id)
    override fun resumeAll() = DownloadRepo.resumeAll()
    override fun cancel(id: String) = DownloadRepo.cancel(id)
    override fun cancelAll() = DownloadRepo.cancelAll()
    override fun waitsForWifi(t: DownloadTask): Boolean = DownloadRepo.waitsForWifi(t)
    override fun allowMobile(id: String) = DownloadRepo.allowMobile(id)
    override fun resumeInterrupted(): Int = DownloadRepo.resumeInterrupted()
    override fun conditionsMet(t: DownloadTask): Boolean = DownloadRepo.conditionsMet(t)
    override fun markQueuedConditions(allowedNetwork: (DownloadTask) -> Boolean) = DownloadRepo.markQueuedConditions(allowedNetwork)
}

/** В отличие от runCatching не поглощает фатальные ошибки VM и отмену корутин. */
@Suppress("TooGenericExceptionCaught")
internal inline fun <T> attemptResult(block: () -> T): Result<T> = try {
    Result.success(block())
} catch (e: CancellationException) {
    throw e
} catch (e: Exception) {
    Result.failure(e)
}
