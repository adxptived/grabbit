package com.ytloader.app

import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

import com.ytloader.app.YtErrors.Fix
import com.ytloader.app.ui.CookiesExport
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/** Проверки этапа 5.9: кнопки ошибок, причина ожидания, прогресс по размерам, обложка, cookies из браузера. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class Stage59Test {

    private fun task(id: String, status: Status = Status.QUEUED, referer: String? = null) = DownloadTask(
        id = id, url = "https://example.com/$id", title = id, thumbnail = null, platform = "Видео",
        quality = "720p", selector = "b", audioOnly = false, status = status, referer = referer,
    )

    // ---------- Карточка ошибки: действия по типу ошибки ----------

    @Test fun fixesForTypicalErrors() {
        assertEquals(listOf(Fix.LOGIN, Fix.REPORT),
            YtErrors.fixes("ERROR: [youtube] x: Sign in to confirm you’re not a bot. Use --cookies-from-browser"))
        assertEquals(listOf(Fix.NO_SUBS, Fix.REPORT),
            YtErrors.fixes("ERROR: Unable to download video subtitles for 'en': HTTP Error 429: Too Many Requests"))
        assertEquals(listOf(Fix.OTHER_QUALITY, Fix.UPDATE_ENGINE, Fix.REPORT),
            YtErrors.fixes("ERROR: [youtube] x: Requested format is not available. Use --list-formats"))
        assertEquals(listOf(Fix.CLEAR_CACHE, Fix.REPORT), YtErrors.fixes("ERROR: [Errno 28] No space left on device"))
        assertEquals(listOf(Fix.STANDARD_DOWNLOADER, Fix.REPORT), YtErrors.fixes("ERROR: aria2c exited with code 1"))
    }

    @Test fun fixesDependOnState() {
        val net = "ERROR: unable to download video data: <urlopen error [Errno 101] Network is unreachable>"
        assertEquals(listOf(Fix.IPV4, Fix.REPORT), YtErrors.fixes(net, ipv4On = false))
        assertEquals(listOf(Fix.REPORT), YtErrors.fixes(net, ipv4On = true))
        val forbidden = "ERROR: unable to download video data: HTTP Error 403: Forbidden"
        assertEquals(listOf(Fix.UPDATE_ENGINE, Fix.LOGIN, Fix.REPORT), YtErrors.fixes(forbidden, hasCookies = false))
        assertEquals(listOf(Fix.UPDATE_ENGINE, Fix.OTHER_QUALITY, Fix.REPORT), YtErrors.fixes(forbidden, hasCookies = true))
        // от нас не зависит — только «Отправить отчёт»
        assertEquals(listOf(Fix.REPORT), YtErrors.fixes("ERROR: [youtube] x: Video unavailable. This video has been removed"))
        assertEquals(listOf(Fix.REPORT), YtErrors.fixes("ERROR: [x] 1: This video is DRM protected"))
        // не больше двух действий + отчёт
        assertTrue(YtErrors.fixes("ERROR: something new and strange").size <= 3)
        assertEquals(Fix.REPORT, YtErrors.fixes("ERROR: something new and strange").last())
    }

    // ---------- Причина ожидания — enum, а не сравнение строк ----------

    @Test fun waitKindFromNetwork() {
        val wifi = NetworkGate.Net(connected = true, unmetered = true, wifi = true)
        val mobile = NetworkGate.Net(connected = true, unmetered = false)
        assertEquals(Wait.QUEUE, NetworkGate.waitKind(wifi, wifiOnly = true))
        assertEquals(Wait.WAIT_WIFI, NetworkGate.waitKind(mobile, wifiOnly = true))
        assertEquals(Wait.QUEUE, NetworkGate.waitKind(mobile, wifiOnly = false))
        assertEquals(Wait.NO_NETWORK, NetworkGate.waitKind(NetworkGate.Net(false, false), wifiOnly = false))
        assertEquals(Wait.CAPTIVE, NetworkGate.waitKind(NetworkGate.Net(true, true, captive = true), wifiOnly = false))
    }

    @Test fun waitAndUserAgentSurviveSave() {
        val t = task("json-" + System.nanoTime()).copy(wait = Wait.WAIT_WIFI, userAgent = "Mozilla/5.0 Test")
        val back = DownloadRepo.fromJson(DownloadRepo.toJson(t))!!
        assertEquals(Wait.WAIT_WIFI, back.wait)
        assertEquals("Mozilla/5.0 Test", back.userAgent)
        // старые записи без поля — обычная очередь
        val old = DownloadRepo.toJson(t).apply { remove("wait"); remove("userAgent") }
        assertEquals(Wait.QUEUE, DownloadRepo.fromJson(old)!!.wait)
        assertNull(DownloadRepo.fromJson(old)!!.userAgent)
    }

    @Test fun requeueStoresWaitAndResumeClearsIt() {
        val a = task("w-" + System.nanoTime())
        DownloadRepo.add(listOf(a))
        try {
            DownloadRepo.claimNext { it.id == a.id }
            DownloadRepo.requeue(a.id, "Жду Wi-Fi", Wait.WAIT_WIFI)
            assertEquals(Wait.WAIT_WIFI, DownloadRepo.get(a.id)?.wait)
            DownloadRepo.allowMobile(a.id)
            assertEquals(Wait.QUEUE, DownloadRepo.get(a.id)?.wait)
            assertTrue(DownloadRepo.get(a.id)!!.allowMetered)
        } finally {
            DownloadRepo.remove(a.id)
        }
    }

    // ---------- D14: ссылки из встроенного браузера ----------

    @Test fun claimNextPrefersBrowserLinks() {
        val plain = task("p-" + System.nanoTime())
        val fromPage = task("b-" + System.nanoTime(), referer = "https://site.example/page")
        DownloadRepo.add(listOf(plain, fromPage))
        try {
            val ids = setOf(plain.id, fromPage.id)
            assertEquals(fromPage.id, DownloadRepo.claimNext { it.id in ids }?.id)
            assertEquals(plain.id, DownloadRepo.claimNext { it.id in ids }?.id)
        } finally {
            DownloadRepo.remove(plain.id); DownloadRepo.remove(fromPage.id)
        }
    }

    @Test fun sequentialBatchTakesOnlyOneSlot() {
        val batch = "batch-" + System.nanoTime()
        val first = task("$batch-1").copy(sequentialBatch = batch)
        val second = task("$batch-2").copy(sequentialBatch = batch)
        val independent = task("$batch-other")
        val ids = setOf(first.id, second.id, independent.id)
        DownloadRepo.add(listOf(first, second, independent))
        try {
            assertEquals(batch, DownloadRepo.fromJson(DownloadRepo.toJson(first))?.sequentialBatch)
            assertEquals(first.id, DownloadRepo.claimNext { it.id in ids }?.id)
            assertEquals(independent.id, DownloadRepo.claimNext { it.id in ids }?.id)
            assertNull(DownloadRepo.claimNext { it.id in ids })
            DownloadRepo.update(first.id) { it.copy(status = Status.DONE) }
            assertEquals(second.id, DownloadRepo.claimNext { it.id in ids }?.id)
        } finally {
            ids.forEach(DownloadRepo::remove)
        }
    }

    @Test fun cookieFilesBelongToTask() {
        assertEquals("abc", DownloadRepo.idOfCacheEntry("abc.cookie"))
        assertEquals("abc", DownloadRepo.idOfCacheEntry("abc.fmt"))
        assertEquals("abc", DownloadRepo.idOfCacheEntry("abc"))
    }

    @Test fun cookieNames() {
        assertEquals(listOf("SID", "HSID", "__Secure-3PSID"), CookiesExport.names("SID=1; HSID=2;__Secure-3PSID=x=y; SID=3"))
        assertEquals(emptyList<String>(), CookiesExport.names(""))
        assertEquals(listOf("a"), CookiesExport.names("a=; broken"))
    }

    // ---------- Прогресс по реальным размерам ----------

    @Test fun overallProgressUsesRealSizes() {
        val sizes = longArrayOf(300, 100)   // видео 75%, звук 25%
        assertEquals(37.5f, DownloadService.overallProgress(2, 1, 50f, sizes), 0.01f)
        assertEquals(75f, DownloadService.overallProgress(2, 2, 0f, sizes), 0.01f)
        assertEquals(87.5f, DownloadService.overallProgress(2, 2, 50f, sizes), 0.01f)
        assertEquals(100f, DownloadService.overallProgress(2, 2, 100f, sizes), 0.01f)
        // размеры неизвестны — прежние 90/10
        assertEquals(45f, DownloadService.overallProgress(2, 1, 50f, LongArray(2)), 0.01f)
        assertEquals(95f, DownloadService.overallProgress(2, 2, 50f, longArrayOf(300, 0)), 0.01f)
        // одна часть — как есть
        assertEquals(42f, DownloadService.overallProgress(1, 1, 42f, LongArray(2)), 0.01f)
    }

    @Test fun savingShowsCopyProgressAndMixedStagesHaveNoCombinedPercentage() {
        val download = task("download", Status.RUNNING).copy(stage = Stage.VIDEO, progress = 63f)
        val saving = task("saving", Status.RUNNING).copy(stage = Stage.SAVING, progress = 99f, partProgress = 24f)
        assertEquals(24f, DownloadService.summaryProgress(listOf(saving)))
        assertEquals(63f, DownloadService.summaryProgress(listOf(download)))
        assertNull(DownloadService.summaryProgress(listOf(download, saving)))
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

    // ---------- FFmpegTool: обложка в MP3/M4A ----------

    @Test fun coverStreamParsing() {
        val probe = """
            Input #0, mov,mp4,m4a,3gp,3g2,mj2, from 'a.mp4':
              Stream #0:0[0x1](und): Video: h264 (High) (avc1 / 0x31637661), yuv420p, 1920x1080, 4000 kb/s, 30 fps
              Stream #0:1[0x2](und): Audio: aac (LC) (mp4a / 0x6134706D), 44100 Hz, stereo, fltp, 128 kb/s (default)
              Stream #0:2[0x0]: Video: mjpeg (Baseline), yuvj420p(pc, bt470bg/unknown/unknown), 1280x720, 90k tbr, 90k tbn (attached pic)
        """.trimIndent()
        assertEquals(FFmpegTool.Cover(2, "mjpeg"), FFmpegTool.parseCover(probe))
        assertNull(FFmpegTool.parseCover("Stream #0:0: Video: h264, yuv420p, 1920x1080\nStream #0:1: Audio: opus"))
        assertEquals(FFmpegTool.Cover(1, "png"), FFmpegTool.parseCover("Stream #0:1: Video: png, rgb24(pc), 1280x720, 90k tbr, 90k tbn (attached pic)"))
    }

    @Test fun mp3KeepsOnlyRealCover() {
        val inp = File("/x/in.mp4"); val out = File("/x/out.mp3")
        val plain = FFmpegTool.args("mp3", inp, out, null, null)
        assertTrue(plain.contains("-vn"))
        val withCover = FFmpegTool.args("mp3", inp, out, null, FFmpegTool.Cover(2, "mjpeg"))
        assertFalse(withCover.contains("-vn"))
        val s = withCover.joinToString(" ")
        assertTrue(s, s.contains("-map 0:a:0 -map 0:2"))
        assertTrue(s, s.contains("-c:v copy"))
        assertTrue(s, s.contains("-disposition:v:0 attached_pic"))
        assertTrue(s, s.contains("-id3v2_version 3"))
        // WebP и прочее в MP3/M4A не кладём — пережимаем в JPEG
        val webp = FFmpegTool.args("m4a", inp, File("/x/out.m4a"), null, FFmpegTool.Cover(3, "webp")).joinToString(" ")
        assertTrue(webp, webp.contains("-c:v mjpeg"))
        assertFalse(webp, webp.contains("id3v2"))
    }

    // ---------- Настройки по умолчанию ----------

    @Test fun nameTemplateDefault() {
        assertEquals("%(title).200B.%(ext)s", Prefs.DEFAULT_NAME)
        assertFalse(Prefs.DEFAULT_NAME.contains("%(id)s"))
    }
}
