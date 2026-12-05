package com.ytloader.app

import android.content.Intent
import android.os.Looper
import android.view.View
import com.google.android.material.chip.Chip
import com.ytloader.app.ui.BrowserActivity
import com.ytloader.app.ui.MainActivity
import com.ytloader.app.ui.MainViewModel
import com.ytloader.app.ui.SettingsActivity
import com.ytloader.app.ui.TaskSheet
import com.ytloader.app.ui.openTaskDetails
import com.ytloader.app.ui.quickDownload
import com.ytloader.app.ui.render
import com.ytloader.app.ui.selectedOption
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Duration

/**
 * Запуск экранов в Robolectric: ловит падения при старте приложения
 * (разметка, тема, onCreate) — без телефона и эмулятора.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class StartupTest {

    @Test fun bestCanBeQueuedWhileFormatsLoad() {
        val url = "https://www.youtube.com/watch?v=GrabbitTest"
        Robolectric.buildActivity(MainActivity::class.java).setup().use { controller ->
            val activity = controller.get()
            activity.render(MainViewModel.Screen.Loading(url, "GrabbitTest", "Видео"))
            activity.b.quickBest.performClick()
            activity.render(MainViewModel.Screen.Loading(url, "GrabbitTest", "Название получено"))
            check(activity.b.quickBest.isSelected)
            check(activity.b.downloadBtn.isEnabled)
            check(activity.b.laterBtn.isEnabled)
            try {
                activity.b.downloadBtn.performClick()
                val task = DownloadRepo.tasks.value.single { it.url == url }
                check(task.selector == Formats.bestSelector())
                activity.b.downloadBtn.performClick()
                check(DownloadRepo.tasks.value.count { it.url == url } == 1)
            } finally {
                DownloadRepo.tasks.value.filter { it.url == url }.forEach { DownloadRepo.remove(it.id) }
            }
        }
    }

    /** По умолчанию до ответа сайта остаются только три быстрых варианта. */
    @Test fun fullQualityListHiddenByDefault() {
        val url = "https://www.youtube.com/watch?v=GrabbitDefault"
        Robolectric.buildActivity(MainActivity::class.java).setup().use { controller ->
            val activity = controller.get()
            Prefs.presetsWhileLoading = false
            activity.render(MainViewModel.Screen.Loading(url, "GrabbitDefault", "Видео"))
            check(activity.b.qualityGroup.visibility == android.view.View.GONE)
            check(activity.options.map { it.height } == listOf(0, 480, 0))
            check(activity.b.laterBtn.isEnabled)
        }
    }

    /** Пока форматы грузятся, можно выбрать не только «Лучшее», но и конкретное качество. */
    @Test fun presetQualityCanBeQueuedWhileFormatsLoad() {
        val url = "https://www.youtube.com/watch?v=Grabbit1080"
        Robolectric.buildActivity(MainActivity::class.java).setup().use { controller ->
            val activity = controller.get()
            Prefs.presetsWhileLoading = true
            activity.render(MainViewModel.Screen.Loading(url, "Grabbit1080"))
            val index = activity.options.indexOfFirst { !it.audioOnly && it.height == 1080 }
            check(index >= 0) { "1080p нет среди пресетов" }
            (activity.b.qualityGroup.getChildAt(index) as Chip).performClick()
            check(activity.selectedOption()?.height == 1080)
            try {
                activity.b.downloadBtn.performClick()
                val task = DownloadRepo.tasks.value.single { it.url == url }
                check(task.selector == Formats.videoSelector(1080))
                // название ещё не пришло — в очереди пока ссылка, её подменит TitleFiller
                check(task.title == url)
            } finally {
                Prefs.presetsWhileLoading = false
                DownloadRepo.tasks.value.filter { it.url == url }.forEach { DownloadRepo.remove(it.id) }
            }
        }
    }

    /** Выбранное до ответа качество не сбрасывается, когда приходит настоящий список форматов. */
    @Test fun chosenPresetSurvivesFormatsArrival() {
        val url = "https://www.youtube.com/watch?v=Grabbit2160"
        Robolectric.buildActivity(MainActivity::class.java).setup().use { controller ->
            val activity = controller.get()
            Prefs.presetsWhileLoading = true
            try {
                activity.render(MainViewModel.Screen.Loading(url, "Grabbit2160", "Видео"))
                val index = activity.options.indexOfFirst { !it.audioOnly && it.height == 2160 }
                check(index >= 0) { "2160p нет среди пресетов" }
                (activity.b.qualityGroup.getChildAt(index) as Chip).performClick()
                activity.render(MainViewModel.Screen.Loaded(videoInfo(url, listOf(2160, 1080, 720))))
                check(activity.selectedOption()?.height == 2160)
            } finally {
                Prefs.presetsWhileLoading = false
            }
        }
    }

    /** Кнопка в результатах поиска ставит видео в очередь, не открывая карточку. */
    @Test fun searchResultQueuesWithoutCard() {
        val url = "https://www.youtube.com/watch?v=GrabbitSearch"
        Robolectric.buildActivity(MainActivity::class.java).setup().use { controller ->
            val activity = controller.get()
            val entry = Entry(url = url, title = "Из поиска", thumbnail = null, duration = 120)
            try {
                activity.quickDownload(entry)
                val task = DownloadRepo.tasks.value.single { it.url == url }
                check(task.title == "Из поиска")
                val presets = Formats.presets()
                check(task.selector == presets[Formats.defaultIndex(presets)].selector)
            } finally {
                DownloadRepo.tasks.value.filter { it.url == url }.forEach { DownloadRepo.remove(it.id) }
            }
        }
    }

    /** VK/Rutube/Twitch: карточка и кнопка «Скачать» есть сразу, без ожидания yt-dlp. */
    @Test fun otherPlatformShowsCardBeforeInfo() {
        val url = "https://vk.com/video-123_456"
        Robolectric.buildActivity(MainActivity::class.java).setup().use { controller ->
            val activity = controller.get()
            activity.render(MainViewModel.Screen.Loading(url, null))
            check(activity.b.infoCard.visibility == android.view.View.VISIBLE)
            check(activity.b.downloadBtn.isEnabled)
            // обложки у VK до ответа сайта нет — не показываем нерабочую кнопку
            check(activity.b.coverChip.visibility == android.view.View.GONE)
            try {
                activity.b.downloadBtn.performClick()
                val task = DownloadRepo.tasks.value.single { it.url == url }
                check(task.platform == "VK")
            } finally {
                DownloadRepo.tasks.value.filter { it.url == url }.forEach { DownloadRepo.remove(it.id) }
            }
        }
    }

    private fun videoInfo(url: String, heights: List<Int>) = MediaInfo(
        url = url, title = "Тест", uploader = "Автор", thumbnail = null, duration = 60,
        views = 0, uploadDate = null, platform = "YouTube", isLive = false, isPlaylist = false,
        entries = emptyList(),
        formats = heights.map { VideoFormat(it, 30, "avc1.64001f", "none", "mp4", 10_000_000L) },
        audioSize = 2_000_000,
    )

    @Test fun playlistReplacesRootNavigationWithSelectionAction() {
        val playlistUrl = "https://www.youtube.com/playlist?list=GrabbitTest"
        val episode = Entry(url = "https://www.youtube.com/watch?v=GrabbitTest", title = "Episode", thumbnail = null, duration = 60, checked = false)
        Robolectric.buildActivity(MainActivity::class.java).setup().use { controller ->
            val activity = controller.get()
            val b = activity.b
            activity.render(MainViewModel.Screen.Loaded(videoInfo(playlistUrl, emptyList()).copy(isPlaylist = true, entries = listOf(episode))))
            check(b.headerBack.visibility == android.view.View.VISIBLE)
            check(b.navCard.visibility == android.view.View.GONE)
            check(b.navRail.visibility == android.view.View.GONE)
            check(b.quickBest.isSelected)
            check(b.playlistDownloadBtn.visibility == android.view.View.GONE)
            b.selectAllBtn.performClick()
            check(b.playlistDownloadBtn.visibility == android.view.View.VISIBLE)
            b.selectAllBtn.performClick()
            check(b.playlistDownloadBtn.visibility == android.view.View.GONE)
        }
    }

    @Test fun rootTabsRetainBrowserAndQuickQueueRequiresLink() {
        Robolectric.buildActivity(MainActivity::class.java).setup().use { controller ->
            val activity = controller.get()
            val b = activity.b
            b.urlInput.setText("")
            check(!b.quickQueueBtn.isEnabled)
            check(b.fetchRow.visibility == View.GONE)
            b.urlInput.setText("https://www.youtube.com/watch?v=GrabbitTest")
            check(b.quickQueueBtn.isEnabled)
            check(b.fetchRow.visibility == View.VISIBLE)
            check(b.quickQueueBtn.visibility == View.VISIBLE)
            b.navDownloads.performClick()
            check(b.browserBtn.visibility == View.VISIBLE)
            check(b.headerTitle.text.toString() == activity.getString(R.string.dl_zagruzki))
        }
    }

    @Test fun loadedLinkHidesFetchRowAndPhoneDetailsOpensTaskSheet() {
        val url = "https://www.youtube.com/watch?v=GrabbitZeroScroll"
        val task = DownloadTask(
            id = "task-sheet-test",
            url = url,
            title = "Zero Scroll Video",
            thumbnail = null,
            platform = "YouTube",
            quality = "1080p",
            selector = "b",
            audioOnly = false,
            status = Status.CANCELED,
        )
        DownloadRepo.add(listOf(task))
        try {
            Robolectric.buildActivity(MainActivity::class.java).setup().use { controller ->
                val activity = controller.get()
                val b = activity.b
                b.urlInput.setText(url)
                check(b.fetchRow.visibility == View.VISIBLE)
                activity.render(MainViewModel.Screen.Loaded(videoInfo(url, listOf(1080, 720))))
                shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(600))
                check(b.fetchRow.visibility == View.GONE)
                check(b.heroControlsRow.visibility == View.GONE)

                b.urlInput.setText("cats")
                check(b.fetchRow.visibility == View.VISIBLE)
                check(b.quickQueueBtn.visibility == View.GONE)

                activity.openTaskDetails(task.id)
                activity.supportFragmentManager.executePendingTransactions()
                check(activity.supportFragmentManager.findFragmentByTag("task") is TaskSheet)
            }
        } finally {
            DownloadRepo.remove(task.id)
        }
    }

    @Test fun appUpdateBannerAndHeaderDotShowOnIdleAndHideOnLoadedOrDismiss() {
        val rel = AppUpdater.Release(
            version = "9.9",
            notes = "- Fixes",
            apkUrl = "https://github.com/adxptived/grabbit/releases/download/v9.9/Grabbit-9.9-arm64-v8a.apk",
            pageUrl = "https://github.com/adxptived/grabbit/releases/tag/v9.9",
        )
        try {
            Robolectric.buildActivity(MainActivity::class.java).setup().use { controller ->
                val activity = controller.get()
                val b = activity.b
                AppUpdater.setAvailableForTest(rel)
                shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(200))
                val banner = activity.updateBanner()
                check(banner.updateBanner.visibility == View.VISIBLE)
                check(banner.updateBannerTitle.text.toString().contains("9.9"))
                check(b.settingsUpdateDot.visibility == View.VISIBLE)

                activity.render(MainViewModel.Screen.Loaded(videoInfo("https://www.youtube.com/watch?v=GrabbitUpdate", listOf(1080))))
                shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(200))
                check(banner.updateBanner.visibility == View.GONE)
                check(b.settingsUpdateDot.visibility == View.VISIBLE)

                activity.render(MainViewModel.Screen.Idle)
                shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(200))
                check(banner.updateBanner.visibility == View.VISIBLE)

                AppUpdater.dismiss(rel.version)
                shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(200))
                check(banner.updateBanner.visibility == View.GONE)
                check(b.settingsUpdateDot.visibility == View.GONE)
            }
        } finally {
            AppUpdater.setAvailableForTest(null)
            Prefs.skippedVersion = ""
            Prefs.cachedUpdateJson = ""
        }
    }

    @Test fun mainScreenStarts() {
        Robolectric.buildActivity(MainActivity::class.java).setup().use { c ->
            // главный экран создан и показан — ни разметка, ни onCreate не упали
            check(!c.get().isFinishing)
        }
    }

    @Test fun mainScreenWithSharedLink() {
        val i = Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_TEXT, "https://youtu.be/dQw4w9WgXcQ").setType("text/plain")
        Robolectric.buildActivity(MainActivity::class.java, i).setup().close()
    }

    @Test fun settingsStarts() {
        Robolectric.buildActivity(SettingsActivity::class.java).setup().close()
    }

    /** Отчёты: история падений, «уже показано», сбои не вытесняют падения, файл для отправки. */
    @Test fun crashReports() {
        val ctx = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
        CrashReport.init(ctx)
        CrashReport.list().forEach { it.delete() }
        check(!CrashReport.pending())
        CrashReport.record(Thread.currentThread(), IllegalStateException("boom"))
        check(CrashReport.pending())
        CrashReport.dismiss()
        check(!CrashReport.pending())
        Thread.sleep(2)
        repeat(8) { CrashReport.recordNonFatal("тест $it", RuntimeException("x$it")); Thread.sleep(2) }
        // 5 сбоев + 1 падение: сбои не вытеснили падение
        check(CrashReport.count() == 6) { "count=${CrashReport.count()}" }
        val f = CrashReport.buildFile()
        val text = f.readText()
        check("boom" in text && "Grabbit" in text) { text.take(300) }
    }

    @Test fun crashScreenStarts() {
        Robolectric.buildActivity(com.ytloader.app.ui.CrashActivity::class.java).setup().close()
    }

    @Test fun browserStarts() {
        Robolectric.buildActivity(BrowserActivity::class.java).setup().close()
    }
}
