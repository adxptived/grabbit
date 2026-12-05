package com.ytloader.app

import android.annotation.SuppressLint
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * A-01/A-06: тонкая Android-оболочка сервиса загрузок — жизненный цикл foreground service,
 * команды из уведомлений, пробуждение воркеров, WakeLock и реакция на смену сети.
 */
class DownloadService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + App.crashGuard)
    private val gate = Any()
    private var workers = 0
    private var lastStartId = 0
    private var destroyed = false
    private var parked = false
    private var foregroundReady = false
    @Volatile private var lastFgsType = 0
    private val attempts = ConcurrentHashMap<String, DownloadTask>()
    private val commandLock = Mutex()
    private var ticker: Job? = null
    private var netWatcher: Job? = null
    private var lockWatcher: Job? = null
    private var wakeLock: PowerManager.WakeLock? = null

    private val repo: TaskRepository = AndroidTaskRepository
    private val config: DownloadConfig = PrefsDownloadConfig
    private val clock: Clock = SystemClock
    private val network: NetworkPolicy = DefaultNetworkPolicy
    private val budget: StorageBudget by lazy { DefaultStorageBudget(applicationContext) }
    private val store: DestinationStore by lazy { AndroidDestinationStore(applicationContext) }
    private val engine: EngineRunner by lazy { AndroidEngineRunner(applicationContext) }
    private val notifications: NotificationSink by lazy {
        AndroidNotificationSink(applicationContext) { synchronized(gate) { !destroyed } }
    }
    private val attemptExecutor: AttemptExecutor by lazy {
        val env = AttemptEnv(repo, config, clock, network, budget, engine, store, notifications)
        AttemptExecutor(env, onAttemptFinished = { task -> attempts.remove(task.id, task) })
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val foreground = startForegroundCompat()
        synchronized(gate) {
            lastStartId = startId
            foregroundReady = foreground
        }
        scope.launch {
            commandLock.withLock {
                DownloadRepo.loaded.first { it }
                if (intent == null && config.autoResume) repo.resumeInterrupted()
                handleCommand(intent)
                NetworkJob.ensureRecovery(this@DownloadService)
                if (!foreground) {
                    stopAttempts()
                    notifications.notifyScheduledReady(repo.claimableNowCount())
                    repo.markQueued(str(R.string.audit_open_to_continue), Wait.QUEUE)
                    stopSelf()
                    return@withLock
                }
                synchronized(gate) {
                    parked = false
                    if (repo.claimableNowCount() > 0) {
                        watchWakeLock()
                        startTicker()
                        watchNetwork()
                        ensureWorkersLocked()
                    } else if (workers == 0) {
                        stopSelfResult(startId)
                    }
                }
            }
        }
        return START_STICKY
    }

    private fun handleCommand(intent: Intent?) {
        when (intent?.action) {
            ACTION_PAUSE_ALL -> repo.pauseAll()
            ACTION_CANCEL_ALL -> repo.cancelAll()
            ACTION_RESUME_ALL -> repo.resumeAll()
            ACTION_RETRY -> intent.getStringExtra(EXTRA_ID)?.let { id ->
                repo.resume(id)
                notifications.cancelTask(id)
            }
            ACTION_PAUSE -> intent.getStringExtra(EXTRA_ID)?.let { repo.pause(it) }
            ACTION_CANCEL -> intent.getStringExtra(EXTRA_ID)?.let { repo.cancel(it) }
            ACTION_ALLOW_MOBILE -> (intent.getStringExtra(EXTRA_ID)?.let { listOf(it) }
                ?: repo.tasks.value.filter { repo.waitsForWifi(it) }.map { it.id })
                .forEach { repo.allowMobile(it) }
        }
    }

    private fun ensureWorkersLocked() {
        if (destroyed || !foregroundReady || parked) return
        val want = config.parallel.coerceAtLeast(1)
        val add = minOf(want - workers, repo.claimableNowCount())
        repeat(add.coerceAtLeast(0)) {
            workers++
            scope.launch { workerLoop() }
        }
    }

    private fun startForegroundCompat(): Boolean {
        val type = resolveForegroundType(repo.tasks.value, Build.VERSION.SDK_INT)
        return try {
            publishForeground(type)
            lastFgsType = type
            true
        } catch (e: Exception) {
            AppLog.e(TAG, "Система не разрешила фоновую работу", e)
            false
        }
    }

    private fun publishForeground(type: Int) {
        val notification = Notifications.summary(this)
        // Older AndroidX Core versions mask out API 35's mediaProcessing type.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM) {
            startForeground(Notifications.ID_PROGRESS, notification, type)
        } else {
            ServiceCompat.startForeground(this, Notifications.ID_PROGRESS, notification, type)
        }
    }

    private fun refreshForegroundType() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.VANILLA_ICE_CREAM) return
        val next = resolveForegroundType(repo.tasks.value, Build.VERSION.SDK_INT)
        if (next == lastFgsType || next == 0) return
        runCatching {
            publishForeground(next)
            lastFgsType = next
        }
    }

    private suspend fun workerLoop() {
        try {
            QueueRunner(
                stopped = { synchronized(gate) { destroyed || !foregroundReady } },
                claim = { filter ->
                    synchronized(gate) {
                        if (destroyed || !foregroundReady) null
                        else repo.claimNext(filter)?.also { attempts[it.id] = it }
                    }
                },
                start = { task ->
                    refreshForegroundType()
                    attemptExecutor.execute(task)
                },
                park = { synchronized(gate) { parked = true } },
                network = network,
                repo = repo,
            ).run()
        } finally {
            Scheduler.arm(this)
            synchronized(gate) {
                workers--
                when {
                    parked -> if (workers == 0) stopSelfResult(lastStartId)
                    repo.claimableNowCount() > 0 -> ensureWorkersLocked()
                    workers == 0 -> stopSelfResult(lastStartId)
                }
            }
        }
    }

    @OptIn(FlowPreview::class)
    private fun watchNetwork() {
        if (netWatcher?.isActive == true) return
        netWatcher = scope.launch {
            combine(network.state, network.wifiOnlyChanges) { n, wifi -> n to wifi }
                .debounce { (n, wifi) -> network.stopDelay(n, wifi) }
                .collect { (n, wifi) ->
                    val reason = network.waitReason(n, wifi) ?: return@collect
                    repo.tasks.value.filter {
                        it.status == Status.RUNNING && it.stage != Stage.SAVING && !network.allowedFor(it, n, wifi)
                    }.forEach {
                        AppLog.w(TAG, "$reason: «${it.title}» ждёт")
                        repo.requeue(it.id, reason, network.waitKind(n, wifi), it.attempt)
                    }
                }
        }
    }

    private fun startTicker() {
        if (ticker?.isActive == true) return
        ticker = scope.launch {
            var last: String? = null
            while (isActive) {
                val key = notifications.summaryKey()
                if (key != last) {
                    last = key
                    notifications.updateSummary()
                }
                delay(1000)
            }
        }
    }

    private fun watchWakeLock() {
        if (lockWatcher?.isActive == true) return
        lockWatcher = scope.launch {
            repo.tasks.map { l -> l.any { it.status == Status.RUNNING } }.distinctUntilChanged().collectLatest { running ->
                if (running) acquireWakeLock() else { delay(3_000); releaseWakeLock() }
            }
        }
    }

    @Synchronized
    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        val pm = getSystemService(POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Grabbit:download").apply {
            setReferenceCounted(false)
            acquire(6 * 60 * 60 * 1000L)
        }
    }

    @Synchronized
    private fun releaseWakeLock() {
        attemptResult { wakeLock?.takeIf { it.isHeld }?.release() }
    }

    private fun stopAttempts() {
        synchronized(gate) {
            destroyed = true
            attempts.values.forEach { repo.interrupt(it.id, it.attempt) }
        }
        // Room rejects synchronous writes from Service.onDestroy's main thread.
        Thread { repo.flush() }.apply { isDaemon = true; start() }
        scope.cancel()
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        val isMedia = Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM &&
            fgsType == ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING
        val kind = if (isMedia) "mediaProcessing" else "dataSync"
        AppLog.w(TAG, "Система остановила фоновую службу ($kind timeout) — ставлю активные задачи на паузу")
        stopAttempts()
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        stopAttempts()
        ticker?.cancel()
        netWatcher?.cancel()
        lockWatcher?.cancel()
        scope.cancel()
        releaseWakeLock()
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        Scheduler.arm(this)
        super.onDestroy()
    }

    companion object {
        private const val TAG = "Download"
        const val ACTION_PAUSE_ALL = "com.ytloader.PAUSE_ALL"
        const val ACTION_CANCEL_ALL = "com.ytloader.CANCEL_ALL"
        const val ACTION_RETRY = "com.ytloader.RETRY"
        const val ACTION_RESUME_ALL = "com.ytloader.RESUME_ALL"
        const val ACTION_PAUSE = "com.ytloader.PAUSE"
        const val ACTION_CANCEL = "com.ytloader.CANCEL"
        const val ACTION_ALLOW_MOBILE = "com.ytloader.ALLOW_MOBILE"
        const val EXTRA_ID = "id"
        const val BROWSER_UA =
            "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/129.0 Mobile Safari/537.36"

        internal fun validResult(file: File): Boolean = ProgressParser.validResult(file)
        fun requiredSpace(expected: Long, alreadyHave: Long = 0): Long = ProgressParser.requiredSpace(expected, alreadyHave)
        fun noSpaceText(need: Long, free: Long): String = ProgressParser.noSpaceText(need, free)
        internal fun summaryProgress(running: List<DownloadTask>): Float? = ProgressParser.summaryProgress(running)
        fun actualText(line: String, audioOnly: Boolean): String? = ProgressParser.actualText(line, audioOnly)
        fun doneMessage(t: DownloadTask, actual: String?): String = ProgressParser.doneMessage(t, actual)
        fun overallProgress(parts: Int, part: Int, pct: Float, sizes: LongArray): Float =
            ProgressParser.overallProgress(parts, part, pct, sizes)
        fun formatSizes(infoJson: String?, ids: List<String>): List<Long> = ProgressParser.formatSizes(infoJson, ids)
        fun titleFromFile(f: File): String = ProgressParser.titleFromFile(f)
        fun sectionBounds(s: String): Pair<Long, Long> = ProgressParser.sectionBounds(s)
        fun parseSpeed(s: String): Long = ProgressParser.parseSpeed(s)
        fun etaText(sec: Long): String = ProgressParser.etaText(sec)
        fun durationText(sec: Long): String = ProgressParser.durationText(sec)
        fun speedText(bps: Long): String = ProgressParser.speedText(bps)
        fun humanError(raw: String): String = ProgressParser.humanError(raw)

        fun start(ctx: Context) {
            ContextCompat.startForegroundService(ctx, Intent(ctx, DownloadService::class.java))
        }

        @SuppressLint("InlinedApi")
        internal fun resolveForegroundType(tasks: List<DownloadTask>, sdkInt: Int): Int {
            if (sdkInt < Build.VERSION_CODES.Q) return 0
            if (sdkInt < Build.VERSION_CODES.VANILLA_ICE_CREAM) return ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            val active = tasks.filter { it.status == Status.RUNNING || (it.status == Status.QUEUED && !it.isScheduled) }
            val hasLocal = active.any { it.isLocalJob }
            val hasRemote = active.any { !it.isLocalJob }
            return when {
                hasLocal && hasRemote -> ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC or ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING
                hasLocal -> ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING
                else -> ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            }
        }
    }
}
