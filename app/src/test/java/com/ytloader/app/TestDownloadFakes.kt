package com.ytloader.app

import android.net.Uri
import com.yausername.youtubedl_android.YoutubeDLRequest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import java.io.File
import java.io.InputStream
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

internal class FakeClock(
    initialNowMs: Long = 1_700_000_000_000L,
    initialElapsedMs: Long = 10_000L,
) : Clock {
    @Volatile var now: Long = initialNowMs
    @Volatile var elapsed: Long = initialElapsedMs

    override fun nowMs(): Long = now
    override fun elapsedMs(): Long = elapsed

    fun advance(ms: Long) {
        now += ms
        elapsed += ms
    }
}

internal class FakeNetworkPolicy(
    initialNet: NetworkGate.Net = NetworkGate.Net(connected = true, unmetered = true, validated = true),
    initialWifiOnly: Boolean = false,
) : NetworkPolicy {
    override val state = MutableStateFlow(initialNet)
    override val wifiOnlyChanges = MutableStateFlow(initialWifiOnly)
    override val wifiOnly: Boolean get() = wifiOnlyChanges.value

    fun setNet(net: NetworkGate.Net) {
        state.value = net
    }

    fun setWifiOnly(enabled: Boolean) {
        wifiOnlyChanges.value = enabled
    }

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

internal class FakeStorageBudget(
    cacheFreeBytes: Long = 10L shl 30,
    destFreeBytes: Long = 10L shl 30,
) : StorageBudget {
    val freeByVolume = ConcurrentHashMap<String, Long>().apply {
        put("cache", cacheFreeBytes)
        put("dest", destFreeBytes)
    }
    private val reservations = mutableMapOf<String, Map<String, Long>>()
    val releasedKeys: MutableList<String> = Collections.synchronizedList(mutableListOf())
    @Volatile var failNextReserve: Boolean = false

    @Synchronized
    override fun reserve(attemptKey: String, requests: List<SpaceBudget.Request>): Boolean {
        val grouped = requests.groupBy { it.volume }
        val wanted = grouped.mapValues { (_, reqs) -> reqs.sumOf { it.bytes.coerceAtLeast(0) } }
        val fits = wanted.all { (volume, bytes) ->
            val others = reservations.filterKeys { it != attemptKey }.values.sumOf { it[volume] ?: 0L }
            bytes <= (grouped.getValue(volume).minOf { it.free } - others).coerceAtLeast(0)
        }
        if (fits) reservations[attemptKey] = wanted
        return fits
    }

    @Synchronized
    override fun reserveForTask(task: DownloadTask, size: Long, have: Long, saving: Boolean): Boolean {
        if (failNextReserve) {
            failNextReserve = false
            return false
        }
        val cacheNeed = if (saving) 0L else ProgressParser.requiredSpace(size, have)
        val destNeed = if (size > 0) size else MIN_FREE
        val requests = listOf(
            SpaceBudget.Request("cache", cacheNeed, freeByVolume["cache"] ?: 0L),
            SpaceBudget.Request("dest", destNeed, freeByVolume["dest"] ?: 0L),
        )
        return reserve("${task.id}:${task.attempt}", requests)
    }

    @Synchronized
    override fun release(attemptKey: String) {
        reservations.remove(attemptKey)
        releasedKeys += attemptKey
    }

    @Synchronized
    fun activeReservationCount(): Int = reservations.size

    override fun isNoSpace(error: Throwable): Boolean = SpaceBudget.isNoSpace(error)

    private companion object {
        const val MIN_FREE = 200L * 1024 * 1024
    }
}

internal class FakeNotificationSink : NotificationSink {
    data class DoneEvent(val task: DownloadTask, val ok: Boolean)

    val doneEvents: MutableList<DoneEvent> = Collections.synchronizedList(mutableListOf())
    val scheduledReadyCounts: MutableList<Int> = Collections.synchronizedList(mutableListOf())
    val cancelledIds: MutableList<String> = Collections.synchronizedList(mutableListOf())
    val summaryUpdates = AtomicInteger(0)

    override fun notifyDone(task: DownloadTask, ok: Boolean) {
        doneEvents += DoneEvent(task, ok)
    }

    override fun notifyScheduledReady(count: Int) {
        scheduledReadyCounts += count
    }

    override fun cancelTask(taskId: String) {
        cancelledIds += taskId
    }

    override fun summaryKey(): String = ""

    override fun updateSummary() {
        summaryUpdates.incrementAndGet()
    }
}

internal class FakeDestinationStore(private val rootDir: File) : DestinationStore {
    @Volatile var storagePermissionNeeded: Boolean = false
    @Volatile var deleteShouldSucceed: (String) -> Boolean = { true }
    @Volatile var onBeforeCopy: (destFile: File) -> Unit = {}

    val deletedDestinations: MutableList<String> = Collections.synchronizedList(mutableListOf())
    val savedFiles: MutableList<File> = Collections.synchronizedList(mutableListOf())

    override fun needsStoragePermission(): Boolean = storagePermissionNeeded

    override fun save(
        src: File,
        subfolder: String?,
        onProgress: (Float) -> Unit,
        isCancelled: () -> Boolean,
        onDestination: (String) -> Unit,
    ): SavedFile {
        if (isCancelled()) throw CancellationException("Cancelled before destination")
        val targetDir = if (subfolder.isNullOrBlank()) rootDir else File(rootDir, subfolder)
        targetDir.mkdirs()
        val dest = SaverNames.reserve(targetDir, src.name)
        onDestination(dest.absolutePath)
        onBeforeCopy(dest)
        if (isCancelled()) {
            dest.delete()
            throw CancellationException("Cancelled during save")
        }
        src.copyTo(dest, overwrite = true)
        onProgress(0.5f)
        if (isCancelled()) {
            dest.delete()
            throw CancellationException("Cancelled after copy")
        }
        onProgress(1f)
        savedFiles += dest
        return SavedFile(Uri.fromFile(dest), dest.absolutePath, Saver.mimeOf(src))
    }

    override fun deleteDestination(destination: String): Boolean {
        deletedDestinations += destination
        if (!deleteShouldSucceed(destination)) return false
        val f = File(destination)
        return !f.exists() || f.delete()
    }
}

internal class FakeDownloadConfig : DownloadConfig {
    override var parallel: Int = 2
    override var autoResume: Boolean = true
    override var downloader: String = "auto"
    override var turbo: Boolean = false
    override var connections: Int = 4
    override var retries: Int = 3
    override var fileBufferBytes: Int = 64 * 1024
    override var rateLimit: String = "0"
    override var forceIpv4: Boolean = false
    override var nameTemplate: String = Prefs.DEFAULT_NAME
    override var fragments: Int = 4
    override var nativeBuffer: String = "1M"
    override var ariaPieceSize: String = "1M"
    override var audioFormat: String = "m4a"
    override var container: String = "mp4"
    override var preferH264: Boolean = true
    override var subtitles: Boolean = false
    override var subLangs: String = "ru,en"
    override var embedThumbnail: Boolean = false
    override var embedMetadata: Boolean = false
    override var sponsorBlock: Boolean = false
    override var sponsorBlockMode: String = "remove"
    override var sponsorBlockCategories: Set<String> = setOf("sponsor", "selfpromo")
    override var verboseLogs: Boolean = false
    override var ytClient: String = ""
    override var lastUpdate: Long = 1_700_000_000_000L
    override var ytdlpVersion: String = "2026.10.26"
}

internal class FakeEngineRunner : EngineRunner {
    @Volatile override var aria2Ready: Boolean = true
    @Volatile override var jsRuntime: String? = "QuickJS"
    @Volatile var version: String = "2026.10.26"

    val ytDlpCalls: MutableList<YoutubeDLRequest> = Collections.synchronizedList(mutableListOf())
    val ytDlpCallCount = AtomicInteger(0)
    val ensureGoneCalls = AtomicInteger(0)

    var onAwaitReady: suspend () -> Unit = {}
    var onExecuteYtDlp: (YoutubeDLRequest, String?, ((Float, Long, String) -> Unit)?) -> EngineResult = { _, _, _ ->
        EngineResult()
    }
    var onUpdateYtDlp: (Long, Boolean) -> String = { _, _ -> "ok" }
    var onRunFfmpeg: (String, List<String>, Long, (Float) -> Unit) -> Unit = { _, _, _, _ -> }
    var onCoverStream: (File) -> FFmpegTool.Cover? = { null }
    var onRunHttp: (HttpDownloadSpec, RemoteFile) -> Unit = { _, _ -> }
    var onProxyEndpoint: () -> NetProxy.Endpoint? = { null }
    var onProbeFile: (String, Map<String, String>, Boolean, NetProxy.Endpoint?) -> RemoteFile = { url, _, _, _ ->
        RemoteFile(url, "file.bin", "application/octet-stream", 1024L, true, FileKind.FILE)
    }
    var onFetchPageImages: (String, String?, String?) -> PageImages.Page? = { _, _, _ -> null }
    var onIsCardInfoRunning: (String) -> Boolean = { false }
    var onCardInfoForDownload: suspend (String, Long) -> MediaInfo? = { _, _ -> null }
    var onFetchMediaInfo: (String) -> MediaInfo = { url ->
        MediaInfo(
            url = url, title = "Video", uploader = null, thumbnail = null, duration = 60, views = 0,
            uploadDate = null, platform = "Web", isLive = false, isPlaylist = false,
            entries = emptyList(), formats = emptyList(), audioSize = 0,
        )
    }
    var onInfoFile: (String?, NetProxy.Endpoint?) -> File? = { _, _ -> null }
    var onEnsureProcessesGone: (File) -> Boolean = { true }
    var onOpenContentStream: (Uri) -> InputStream? = { null }
    var onQueryDisplayName: (Uri) -> String? = { null }
    var onIsIncomingLocalFile: (File) -> Boolean = { false }
    var onCacheImageThumb: (String, File) -> Unit = { _, _ -> }

    override suspend fun awaitReady() = onAwaitReady()

    override fun versionAtLeast(min: String): Boolean = Engine.versionAtLeast(version, min)

    override fun ytClientOrder(savedClient: String): List<String> = Engine.ytClientOrder(savedClient)

    override fun ytExtractorArgs(client: String): String = Engine.ytExtractorArgs(client)

    override fun applyCommon(req: YoutubeDLRequest, cookies: Boolean, proxy: NetProxy.Endpoint?) {
        return
    }

    override fun executeYtDlp(
        req: YoutubeDLRequest,
        processId: String?,
        callback: ((Float, Long, String) -> Unit)?,
    ): EngineResult {
        ytDlpCalls += req
        ytDlpCallCount.incrementAndGet()
        return onExecuteYtDlp(req, processId, callback)
    }

    override fun updateYtDlp(waitMs: Long, background: Boolean): String = onUpdateYtDlp(waitMs, background)

    override fun logWarnings(tag: String, stderr: String) {
        return
    }

    override fun runFfmpeg(id: String, args: List<String>, durationHint: Long, onProgress: (Float) -> Unit) =
        onRunFfmpeg(id, args, durationHint, onProgress)

    override fun coverStream(input: File): FFmpegTool.Cover? = onCoverStream(input)

    override fun runHttp(spec: HttpDownloadSpec, file: RemoteFile) = onRunHttp(spec, file)

    override fun proxyEndpoint(): NetProxy.Endpoint? = onProxyEndpoint()

    override fun probeFile(
        url: String,
        headers: Map<String, String>,
        refresh: Boolean,
        endpoint: NetProxy.Endpoint?,
    ): RemoteFile = onProbeFile(url, headers, refresh, endpoint)

    override fun fetchPageImages(url: String, userAgent: String?, cookieHeader: String?): PageImages.Page? =
        onFetchPageImages(url, userAgent, cookieHeader)

    override fun isCardInfoRunning(url: String): Boolean = onIsCardInfoRunning(url)

    override suspend fun cardInfoForDownload(url: String, timeoutMs: Long): MediaInfo? =
        onCardInfoForDownload(url, timeoutMs)

    override fun fetchMediaInfo(url: String): MediaInfo = onFetchMediaInfo(url)

    override fun infoFile(infoJson: String?, proxy: NetProxy.Endpoint?): File? = onInfoFile(infoJson, proxy)

    override fun ensureProcessesGone(dir: File): Boolean {
        ensureGoneCalls.incrementAndGet()
        return onEnsureProcessesGone(dir)
    }

    override fun openContentStream(uri: Uri): InputStream? = onOpenContentStream(uri)

    override fun queryDisplayName(uri: Uri): String? = onQueryDisplayName(uri)

    override fun isIncomingLocalFile(file: File): Boolean = onIsIncomingLocalFile(file)

    override fun cacheImageThumb(taskId: String, file: File) = onCacheImageThumb(taskId, file)
}
