package com.ytloader.app

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/**
 * Загрузки по расписанию: будильник на время ближайшей запланированной загрузки.
 * Точный будильник (если разрешён) может запустить загрузку в фоне; иначе — уведомление «Пора качать».
 */
object Scheduler {
    private const val TAG = "Schedule"
    private const val ACTION_FIRE = "com.ytloader.SCHEDULE_FIRE"

    private fun pending(ctx: Context) = PendingIntent.getBroadcast(
        ctx, 7, Intent(ctx, ScheduleReceiver::class.java).setAction(ACTION_FIRE),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
    )

    /** Можно ли ставить точный будильник (Android 12+ спрашивает разрешение). */
    fun canExact(ctx: Context): Boolean {
        val am = ctx.getSystemService(AlarmManager::class.java) ?: return false
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.S || am.canScheduleExactAlarms()
    }

    /** Ставит (или снимает) будильник на ближайшую запланированную загрузку. */
    fun arm(ctx: Context) {
        val app = ctx.applicationContext
        val am = app.getSystemService(AlarmManager::class.java) ?: return
        val next = DownloadRepo.nextScheduled()
        val pi = pending(app)
        if (next <= 0L) { am.cancel(pi); return }
        try {
            if (canExact(app)) am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, next, pi)
            else am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, next, pi)
            AppLog.i(TAG, "Будильник на ${timeText(next)}" + if (canExact(app)) "" else " (неточный)")
        } catch (e: SecurityException) {
            am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, next, pi)
        }
    }

    /** Время сработало: запускаем очередь. */
    fun fire(ctx: Context) {
        val app = ctx.applicationContext
        val due = DownloadRepo.tasks.value.count { it.status == Status.QUEUED && !it.isScheduled }
        AppLog.i(TAG, "Время запланированных загрузок: $due")
        if (due > 0) {
            try {
                DownloadService.start(app)
            } catch (e: Exception) {
                // Android 12+ не дал стартовать из фона — просим открыть приложение
                AppLog.w(TAG, "Фоновый запуск запрещён: ${e.message}")
                Notifications.scheduledReady(app, due)
            }
        }
        arm(app)
    }

    fun timeText(t: Long): String {
        val f = java.text.SimpleDateFormat(
            if (android.text.format.DateUtils.isToday(t)) "HH:mm" else "d MMM, HH:mm", java.util.Locale.getDefault()
        )
        return f.format(java.util.Date(t))
    }
}

/** Будильник расписания и перезагрузка телефона (будильники после неё сбрасываются). */
class ScheduleReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        val done = goAsync()
        App.scope.launch {
            try {
                DownloadRepo.loaded.first { it }
                if (intent.action == Intent.ACTION_BOOT_COMPLETED || intent.action == Intent.ACTION_MY_PACKAGE_REPLACED) Scheduler.arm(ctx)
                else Scheduler.fire(ctx)
            } finally {
                done.finish()
            }
        }
    }
}
