package com.ytloader.app

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context

/**
 * D5: когда все задачи ждут сети (или Wi-Fi), на Android 11 и ниже не держим foreground-сервис
 * с уведомлением часами, а отдаём ожидание системе. Как только появится подходящая сеть,
 * JobScheduler разбудит приложение и сервис загрузок запустится снова.
 *
 * На Android 12+ запуск foreground-сервиса из фона запрещён, поэтому там сервис продолжает
 * ждать сам (как и раньше), но уже без wakelock — см. DownloadService.watchWakeLock.
 */
class NetworkJob : JobService() {

    override fun onStartJob(params: JobParameters?): Boolean {
        AppLog.i(TAG, "Сеть появилась — возобновляю загрузки")
        runCatching { DownloadService.start(applicationContext) }
            .onFailure { AppLog.w(TAG, "Не удалось запустить сервис загрузок: ${it.message}") }
        return false
    }

    override fun onStopJob(params: JobParameters?): Boolean = false

    companion object {
        private const val TAG = "NetworkJob"
        const val JOB_ID = 4711

        /** Планирует пробуждение при появлении сети. false — если система отказала. */
        fun schedule(ctx: Context, unmetered: Boolean): Boolean {
            val js = ctx.getSystemService(JobScheduler::class.java) ?: return false
            val info = JobInfo.Builder(JOB_ID, ComponentName(ctx, NetworkJob::class.java))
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
