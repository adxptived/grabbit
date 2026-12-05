package com.ytloader.app

import com.yausername.youtubedl_android.YoutubeDLRequest
import com.ytloader.app.ui.ThumbPlan
import com.ytloader.app.ui.ThumbPlan.Act
import java.io.File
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
class EngineTest {

    // ---------- Быстрый анализ YouTube: JS выключен, несмотря на параметр библиотеки ----------
    @Test fun disableJsWinsOverLibraryRuntime() {
        val req = YoutubeDLRequest("https://www.youtube.com/watch?v=dQw4w9WgXcQ")
        req.addOption("-J")
        Engine.disableJs(req)
        req.addOption("--extractor-args", Engine.FAST_YT_ARGS)
        // так youtubedl-android 0.18 добавляет QuickJS при каждом запуске
        req.addOption("--js-runtimes", "quickjs:/data/app/lib/arm64/libqjs.so")
        val cmd = req.buildCommand()
        val no = cmd.indexOf("--no-js-runtimes")
        assertTrue(no > 0)
        // все «--js-runtimes» идут раньше сброса — итог: без JS
        assertTrue(cmd.lastIndexOf("--js-runtimes") < no)
        assertEquals(listOf("--js-runtimes", "deno", "--js-runtimes", "quickjs:/data/app/lib/arm64/libqjs.so", "--no-js-runtimes"),
            cmd.subList(cmd.indexOf("--js-runtimes"), no + 1))
        assertTrue("player_client=default" in Engine.FAST_YT_ARGS)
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

    @Test fun ytDlpAge() {
        val cal = java.util.Calendar.getInstance().apply { clear(); set(2026, 0, 31) }
        assertEquals(30L, Engine.versionAgeDays("2026.01.01", cal.timeInMillis))
        assertNull(Engine.versionAgeDays("nightly", cal.timeInMillis))
    }

    @Test fun ytDlpVersionGate() {
        assertTrue(Engine.versionAtLeast("2026.08.19", "2024.08.01"))
        assertTrue(Engine.versionAtLeast("2024.08.01", "2024.08.01"))
        assertTrue(Engine.versionAtLeast("2024.10.7", "2024.08.01"))
        assertFalse(Engine.versionAtLeast("2024.07.30", "2024.08.01"))
        assertFalse(Engine.versionAtLeast("", "2024.08.01"))
        assertFalse(Engine.versionAtLeast("nightly", "2024.08.01"))
    }

    // ---------- helpers ----------

    private fun v(h: Int, codec: String, size: Long, ext: String = "mp4") = VideoFormat(h, 30, codec, "none", ext, size)
}
