package com.ytloader.app

import java.io.File
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

internal data class DownloadAttempt(val taskId: String, val attemptId: Int) {
    val key: String get() = "$taskId:$attemptId"
}

/**
 * A-06: контекст выполнения одной попытки со всеми внедрёнными зависимостями и общими хелперами.
 */
internal class AttemptEnv(
    val repo: TaskRepository,
    val config: DownloadConfig,
    val clock: Clock,
    val network: NetworkPolicy,
    val budget: StorageBudget,
    val engine: EngineRunner,
    val store: DestinationStore,
    val notifications: NotificationSink,
    val retry: RetryPolicy = RetryPolicy(network) { config.forceIpv4 },
    publisherOverride: ResultPublisher? = null,
    val retryDelayScaleMs: Long = 1_000L,
) {
    val publisher: ResultPublisher = publisherOverride ?: ResultPublisher(
        repo = repo,
        budget = budget,
        store = store,
        notifications = notifications,
        clock = clock,
        stopped = ::stoppedByUser,
    )
    fun stoppedByUser(task: DownloadTask): Boolean {
        val current = repo.get(task.id)
        if (current?.attempt != task.attempt) return true
        val st = current.status
        if (st == Status.PAUSED) AppLog.i(TAG, "Поставлено на паузу")
        if (st == Status.CANCELED) AppLog.i(TAG, "Прервано пользователем")
        if (st == Status.QUEUED) AppLog.i(TAG, "Возвращено в очередь: ${current.message}")
        return st != Status.RUNNING
    }

    @Suppress("TooGenericExceptionCaught")
    suspend fun engineReadyOrFail(task: DownloadTask): Boolean = try {
        engine.awaitReady()
        true
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        AppLog.e(TAG, "Движок не готов", e)
        repo.transition(task.id, task.attempt) {
            it.copy(status = Status.ERROR, message = str(R.string.xb_engine_not_started), error = e.message)
        }
        false
    }

    suspend fun stillRunningAfter(task: DownloadTask, ms: Long): Boolean =
        withTimeoutOrNull(ms) {
            repo.tasks.first { list ->
                list.find { it.id == task.id }
                    ?.let { it.status != Status.RUNNING || it.attempt != task.attempt } != false
            }
        } == null

    suspend fun networkRetry(
        task: DownloadTask,
        raw: String,
        ipv4: Boolean,
        again: suspend (DownloadTask, Boolean) -> Unit,
    ): Boolean = when (val step = retry.next(task, raw, ipv4)) {
        RetryPolicy.Step.Stop -> false
        is RetryPolicy.Step.Waiting -> {
            AppLog.w(TAG, "Сетевая ошибка (${retry.count(task.id)}): ${YtErrors.lastError(raw).take(200)} — ${step.reason}")
            repo.transition(task.id, task.attempt) {
                it.copy(
                    status = Status.QUEUED, stage = Stage.WAITING, message = step.reason,
                    wait = step.kind, speed = "", speedBps = 0, eta = 0,
                )
            }
            true
        }
        is RetryPolicy.Step.Retry -> performNetworkRetry(task, raw, ipv4, step, again)
    }

    private suspend fun performNetworkRetry(
        task: DownloadTask,
        raw: String,
        ipv4: Boolean,
        step: RetryPolicy.Step.Retry,
        again: suspend (DownloadTask, Boolean) -> Unit,
    ): Boolean {
        val id = task.id
        val last = YtErrors.lastError(raw).take(200)
        if (step.useIpv4 && !ipv4) AppLog.i(TAG, "Повторные таймауты — следующая попытка через IPv4")
        AppLog.w(TAG, "Сетевая ошибка (${step.attempt}): $last — повтор через ${step.waitSec} с")
        repo.transition(id, task.attempt) {
            it.copy(
                stage = Stage.WAITING,
                message = str(R.string.xb_retry_in, step.waitSec, step.hint),
                speed = "", speedBps = 0, eta = 0,
            )
        }
        if (stillRunningAfter(task, step.waitSec * retryDelayScaleMs)) {
            val t = repo.get(id)?.takeIf { it.status == Status.RUNNING && it.attempt == task.attempt }
            if (t != null) {
                repo.transition(id, task.attempt) {
                    it.copy(stage = Stage.CONNECTING, message = str(R.string.dl_podklyuchenie))
                }
                again(t, step.useIpv4)
            }
        }
        return true
    }

    @Suppress("ReturnCount", "TooGenericExceptionCaught")
    suspend fun resolvePreferredQuality(task: DownloadTask, fallback: Boolean = false): DownloadTask? {
        val needsQuality = fallback || task.preferredHeight > 0
        if (!needsQuality || task.job != null || FileProbe.looksLikeFile(task.url)) return task
        if (!engineReadyOrFail(task)) return null
        val info = try {
            engine.fetchMediaInfo(task.url)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (!stoppedByUser(task)) publisher.fail(task, str(R.string.xb_quality_check_failed), e.message.orEmpty())
            return null
        }
        if (info.file != null) return task
        repo.transition(task.id, task.attempt) { current ->
            Formats.selectQuality(
                current,
                info,
                task.preferredHeight,
                fallback,
                container = config.container,
                preferH264 = config.preferH264,
                audioFormat = config.audioFormat,
            )
        }
        return repo.get(task.id)?.takeIf { it.status == Status.RUNNING && it.attempt == task.attempt }
    }

    fun fileHeaders(task: DownloadTask): Map<String, String> = buildMap {
        put("User-Agent", task.userAgent ?: DownloadService.BROWSER_UA)
        task.referer?.takeIf { it != task.url }?.let { put("Referer", it) }
        repo.cookieHeader(task.id)?.let { put("Cookie", it) }
    }

    @Suppress("LongParameterList")
    fun toFileTask(
        task: DownloadTask,
        url: String = task.url,
        referer: String? = task.referer,
        thumb: String? = task.thumbnail,
        name: String,
        mime: String? = null,
        title: String? = null,
    ): DownloadTask? {
        repo.transition(task.id, task.attempt) {
            it.copy(
                job = "file", url = url, referer = referer, thumbnail = thumb ?: it.thumbnail, selector = "", audioOnly = false,
                quality = FileProbe.qualityLabel(name, mime), section = null,
                title = if (it.title == it.url || it.title.isBlank()) title ?: name else it.title,
                stage = Stage.CONNECTING, message = str(R.string.dl_podklyuchenie), progress = 0f, partProgress = 0f,
            )
        }
        return repo.get(task.id)?.takeIf { it.status == Status.RUNNING && it.attempt == task.attempt }
    }

    private companion object {
        const val TAG = "Download"
    }
}

/**
 * A-01/A-06: координатор жизненного цикла одной попытки (`stop → ожидание → загрузка → сохранение → очистка`).
 */
internal class AttemptExecutor(
    private val env: AttemptEnv,
    private val attemptLocks: ConcurrentHashMap<String, Mutex> = sharedAttemptLocks,
    private val onAttemptFinished: (DownloadTask) -> Unit = {},
) {
    private val requestBuilder = YtDlpRequestBuilder(env.repo, env.config, env.engine)
    private val progressTracker = YtDlpProgressTracker(env.repo, env.config, env.clock, env::stoppedByUser)
    private val directFile = DirectFileExecutor(env)
    private val subtitles = SubtitlesExecutor(env, requestBuilder)
    private val localJob = LocalJobExecutor(env)
    private val ytDlp = YtDlpExecutor(env, requestBuilder, progressTracker, directFile)

    @Suppress("TooGenericExceptionCaught")
    suspend fun execute(task: DownloadTask) {
        val attempt = DownloadAttempt(task.id, task.attempt)
        try {
            attemptLocks.getOrPut(task.id) { Mutex() }.withLock {
                try {
                    if (env.stoppedByUser(task)) return@withLock
                    check(env.repo.flush()) { str(R.string.audit_history_failed) }
                    check(env.engine.ensureProcessesGone(env.repo.tempDir(task.id))) {
                        str(R.string.audit_previous_attempt_busy)
                    }
                    if (env.stoppedByUser(task)) return@withLock
                    prepareDestination(task)
                    if (!resumeSaving(task)) env.resolvePreferredQuality(task)?.let { dispatchTask(it) }
                } finally {
                    cleanupAttempt(task)
                }
            }
        } catch (e: CancellationException) {
            env.repo.interrupt(task.id, task.attempt)
            throw e
        } catch (e: Exception) {
            AppLog.e(TAG, "Необработанная ошибка попытки ${task.attempt}", e)
            if (!env.publisher.resultFailure(task, e)) {
                env.publisher.fail(task, str(R.string.audit_attempt_failed), e.message.orEmpty())
            }
        } finally {
            if (env.repo.transition(task.id, task.attempt) {
                    it.copy(
                        status = Status.ERROR,
                        message = str(R.string.audit_attempt_failed),
                        error = str(R.string.audit_attempt_failed),
                    )
                }
            ) {
                AppLog.e(TAG, "Попытка ${task.attempt} завершилась без конечного состояния")
            }
            env.budget.release(attempt.key)
            onAttemptFinished(task)
        }
    }

    private fun prepareDestination(task: DownloadTask) {
        if (env.store.needsStoragePermission()) throw DestinationFailure()
        val remaining = task.deferredDestinations.filterNot { env.store.deleteDestination(it) }
        env.repo.transition(task.id, task.attempt) { it.copy(deferredDestinations = remaining) }
        task.pendingDest?.let { dest ->
            if (!env.store.deleteDestination(dest)) {
                throw DestinationFailure(IllegalStateException(str(R.string.audit_cleanup_failed)))
            }
            env.repo.transition(task.id, task.attempt) { it.copy(pendingDest = null) }
        }
    }

    private fun resumeSaving(task: DownloadTask): Boolean {
        val source = task.savingSource?.let(::File)?.takeIf { it.isFile } ?: return false
        val dir = env.repo.tempDir(task.id)
        if (!source.canonicalPath.startsWith(dir.canonicalPath + File.separator)) return false
        val saved = env.publisher.save(task, source)
        env.publisher.complete(task, saved) {
            it.copy(
                status = Status.DONE, stage = Stage.FINISHED, progress = 100f, partProgress = 100f,
                message = str(R.string.adapter_gotovo), fileSize = source.length(), finishedAt = env.clock.nowMs(),
                resultUri = saved.uri.toString(), mime = saved.mime, savedPath = saved.path,
                speed = "", speedBps = 0, eta = 0, connections = 0,
            )
        }
        dir.deleteRecursively()
        env.repo.cookieFile(task.id).delete()
        env.repo.get(task.id)?.let { env.notifications.notifyDone(it, true) }
        return true
    }

    private suspend fun dispatchTask(task: DownloadTask) {
        val dir = env.repo.tempDir(task.id).apply { mkdirs() }
        val resumed = dir.listFiles()?.isNotEmpty() == true
        AppLog.i(TAG, (if (resumed) "Продолжение" else "Старт") + ": «${task.title}» [${task.quality}] ${task.url}")
        AppLog.d(TAG, "Формат: ${task.selector}")
        val have = if (resumed) dir.walkTopDown().filter { it.isFile }.sumOf { it.length() } else 0L
        if (!env.publisher.reserveSpace(task, task.expectedSize, have)) return
        when {
            task.isFileJob -> directFile.run(task, dir)
            task.isSubsJob -> subtitles.run(task, dir)
            task.job != null -> localJob.run(task, dir)
            else -> ytDlp.run(task, dir)
        }
    }

    private fun cleanupAttempt(task: DownloadTask) {
        if (env.stoppedByUser(task)) env.engine.ensureProcessesGone(env.repo.tempDir(task.id))
        val current = env.repo.get(task.id)
        if (current == null || (current.attempt == task.attempt && current.status == Status.CANCELED)) {
            env.repo.tempDir(task.id).deleteRecursively()
        }
    }

    companion object {
        val sharedAttemptLocks = ConcurrentHashMap<String, Mutex>()
        private const val TAG = "Download"
    }
}
