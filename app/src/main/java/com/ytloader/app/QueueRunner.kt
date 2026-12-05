package com.ytloader.app

import android.os.Build
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

/**
 * A-01: цикл воркера вынесен из [DownloadService]. Сервис отвечает за жизненный цикл,
 * воркеры и попытки; здесь — «взять следующую задачу, дождаться сети или остановиться».
 *
 * [stopped] — сервис уничтожен или потерял foreground; [claim] захватывает задачу под
 * сервисным замком; [start] выполняет попытку; [park] отдаёт ожидание сети JobScheduler'у.
 */
internal class QueueRunner(
    private val stopped: () -> Boolean,
    private val claim: (filter: (DownloadTask) -> Boolean) -> DownloadTask?,
    private val start: suspend (DownloadTask) -> Unit,
    private val park: () -> Unit,
    private val network: NetworkPolicy = DefaultNetworkPolicy,
    private val repo: TaskRepository = AndroidTaskRepository,
    private val scheduleNetworkJob: (unmetered: Boolean) -> Boolean = {
        NetworkJob.schedule(App.instance, unmetered = it)
    },
    private val sdkInt: Int = Build.VERSION.SDK_INT,
    private val recheckMs: Long = 5_000L,
) {
    @Suppress("LoopWithTooManyJumpStatements")
    suspend fun run() {
        while (true) {
            // нет сети или включено «Только по Wi-Fi» — очередь ждёт, а не падает с ошибкой;
            // конвертация и обрезка готовых файлов сеть не используют и идут сразу, а задачи
            // с «Скачать по мобильной сети» не ждут Wi-Fi (D5)
            val reason = network.waitReason()
            if (stopped()) return
            val task = claim { t -> network.allowedFor(t) && repo.conditionsMet(t) }
            if (task != null) {
                start(task)
                continue
            }
            if (!waitUntilUnblocked(reason)) break
            awaitClaimable()
            if (stopped()) return
            repo.markQueued(str(R.string.dl_v_ocheredi), Wait.QUEUE) {
                network.allowedFor(it) && repo.conditionsMet(it)
            }
            AppLog.i(TAG, "Условия выполнены — продолжаю")
        }
    }

    private fun waitUntilUnblocked(reason: String?): Boolean {
        if (repo.claimableNowCount() == 0) return false
        if (reason != null) {
            repo.markQueued(reason, network.waitKind()) { !network.allowedFor(it) }
            AppLog.i(TAG, reason)
        }
        repo.markQueuedConditions { t -> network.allowedFor(t) }
        if (isOnlyWindowBlocked(reason)) return false
        // Android ≤ 11: не держим сервис и wakelock, пока нет сети, — JobScheduler запустит
        // загрузки, когда появится подходящая сеть (D6). На 12+ запуск сервиса из фона запрещён.
        val parkedByJob = reason != null &&
            sdkInt <= Build.VERSION_CODES.R &&
            repo.runningCount() == 0 &&
            scheduleNetworkJob(network.block() == NetworkGate.Block.WIFI_ONLY)
        if (parkedByJob) {
            park()
            AppLog.i(TAG, "Жду сеть без фоновой службы — продолжу, когда она появится")
            return false
        }
        return true
    }

    private fun isOnlyWindowBlocked(reason: String?): Boolean {
        if (reason != null || repo.claimableNowCount { network.allowedFor(it) } <= 0) return false
        val anyEligibleNow = repo.claimableNowCount { network.allowedFor(it) && repo.conditionsMet(it) } > 0
        if (anyEligibleNow) return false
        return repo.tasks.value.none { it.status == Status.QUEUED && it.wait == Wait.WAIT_CHARGING }
    }

    /**
     * Ждёт, пока какую-нибудь задачу можно будет начать: сеть появилась, разрешили мобильную сеть
     * для задачи или очередь опустела. Настройку «Только по Wi-Fi» отслеживает реактивно и перечитывает по таймауту.
     */
    private suspend fun awaitClaimable() {
        while (true) {
            if (stopped()) return
            val ok = withTimeoutOrNull(recheckMs) {
                combine(network.state, network.wifiOnlyChanges, repo.tasks) { n, wifi, l ->
                    stopped() || l.isEmpty() || repo.claimableNowCount() == 0 ||
                        repo.claimableNowCount { network.allowedFor(it, n, wifi) && repo.conditionsMet(it) } > 0
                }.first { it }
            }
            if (ok == true) return
        }
    }

    private companion object {
        const val TAG = "Download"
    }
}
