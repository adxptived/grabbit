package com.ytloader.app

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.widget.RemoteViews
import com.ytloader.app.ui.BrowserActivity
import com.ytloader.app.ui.MainActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/** Виджет на рабочий стол: что сейчас качается + «Вставить ссылку», «Браузер», «Загрузки». */
class GrabbitWidget : AppWidgetProvider() {

    override fun onUpdate(ctx: Context, mgr: AppWidgetManager, ids: IntArray) = render(ctx, mgr, ids)

    companion object {
        /** Короткий статус очереди для виджета. */
        fun statusText(tasks: List<DownloadTask>): String {
            val running = tasks.filter { it.status == Status.RUNNING }
            val waiting = tasks.count { it.status == Status.QUEUED && !it.isScheduled }
            val scheduled = tasks.filter { it.isScheduled }
            return when {
                running.isNotEmpty() -> {
                    val pct = running.map { it.progress }.average().toInt()
                    val head = if (running.size == 1) running[0].title else str(R.string.widget_kachaetsya_n, running.size)
                    "$head · $pct%" + if (waiting > 0) " · " + str(R.string.widget_v_ocheredi_n, waiting) else ""
                }
                waiting > 0 -> str(R.string.widget_v_ocheredi_n, waiting)
                scheduled.isNotEmpty() -> str(R.string.widget_zaplanirovano, scheduled.size, Scheduler.timeText(scheduled.minOf { it.startAt }))
                else -> str(R.string.widget_net_zagruzok)
            }
        }

        private fun activity(ctx: Context, code: Int, intent: Intent) = PendingIntent.getActivity(
            ctx, code, intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        fun render(ctx: Context, mgr: AppWidgetManager = AppWidgetManager.getInstance(ctx), ids: IntArray? = null) {
            val all = ids ?: mgr.getAppWidgetIds(ComponentName(ctx, GrabbitWidget::class.java))
            if (all.isEmpty()) return
            val v = RemoteViews(ctx.packageName, R.layout.widget_grabbit).apply {
                setTextViewText(R.id.widgetStatus, statusText(DownloadRepo.tasks.value))
                setOnClickPendingIntent(R.id.widgetPaste, activity(ctx, 41,
                    Intent(ctx, MainActivity::class.java).putExtra(MainActivity.EXTRA_PASTE, true)))
                setOnClickPendingIntent(R.id.widgetBrowser, activity(ctx, 42, Intent(ctx, BrowserActivity::class.java)))
                setOnClickPendingIntent(R.id.widgetDownloads, activity(ctx, 43,
                    Intent(ctx, MainActivity::class.java).putExtra(MainActivity.EXTRA_OPEN_DOWNLOADS, true)))
                setOnClickPendingIntent(R.id.widgetStatus, activity(ctx, 43,
                    Intent(ctx, MainActivity::class.java).putExtra(MainActivity.EXTRA_OPEN_DOWNLOADS, true)))
            }
            runCatching { mgr.updateAppWidget(all, v) }
        }

        /** Обновляет виджет при изменениях очереди (не чаще раза в 1,5 с). */
        @OptIn(FlowPreview::class)
        fun observe(ctx: Context, scope: CoroutineScope) {
            val app = ctx.applicationContext
            scope.launch {
                DownloadRepo.tasks.map { statusText(it) }.distinctUntilChanged().debounce(1500).collect {
                    render(app)
                }
            }
        }
    }
}
