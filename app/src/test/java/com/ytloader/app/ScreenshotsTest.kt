package com.ytloader.app

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.Shader
import android.os.Looper
import android.view.View
import com.ytloader.app.ui.MainActivity
import com.ytloader.app.ui.MainViewModel
import com.ytloader.app.ui.askLocalAction
import com.ytloader.app.ui.askSubtitles
import com.ytloader.app.ui.openTab
import com.ytloader.app.ui.render
import com.ytloader.app.ui.showClipboardSuggestion
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assume
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowStatFs
import java.io.File
import java.time.Duration

/**
 * Снимки экранов для проверки интерфейса без телефона:
 * GRABBIT_SHOTS=/папка ./gradlew :app:testDebugUnitTest --tests '*ScreenshotsTest*'.
 * Как на телефоне: тёмная тема (основной стиль — тёмное стекло), движок готов, места хватает,
 * у видео есть превью. Без переменной окружения тесты пропускаются (в CI не запускаются).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w393dp-h852dp-port-night-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ScreenshotsTest {
    private val out = System.getenv("GRABBIT_SHOTS")?.let { File(it) }
    private var thumb = ""
    private lateinit var thumbBmp: Bitmap
    private lateinit var mainThumbBmp: Bitmap

    @Before fun prep() {
        Assume.assumeTrue("GRABBIT_SHOTS не задан", out != null)
        out!!.mkdirs()
        java.util.Locale.setDefault(java.util.Locale.ENGLISH)
        val app = RuntimeEnvironment.getApplication()
        // ~11 ГБ свободно — без ложного «Мало места»
        listOf(app.cacheDir, app.filesDir).forEach { ShadowStatFs.registerStats(it, 8_000_000, 3_000_000, 3_000_000) }
        thumb = makeThumb(File(app.cacheDir, "shot-thumb.jpg"))
        mainThumbBmp = roundedTop(thumbBmp, 28f * app.resources.displayMetrics.density)
        Prefs.swipeHintShown = true
        engineReady()
    }

    /** Движок в тесте не запускается — показываем, как будто yt-dlp готов. */
    @Suppress("UNCHECKED_CAST")
    private fun engineReady() {
        val f = Engine::class.java.getDeclaredField("_state").apply { isAccessible = true }
        (f.get(null) as MutableStateFlow<Engine.State>).value = Engine.State.Ready("2025.10.22")
    }

    /** Цветное «превью» вместо картинки из сети. */
    private fun makeThumb(f: File): String {
        val bmp = Bitmap.createBitmap(640, 360, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        c.drawRect(0f, 0f, 640f, 360f, Paint().apply {
            shader = LinearGradient(0f, 0f, 640f, 360f, Color.parseColor("#2B1B6B"), Color.parseColor("#D9466F"), Shader.TileMode.CLAMP)
        })
        listOf(Triple(140f, 120f, "#FFB347"), Triple(470f, 230f, "#46C2D9"), Triple(330f, 60f, "#9C6BFF")).forEach { (x, y, col) ->
            c.drawCircle(x, y, 170f, Paint(Paint.ANTI_ALIAS_FLAG).apply {
                shader = RadialGradient(x, y, 170f, Color.parseColor(col), Color.TRANSPARENT, Shader.TileMode.CLAMP)
            })
        }
        thumbBmp = bmp
        f.outputStream().use { bmp.compress(Bitmap.CompressFormat.JPEG, 92, it) }
        return "file://" + f.absolutePath
    }

    private fun idle() {
        repeat(8) {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(400))
            Thread.sleep(100)   // фоновые потоки: сравнение списков, загрузка превью
        }
    }

    /** Анимации появления списков (layoutAnimation) идут по времени отрисовки окна, которого в тесте нет. */
    private fun stopViewAnimations(v: View) {
        v.clearAnimation()
        if (v is android.view.ViewGroup) {
            // null нельзя: ViewGroup спрашивает у контроллера isDone() — ставим мгновенную анимацию
            if (v.layoutAnimation != null) v.layoutAnimation = android.view.animation.LayoutAnimationController(
                android.view.animation.AlphaAnimation(1f, 1f).apply { duration = 0 }, 0f)
            for (i in 0 until v.childCount) stopViewAnimations(v.getChildAt(i))
        }
    }

    private fun save(v: View, name: String) {
        engineReady(); idle()
        stopViewAnimations(v)
        roundCards(v)
        applyThumbs(v)
        releaseVersion(v)
        val bmp = Bitmap.createBitmap(v.width.coerceAtLeast(1), v.height.coerceAtLeast(1), Bitmap.Config.ARGB_8888)
        v.draw(Canvas(bmp))
        File(out, "$name.png").outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    /** Coil в Robolectric не успевает/не умеет грузить file:// — ставим превью напрямую перед снимком. */
    private fun applyThumbs(v: View) {
        if (v is android.widget.ImageView && (v.id == R.id.thumb || v.id == R.id.miniThumb)) {
            val main = v.id == R.id.thumb && inside(v, R.id.infoCard)
            if (main) v.background = null
            v.setImageBitmap(if (main) mainThumbBmp else thumbBmp)
            v.scaleType = android.widget.ImageView.ScaleType.CENTER_CROP
        }
        if (v is android.view.ViewGroup) for (i in 0 until v.childCount) applyThumbs(v.getChildAt(i))
    }

    /** В снимках показываем версию релиза, без суффикса debug-сборки. */
    private fun releaseVersion(v: View) {
        if (v is android.widget.TextView && v.id == R.id.headerSubtitle) v.text = "v6.0"
        if (v is android.view.ViewGroup) for (i in 0 until v.childCount) releaseVersion(v.getChildAt(i))
    }

    private fun inside(v: View, id: Int): Boolean {
        var p = v.parent
        while (p is View) {
            if (p.id == id) return true
            p = p.parent
        }
        return false
    }

    /** Превью карточки видео: верхние углы скруглены как у карточки, нижние остаются прямыми. */
    private fun roundedTop(src: Bitmap, radius: Float): Bitmap {
        val out = Bitmap.createBitmap(src.width, src.height, Bitmap.Config.ARGB_8888)
        val c = Canvas(out)
        val path = android.graphics.Path().apply {
            addRoundRect(
                android.graphics.RectF(0f, 0f, src.width.toFloat(), src.height.toFloat()),
                floatArrayOf(radius, radius, radius, radius, 0f, 0f, 0f, 0f),
                android.graphics.Path.Direction.CW,
            )
        }
        c.clipPath(path)
        c.drawBitmap(src, 0f, 0f, null)
        return out
    }

    /**
     * Robolectric не обрезает фон ребёнка по скруглению MaterialCardView: градиент панели
     * рисуется с квадратными верхними углами, хотя на телефоне карточка их скругляет.
     * Для снимка перекрашиваем фон в такой же градиент, но со скруглением карточки.
     */
    private fun roundCards(v: View) {
        if (v is com.google.android.material.card.MaterialCardView) {
            v.clipToOutline = true
            v.invalidateOutline()
            if (v.id == R.id.statusPanel) {
                v.getChildAt(0)?.let { child ->
                    val gd = android.graphics.drawable.GradientDrawable(
                        android.graphics.drawable.GradientDrawable.Orientation.TOP_BOTTOM,
                        intArrayOf(
                            androidx.core.content.ContextCompat.getColor(v.context, R.color.hero_start),
                            androidx.core.content.ContextCompat.getColor(v.context, R.color.hero_end),
                        ),
                    )
                    gd.cornerRadius = v.radius
                    child.background = gd
                }
            }
        }
        if (v is android.view.ViewGroup) for (i in 0 until v.childCount) roundCards(v.getChildAt(i))
    }

    private fun shot(a: Activity, name: String) = save(a.window.decorView, name)

    private fun video() = MediaInfo(
        url = "https://www.youtube.com/watch?v=dQw4w9WgXcQ", title = "Rick Astley — Never Gonna Give You Up (Official Video)",
        uploader = "Rick Astley", thumbnail = thumb, duration = 213, views = 1_600_000_000, uploadDate = "20091025",
        platform = "YouTube", isLive = false, isPlaylist = false, entries = emptyList(),
        formats = listOf(
            VideoFormat(2160, 30, "vp09.00.50.08", "none", "webm", 900L shl 20),
            VideoFormat(1080, 30, "avc1.640028", "none", "mp4", 120L shl 20),
            VideoFormat(720, 30, "avc1.4d401f", "none", "mp4", 60L shl 20),
            VideoFormat(480, 30, "avc1.4d401e", "none", "mp4", 30L shl 20),
            VideoFormat(360, 30, "avc1.4d401e", "none", "mp4", 18L shl 20),
        ),
        audioSize = 3L shl 20,
    )

    private fun playlist() = video().copy(
        title = "Example Series, Season 1", isPlaylist = true, formats = emptyList(),
        entries = (1..12).map { Entry("https://youtu.be/x$it", "Episode $it: a very long episode title number $it", thumb, 1500L + it * 60, checked = it <= 9) },
    )

    // ---------- 5.15: файлы, картинки, субтитры ----------

    private fun fileCard(): MediaInfo {
        val url = "https://files.example.com/reports/annual-2025.zip"
        return MediaInfo(
            url = url, title = "Annual Report 2025.zip", uploader = "files.example.com", thumbnail = null, duration = 0, views = 0,
            uploadDate = null, platform = Links.platform(url), isLive = false, isPlaylist = false, entries = emptyList(),
            formats = emptyList(), audioSize = 0,
            file = RemoteFile(url, "Annual Report 2025.zip", "application/zip", 245L shl 20, true, FileKind.FILE),
        )
    }

    private fun imageCard() = fileCard().copy(
        url = "https://www.pinterest.com/pin/123/", title = "Cozy Scandinavian Kitchen", uploader = "pinterest.com",
        thumbnail = thumb, images = true, platform = "Pinterest",
        file = RemoteFile("https://i.pinimg.com/originals/a/b/c.jpg", "c.jpg", "image/jpeg", 2_400_000, true, FileKind.FILE),
    )

    private fun imagesCard() = fileCard().copy(
        url = "https://example.com/post/42", title = "Conference Photo Report", uploader = "example.com", thumbnail = thumb,
        images = true, isPlaylist = true, file = null,
        entries = (1..6).map { Entry("https://example.com/img/$it.jpg", str(R.string.img_entry), thumb, 0, checked = it <= 4, episodeNo = it) },
    )

    private fun videoWithSubs() = video().copy(
        subtitles = listOf(SubTrack("en", "English", false), SubTrack("en-orig", "English – automatic", true),
            SubTrack("ru", "Russian – auto-translated", true)),
    )

    private fun fileTasks(): List<DownloadTask> {
        val now = System.currentTimeMillis()
        fun t(id: String, title: String, st: Status, job: String, quality: String, stage: Stage = Stage.WAITING) = DownloadTask(
            id = "shot-f-$id", url = "https://example.com/$id", title = title, thumbnail = null, platform = "Site",
            quality = quality, selector = "", audioOnly = false, status = st, stage = stage, job = job,
            createdAt = now - id.length * 60_000L, startedAt = now - 60_000,
        )
        return listOf(
            t("zip", "Annual Report 2025.zip", Status.RUNNING, "file", "Archive · ZIP", Stage.VIDEO).copy(
                progress = 37f, partProgress = 37f, total = 245L shl 20, downloaded = 91L shl 20, speedBps = 6_200_000, eta = 25,
                connections = 4, message = "Downloading file"),
            t("apk", "app-release.apk", Status.RUNNING, "file", "App · APK", Stage.VIDEO).copy(
                downloaded = 12L shl 20, speedBps = 1_800_000, message = "Downloading file"),
            t("cmp", "Vacation 2025 (720p)", Status.RUNNING, "compress", "Compressing · 720p", Stage.POSTPROCESS).copy(
                url = "file:///x/a.mp4", platform = "Phone", progress = 54f, partProgress = 54f, message = "Compressing video to 720p…"),
            t("srt", "Rick Astley — Never Gonna Give You Up", Status.DONE, "subs", "Subtitles · English", Stage.FINISHED).copy(
                progress = 100f, fileSize = 4_200, finishedAt = now - 600_000, savedPath = "Download/Grabbit/Rick.en.srt", resultUri = "content://x/3"),
            t("mp3", "Meeting recording", Status.DONE, "mp3", "MP3", Stage.FINISHED).copy(
                url = "file:///x/b.m4a", platform = "Phone", audioOnly = true, progress = 100f, fileSize = 8L shl 20,
                finishedAt = now - 900_000, savedPath = "Download/Grabbit/Meeting recording.mp3", resultUri = "content://x/4", mime = "audio/mpeg"),
            t("pdf", "Manual.pdf", Status.ERROR, "file", "Document · PDF").copy(
                message = "File not found: it was deleted or the link expired", error = "HTTP Error 404: Not Found"),
        )
    }

    private fun tasks(): List<DownloadTask> {
        val now = System.currentTimeMillis()
        fun t(id: String, title: String, st: Status, stage: Stage = Stage.WAITING, p: Float = 0f) = DownloadTask(
            id = "shot-$id", url = "https://youtu.be/$id", title = title, thumbnail = thumb, platform = "YouTube",
            quality = "1080p", selector = "b", audioOnly = false, status = st, stage = stage, progress = p, partProgress = p,
            createdAt = now - id.length * 60_000L, startedAt = now - 60_000,
        )
        return listOf(
            t("run", "How Neural Networks Work – Lecture", Status.RUNNING, Stage.VIDEO, 42f).copy(
                parts = 2, part = 1, total = 180L shl 20, downloaded = 75L shl 20, speedBps = 4_500_000, eta = 25, message = "Downloading video"),
            t("q", "Podcast: Episode 120", Status.QUEUED).copy(message = "Queued"),
            t("wifi", "Long 4K Movie", Status.QUEUED).copy(message = "Waiting for Wi-Fi", wait = Wait.WAIT_WIFI),
            t("pause", "Music Video", Status.PAUSED, Stage.VIDEO, 63f).copy(message = "Paused"),
            t("err", "Private video", Status.ERROR).copy(message = "Sign in to YouTube: confirm you are not a bot",
                error = "ERROR: [youtube] x: Sign in to confirm you’re not a bot"),
            t("done", "Rick Astley — Never Gonna Give You Up", Status.DONE, Stage.FINISHED, 100f).copy(
                fileSize = 125L shl 20, finishedAt = now - 3_600_000, startedAt = now - 3_700_000,
                savedPath = "Download/Grabbit/Rick.mp4", resultUri = "content://x/1"),
            t("done2", "Yesterday’s video", Status.DONE, Stage.FINISHED, 100f).copy(
                fileSize = 40L shl 20, finishedAt = now - 26 * 3_600_000L, createdAt = now - 27 * 3_600_000L, startedAt = now - 27 * 3_600_000L,
                savedPath = "Download/Grabbit/Old.mp4", resultUri = "content://x/2"),
        )
    }

    private fun main(block: (MainActivity) -> Unit) =
        Robolectric.buildActivity(MainActivity::class.java).setup().use { c -> block(c.get()) }

    private fun withTasks(block: () -> Unit) {
        val list = tasks()
        DownloadRepo.add(list)
        try { block() } finally { list.forEach { DownloadRepo.remove(it.id) } }
    }

    private fun sheet(a: MainActivity, id: String, name: String) {
        val s = com.ytloader.app.ui.TaskSheet.newInstance(id)
        s.show(a.supportFragmentManager, name)
        idle()
        s.dialog?.window?.decorView?.let { save(it, name) }
        s.dismiss(); idle()
    }

    @Test fun home() = main { shot(it, "01-home") }

    @Test fun clipboardBanner() = main { a ->
        a.showClipboardSuggestion("https://youtu.be/xrMsXAAIHEw")
        shot(a, "27-clipboard-banner")
    }

    @Test fun videoCard() = main { a -> a.render(MainViewModel.Screen.Loaded(video())); shot(a, "02-video") }

    @Test fun playlistCard() = main { a -> a.render(MainViewModel.Screen.Loaded(playlist())); shot(a, "03-playlist") }

    @Test fun downloads() = withTasks { main { a -> a.openTab(R.id.nav_downloads); shot(a, "04-downloads") } }

    @Test fun downloadsHistory() = withTasks {
        main { a ->
            a.openTab(R.id.nav_downloads); idle()
            a.findViewById<androidx.recyclerview.widget.RecyclerView>(R.id.tasksList).scrollToPosition(6)
            shot(a, "12-downloads-history")
        }
    }

    @Test fun sheets() = withTasks {
        main { a ->
            a.openTab(R.id.nav_downloads)
            sheet(a, "shot-run", "05-sheet-running")
            sheet(a, "shot-err", "06-sheet-error")
        }
    }

    @Test @Config(fontScale = 2.0f, qualifiers = "w360dp-h780dp-port-night-xhdpi") fun bigFont() =
        main { a -> a.render(MainViewModel.Screen.Loaded(video())); shot(a, "07-video-bigfont") }

    @Test fun settings() = Robolectric.buildActivity(com.ytloader.app.ui.SettingsActivity::class.java).setup().use { c -> shot(c.get(), "08-settings") }

    @Test @Config(qualifiers = "w393dp-h852dp-port-notnight-xhdpi") fun homeLight() = main { shot(it, "09-home-light") }

    @Test @Config(qualifiers = "w393dp-h852dp-port-notnight-xhdpi") fun videoLight() =
        main { a -> a.render(MainViewModel.Screen.Loaded(video())); shot(a, "10-video-light") }

    @Test @Config(qualifiers = "w393dp-h852dp-port-notnight-xhdpi") fun downloadsLight() =
        withTasks { main { a -> a.openTab(R.id.nav_downloads); shot(a, "11-downloads-light") } }

    /** Стартовый экран с «Недавними» и мини-панелью идущей загрузки. */
    @Test fun homeActive() = withTasks {
        Recents.addSearch("lofi hip hop")
        Recents.addLink("https://youtu.be/abc", "How Neural Networks Work – Lecture")
        try { main { shot(it, "13-home-active") } } finally { Recents.clear() }
    }

    @Test @Config(fontScale = 2.0f, qualifiers = "w360dp-h780dp-port-night-xhdpi") fun homeBigFont() =
        main { shot(it, "14-home-bigfont") }

    @Test @Config(qualifiers = "w393dp-h852dp-port-notnight-xhdpi") fun sheetsLight() = withTasks {
        main { a ->
            a.openTab(R.id.nav_downloads)
            sheet(a, "shot-run", "15-sheet-running-light")
        }
    }

    @Test fun fileCardShot() = main { a -> a.render(MainViewModel.Screen.Loaded(fileCard())); shot(a, "16-file") }

    @Test fun imageCardShot() = main { a -> a.render(MainViewModel.Screen.Loaded(imageCard())); shot(a, "17-image") }

    @Test fun imagesCardShot() = main { a -> a.render(MainViewModel.Screen.Loaded(imagesCard())); shot(a, "18-images") }

    @Test fun videoSubsShot() = main { a ->
        a.render(MainViewModel.Screen.Loaded(videoWithSubs())); shot(a, "19-video-subs")
        a.askSubtitles(); idle()
        org.robolectric.shadows.ShadowDialog.getLatestDialog()?.window?.decorView?.let { save(it, "20-subs-dialog") }
    }

    @Test fun filesDownloads() {
        val list = fileTasks()
        DownloadRepo.add(list)
        try {
            main { a ->
                a.openTab(R.id.nav_downloads); shot(a, "21-downloads-files")
                sheet(a, "shot-f-zip", "24-sheet-file")
                sheet(a, "shot-f-apk", "25-sheet-file-nosize")
                a.findViewById<androidx.recyclerview.widget.RecyclerView>(R.id.tasksList).scrollToPosition(5)
                shot(a, "26-downloads-files-done")
                a.askLocalAction(listOf(LocalFiles.Item(android.net.Uri.parse("content://x/v1"), "Vacation 2025.mp4", false, 300L shl 20)))
                idle()
                org.robolectric.shadows.ShadowDialog.getLatestDialog()?.window?.decorView?.let { save(it, "22-local-dialog") }
            }
        } finally { list.forEach { DownloadRepo.remove(it.id) } }
    }

    @Test @Config(qualifiers = "w393dp-h852dp-port-notnight-xhdpi") fun fileCardLight() =
        main { a -> a.render(MainViewModel.Screen.Loaded(fileCard())); shot(a, "23-file-light") }
}
