package com.ytloader.app

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/**
 * D5: когда все задачи ждут сети (или Wi-Fi), на Android 11 и ниже не держим foreground-сервис
 * с уведомлением часами, а отдаём ожидание системе. Как только появится подходящая сеть,
 * JobScheduler разбудит приложение и сервис загрузок запустится снова.
 *
 * На Android 12+ запуск foreground-сервиса из фона запрещён, поэтому там сервис продолжает
 * ждать сам (как и раньше), но уже без wakelock — см. DownloadService.watchWakeLock.
 */
class NetworkJob : JobService() {

    private var recovery: Job? = null

    override fun onStartJob(params: JobParameters?): Boolean {
        recovery = App.scope.launch {
            DownloadRepo.loaded.first { it }
            if (Prefs.autoResume) DownloadRepo.resumeInterrupted()
            try {
                SubscriptionsRepo.checkDueSubscriptions(applicationContext)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                AppLog.w(TAG, "Subscription check failed: ${e.message}")
            }
            val queued = DownloadRepo.claimableNowCount()
            if (queued > 0) {
                runCatching { DownloadService.start(applicationContext) }.onFailure {
                    AppLog.w(TAG, "Не удалось запустить сервис загрузок: ${it.message}")
                    Notifications.scheduledReady(applicationContext, queued)
                }
            }
            jobFinished(params, false)
        }
        return true
    }

    override fun onStopJob(params: JobParameters?): Boolean {
        recovery?.cancel()
        return true
    }

    companion object {
        private const val TAG = "NetworkJob"
        const val JOB_ID = 4711
        private const val RECOVERY_ID = 4712

        /** Страховка после убийства процесса: периодическая, не зависит от onDestroy. */
        fun ensureRecovery(ctx: Context) {
            val js = ctx.getSystemService(JobScheduler::class.java) ?: return
            if (js.getPendingJob(RECOVERY_ID) != null) return
            val info = JobInfo.Builder(RECOVERY_ID, ComponentName(ctx, NetworkJob::class.java))
                .setPersisted(true)
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                .setPeriodic(15 * 60_000L)
                .build()
            runCatching { js.schedule(info) }.onFailure { AppLog.w(TAG, "Recovery: ${it.message}") }
        }

        /** Планирует пробуждение при появлении сети. false — если система отказала. */
        fun schedule(ctx: Context, unmetered: Boolean): Boolean {
            val js = ctx.getSystemService(JobScheduler::class.java) ?: return false
            val info = JobInfo.Builder(JOB_ID, ComponentName(ctx, NetworkJob::class.java))
                .setPersisted(true)
                .setMinimumLatency(30_000L)
                .setRequiredNetworkType(
                    if (unmetered) JobInfo.NETWORK_TYPE_UNMETERED else JobInfo.NETWORK_TYPE_ANY
                )
                .build()
            val ok = runCatching { js.schedule(info) == JobScheduler.RESULT_SUCCESS }.getOrDefault(false)
            AppLog.i(TAG, "Жду ${if (unmetered) "Wi-Fi" else "сеть"} через JobScheduler: ${if (ok) "ок" else "отказ"}")
            return ok
        }

        fun cancel(ctx: Context) {
            runCatching { ctx.getSystemService(JobScheduler::class.java)?.cancel(JOB_ID) }
        }
    }
}
