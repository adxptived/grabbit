package com.ytloader.app

import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Проверки этапа 5.8: форматы (D13), клиенты YouTube (D8), сеть (D5), место (D12), обновления (U4). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class Stage58Test {

    private fun v(h: Int, codec: String, size: Long, ext: String = "mp4") = VideoFormat(h, 30, codec, "none", ext, size)

    // ---------- D13: совместимые форматы ----------

    @Test fun mp4SelectorPrefersAacAndAvoidsAv1() {
        val s = Formats.videoSelector(1080, container = "mp4", preferH264 = false, av1 = false)
        val parts = s.split('/')
        assertEquals("bv[height<=1080][vcodec!^=av01]+ba[ext=m4a]", parts[0])
        assertTrue("AV1 — только запасным вариантом", parts.contains("bv[height<=1080]+ba"))
        assertTrue(parts.indexOf("bv[height<=1080]+ba") > parts.indexOf("bv[height<=1080][vcodec!^=av01]+ba"))
        assertEquals("bv*+ba", parts[parts.size - 2])
        assertEquals("b", parts.last())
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
        assertEquals("bv*[vcodec!^=av01]+ba[ext=m4a]/bv*[vcodec!^=av01]+ba/bv*+ba/b", Formats.bestSelector("mp4", av1 = false))
        assertEquals("bv*+ba/b", Formats.bestSelector("mkv", av1 = true))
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

    // ---------- D8: клиенты YouTube ----------

    @Test fun clientSetsAndMigration() {
        assertEquals("", Engine.normalizeClient(""))
        assertEquals("tv,web_safari,android_vr", Engine.normalizeClient("tv"))
        assertEquals("tv,web_safari,android_vr", Engine.normalizeClient("android_vr"))
        assertEquals("tv_simply,web_embedded,mweb", Engine.normalizeClient("mweb"))
        assertEquals("", Engine.normalizeClient("ios"))   // убранный клиент — выбор yt-dlp
        val order = Engine.ytClientOrder("tv_simply,web_embedded,mweb")
        assertEquals(3, order.size)
        assertEquals("tv_simply,web_embedded,mweb", order[0])
        assertEquals(Engine.YT_CLIENTS.toSet(), order.toSet())
    }

    @Test fun checkReportParsing() {
        val err = """
            [debug] Command-line config: ['-v']
            [debug] yt-dlp version stable@2025.09.26 from yt-dlp/yt-dlp [12345] (pip)
            [debug] JS runtimes: quickjs-2025-04-26
        """.trimIndent()
        val r = Engine.checkReport(true, "360|avc1.42001E|mp4a.40.2", err, "", hasCookies = false, ms = 2300)
        assertTrue(r, r.contains("yt-dlp: 2025.09.26"))
        assertTrue(r, r.contains(str(R.string.xb_check_js_runtime) + str(R.string.xb_check_js_ok, "quickjs-2025-04-26")))
        assertTrue(r, r.contains("Cookies: " + str(R.string.xb_check_cookies_no_login)))
        assertTrue(r, r.contains(str(R.string.xb_check_video_ok) + str(R.string.xb_check_height, 360) + " · H.264"))

        val bad = Engine.checkReport(false, "", "[debug] JS runtimes: none\nWARNING: [youtube] The provided YouTube account cookies are no longer valid\nERROR: [youtube] x: Sign in to confirm you’re not a bot", "tv", true, 900)
        assertTrue(bad, bad.contains(str(R.string.xb_check_js_runtime) + str(R.string.xb_check_js_none)))
        assertTrue(bad, bad.contains("Cookies: " + str(R.string.xb_check_cookies_stale)))
        assertTrue(bad, bad.contains(str(R.string.xb_check_client) + "tv"))
        assertTrue(bad, bad.contains("✗"))
    }

    // ---------- D5: VPN и Wi-Fi ----------

    private fun task(allowMetered: Boolean = false, job: String? = null) = DownloadTask(
        url = "https://youtu.be/x", title = "x", thumbnail = null, platform = "YouTube",
        quality = "720p", selector = "b", audioOnly = false, allowMetered = allowMetered, job = job,
    )

    @Test fun vpnOverWifiIsWifi() {
        val vpnOnWifi = NetworkGate.Net(connected = true, unmetered = false, vpn = true, wifi = true)
        assertEquals(NetworkGate.Block.NONE, NetworkGate.block(vpnOnWifi, wifiOnly = true))
        val vpnOnMobile = NetworkGate.Net(connected = true, unmetered = false, vpn = true, wifi = false)
        assertEquals(NetworkGate.Block.WIFI_ONLY, NetworkGate.block(vpnOnMobile, wifiOnly = true))
        assertTrue(NetworkGate.waitReason(vpnOnMobile, true)!!.contains("VPN"))
        val hotspot = NetworkGate.Net(connected = true, unmetered = false, meteredWifi = true)
        assertTrue(NetworkGate.waitReason(hotspot, true)!!.contains(str(R.string.xa_wait_wifi_metered)))
        assertNull(NetworkGate.waitReason(hotspot, false))
    }

    @Test fun allowedForTask() {
        val mobile = NetworkGate.Net(connected = true, unmetered = false)
        val none = NetworkGate.Net(connected = false, unmetered = false)
        val captive = NetworkGate.Net(connected = true, unmetered = true, captive = true)
        assertFalse(NetworkGate.allowedFor(task(), mobile, wifiOnly = true))
        assertTrue("«Скачать по мобильной сети»", NetworkGate.allowedFor(task(allowMetered = true), mobile, wifiOnly = true))
        assertFalse("без сети не помогает", NetworkGate.allowedFor(task(allowMetered = true), none, wifiOnly = true))
        assertFalse(NetworkGate.allowedFor(task(allowMetered = true), captive, wifiOnly = false))
        assertTrue("конвертация — без сети", NetworkGate.allowedFor(task(job = "mp3"), none, wifiOnly = true))
        assertTrue(NetworkGate.allowedFor(task(), mobile, wifiOnly = false))
    }

    @Test fun taskFieldsPersist() {
        val t = task(allowMetered = true).copy(expectedSize = 123_456_789, actual = "720p · H.264 · AAC", preciseCut = true)
        val back = DownloadRepo.fromJson(DownloadRepo.toJson(t))!!
        assertTrue(back.allowMetered)
        assertEquals(123_456_789, back.expectedSize)
        assertEquals("720p · H.264 · AAC", back.actual)
        assertTrue(back.preciseCut)
    }

    @Test fun cacheEntryIds() {
        assertEquals("abc", DownloadRepo.idOfCacheEntry("abc.path"))
        assertEquals("abc", DownloadRepo.idOfCacheEntry("abc.fmt"))
        assertEquals("abc", DownloadRepo.idOfCacheEntry("abc"))
    }

    // ---------- D12: место ----------

    @Test fun requiredSpaceRules() {
        val mb = 1024L * 1024
        assertEquals(200 * mb, DownloadService.requiredSpace(0))
        assertEquals((1000 * mb * 2.1).toLong() + 200 * mb, DownloadService.requiredSpace(1000 * mb))
        // докачка: уже скачанное не считаем повторно, но запас 200 МБ остаётся
        assertEquals(200 * mb, DownloadService.requiredSpace(100 * mb, alreadyHave = 10_000 * mb))
        val prefix = str(R.string.xb_no_space, "", "").substringBefore(':')
        assertTrue(DownloadService.noSpaceText(3000 * mb, 100 * mb).startsWith(prefix))
    }

    // ---------- D13: что скачалось на самом деле ----------

    @Test fun actualAndDoneMessage() {
        assertEquals("1080p · H.264 · AAC", DownloadService.actualText("1080|avc1.640028|mp4a.40.2", audioOnly = false))
        assertEquals("Opus", DownloadService.actualText("NA|none|opus", audioOnly = true))
        assertEquals("720p · VP9 · Opus", DownloadService.actualText("720|vp09.00.31.08|opus", false))
        assertNull(DownloadService.actualText("", false))
        val fallback = task().copy(quality = "1080p" + str(R.string.xb_quality_fallback))
        assertEquals(str(R.string.adapter_gotovo) + str(R.string.xb_no_quality_suffix, "720p"),
            DownloadService.doneMessage(fallback, "720p · H.264 · AAC"))
        assertEquals(str(R.string.adapter_gotovo) + str(R.string.xb_no_subs_suffix),
            DownloadService.doneMessage(task().copy(noSubs = true), "720p"))
        assertEquals(str(R.string.adapter_gotovo), DownloadService.doneMessage(task(), null))
    }

    // ---------- U4: подпись обновления ----------

    @Test fun signerVerdicts() {
        val old = setOf("aa")
        assertEquals(AppUpdater.SignerCheck.MATCH, AppUpdater.signerVerdict(old, setOf("aa")))
        // новый ключ с историей ротации (старый → новый) — годится
        assertEquals(AppUpdater.SignerCheck.MATCH, AppUpdater.signerVerdict(old, setOf("aa", "bb")))
        assertEquals(AppUpdater.SignerCheck.MISMATCH, AppUpdater.signerVerdict(old, setOf("bb")))
        assertEquals(AppUpdater.SignerCheck.UNKNOWN, AppUpdater.signerVerdict(old, emptySet()))
        assertEquals(AppUpdater.SignerCheck.UNKNOWN, AppUpdater.signerVerdict(emptySet(), setOf("aa")))
    }

    @Test fun secretsHeader() {
        val iv = ByteArray(12)
        assertEquals(12, Secrets.parseHeader(byteArrayOf(1, 12) + iv + ByteArray(20)))
        assertTrue(runCatching { Secrets.parseHeader("ghp_plain_token".toByteArray()) }.isFailure)
        assertTrue(runCatching { Secrets.parseHeader(byteArrayOf(1, 12, 0)) }.isFailure)
    }
}
