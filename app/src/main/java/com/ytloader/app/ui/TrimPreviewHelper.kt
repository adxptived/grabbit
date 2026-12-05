package com.ytloader.app.ui

import android.content.Context
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Извлечение ключевых кадров начала/конца для диалога обрезки без зависимости Media3 (Фаза 6 P3). */
internal object TrimPreviewHelper {

    suspend fun extractKeyframe(
        ctx: Context,
        uriStr: String,
        timeSec: Long,
        maxWidthPx: Int = 320,
    ): Bitmap? = withContext(Dispatchers.IO) {
        if (uriStr.isBlank()) return@withContext null
        val app = ctx.applicationContext
        val mmr = MediaMetadataRetriever()
        try {
            val uri = Uri.parse(uriStr)
            if (uri.scheme == "file" && !uri.path.isNullOrBlank()) {
                mmr.setDataSource(uri.path)
            } else {
                mmr.setDataSource(app, uri)
            }
            val timeUs = timeSec.coerceAtLeast(0L) * 1_000_000L
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
                mmr.getScaledFrameAtTime(
                    timeUs,
                    MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
                    maxWidthPx,
                    maxWidthPx,
                )
            } else {
                mmr.getFrameAtTime(timeUs, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
            }
        } catch (_: RuntimeException) {
            null
        } finally {
            runCatching { mmr.release() }
        }
    }
}
