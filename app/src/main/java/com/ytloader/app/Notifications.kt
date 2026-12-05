package com.ytloader.app

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import com.ytloader.app.ui.LoginActivity
import com.ytloader.app.ui.MainActivity
import com.ytloader.app.ui.SettingsActivity
import com.ytloader.app.ui.TaskActions
import com.ytloader.app.ui.savedContentUri

object Notifications {
    const val CH_PROGRESS = "progress"
    const val CH_DONE = "done"
    const val ID_PROGRESS = 1
    const val ID_SCHEDULED = 2
    const val ID_CRASH = 3

    fun createChannels(ctx: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = ctx.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CH_PROGRESS, str(R.string.notif_hod_zagruzki), NotificationManager.IMPORTANCE_LOW),
        )
        nm.createNotificationChannel(
            NotificationChannel(CH_DONE, str(R.string.notif_zagruzka_zavershena), NotificationManager.IMPORTANCE_DEFAULT),
        )
    }

    private fun openAppIntent(ctx: Context) = PendingIntent.getActivity(
        ctx, 0,
        Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
            .putExtra(MainActivity.EXTRA_OPEN_DOWNLOADS, true),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    private fun serviceIntent(ctx: Context, action: String, code: Int) = PendingIntent.getService(
        ctx, code,
        Intent(ctx, DownloadService::class.java).setAction(action),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    private fun taskIntent(ctx: Context, action: String, id: String?, code: Int): PendingIntent {
        val i = Intent(ctx, DownloadService::class.java).setAction(action).apply { if (id != null) putExtra(DownloadService.EXTRA_ID, id) }
        val flags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) PendingIntent.getForegroundService(ctx, code, i, flags)
        else PendingIntent.getService(ctx, code, i, flags)
    }

    /** Отпечаток содержимого сводного уведомления: если не изменился — уведомление не перестраиваем. */
    fun summaryKey(): String {
        val active = DownloadRepo.tasks.value.filter { it.status == Status.RUNNING || it.status == Status.QUEUED }
        val head = active.take(5).joinToString("|") {
            val bytes = if (it.isFileJob && it.total <= 0) it.downloaded else 0L
            "${it.id}:${it.status}:${it.stage}:${it.progress.toInt()}:$bytes:${it.speedBps / 102_400}:${it.eta}:${it.message}:${it.wait}"
        }
        val hide = runCatching { Prefs.hideLockscreenTitles }.getOrDefault(false)
        return "${active.size}|$head:${NetworkGate.block() == NetworkGate.Block.WIFI_ONLY}:$hide"
    }

    /** Сводное уведомление о всех активных загрузках (§8.7). */
    fun summary(ctx: Context): android.app.Notification {
        val all = DownloadRepo.tasks.value
        val running = all.filter { it.status == Status.RUNNING }
        val queued = all.count { it.status == Status.QUEUED }
        val pausedCount = all.count { it.status == Status.PAUSED }
        val waiting = all.filter { it.status == Status.QUEUED && it.wait != Wait.QUEUE && !it.isScheduled }
        val avg = DownloadService.summaryProgress(running)?.toInt()
        val indeterminate = avg == null || (running.isNotEmpty() && running.all { it.total <= 0L && it.progress <= 0f })

        val b = NotificationCompat.Builder(ctx, CH_PROGRESS)
            .setSmallIcon(R.drawable.ic_notify)
            .setContentTitle(summaryTitle(running, waiting, queued))
            .setContentText(summaryText(running, waiting, queued, avg))
            .setSubText(if (queued > 0) str(R.string.notif_v_ocheredi, queued) else null)
            .setStyle(if (running.size > 1) summaryInbox(running, queued) else null)
            .setProgress(100, if (indeterminate) 0 else avg ?: 0, indeterminate)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setContentIntent(openAppIntent(ctx))

        addSummaryActions(ctx, b, running, pausedCount, all.filter { DownloadRepo.waitsForWifi(it) })
        applyLockscreenPrivacy(ctx, b, CH_PROGRESS, str(R.string.notif_lock_downloading))
        return b.build()
    }

    private fun summaryTitle(running: List<DownloadTask>, waiting: List<DownloadTask>, queued: Int): String = when {
        running.size == 1 -> running[0].title
        running.size > 1 -> str(R.string.dl_zagruzhaetsya, running.size)
        waiting.isNotEmpty() && waiting.size == queued -> waiting[0].message.ifEmpty { str(R.string.notif_podgotovka) }
        queued > 0 -> str(R.string.notif_podgotovka)
        else -> str(R.string.app_name)
    }

    private fun summaryText(running: List<DownloadTask>, waiting: List<DownloadTask>, queued: Int, avg: Int?): String = when {
        running.size == 1 -> taskLine(running[0])
        running.size > 1 -> listOfNotNull(
            avg?.let { "$it%" },
            DownloadService.speedText(running.sumOf { it.speedBps }).ifEmpty { null },
        ).joinToString(" · ").ifEmpty { running.first().message }
        waiting.isNotEmpty() && waiting.size == queued -> str(R.string.notif_zhdut, waiting.joinToString(", ") { it.title.take(30) })
        else -> str(R.string.notif_zapusk_dvizhka)
    }

    private fun summaryInbox(running: List<DownloadTask>, queued: Int): NotificationCompat.InboxStyle {
        val style = NotificationCompat.InboxStyle()
        running.take(5).forEach { style.addLine("${it.title.take(40)} — ${taskLine(it)}") }
        if (queued > 0) style.setSummaryText(str(R.string.notif_v_ocheredi, queued))
        return style
    }

    private fun addSummaryActions(
        ctx: Context,
        b: NotificationCompat.Builder,
        running: List<DownloadTask>,
        pausedCount: Int,
        wifiWaiters: List<DownloadTask>,
    ) {
        if (running.size == 1) {
            val id = running[0].id
            b.addAction(R.drawable.ic_pause, str(R.string.adapter_pauza), taskIntent(ctx, DownloadService.ACTION_PAUSE, id, 4))
            b.addAction(R.drawable.ic_close, str(R.string.adapter_otmenit), taskIntent(ctx, DownloadService.ACTION_CANCEL, id, 5))
        } else {
            if (running.isNotEmpty()) {
                b.addAction(R.drawable.ic_pause, str(R.string.adapter_pauza), serviceIntent(ctx, DownloadService.ACTION_PAUSE_ALL, 1))
            }
            if (pausedCount > 0) {
                b.addAction(R.drawable.ic_play, str(R.string.adapter_prodolzhit), taskIntent(ctx, DownloadService.ACTION_RESUME_ALL, null, 7))
            }
            b.addAction(R.drawable.ic_close, str(R.string.dl_otmenit_vse), serviceIntent(ctx, DownloadService.ACTION_CANCEL_ALL, 2))
        }
        if (wifiWaiters.isNotEmpty()) {
            b.addAction(
                R.drawable.ic_retry,
                str(R.string.notif_po_mobilnoy),
                taskIntent(ctx, DownloadService.ACTION_ALLOW_MOBILE, wifiWaiters.singleOrNull()?.id, 6),
            )
        }
    }

    private fun applyLockscreenPrivacy(ctx: Context, b: NotificationCompat.Builder, channel: String, publicText: String) {
        if (!runCatching { Prefs.hideLockscreenTitles }.getOrDefault(false)) return
        val publicNotif = NotificationCompat.Builder(ctx, channel)
            .setSmallIcon(R.drawable.ic_notify)
            .setContentTitle(str(R.string.app_name))
            .setContentText(publicText)
            .setOnlyAlertOnce(true)
            .build()
        b.setVisibility(NotificationCompat.VISIBILITY_PRIVATE).setPublicVersion(publicNotif)
    }

    /** Краткий статус задачи одной строкой. */
    fun taskLine(t: DownloadTask, withPercent: Boolean = true): String = when (t.stage) {
        Stage.VIDEO, Stage.AUDIO -> listOfNotNull(
            if (!withPercent) null else if (t.isFileJob && t.total <= 0) Formats.bytes(t.downloaded) else "%.0f%%".format(t.progress),
            if (t.parts > 1) (if (t.stage == Stage.VIDEO) str(R.string.sheet_video) else str(R.string.sheet_zvuk)) else null,
            DownloadService.speedText(t.speedBps).ifEmpty { null },
            DownloadService.etaText(t.eta).ifEmpty { null }?.let { "~$it" },
        ).joinToString(" · ")
        else -> t.message
    }

    private val shownDone = java.util.Collections.synchronizedSet(mutableSetOf<Int>())

    fun scheduledNotificationsEnabled(ctx: Context): Boolean {
        val nm = NotificationManagerCompat.from(ctx)
        return nm.areNotificationsEnabled() &&
            nm.getNotificationChannelCompat(CH_DONE)?.importance != NotificationManager.IMPORTANCE_NONE
    }

    fun scheduledReady(ctx: Context, count: Int) {
        if (count <= 0) return
        val nm = NotificationManagerCompat.from(ctx)
        if (!scheduledNotificationsEnabled(ctx)) {
            Prefs.missedSchedule = ctx.resources.getQuantityString(R.plurals.audit_schedule_missed, count, count)
            return
        }
        val n = NotificationCompat.Builder(ctx, CH_DONE)
            .setSmallIcon(R.drawable.ic_notify)
            .setContentTitle(str(R.string.notif_pora_kachat))
            .setContentText(str(R.string.notif_pora_kachat_text, count))
            .setAutoCancel(true)
            .setContentIntent(openAppIntent(ctx))
            .build()
        try {
            nm.notify(ID_SCHEDULED, n)
        } catch (_: SecurityException) {
            Prefs.missedSchedule = ctx.resources.getQuantityString(R.plurals.audit_schedule_missed, count, count)
        }
    }

    fun crashed(ctx: Context) {
        val nm = NotificationManagerCompat.from(ctx)
        if (!nm.areNotificationsEnabled()) return
        val pi = PendingIntent.getActivity(
            ctx, 9,
            Intent(ctx, com.ytloader.app.ui.CrashActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val n = NotificationCompat.Builder(ctx, CH_DONE)
            .setSmallIcon(R.drawable.ic_notify)
            .setContentTitle(str(R.string.crash_notif_title))
            .setContentText(str(R.string.crash_notif_text))
            .setAutoCancel(true)
            .setContentIntent(pi)
            .build()
        try { nm.notify(ID_CRASH, n) } catch (_: SecurityException) {}
    }

    fun clearDone(ctx: Context) {
        val nm = NotificationManagerCompat.from(ctx)
        synchronized(shownDone) { shownDone.forEach { nm.cancel(it) }; shownDone.clear() }
    }

    fun done(ctx: Context, task: DownloadTask, ok: Boolean) {
        if (!Prefs.notifyDone || App.isForeground) return
        val nm = NotificationManagerCompat.from(ctx)
        if (!nm.areNotificationsEnabled()) return
        val mime = TaskActions.resultMime(task)
        val uri = task.savedContentUri
        val openIntent = if (ok && uri != null) {
            PendingIntent.getActivity(
                ctx, task.id.hashCode(),
                Intent(Intent.ACTION_VIEW).setDataAndType(uri, mime)
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
        } else openAppIntent(ctx)

        val reason = task.message.ifBlank { DownloadService.humanError(task.error.orEmpty()) }
        val b = NotificationCompat.Builder(ctx, CH_DONE)
            .setSmallIcon(R.drawable.ic_notify)
            .setContentTitle(if (ok) str(R.string.sheet_skachano) else reason.take(64))
            .setContentText(task.title)
            .setAutoCancel(true)
            .setContentIntent(openIntent)

        if (ok && uri != null) {
            b.addAction(R.drawable.ic_open, str(R.string.adapter_otkryt), openIntent)
            val send = Intent(Intent.ACTION_SEND).setType(mime).putExtra(Intent.EXTRA_STREAM, uri)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            send.clipData = ClipData.newRawUri(task.title, uri)
            val chooser = Intent.createChooser(send, str(R.string.dl_podelitsya)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            b.addAction(
                R.drawable.ic_share, str(R.string.dl_podelitsya),
                PendingIntent.getActivity(ctx, task.id.hashCode() + 1, chooser, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT),
            )
        } else if (!ok) {
            addErrorAction(ctx, b, task)
        }
        applyLockscreenPrivacy(ctx, b, CH_DONE, str(if (ok) R.string.notif_lock_done else R.string.notif_lock_error))
        try {
            nm.notify(task.id.hashCode(), b.build())
            shownDone.add(task.id.hashCode())
        } catch (_: SecurityException) {
        }
    }

    private fun addErrorAction(ctx: Context, b: NotificationCompat.Builder, task: DownloadTask) {
        val hasCookies = runCatching { Prefs.cookiesFile().let { it.exists() && it.length() > 0 } }.getOrDefault(false)
        val primaryFix = YtErrors.fixes(task.error.orEmpty(), task.message, Prefs.forceIpv4, hasCookies).firstOrNull()
        val reqCode = task.id.hashCode() + 2
        when {
            task.destinationError -> b.addAction(
                R.drawable.ic_folder,
                str(R.string.audit_choose_folder),
                PendingIntent.getActivity(
                    ctx, reqCode,
                    Intent(ctx, SettingsActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
                ),
            )
            primaryFix == YtErrors.Fix.LOGIN -> b.addAction(
                R.drawable.ic_lock,
                str(R.string.fix_login),
                PendingIntent.getActivity(
                    ctx, reqCode,
                    Intent(ctx, LoginActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
                ),
            )
            else -> b.addAction(
                R.drawable.ic_retry,
                str(R.string.adapter_povtorit),
                taskIntent(ctx, DownloadService.ACTION_RETRY, task.id, reqCode),
            )
        }
    }
}
