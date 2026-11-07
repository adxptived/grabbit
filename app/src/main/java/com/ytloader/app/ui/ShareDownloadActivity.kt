package com.ytloader.app.ui

import com.ytloader.app.str

import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.ytloader.app.AppLog
import com.ytloader.app.DownloadRepo
import com.ytloader.app.DownloadService
import com.ytloader.app.DownloadTask
import com.ytloader.app.Formats
import com.ytloader.app.Links
import com.ytloader.app.Prefs
import com.ytloader.app.R
import com.ytloader.app.Recents

/**
 * «Поделиться → Скачать сразу»: ссылка встаёт в очередь в качестве по умолчанию,
 * приложение не открывается — остаётся только короткое сообщение.
 */
class ShareDownloadActivity : AppCompatActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val text = when (intent?.action) {
            Intent.ACTION_SEND -> intent.getStringExtra(Intent.EXTRA_TEXT).orEmpty()
            Intent.ACTION_VIEW -> intent.dataString.orEmpty()
            else -> ""
        }
        val urls = Links.urls(text)
        if (urls.isEmpty()) {
            Toast.makeText(this, str(R.string.share_net_ssylki), Toast.LENGTH_SHORT).show()
            finish()
            return
        }
        val presets = Formats.presets()
        val audio = Prefs.defaultQuality == "audio" || Prefs.startMode == "audio"
        val o = if (audio) presets.first { it.audioOnly } else presets[Formats.defaultIndex(presets)]
        val tasks = urls.filter { u -> DownloadRepo.tasks.value.none { it.url == u && it.isActive } }.map { u ->
            DownloadTask(
                url = u, title = u, thumbnail = null, platform = Links.platform(u),
                quality = if (o.audioOnly) str(R.string.home_zvuk, Prefs.audioFormat.uppercase()) else o.label,
                selector = o.selector, audioOnly = o.audioOnly,
            )
        }
        if (tasks.isEmpty()) {
            Toast.makeText(this, str(R.string.home_eto_video_uzhe_skachivaetsya), Toast.LENGTH_SHORT).show()
        } else {
            DownloadRepo.add(tasks)
            com.ytloader.app.TitleFiller.fill(tasks)
            urls.forEach { Recents.addLink(it, null) }
            runCatching { DownloadService.start(this) }.onFailure { AppLog.e("Share", "Не удалось запустить загрузку", it) }
            Toast.makeText(this, str(R.string.share_skachivayu, tasks.size, o.label), Toast.LENGTH_SHORT).show()
        }
        finish()
    }
}
