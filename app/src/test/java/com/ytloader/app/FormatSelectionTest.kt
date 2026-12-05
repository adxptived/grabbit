package com.ytloader.app

import com.yausername.youtubedl_android.YoutubeDLRequest
import com.ytloader.app.YtErrors.Fix
import com.ytloader.app.ui.CookiesExport
import com.ytloader.app.ui.ThumbPlan
import com.ytloader.app.ui.ThumbPlan.Act
import java.io.File
import java.nio.file.Files
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class FormatSelectionTest {

    @Test fun missingHeightPausesWithAvailableChoicesUnlessBestWasAllowed() {
        val source = info(1080, 720)
        val task = DownloadTask(
            url = source.url, title = "t", thumbnail = null, platform = "Web", quality = "480p",
            selector = "bv[height<=480]+ba", audioOnly = false, status = Status.RUNNING,
            preferredHeight = 480, allowBestFallback = false,
        )
        val paused = Formats.selectQuality(task, source, 480)
        assertEquals(Status.PAUSED, paused.status)
        assertEquals(listOf(1080, 720), paused.availableHeights)
        val best = Formats.selectQuality(task.copy(allowBestFallback = true), source, 480)
        assertEquals(Status.RUNNING, best.status)
        assertTrue(best.selector.contains("height=1080"))
        val nearest = Formats.selectQuality(task, info(1080, 360, 240), 480)
        assertEquals(Status.RUNNING, nearest.status)
        assertTrue(nearest.selector.contains("height=360"))
    }

    @Test fun fallbackChoosesNearestHeightNotAboveRequest() {
        val available = listOf(2160, 1080, 360, 240)
        assertEquals(360, Formats.fallbackHeight(available, 480, false))
        assertEquals(360, Formats.fallbackHeight(available, 480, true))
        assertEquals(1080, Formats.fallbackHeight(available, 1080, false))
        assertNull(Formats.fallbackHeight(available, 144, false))
        assertEquals(2160, Formats.fallbackHeight(available, 144, true))
        assertNull(Formats.fallbackHeight(emptyList(), 480, true))
        assertTrue(Formats.videoSelector(480).split('/').all { "height<=480" in it || "height=480" in it })
    }


    @Test fun fastYoutubeAllowedOnlyWhenSafe() {
        val now = 10L * 24 * 60 * 60 * 1000
        assertTrue(Engine.fastYoutubeAllowed("2026.10.26", "", 0L, now))
        // версия ещё не известна (не было обновления) — библиотека и так требует свежий yt-dlp
        assertTrue(Engine.fastYoutubeAllowed("", "", 0L, now))
        // старый yt-dlp не знает --no-js-runtimes
        assertFalse(Engine.fastYoutubeAllowed("2025.10.22", "", 0L, now))
        // свои клиенты или JS в доп. аргументах — не вмешиваемся
        assertFalse(Engine.fastYoutubeAllowed("2026.10.26", "--extractor-args youtube:player_client=tv", 0L, now))
        assertFalse(Engine.fastYoutubeAllowed("2026.10.26", "--js-runtimes node", 0L, now))
        // недавно была проверка «вы не бот» — пауза, потом снова пробуем
        assertFalse(Engine.fastYoutubeAllowed("2026.10.26", "", now - 30 * 60 * 1000L, now))
        assertTrue(Engine.fastYoutubeAllowed("2026.10.26", "", now - 3 * 60 * 60 * 1000L, now))
    }

    @Test fun fastAnswerIsCheckedAgainstQuickQualities() {
        assertNull(InfoFetcher.fastProblem(info(360, 720, 1080), "", null))
        assertNull(InfoFetcher.fastProblem(info(360, 1080, 2160), "", info(1080, 2160)))
        assertEquals("нет видеоформатов", InfoFetcher.fastProblem(info(), "", null))
        assertTrue(InfoFetcher.fastProblem(info(360), "", info(360, 1080))!!.contains("1080p"))
        assertTrue(InfoFetcher.fastProblem(info(360, 1080), "WARNING: [youtube] x: visionos client https formats require a GVS PO Token", null) != null)
        assertTrue(InfoFetcher.fastProblem(info(360), "WARNING: Only images are available for download", null) != null)
        // плейлист без форматов — нормально
        assertNull(InfoFetcher.fastProblem(info(playlist = true), "", null))
    }

    // ---------- D13: совместимые форматы ----------
    @Test fun mp4SelectorPrefersAacAndAvoidsAv1() {
        val s = Formats.videoSelector(1080, container = "mp4", preferH264 = false, av1 = false)
        val parts = s.split('/')
        assertEquals("bv[height<=1080][vcodec!^=av01]+ba[ext=m4a]", parts[0])
        assertTrue("AV1 — только запасным вариантом", parts.contains("bv[height<=1080]+ba"))
        assertTrue(parts.indexOf("bv[height<=1080]+ba") > parts.indexOf("bv[height<=1080][vcodec!^=av01]+ba"))
        assertEquals("bv[height<=1080]+ba", parts[parts.size - 2])
        assertEquals("b[height<=1080]", parts.last())
    }

    @Test fun av1AllowedWithHardwareDecoder() {
        val s = Formats.videoSelector(720, container = "mkv", preferH264 = false, av1 = true)
        assertFalse(s.contains("av01"))
        assertFalse("в MKV звук любой", s.contains("ba[ext=m4a]"))
        assertTrue(s.startsWith("bv[height<=720]+ba/"))
    }

    @Test fun preferH264GoesFirst() {
        val s = Formats.videoSelector(1080, container = "mp4", preferH264 = true, av1 = false)
        assertTrue(s.startsWith("bv[height=1080][vcodec^=avc]+ba[ext=m4a]/"))
    }

    @Test fun exactSelectorKeepsEveryFallbackAtRequestedHeight() {
        val options = Formats.videoSelector(1080, container = "mp4", preferH264 = true, av1 = false, exact = true)
        assertTrue(options.split('/').all { "[height=1080]" in it })
    }

    @Test fun bestSelectorRules() {
        assertEquals("bv*[vcodec!^=av01]+ba[ext=m4a]/bv*[vcodec!^=av01]+ba/bv*+ba/b",
            Formats.bestSelector("mp4", av1 = false, preferH264 = false))
        assertEquals("bv*+ba/b", Formats.bestSelector("mkv", av1 = true, preferH264 = false))
        // F-06: «Лучшее» тоже уважает «Предпочитать H.264»
        assertEquals(
            "bv*[vcodec^=avc]+ba[ext=m4a]/bv*[vcodec^=avc]+ba/bv*[vcodec!^=av01]+ba[ext=m4a]/bv*[vcodec!^=av01]+ba/bv*+ba/b",
            Formats.bestSelector("mp4", av1 = false, preferH264 = true),
        )
    }

    @Test fun pickVideoMatchesSelector() {
        val fmts = listOf(v(1080, "avc1.640028", 100), v(1080, "vp09.00.40.08", 80), v(1080, "av01.0.08M.08", 60), v(720, "avc1.4d401f", 50))
        assertEquals("vp09.00.40.08", Formats.pickVideo(fmts, 1080, preferH264 = false, av1 = false)?.vcodec)
        assertEquals("av01.0.08M.08", Formats.pickVideo(fmts, 1080, preferH264 = false, av1 = true)?.vcodec)
        assertEquals("avc1.640028", Formats.pickVideo(fmts, 1080, preferH264 = true, av1 = false)?.vcodec)
        // только AV1 этой высоты — берём его, а не ничего
        assertEquals("av01.0.12M.08", Formats.pickVideo(listOf(v(2160, "av01.0.12M.08", 900)), 2160, false, false)?.vcodec)
        assertNull(Formats.pickVideo(fmts, 480, false, false))
    }

    @Test fun codecNames() {
        assertEquals("H.264", Engine.codecName("avc1.64001F"))
        assertEquals("VP9", Engine.codecName("vp09.00.51.08"))
        assertEquals("VP9", Engine.codecName("vp9"))
        assertEquals("AV1", Engine.codecName("av01.0.05M.08"))
        assertEquals("H.265", Engine.codecName("hvc1.1.6.L93.B0"))
        assertEquals("—", Engine.codecName("none"))
    }

    @Test fun formatSizesFromInfoJson() {
        val f = Files.createTempFile("info", ".json").toFile()
        try {
            f.writeText("""{"id":"x","formats":[{"format_id":"137","filesize":3000},{"format_id":"140","filesize_approx":1000.0},{"format_id":"18"}]}""")
            assertEquals(listOf(3000L, 1000L), DownloadService.formatSizes(f.path, listOf("137", "140")))
            assertEquals(listOf(0L), DownloadService.formatSizes(f.path, listOf("18")))
            assertEquals(emptyList<Long>(), DownloadService.formatSizes(null, listOf("137")))
            assertEquals(emptyList<Long>(), DownloadService.formatSizes(File(f.parentFile, "missing.json").path, listOf("137")))
        } finally {
            f.delete()
        }
    }

    @Test fun speedAndSections() {
        assertEquals(1024L * 1024 * 3 / 2, DownloadService.parseSpeed("1.5MiB/s"))
        assertEquals(500L * 1024, DownloadService.parseSpeed("500KiB/s"))
        assertEquals(0L, DownloadService.parseSpeed("Unknown B/s"))
        assertEquals(60L to 150L, DownloadService.sectionBounds("*60-150"))
        assertEquals("1:05", DownloadService.durationText(65))
        assertEquals("1:01:01", DownloadService.durationText(3661))
    }

    @Test fun quickYoutubeFormats() {
        val json = """
        {"playabilityStatus":{"status":"OK"},
         "videoDetails":{"title":"Клип","author":"Канал","lengthSeconds":"200","viewCount":"1234",
           "thumbnail":{"thumbnails":[{"url":"https://i.ytimg.com/a.jpg"},{"url":"https://i.ytimg.com/b.jpg"}]}},
         "streamingData":{
           "formats":[{"mimeType":"video/mp4; codecs=\"avc1.42001E, mp4a.40.2\"","height":360,"fps":30,"bitrate":500000}],
           "adaptiveFormats":[
             {"mimeType":"video/mp4; codecs=\"avc1.640028\"","height":1080,"fps":60,"contentLength":"50000000"},
             {"mimeType":"video/webm; codecs=\"vp9\"","height":2160,"fps":30,"contentLength":"200000000"},
             {"mimeType":"audio/mp4; codecs=\"mp4a.40.2\"","contentLength":"3000000"},
             {"mimeType":"audio/webm; codecs=\"opus\"","contentLength":"2500000"}]}}
        """
        val i = YtQuick.parse(JSONObject(json), "abcdefghijk")!!
        assertEquals("Клип", i.title)
        assertEquals("Канал", i.uploader)
        assertEquals(200L, i.duration)
        assertEquals(3_000_000L, i.audioSize)
        assertEquals(setOf(360, 1080, 2160), i.formats.map { it.height }.toSet())
        val hd = i.formats.first { it.height == 1080 }
        assertEquals("avc1.640028", hd.vcodec); assertEquals("none", hd.acodec); assertEquals(60, hd.fps)
        assertEquals("mp4a.40.2", i.formats.first { it.height == 360 }.acodec)
        assertEquals("https://i.ytimg.com/b.jpg", i.thumbnail)
        assertNull(YtQuick.parse(JSONObject("""{"playabilityStatus":{"status":"LOGIN_REQUIRED"}}"""), "x"))
    }

    // ---------- helpers ----------

    private fun info(vararg heights: Int, playlist: Boolean = false) = MediaInfo(
        url = "https://www.youtube.com/watch?v=dQw4w9WgXcQ", title = "t", uploader = null, thumbnail = null,
        duration = 10, views = 0, uploadDate = null, platform = "YouTube", isLive = false, isPlaylist = playlist,
        entries = emptyList(), formats = heights.map { VideoFormat(it, 30, "avc1", "none", "mp4", 1) }, audioSize = 0,
    )

    private fun v(h: Int, codec: String, size: Long, ext: String = "mp4") = VideoFormat(h, 30, codec, "none", ext, size)
}
