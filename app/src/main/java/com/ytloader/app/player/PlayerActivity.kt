package com.ytloader.app.player

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.annotation.OptIn
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import androidx.media3.ui.PlayerView
import com.google.common.util.concurrent.ListenableFuture
import com.ytloader.app.AppLog

/** Встроенный плеер для скачанных видео и музыки. */
@OptIn(UnstableApi::class)
class PlayerActivity : AppCompatActivity() {

    private lateinit var view: PlayerView
    private var future: ListenableFuture<MediaController>? = null
    private var controller: MediaController? = null
    private val isAudio get() = intent.getStringExtra(EXTRA_MIME)?.startsWith("audio") == true

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        view = PlayerView(this).apply {
            setBackgroundColor(Color.BLACK)
            setShowSubtitleButton(true)
            setShowNextButton(false)
            setShowPreviousButton(false)
            artworkDisplayMode = PlayerView.ARTWORK_DISPLAY_MODE_FIT
            controllerShowTimeoutMs = if (isAudio) 0 else 3000
            controllerHideOnTouch = !isAudio
            setFullscreenButtonClickListener { finish() }
        }
        setContentView(FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            addView(view, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        })
        if (!isAudio) {
            // видео — на весь экран, системные панели появляются жестом
            WindowCompat.setDecorFitsSystemWindows(window, false)
            WindowInsetsControllerCompat(window, view).apply {
                hide(WindowInsetsCompat.Type.systemBars())
                systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            }
        }
    }

    override fun onStart() {
        super.onStart()
        val token = SessionToken(this, ComponentName(this, PlaybackService::class.java))
        val f = MediaController.Builder(this, token).buildAsync()
        future = f
        f.addListener({
            val c = runCatching { f.get() }.getOrElse {
                AppLog.e("Player", "Плеер не запустился", it); finish(); return@addListener
            }
            controller = c
            view.player = c
            val uri = intent.data
            // тот же файл уже играет (вернулись из шторки) — не начинаем заново
            if (uri != null && c.currentMediaItem?.mediaId != uri.toString()) {
                c.setMediaItem(
                    MediaItem.Builder().setUri(uri).setMediaId(uri.toString())
                        .setMediaMetadata(
                            MediaMetadata.Builder()
                                .setTitle(intent.getStringExtra(EXTRA_TITLE))
                                .setArtist(intent.getStringExtra(EXTRA_SUB))
                                .setArtworkUri(intent.getStringExtra(EXTRA_ART)?.let(Uri::parse))
                                .build()
                        ).build()
                )
                c.prepare()
                c.play()
            }
        }, ContextCompat.getMainExecutor(this))
    }

    override fun onStop() {
        // видео без экрана не нужно; музыка продолжает играть в фоне
        if (!isAudio && !isChangingConfigurations) controller?.pause()
        view.player = null
        future?.let { MediaController.releaseFuture(it) }
        future = null
        controller = null
        super.onStop()
    }

    companion object {
        private const val EXTRA_TITLE = "title"
        private const val EXTRA_SUB = "sub"
        private const val EXTRA_MIME = "mime"
        private const val EXTRA_ART = "art"

        fun intent(ctx: Context, uri: Uri, mime: String?, title: String, sub: String?, artwork: String?): Intent =
            Intent(ctx, PlayerActivity::class.java)
                .setData(uri)
                .putExtra(EXTRA_MIME, mime)
                .putExtra(EXTRA_TITLE, title)
                .putExtra(EXTRA_SUB, sub)
                .putExtra(EXTRA_ART, artwork)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
}
