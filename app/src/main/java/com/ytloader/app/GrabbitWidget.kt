package com.ytloader.app

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.net.Uri
import android.os.Build
import android.view.View
import android.widget.RemoteViews
import com.ytloader.app.ui.BrowserActivity
import com.ytloader.app.ui.MainActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.sample
import kotlinx.coroutines.launch

/**
 * Виджет на рабочий стол:
 * - что качается сейчас — обложка, название, скорость и полоса прогресса, кнопка паузы;
 * - если ничего не качается — последнее скачанное видео (нажатие открывает его);
 * - внизу: «Вставить ссылку» (главная кнопка), браузер и загрузки — иконками.
 */
class GrabbitWidget : AppWidgetProvider() {

    override fun onUpdate(ctx: Context, mgr: AppWidgetManager, ids: IntArray) = render(ctx, mgr, ids)

    companion object {
        /** Что показать в карточке: идущая, ожидающая, на паузе или последняя готовая загрузка. */
        internal fun pick(tasks: List<DownloadTask>): DownloadTask? =
            tasks.filter { it.status == Status.RUNNING }.maxByOrNull { it.startedAt }
                ?: tasks.firstOrNull { it.status == Status.QUEUED && !it.isScheduled }
                ?: tasks.filter { it.status == Status.PAUSED }.maxByOrNull { it.createdAt }
                ?: tasks.filter { it.status == Status.DONE }.maxByOrNull { it.finishedAt }

        /** Сводка справа в заголовке: «2 в работе» / «Запланировано…» / «13 готово». */
        internal fun summary(tasks: List<DownloadTask>): String {
            val active = tasks.count { (it.isActive && !it.isScheduled) || it.status == Status.PAUSED }
            val scheduled = tasks.filter { it.isScheduled }
            val done = tasks.count { it.status == Status.DONE }
            return when {
                active > 0 -> str(R.string.widget_zagruzok_n, active)
                scheduled.isNotEmpty() -> str(R.string.widget_zaplanirovano, scheduled.size, Scheduler.timeText(scheduled.minOf { it.startAt }))
                done > 0 -> str(R.string.widget_gotovo_n, done)
                else -> ""
            }
        }

        /** Старое API для совместимости (тесты, логи). */
        fun statusText(tasks: List<DownloadTask>): String = summary(tasks).ifEmpty { str(R.string.widget_net_zagruzok) }

        private fun activity(ctx: Context, code: Int, intent: Intent) = PendingIntent.getActivity(
            ctx, code, intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        /** Нажатие на виджет — разрешённый способ запустить фоновую службу загрузок. */
        private fun service(ctx: Context, code: Int, action: String): PendingIntent {
            val i = Intent(ctx, DownloadService::class.java).setAction(action)
            val flags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) PendingIntent.getForegroundService(ctx, code, i, flags)
            else PendingIntent.getService(ctx, code, i, flags)
        }

        private fun openDownloads(ctx: Context) = activity(ctx, 43,
            Intent(ctx, MainActivity::class.java).putExtra(MainActivity.EXTRA_OPEN_DOWNLOADS, true))

        fun render(ctx: Context, mgr: AppWidgetManager = AppWidgetManager.getInstance(ctx), ids: IntArray? = null) {
            val all = ids ?: runCatching { mgr.getAppWidgetIds(ComponentName(ctx, GrabbitWidget::class.java)) }.getOrNull() ?: return
            if (all.isEmpty()) return
            val tasks = DownloadRepo.tasks.value
            val t = pick(tasks)
            val v = RemoteViews(ctx.packageName, R.layout.widget_grabbit)
            v.setTextViewText(R.id.widgetSummary, summary(tasks))

            if (t == null) {
                v.setTextViewText(R.id.widgetTitle, str(R.string.widget_net_zagruzok))
                v.setTextViewText(R.id.widgetSub, str(R.string.widget_podskazka))
                v.setViewVisibility(R.id.widgetProgress, View.GONE)
                v.setViewVisibility(R.id.widgetAction, View.GONE)
                v.setImageViewResource(R.id.widgetThumb, R.mipmap.ic_launcher)
                v.setOnClickPendingIntent(R.id.widgetNow, activity(ctx, 41,
                    Intent(ctx, MainActivity::class.java).putExtra(MainActivity.EXTRA_PASTE, true)))
            } else {
                v.setTextViewText(R.id.widgetTitle, t.title)
                val pct = t.progress.toInt().coerceIn(0, 100)
                val sub = when (t.status) {
                    Status.RUNNING -> listOf(
                        "$pct%",
                        DownloadService.speedText(t.speedBps).ifEmpty { null },
                        DownloadService.etaText(t.eta).ifEmpty { null }?.let { "~$it" },
                    ).filterNotNull().joinToString(" · ").let { if (t.stage == Stage.VIDEO || t.stage == Stage.AUDIO) it else t.message }
                    Status.QUEUED -> t.message.takeIf { it.isNotBlank() && t.wait != Wait.QUEUE } ?: str(R.string.widget_v_ocheredi_zhdet)
                    Status.PAUSED -> str(R.string.widget_na_pauze, "$pct%")
                    else -> str(R.string.widget_posledneye, listOfNotNull(t.platform, t.fileSize.takeIf { it > 0 }?.let { Formats.bytes(it) }).joinToString(" · "))
                }
                v.setTextViewText(R.id.widgetSub, sub)
                val showBar = t.status == Status.RUNNING || t.status == Status.PAUSED
                v.setViewVisibility(R.id.widgetProgress, if (showBar) View.VISIBLE else View.GONE)
                if (showBar) v.setProgressBar(R.id.widgetProgress, 100, pct, t.status == Status.RUNNING && pct == 0)
                val thumb = thumbBitmap(ctx, t)
                if (thumb != null) v.setImageViewBitmap(R.id.widgetThumb, thumb) else v.setImageViewResource(R.id.widgetThumb, R.mipmap.ic_launcher)

                // круглая кнопка: пауза / продолжить / смотреть
                v.setViewVisibility(R.id.widgetAction, View.VISIBLE)
                when (t.status) {
                    Status.RUNNING, Status.QUEUED -> {
                        v.setImageViewResource(R.id.widgetAction, R.drawable.ic_pause)
                        v.setOnClickPendingIntent(R.id.widgetAction, service(ctx, 44, DownloadService.ACTION_PAUSE_ALL))
                    }
                    Status.PAUSED -> {
                        v.setImageViewResource(R.id.widgetAction, R.drawable.ic_play)
                        v.setOnClickPendingIntent(R.id.widgetAction, service(ctx, 45, DownloadService.ACTION_RESUME_ALL))
                    }
                    else -> {
                        val uri = t.resultUri
                        if (uri == null) v.setViewVisibility(R.id.widgetAction, View.GONE)
                        else {
                            v.setImageViewResource(R.id.widgetAction, R.drawable.ic_play)
                            v.setOnClickPendingIntent(R.id.widgetAction, PendingIntent.getActivity(
                                ctx, 46,
                                Intent(Intent.ACTION_VIEW).setDataAndType(Uri.parse(uri), t.mime ?: "video/*")
                                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK),
                                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
                            ))
                        }
                    }
                }
                v.setOnClickPendingIntent(R.id.widgetNow, openDownloads(ctx))
            }

            v.setOnClickPendingIntent(R.id.widgetPaste, activity(ctx, 41,
                Intent(ctx, MainActivity::class.java).putExtra(MainActivity.EXTRA_PASTE, true)))
            v.setOnClickPendingIntent(R.id.widgetBrowser, activity(ctx, 42, Intent(ctx, BrowserActivity::class.java)))
            v.setOnClickPendingIntent(R.id.widgetDownloads, openDownloads(ctx))
            runCatching { mgr.updateAppWidget(all, v) }
        }

        // ---------- Обложка: уменьшенная, со скруглёнными углами (RemoteViews не умеет скруглять сам) ----------

        private var thumbKey: String? = null
        private var thumbCache: Bitmap? = null

        @Synchronized
        private fun thumbBitmap(ctx: Context, t: DownloadTask): Bitmap? {
            val f = ThumbCache.file(t.id)?.takeIf { it.length() > 0 } ?: return null
            val key = f.absolutePath + f.lastModified()
            if (key == thumbKey) return thumbCache
            val bmp = runCatching {
                val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeFile(f.absolutePath, o)
                var s = 1
                while (o.outWidth / (s * 2) >= 240) s *= 2
                val src = BitmapFactory.decodeFile(f.absolutePath, BitmapFactory.Options().apply { inSampleSize = s }) ?: return null
                // радиус ~10dp при ширине превью 72dp — в пикселях картинки
                rounded(src, src.width * 10f / 72f)
            }.getOrNull()
            thumbKey = key
            thumbCache = bmp
            return bmp
        }

        private fun rounded(src: Bitmap, radius: Float): Bitmap {
            val out = Bitmap.createBitmap(src.width, src.height, Bitmap.Config.ARGB_8888)
            val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { shader = BitmapShader(src, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP) }
            Canvas(out).drawRoundRect(RectF(0f, 0f, src.width.toFloat(), src.height.toFloat()), radius, radius, p)
            if (out !== src) src.recycle()
            return out
        }

        /** Отпечаток того, что видно на виджете: обновляем только когда он меняется. */
        private fun key(tasks: List<DownloadTask>): String {
            val t = pick(tasks)
            return summary(tasks) + "|" + (t?.let { "${it.id}:${it.status}:${it.stage}:${it.progress.toInt()}:${it.speedBps / 204_800}:${it.title}" } ?: "-")
        }

        /**
         * Обновляет виджет при изменениях очереди не чаще раза в секунду (U3). sample, а не debounce:
         * во время загрузки ключ меняется чаще раза в секунду, и debounce не пропускал бы ничего.
         */
        @OptIn(FlowPreview::class)
        fun observe(ctx: Context, scope: CoroutineScope) {
            val app = ctx.applicationContext
            scope.launch {
                DownloadRepo.tasks.map { key(it) }.distinctUntilChanged().sample(1000).collect { render(app) }
            }
        }
    }
}
