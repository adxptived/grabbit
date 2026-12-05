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
import com.ytloader.app.TitleFiller

/**
 * «Поделиться → Скачать сразу»: ссылка встаёт в очередь в качестве по умолчанию,
 * приложение не открывается — остаётся только короткое сообщение.
 * S-08: экспортированное действие ограничено числом ссылок и частотой, статус — честный.
 */
class ShareDownloadActivity : AppCompatActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val now = System.currentTimeMillis()
        if (now - Prefs.lastShareAt < MIN_INTERVAL_MS) {
            Toast.makeText(this, str(R.string.audit_share_rate), Toast.LENGTH_SHORT).show()
            finish()
            return
        }
        Prefs.lastShareAt = now
        val text = when (intent?.action) {
            Intent.ACTION_SEND -> intent.getStringExtra(Intent.EXTRA_TEXT).orEmpty()
            Intent.ACTION_VIEW -> intent.dataString.orEmpty()
            else -> ""
        }
        val all = Links.urls(text)
        val urls = Links.shareUrls(text)
        if (urls.isEmpty()) {
            Toast.makeText(this, str(R.string.share_net_ssylki), Toast.LENGTH_SHORT).show()
            finish()
            return
        }
        if (all.size > urls.size) {
            Toast.makeText(this, str(R.string.audit_share_limit, Links.MAX_SHARE_LINKS, urls.size), Toast.LENGTH_LONG).show()
        }
        val presets = Formats.presets()
        val audio = Prefs.defaultQuality == "audio" || Prefs.startMode == "audio"
        val o = if (audio) presets.first { it.audioOnly } else presets[Formats.defaultIndex(presets)]
        val tasks = urls.map { u ->
            DownloadTask(
                url = u, title = u, thumbnail = null, platform = Links.platform(u),
                quality = if (o.audioOnly) str(R.string.home_zvuk, Prefs.audioFormat.uppercase()) else o.label,
                selector = o.selector, audioOnly = o.audioOnly,
            )
        }
        val added = DownloadRepo.add(tasks)
        if (added.added.isEmpty()) {
            Toast.makeText(this, str(R.string.audit_already_queued_share, added.skipped.size), Toast.LENGTH_SHORT).show()
            finish()
            return
        }
        TitleFiller.fill(added.added)
        urls.forEach { Recents.addLink(it, null) }
        val started = runCatching { DownloadService.start(this) }
        started.onFailure { AppLog.e("Share", "Не удалось запустить загрузку", it) }
        // «Скачиваю» — только если служба действительно стартовала
        val msg = if (started.isSuccess) str(R.string.share_skachivayu, added.added.size, o.label)
        else str(R.string.audit_open_to_continue)
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
        finish()
    }

    private companion object {
        /** S-08: не чаще одного раза в несколько секунд — защита от потока ссылок от чужого приложения. */
        const val MIN_INTERVAL_MS = 3_000L
    }
}
