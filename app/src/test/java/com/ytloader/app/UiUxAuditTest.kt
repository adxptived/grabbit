package com.ytloader.app

import android.content.res.Configuration
import android.view.View
import androidx.appcompat.view.ContextThemeWrapper
import androidx.core.content.ContextCompat
import androidx.core.graphics.ColorUtils
import androidx.lifecycle.SavedStateHandle
import com.ytloader.app.ui.BrowserActivity
import com.ytloader.app.ui.CookiesExport
import com.ytloader.app.ui.DownloadsFilter
import com.ytloader.app.ui.LogParser
import com.ytloader.app.ui.LogsActivity
import com.ytloader.app.ui.MainActivity
import com.ytloader.app.ui.MainViewModel
import com.ytloader.app.ui.SettingsActivity
import com.ytloader.app.ui.StepProgressView
import com.ytloader.app.ui.TaskDetailFragment
import com.ytloader.app.ui.TimeParser
import com.ytloader.app.ui.applyFormatFromSheet
import com.ytloader.app.ui.askSchedule
import com.ytloader.app.ui.computeReadableFloorSp
import com.ytloader.app.ui.render
import com.ytloader.app.ui.renderMiniBar
import com.ytloader.app.ui.selectedOption
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.nio.file.Files

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class UiUxAuditTest {

    @Test
    fun savedStatePreservesQualityTrimAndImmutablePlaylistSelection() {
        val handle = SavedStateHandle()
        val vm = MainViewModel(handle)
        val url = "https://www.youtube.com/playlist?list=PLaudit"
        val opt = QualityOption("720p", "MP4 · ~60 MB", Formats.videoSelector(720), audioOnly = false, height = 720, size = 60_000_000L)
        vm.saveQuality(url, opt)
        vm.saveTrim(url, enabled = true, start = "0:10", end = "1:05", precise = true)

        val entry1 = Entry("https://youtu.be/ep1", "Ep 1", null, 120, checked = true, episodeNo = 1)
        val entry2 = Entry("https://youtu.be/ep2", "Ep 2", null, 120, checked = false, episodeNo = 2)
        val info = sampleMediaInfo(url = url, isPlaylist = true, entries = listOf(entry1, entry2))

        assertEquals(setOf(entry1.url), vm.selectedEntries(info))
        val updatedSelection = vm.toggleEntrySelected(info, entry2.url)
        assertEquals(setOf(entry1.url, entry2.url), updatedSelection)
        // Entry instances remain immutable (N-06)
        assertTrue(entry1.checked)
        assertFalse(entry2.checked)

        // Recreate ViewModel from same SavedStateHandle (rotation simulation)
        val recreated = MainViewModel(handle)
        assertEquals(720, recreated.savedQuality(url)?.height)
        assertEquals(true, recreated.savedTrim(url)?.enabled)
        assertEquals("0:10", recreated.savedTrim(url)?.start)
        assertEquals("1:05", recreated.savedTrim(url)?.end)
        assertEquals(true, recreated.savedTrim(url)?.precise)
        assertEquals(setOf(entry1.url, entry2.url), recreated.selectedEntries(info))

        // RefreshingLoaded preserves saved quality selection (U-02)
        val videoUrl = "https://www.youtube.com/watch?v=AuditKeep720"
        Robolectric.buildActivity(MainActivity::class.java).setup().use { c ->
            val a = c.get()
            a.vm.saveQuality(videoUrl, opt)
            a.render(MainViewModel.Screen.Loaded(sampleMediaInfo(videoUrl, formats = listOf(2160, 1080, 720, 480))))
            assertEquals(720, a.selectedOption()?.height)
        }
    }

    @Test
    fun timeParserRejectsInvalidAndOverDurationBounds() {
        assertEquals(65L, (TimeParser.parseStrict("1:05") as TimeParser.Result.Ok).seconds)
        assertEquals(3723L, (TimeParser.parseStrict("1:02:03") as TimeParser.Result.Ok).seconds)
        assertTrue(TimeParser.parseStrict("-5") is TimeParser.Result.Error)
        assertTrue(TimeParser.parseStrict("1:65") is TimeParser.Result.Error)
        assertTrue(TimeParser.parseStrict("1:60:00") is TimeParser.Result.Error)
        assertTrue(TimeParser.parseStrict("") is TimeParser.Result.Error)
        assertTrue(TimeParser.parseStrict("3:00", maxDurationSec = 120L) is TimeParser.Result.Error)

        val inverted = TimeParser.validateRange("1:00", "0:45", 180L)
        assertFalse(inverted.isValid)
        assertNotNull(inverted.endError)

        val valid = TimeParser.validateRange("0:15", "1:30", 180L)
        assertTrue(valid.isValid)
        assertEquals(15L, valid.startSec)
        assertEquals(90L, valid.endSec)
    }

    @Test
    fun liveStreamBlocksSchedulingDialog() {
        val url = "https://www.youtube.com/watch?v=LiveAudit"
        val live = sampleMediaInfo(url = url, isLive = true, liveStatus = "is_live")
        Robolectric.buildActivity(MainActivity::class.java).setup().use { c ->
            val a = c.get()
            a.render(MainViewModel.Screen.Loaded(live))
            assertFalse(a.b.laterBtn.isEnabled)
            a.askSchedule()
            assertNull(a.supportFragmentManager.findFragmentByTag("schedule_picker"))
        }
    }

    @Test
    fun imeVisibleHidesMiniBarEvenWithRunningTask() {
        val running = DownloadTask(
            url = "https://youtu.be/ImeMini",
            title = "Running",
            thumbnail = null,
            platform = "YouTube",
            quality = "1080p",
            selector = "b",
            audioOnly = false,
            status = Status.RUNNING,
            stage = Stage.VIDEO,
        )
        Robolectric.buildActivity(MainActivity::class.java).setup().use { c ->
            val a = c.get()
            a.imeVisible = false
            a.renderMiniBar(listOf(running))
            assertEquals(View.VISIBLE, a.b.miniBar.visibility)

            a.imeVisible = true
            a.renderMiniBar(listOf(running))
            assertEquals(View.GONE, a.b.miniBar.visibility)
        }
    }

    @Test
    fun browserScanGenerationRejectsStaleResults() {
        assertTrue(BrowserActivity.isScanCurrent(5L, 5L))
        assertFalse(BrowserActivity.isScanCurrent(4L, 5L))
    }

    @Test
    fun textFitRespectsLargeFontScaleAndMinFloor() {
        assertEquals(14f, computeReadableFloorSp(baseSp = 14f, fontScale = 2.0f, requestedMinSp = 8f), 0.01f)
        assertEquals(11f, computeReadableFloorSp(baseSp = 14f, fontScale = 1.0f, requestedMinSp = 8f), 0.01f)
        assertEquals(12f, computeReadableFloorSp(baseSp = 14f, fontScale = 1.0f, requestedMinSp = 12f), 0.01f)
    }

    @Test
    fun semanticColorsMeetWcagContrastInLightAndNight() {
        val baseCtx = RuntimeEnvironment.getApplication()
        listOf(Configuration.UI_MODE_NIGHT_NO, Configuration.UI_MODE_NIGHT_YES).forEach { nightFlag ->
            val cfg = Configuration(baseCtx.resources.configuration).apply {
                uiMode = (uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or nightFlag
            }
            val themed = baseCtx.createConfigurationContext(cfg)
            val primary = ContextCompat.getColor(themed, R.color.c_primary)
            val onPrimary = ContextCompat.getColor(themed, R.color.c_on_primary)
            val warning = ContextCompat.getColor(themed, R.color.c_warning)
            val surface = ContextCompat.getColor(themed, R.color.c_surface)
            val card = ContextCompat.getColor(themed, R.color.c_card)

            val primaryRatio = ColorUtils.calculateContrast(onPrimary, primary)
            val warnSurfaceRatio = ColorUtils.calculateContrast(warning, surface)
            val warnCardRatio = ColorUtils.calculateContrast(warning, card)
            assertTrue("primary contrast $primaryRatio < 4.5", primaryRatio >= 4.5)
            assertTrue("warning/surface contrast $warnSurfaceRatio < 4.5", warnSurfaceRatio >= 4.5)
            assertTrue("warning/card contrast $warnCardRatio < 4.5", warnCardRatio >= 4.5)
        }
    }

    @Test
    @Config(qualifiers = "ldrtl")
    fun stepProgressViewRendersInRtlDirection() {
        val ctx = ContextThemeWrapper(RuntimeEnvironment.getApplication(), R.style.AppTheme)
        val view = StepProgressView(ctx).apply {
            layoutDirection = View.LAYOUT_DIRECTION_RTL
            set(listOf("Start", "Video", "Audio", "Save", "Done"), current = 2, fraction = 0.5f, mode = StepProgressView.Mode.RUNNING)
            measure(View.MeasureSpec.makeMeasureSpec(600, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(100, View.MeasureSpec.EXACTLY))
            layout(0, 0, 600, 100)
        }
        val bmp = android.graphics.Bitmap.createBitmap(600, 100, android.graphics.Bitmap.Config.ARGB_8888)
        view.draw(android.graphics.Canvas(bmp))
        assertEquals(View.LAYOUT_DIRECTION_RTL, view.layoutDirection)
    }

    @Test
    fun sponsorBlockRequestBuilderAppliesModeAndCategories() {
        val dir = Files.createTempDirectory("sb-req-").toFile()
        try {
            val cfg = FakeDownloadConfig().apply {
                sponsorBlock = true
                sponsorBlockMode = "mark"
                sponsorBlockCategories = setOf("sponsor", "intro")
            }
            val builder = YtDlpRequestBuilder(AndroidTaskRepository, cfg, FakeEngineRunner())
            val task = DownloadTask(
                url = "https://www.youtube.com/watch?v=dQw4w9WgXcQ",
                title = "Test",
                thumbnail = null,
                platform = "YouTube",
                quality = "1080p",
                selector = "bv*+ba/b",
                audioOnly = false,
            )
            val markSpec = VideoRequestSpec(
                task, dir, useAria = false, conns = 1, infoFile = null,
                client = "", resultFile = File(dir, "r.mp4"), ipv4 = false, proxy = null,
            )
            val markCmd = builder.buildVideo(markSpec).buildCommand().toList()
            val markIdx = markCmd.indexOf("--sponsorblock-mark")
            assertTrue(markIdx >= 0)
            assertEquals("intro,sponsor", markCmd[markIdx + 1])

            cfg.sponsorBlockMode = "remove"
            cfg.sponsorBlockCategories = setOf("sponsor", "selfpromo")
            val remSpec = VideoRequestSpec(
                task, dir, useAria = false, conns = 1, infoFile = null,
                client = "", resultFile = File(dir, "r.mp4"), ipv4 = false, proxy = null,
            )
            val remCmd = builder.buildVideo(remSpec).buildCommand().toList()
            val remIdx = remCmd.indexOf("--sponsorblock-remove")
            assertTrue(remIdx >= 0)
            assertEquals("selfpromo,sponsor", remCmd[remIdx + 1])
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun failedSeasonPlaceholderAndRestrictedEntriesArePreserved() {
        val show = InfoFetcher.parse(
            JSONObject(
                """{"_type":"playlist","title":"Show","entries":[
                {"_type":"url","ie_key":"YoutubeTab","id":"PLs1","title":"Season 1"},
                {"_type":"url","ie_key":"YoutubeTab","id":"PLs2","title":"Season 2"}]}""",
            ),
            "",
        )
        val s1 = InfoFetcher.parse(
            JSONObject("""{"_type":"playlist","title":"S1","entries":[{"_type":"url","ie_key":"Youtube","id":"aaaaaaaaaa1","title":"Ep 1"}]}"""),
            "",
        )
        val merged = InfoFetcher.mergeSeasons(
            show.entries,
            show.entries,
            listOf(s1, null),
            100,
            includeFailedPlaceholders = true,
        )
        assertEquals(2, merged.size)
        assertFalse(merged[0].failedSeason)
        assertTrue(merged[1].failedSeason)
        assertEquals(2, merged[1].seasonNo)

        val restrictedJson = """{"_type":"playlist","title":"Members","entries":[
            {"_type":"url","ie_key":"Youtube","id":"aaaaaaaaaa1","title":"Public Ep"},
            {"_type":"url","ie_key":"Youtube","id":"aaaaaaaaaa2","title":"Members Ep","availability":"subscriber_only"}]}"""
        val parsed = InfoFetcher.parse(JSONObject(restrictedJson), "")
        assertEquals(2, parsed.entries.size)
        assertTrue(parsed.entries[0].checked)
        assertFalse(parsed.entries[1].checked)
        assertEquals("subscriber_only", parsed.entries[1].availability)
    }

    @Test
    fun downloadsFilterSeparatesQueueLibraryAndScheduled() {
        val queued = sampleTask("q", Status.QUEUED)
        val scheduled = sampleTask("s", Status.QUEUED).copy(startAt = System.currentTimeMillis() + 3_600_000L)
        val done = sampleTask("d", Status.DONE).copy(resultUri = "content://downloads/1")
        val all = listOf(queued, scheduled, done)

        val autoQueue = DownloadsFilter.compute(
            all,
            DownloadsFilter.Params(MainViewModel.DL_SECTION_AUTO, R.id.fAll, R.id.kAny, "", "new", false),
        )
        assertEquals(DownloadsFilter.Section.QUEUE, autoQueue.section)
        assertEquals(listOf(queued, scheduled), autoQueue.items)
        assertEquals(1, autoQueue.scheduledCount)

        val schedOnly = DownloadsFilter.compute(
            all,
            DownloadsFilter.Params(MainViewModel.DL_SECTION_QUEUE, R.id.fScheduled, R.id.kAny, "", "new", false),
        )
        assertEquals(listOf(scheduled), schedOnly.items)

        val library = DownloadsFilter.compute(
            all,
            DownloadsFilter.Params(MainViewModel.DL_SECTION_LIBRARY, R.id.fAll, R.id.kAny, "", "new", false),
        )
        assertEquals(DownloadsFilter.Section.LIBRARY, library.section)
        assertEquals(listOf(done), library.items)
    }

    @Test
    fun logParserParsesFiltersAndFormatsVisibleEntries() {
        val raw = """
            03.12 21:00:01.000 I/Queue: Started job
            03.12 21:00:02.000 W/Net: Retry in 2s
            03.12 21:00:03.000 E/Download: BOOM
            java.lang.IllegalStateException: crash
        """.trimIndent()
        val parsed = LogParser.parse(raw)
        assertEquals(3, parsed.size)
        assertTrue(parsed[2].details.contains("IllegalStateException"))

        val warnings = LogParser.filter(parsed, LogParser.LevelFilter.WARN_OR_ERROR, tag = null, query = "")
        assertEquals(2, warnings.size)

        val byTag = LogParser.filter(parsed, LogParser.LevelFilter.ALL, tag = "Download", query = "BOOM")
        assertEquals(1, byTag.size)
        val copied = LogParser.formatVisible(byTag)
        assertTrue(copied.contains("Download"))
        assertFalse(copied.contains("Started job"))
    }

    @Test
    fun cookiesExportListsAndRemovesDomainsSafely() {
        val netscape = """
            # Netscape HTTP Cookie File
            .youtube.com	TRUE	/	TRUE	0	SID	abc
            accounts.google.com	FALSE	/	TRUE	0	LSID	xyz
            .twitch.tv	TRUE	/	TRUE	0	auth	tok
        """.trimIndent()
        val domains = CookiesExport.domains(netscape)
        assertEquals(3, domains.size)
        val afterRemove = CookiesExport.removeDomain(netscape, "youtube.com")
        assertFalse("youtube.com" in afterRemove)
        assertTrue("twitch.tv" in afterRemove)
        assertTrue("accounts.google.com" in afterRemove)
    }

    @Test
    fun settingsEngineCategoryAndLogsActivityStartCleanly() {
        Robolectric.buildActivity(SettingsActivity::class.java).setup().use { c ->
            c.get().showCategory("cat_engine", animate = false)
            assertEquals("cat_engine", c.get().currentCategoryKey)
        }
        Robolectric.buildActivity(LogsActivity::class.java).setup().close()
    }

    @Test
    fun errorCardInflatesCleanlyEvenWithTaskDetailAttached() {
        val postUrl = "https://www.youtube.com/post/Ugkxy65-0e2nqj6PkOtcmT8bz3OTFgDoCD3q"
        Robolectric.buildActivity(MainActivity::class.java).setup().use { c ->
            val a = c.get()
            a.b.urlInput.setText(postUrl)
            a.b.downloadsDetailPane.visibility = View.VISIBLE
            a.supportFragmentManager.beginTransaction()
                .replace(R.id.downloadsDetailPane, TaskDetailFragment.newInstance("missing-task"))
                .commitNow()

            a.render(MainViewModel.Screen.Failed("ERROR: [youtube:tab] post: This channel does not have a X tab"))
            assertEquals(View.VISIBLE, a.errorCard().errorCard.visibility)
            assertEquals(View.VISIBLE, a.errorCard().errBrowser.visibility)
        }
    }

    @Test
    fun customQualityCardShowsForNonPresetFormatAndHidesForPresets() {
        val url = "https://www.youtube.com/watch?v=CustomCardTest"
        val info = sampleMediaInfo(url, formats = listOf(2160, 1080, 720, 480))
        val prevPref = Prefs.presetsWhileLoading
        Prefs.presetsWhileLoading = false
        try {
            Robolectric.buildActivity(MainActivity::class.java).setup().use { c ->
                val a = c.get()
                a.render(MainViewModel.Screen.Loaded(info))
                val opt1080 = Formats.forVideo(info).first { it.height == 1080 }
                a.applyFormatFromSheet(url, opt1080)

                assertEquals(View.VISIBLE, a.b.customQualityCard.visibility)
                assertTrue(a.b.customQualityTitle.text.toString().contains("1080p"))
                assertFalse(a.b.quickBest.isSelected)
                assertFalse(a.b.quickEco.isSelected)
                assertFalse(a.b.quickAudio.isSelected)

                a.b.quickBest.performClick()
                assertTrue(a.b.quickBest.isSelected)
                assertEquals(View.GONE, a.b.customQualityCard.visibility)
            }
        } finally {
            Prefs.presetsWhileLoading = prevPref
        }
    }

    @Test
    fun snackbarAnchorsAboveMiniBarWhenVisible() {
        val running = DownloadTask(
            url = "https://youtu.be/SnackAnchor",
            title = "Running",
            thumbnail = null,
            platform = "YouTube",
            quality = "1080p",
            selector = "b",
            audioOnly = false,
            status = Status.RUNNING,
            stage = Stage.VIDEO,
        )
        Robolectric.buildActivity(MainActivity::class.java).setup().use { c ->
            val a = c.get()
            a.imeVisible = false
            a.renderMiniBar(listOf(running))
            assertTrue(a.currentSnackbarAnchor() === a.b.miniBar)

            a.renderMiniBar(emptyList())
            assertTrue(a.currentSnackbarAnchor() === a.b.navCard)
        }
    }

    private fun sampleTask(id: String, status: Status) = DownloadTask(
        id = id,
        url = "https://youtu.be/$id",
        title = "Title $id",
        thumbnail = null,
        platform = "YouTube",
        quality = "1080p",
        selector = "b",
        audioOnly = false,
        status = status,
    )

    private fun sampleMediaInfo(
        url: String,
        isLive: Boolean = false,
        liveStatus: String? = null,
        isPlaylist: Boolean = false,
        entries: List<Entry> = emptyList(),
        formats: List<Int> = listOf(1080, 720, 480),
    ) = MediaInfo(
        url = url,
        title = "Test",
        uploader = "Author",
        thumbnail = "https://i.ytimg.com/vi/abc/hqdefault.jpg",
        duration = if (isLive) 0L else 180L,
        views = 1000L,
        uploadDate = "20261201",
        platform = "YouTube",
        isLive = isLive,
        isPlaylist = isPlaylist,
        entries = entries,
        formats = formats.map { VideoFormat(it, 30, "avc1.64001f", "none", "mp4", 20_000_000L) },
        audioSize = 2_000_000L,
        liveStatus = liveStatus,
    )
}
