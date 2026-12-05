package com.ytloader.app

import java.util.Calendar
import java.util.TimeZone

/** Условия запуска запланированной задачи (Фаза 6 P1). */
data class ScheduleConditionSpec(
    val requireWifi: Boolean = false,
    val requireCharging: Boolean = false,
    val windowStartHour: Int = -1,
    val windowEndHour: Int = -1,
) {
    val hasWindow: Boolean
        get() = windowStartHour in 0..23 && windowEndHour in 0..23 && windowStartHour != windowEndHour
}

internal object ScheduleConditions {

    fun hasWindow(task: DownloadTask): Boolean =
        task.windowStartHour in 0..23 &&
            task.windowEndHour in 0..23 &&
            task.windowStartHour != task.windowEndHour

    fun isInWindow(startHour: Int, endHour: Int, hourNow: Int): Boolean {
        if (startHour !in 0..23 || endHour !in 0..23 || startHour == endHour) return true
        return if (startHour < endHour) {
            hourNow in startHour until endHour
        } else {
            hourNow >= startHour || hourNow < endHour
        }
    }

    fun hourOf(nowMs: Long, tz: TimeZone = TimeZone.getDefault()): Int =
        Calendar.getInstance(tz).apply { timeInMillis = nowMs }.get(Calendar.HOUR_OF_DAY)

    fun canRunNow(
        task: DownloadTask,
        nowMs: Long,
        isWifi: Boolean,
        isCharging: Boolean,
        tz: TimeZone = TimeZone.getDefault(),
    ): Boolean {
        if (task.startAt > nowMs) return false
        if (task.requireWifi && !task.allowMetered && !isWifi) return false
        if (task.requireCharging && !isCharging) return false
        return isInWindow(task.windowStartHour, task.windowEndHour, hourOf(nowMs, tz))
    }

    /** Ближайший момент открытия окна часов (0 если окна нет или окно уже открыто). */
    fun nextWindowOpenMs(task: DownloadTask, nowMs: Long, tz: TimeZone = TimeZone.getDefault()): Long {
        if (!hasWindow(task)) return 0L
        val cal = Calendar.getInstance(tz).apply { timeInMillis = nowMs }
        if (isInWindow(task.windowStartHour, task.windowEndHour, cal.get(Calendar.HOUR_OF_DAY))) return 0L
        val target = Calendar.getInstance(tz).apply {
            timeInMillis = nowMs
            set(Calendar.HOUR_OF_DAY, task.windowStartHour)
            set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
            if (timeInMillis <= nowMs) add(Calendar.DAY_OF_MONTH, 1)
        }
        return target.timeInMillis
    }

    fun nextEligibleAt(task: DownloadTask, nowMs: Long, tz: TimeZone = TimeZone.getDefault()): Long {
        val base = maxOf(nowMs, task.startAt)
        val winOpen = nextWindowOpenMs(task, base, tz)
        return maxOf(task.startAt, winOpen)
    }

    fun conditionBlockedWait(
        task: DownloadTask,
        nowMs: Long,
        isCharging: Boolean,
        tz: TimeZone = TimeZone.getDefault(),
    ): Pair<Wait, String>? {
        if (!isInWindow(task.windowStartHour, task.windowEndHour, hourOf(nowMs, tz))) {
            return Wait.WAIT_WINDOW to str(R.string.wait_window, task.windowStartHour, task.windowEndHour)
        }
        if (task.requireCharging && !isCharging) {
            return Wait.WAIT_CHARGING to str(R.string.wait_charging)
        }
        return null
    }

    fun describeConditions(task: DownloadTask): String = buildList {
        if (task.requireWifi) add(str(R.string.cond_wifi))
        if (task.requireCharging) add(str(R.string.cond_charging))
        if (hasWindow(task)) add(str(R.string.cond_window, task.windowStartHour, task.windowEndHour))
    }.joinToString(" · ")
}
