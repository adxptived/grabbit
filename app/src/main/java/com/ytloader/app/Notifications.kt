package com.ytloader.app

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import com.ytloader.app.ui.MainActivity

object Notifications {
    const val CH_PROGRESS = "progress"
    const val CH_DONE = "done"
    const val ID_PROGRESS = 1

    fun createChannels(ctx: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = ctx.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CH_PROGRESS, str(R.string.notif_hod_zagruzki), NotificationManager.IMPORTANCE_LOW)
        )
        nm.createNotificationChannel(
            NotificationChannel(CH_DONE, str(R.string.notif_zagruzka_zavershena), NotificationManager.IMPORTANCE_DEFAULT)
        )
    }

    private fun openAppIntent(ctx: Context) = PendingIntent.getActivity(
        ctx, 0,
        Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
            .putExtra(MainActivity.EXTRA_OPEN_DOWNLOADS, true),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
    )

    private fun serviceIntent(ctx: Context, action: String, code: Int) = PendingIntent.getService(
        ctx, code,
        Intent(ctx, DownloadService::class.java).setAction(action),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
    )

    /** Отпечаток содержимого сводного уведомления: если не изменился — уведомление не перестраиваем. */
    fun summaryKey(): String = DownloadRepo.tasks.value
        .filter { it.status == Status.RUNNING || it.status == Status.QUEUED }
        .joinToString("|") { "${it.id}:${it.status}:${it.stage}:${it.progress.toInt()}:${it.speedBps / 102_400}:${it.eta}:${it.message}" }

    /** Сводное уведомление о всех активных загрузках. */
    fun summary(ctx: Context): android.app.Notification {
        val all = DownloadRepo.tasks.value
        val running = all.filter { it.status == Status.RUNNING }
        val queued = all.count { it.status == Status.QUEUED }
        val speed = running.sumOf { it.speedBps }
        val avg = if (running.isEmpty()) 0 else running.map { it.progress }.average().toInt()
        val busy = running.isEmpty() || running.all { it.progress <= 0f } ||
            running.all { it.stage == Stage.MERGING || it.stage == Stage.POSTPROCESS || it.stage == Stage.SAVING }

        val title = when {
            running.size == 1 -> running[0].title
            running.size > 1 -> str(R.string.dl_zagruzhaetsya, running.size)
            queued > 0 -> str(R.string.notif_podgotovka)
            else -> "Grabbit"
        }
        val text = when {
            running.size == 1 -> taskLine(running[0])
            running.size > 1 -> listOfNotNull("$avg%", DownloadService.speedText(speed).ifEmpty { null }).joinToString(" · ")
            else -> str(R.string.notif_zapusk_dvizhka)
        }
        val style = NotificationCompat.InboxStyle()
        running.take(5).forEach { style.addLine("${it.title.take(40)} — ${taskLine(it)}") }
        if (queued > 0) style.setSummaryText(str(R.string.notif_v_ocheredi, queued))

        return NotificationCompat.Builder(ctx, CH_PROGRESS)
            .setSmallIcon(R.drawable.ic_notify)
            .setContentTitle(title)
            .setContentText(text)
            .setSubText(if (queued > 0) str(R.string.notif_v_ocheredi, queued) else null)
            .setStyle(if (running.size > 1) style else null)
            .setProgress(100, avg.coerceIn(0, 100), busy)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setContentIntent(openAppIntent(ctx))
            .addAction(R.drawable.ic_pause, str(R.string.adapter_pauza), serviceIntent(ctx, DownloadService.ACTION_PAUSE_ALL, 1))
            .addAction(R.drawable.ic_close, str(R.string.dl_otmenit_vse), serviceIntent(ctx, DownloadService.ACTION_CANCEL_ALL, 2))
            .build()
    }

    /** Краткий статус задачи одной строкой. */
    fun taskLine(t: DownloadTask): String = when (t.stage) {
        Stage.VIDEO, Stage.AUDIO -> listOfNotNull(
            "%.0f%%".format(t.progress),
            if (t.parts > 1) (if (t.stage == Stage.VIDEO) str(R.string.sheet_video) else str(R.string.sheet_zvuk)) else null,
            DownloadService.speedText(t.speedBps).ifEmpty { null },
            DownloadService.etaText(t.eta).ifEmpty { null }?.let { "~$it" },
        ).joinToString(" · ")
        else -> t.message
    }

    private val shownDone = java.util.Collections.synchronizedSet(mutableSetOf<Int>())

    /** Убрать уведомления «Скачано», когда пользователь открыл приложение. */
    /** Пришло время запланированной загрузки, а система не дала стартовать в фоне — просим открыть. */
    fun scheduledReady(ctx: Context, count: Int) {
        val nm = NotificationManagerCompat.from(ctx)
        if (!nm.areNotificationsEnabled()) return
        val n = NotificationCompat.Builder(ctx, CH_DONE)
            .setSmallIcon(R.drawable.ic_notify)
            .setContentTitle(str(R.string.notif_pora_kachat))
            .setContentText(str(R.string.notif_pora_kachat_text, count))
            .setAutoCancel(true)
            .setContentIntent(openAppIntent(ctx))
            .build()
        try { nm.notify(ID_SCHEDULED, n) } catch (_: SecurityException) {}
    }

    const val ID_SCHEDULED = 2
    const val ID_CRASH = 3

    /** Падение в фоне: уведомление, по нажатию — экран с отчётом. Вызывается из обработчика падений. */
    fun crashed(ctx: Context) {
        val nm = NotificationManagerCompat.from(ctx)
        if (!nm.areNotificationsEnabled()) return
        val pi = PendingIntent.getActivity(
            ctx, 9,
            Intent(ctx, com.ytloader.app.ui.CrashActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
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
        if (!Prefs.notifyDone) return
        // приложение открыто — сообщим внутри него, без системного уведомления
        if (App.isForeground) return
        val nm = NotificationManagerCompat.from(ctx)
        if (!nm.areNotificationsEnabled()) return
        val mime = task.mime ?: "video/*"
        val intent = if (ok && task.resultUri != null) {
            PendingIntent.getActivity(
                ctx, task.id.hashCode(),
                Intent(Intent.ACTION_VIEW).setDataAndType(Uri.parse(task.resultUri), mime)
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK),
                PendingIntent.FLAG_IMMUTABLE
            )
        } else openAppIntent(ctx)
        val b = NotificationCompat.Builder(ctx, CH_DONE)
            .setSmallIcon(R.drawable.ic_notify)
            .setContentTitle(if (ok) str(R.string.sheet_skachano) else str(R.string.notif_oshibka_zagruzki))
            .setContentText(task.title)
            .setAutoCancel(true)
            .setContentIntent(intent)
        // «Поделиться» прямо из уведомления — без открытия приложения
        if (ok && task.resultUri != null) {
            val send = Intent(Intent.ACTION_SEND).setType(mime)
                .putExtra(Intent.EXTRA_STREAM, Uri.parse(task.resultUri))
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            val chooser = Intent.createChooser(send, str(R.string.dl_podelitsya)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            b.addAction(R.drawable.ic_share, str(R.string.dl_podelitsya),
                PendingIntent.getActivity(ctx, task.id.hashCode() + 1, chooser, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
        } else if (!ok) {
            b.addAction(R.drawable.ic_retry, str(R.string.adapter_povtorit),
                Intent(ctx, DownloadService::class.java).setAction(DownloadService.ACTION_RETRY).putExtra(DownloadService.EXTRA_ID, task.id).let { i ->
                    val flags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) PendingIntent.getForegroundService(ctx, task.id.hashCode() + 2, i, flags)
                    else PendingIntent.getService(ctx, task.id.hashCode() + 2, i, flags)
                })
        }
        val n = b.build()
        try {
            nm.notify(task.id.hashCode(), n)
            shownDone.add(task.id.hashCode())
        } catch (_: SecurityException) {
        }
    }
}
