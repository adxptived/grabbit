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
        NetworkJob.ensureRecovery(app)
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

    internal fun overdue(tasks: List<DownloadTask>, now: Long): List<DownloadTask> = tasks.filter {
        it.status == Status.QUEUED && (
            (it.startAt > 0 && it.startAt <= now) ||
                (it.wait == Wait.WAIT_WINDOW && ScheduleConditions.hasWindow(it) &&
                    ScheduleConditions.isInWindow(it.windowStartHour, it.windowEndHour, ScheduleConditions.hourOf(now)))
            )
    }

    internal fun bootRequiresTap(sdk: Int, boot: Boolean): Boolean = boot && sdk >= 35

    /** Время сработало: запускаем очередь; Android 15 запрещает dataSync из BOOT. */
    internal fun fire(
        ctx: Context,
        boot: Boolean = false,
        scheduledOnly: Boolean = false,
        clock: Clock = DownloadRepo.clock,
        notifications: NotificationSink = AndroidNotificationSink(ctx.applicationContext),
        starter: (Context) -> Unit = { DownloadService.start(it) },
    ) {
        val app = ctx.applicationContext
        val due = if (scheduledOnly) overdue(DownloadRepo.tasks.value, clock.nowMs()).size
        else DownloadRepo.claimableNowCount()
        AppLog.i(TAG, "Время запланированных загрузок: $due")
        if (due > 0) {
            try {
                if (bootRequiresTap(Build.VERSION.SDK_INT, boot)) notifications.notifyScheduledReady(due)
                else starter(app)
            } catch (e: Exception) {
                // Android 12+ не дал стартовать из фона — просим открыть приложение
                AppLog.w(TAG, "Фоновый запуск запрещён: ${e.message}")
                notifications.notifyScheduledReady(due)
            }
        }
        arm(app)
    }

    fun timeText(t: Long): String {
        val locale = java.util.Locale.getDefault()
        val timeOnly = java.text.SimpleDateFormat("HH:mm", locale).format(java.util.Date(t))
        if (android.text.format.DateUtils.isToday(t)) return str(R.string.scheduler_today_at, timeOnly)
        val tomorrow = java.util.Calendar.getInstance().apply {
            add(java.util.Calendar.DAY_OF_MONTH, 1)
        }
        val cal = java.util.Calendar.getInstance().apply { timeInMillis = t }
        val isTomorrow = cal.get(java.util.Calendar.YEAR) == tomorrow.get(java.util.Calendar.YEAR) &&
            cal.get(java.util.Calendar.DAY_OF_YEAR) == tomorrow.get(java.util.Calendar.DAY_OF_YEAR)
        if (isTomorrow) return str(R.string.scheduler_tomorrow_at, timeOnly)
        return java.text.SimpleDateFormat("d MMM, HH:mm", locale).format(java.util.Date(t))
    }
}

/** Будильник расписания и перезагрузка телефона (будильники после неё сбрасываются). */
class ScheduleReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        val done = goAsync()
        App.scope.launch {
            try {
                DownloadRepo.loaded.first { it }
                val boot = intent.action == Intent.ACTION_BOOT_COMPLETED
                val restored = boot || intent.action == Intent.ACTION_MY_PACKAGE_REPLACED
                if (restored) {
                    NetworkJob.ensureRecovery(ctx)
                    Scheduler.fire(ctx, boot = boot, scheduledOnly = true)
                } else Scheduler.fire(ctx)
            } finally {
                done.finish()
            }
        }
    }
}
