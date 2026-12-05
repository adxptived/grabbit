package com.ytloader.app

import com.yausername.youtubedl_android.YoutubeDLRequest
import com.ytloader.app.YtErrors.Fix
import com.ytloader.app.ui.CookiesExport
import com.ytloader.app.ui.ThumbPlan
import com.ytloader.app.ui.ThumbPlan.Act
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Files
import java.util.Collections
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ErrorMessagesTest {

    @Test fun botCheckDetected() {
        assertTrue(YtErrors.isBotCheck("ERROR: [youtube] x: Sign in to confirm you’re not a bot. This helps protect our community."))
        assertFalse(YtErrors.isBotCheck("ERROR: [youtube] x: Sign in to confirm your age. This video may be inappropriate"))
    }

    // ---------- Ссылка без видео, задачи без yt-dlp ----------
    @Test fun noVideoErrors() {
        assertTrue(YtErrors.isNoVideo("ERROR: Unsupported URL: https://example.com/a"))
        assertTrue(YtErrors.isNoVideo("WARNING: x\nERROR: [Instagram] Cx1: No video formats found!; please report"))
        assertTrue(YtErrors.isNoVideo("ERROR: [twitter] 123: No video could be found in this tweet"))
        assertFalse(YtErrors.isNoVideo("ERROR: [generic] Unable to download webpage: HTTP Error 404: Not Found"))
        assertFalse(YtErrors.isNoVideo("ERROR: [youtube] x: Private video"))
    }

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

    // ---------- D10: тексты ошибок ----------
    @Test fun humanErrorsPhrases() {
        assertTrue(human("ERROR: [youtube] x: Sign in to confirm your age. This video may be inappropriate for some users.")
            .startsWith(str(R.string.xa_err_age)))
        assertTrue(human("ERROR: [youtube] x: Sign in to confirm you’re not a bot. Use --cookies-from-browser")
            .contains(str(R.string.xa_err_bot)))
        assertEquals(str(R.string.xa_err_unavailable),
            human("ERROR: [youtube] x: Video unavailable. This video has been removed by the uploader"))
        assertTrue(human("ERROR: [youtube] x: The uploader has not made this video available in your country")
            .startsWith(str(R.string.xa_err_geo)))
        assertTrue(human("ERROR: [youtube] x: This content isn't available, try again later. The current session has been rate-limited by YouTube")
            .contains(str(R.string.xa_err_rate_limited_network)))
        assertTrue(human("ERROR: [youtube] x: This live event will begin in 3 hours.").startsWith(str(R.string.xa_err_upcoming)))
        assertEquals(str(R.string.xa_err_offline), human("ERROR: [twitch:stream] abc: The channel is not currently live"))
        assertEquals(str(R.string.xa_err_drm), human("ERROR: [x] 1: This video is DRM protected"))
        assertEquals(str(R.string.xa_err_404), human("ERROR: [generic] Unable to download webpage: HTTP Error 404: Not Found"))
        assertEquals(str(R.string.xa_err_members), human("ERROR: [youtube] x: Join this channel to get access to members-only content"))
        assertTrue(human("ERROR: [youtube] x: Unable to download API page: <urlopen error [Errno 7] No address associated with hostname>")
            .startsWith(str(R.string.xa_err_network)))
        assertTrue(human("ERROR: Unable to download video subtitles for 'en': HTTP Error 429: Too Many Requests")
            .contains(str(R.string.xa_err_subs_429)))
    }

    /** Ложные срабатывания старого поиска подстрок. */
    @Test fun humanErrorsFalseCases() {
        // «not found» — не 404
        assertNotEquals(str(R.string.xa_err_404), human("ERROR: ffmpeg not found. Please install or provide the path"))
        assertTrue(human("ERROR: ffmpeg not found. Please install").contains("ffmpeg"))
        assertNotEquals(str(R.string.xa_err_404), human("ERROR: cookies file not found: /x/cookies.txt"))
        // «age» внутри page/usage/message + «restricted» — не возрастное ограничение
        assertFalse(human("ERROR: [vimeo] 1: This page is restricted by the owner, see usage message").startsWith(str(R.string.xa_err_age)))
        assertFalse(human("ERROR: [vimeo] 1: This page restricted to logged in users").startsWith(str(R.string.xa_err_age)))
        assertTrue(human("ERROR: [youtube] x: This video is age-restricted").startsWith(str(R.string.xa_err_age)))
        // «drm» внутри слова — не DRM
        assertNotEquals(str(R.string.xa_err_drm), human("ERROR: [generic] hydrmatic: Unable to extract title"))
        // предупреждения не влияют на итог: решает строка ERROR
        assertEquals(str(R.string.xa_err_private), human("WARNING: [youtube] HTTP Error 403: retrying\nWARNING: timed out\nERROR: [youtube] x: Private video"))
        assertEquals(str(R.string.home_oshibka) + "something odd", human("WARNING: Sign in to confirm\nnoise\nERROR: something odd"))
        // сетевая ошибка — только если она в строке ERROR, а не в предупреждении о повторе
        assertFalse(YtErrors.isNetworkError("WARNING: The read operation timed out\nERROR: [youtube] x: Private video"))
        assertTrue(YtErrors.isNetworkError("ERROR: unable to download video data: <urlopen error [Errno 101] Network is unreachable>"))
    }

    @Test fun outdatedAndJsRuntime() {
        assertTrue(human("WARNING: Your yt-dlp version (2024.01.01) is older than 90 days!\nERROR: unable to download video data: HTTP Error 403: Forbidden")
            .contains(str(R.string.xa_err_yt_dlp_outdated)))
        assertTrue(human("ERROR: unable to download video data: HTTP Error 403: Forbidden").contains("403"))
        assertTrue(human("WARNING: [youtube] x: No supported JavaScript runtime could be found.\nERROR: [youtube] x: Requested format is not available")
            .contains(str(R.string.xa_err_js_challenge)))
        assertEquals(str(R.string.xa_err_bad_quality),
            human("ERROR: [youtube] x: Requested format is not available. Use --list-formats"))
    }

    @Test fun warningsAreDeduplicated() {
        val w = YtErrors.warnings((1..30).joinToString("\n") { "WARNING: [youtube] msg ${it % 12}" } + "\nERROR: x")
        assertEquals(10, w.size)
        assertEquals("[youtube] msg 1", w.first())
        assertEquals(1, YtErrors.warnings("WARNING: a\nWARNING: a\n[download] 5%").size)
    }

    @Test fun humanErrors() {
        assertEquals(str(R.string.xa_err_private), DownloadService.humanError("ERROR: [youtube] abc: Private video"))
        assertTrue(DownloadService.humanError("ERROR: HTTP Error 403: Forbidden").contains("403"))
        assertEquals(str(R.string.home_oshibka) + "something odd", DownloadService.humanError("noise\nERROR: something odd"))
    }

    // ---------- helpers ----------

    // ---------- Загрузка файла: локальный сервер ----------
    /**
     * Сервер файлов на сокете (com.sun.net.httpserver в тестах Android не виден): HEAD, Range, ETag;
     * режимы — обрыв, «не отдаю частями», без HEAD, медленная отдача. Каждый ответ закрывает соединение.
     */
    private class Server(val data: ByteArray) {
        val ranged: MutableList<String> = Collections.synchronizedList(ArrayList<String>())
        val gets = AtomicInteger()
        val heads = AtomicInteger()
        @Volatile var ranges = true
        @Volatile var fakeRanges = false
        @Volatile var wrongRangeStart = false
        @Volatile var noHead = false
        @Volatile var delayMs = 0L
        val cutOnce = AtomicBoolean(false)
        @Volatile var cutAt = 0
        private val sock = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        private val pool = Executors.newCachedThreadPool()

        init {
            Thread {
                while (!sock.isClosed) {
                    val c = try { sock.accept() } catch (e: IOException) { break }
                    pool.execute { runCatching { c.use { serve(it) } } }
                }
            }.apply { isDaemon = true; start() }
        }

        fun url(path: String = "/files/test.bin") = "http://127.0.0.1:${sock.localPort}$path"
        fun stop() { runCatching { sock.close() }; pool.shutdownNow() }

        private fun line(inp: InputStream): String? {
            val sb = StringBuilder()
            while (true) {
                val b = inp.read()
                if (b < 0) return if (sb.isEmpty()) null else sb.toString()
                if (b == '\n'.code) return sb.toString().trimEnd('\r')
                sb.append(b.toChar())
            }
        }

        private fun serve(c: Socket) {
            c.soTimeout = 15_000
            val inp = BufferedInputStream(c.getInputStream())
            val req = line(inp) ?: return
            val headers = HashMap<String, String>()
            while (true) {
                val l = line(inp) ?: return
                if (l.isEmpty()) break
                val i = l.indexOf(':')
                if (i > 0) headers[l.substring(0, i).trim().lowercase()] = l.substring(i + 1).trim()
            }
            val method = req.substringBefore(' ')
            val path = req.substringAfter(' ').substringBefore(' ').substringBefore('?')
            val head = method == "HEAD"
            if (head) heads.incrementAndGet()
            val out = BufferedOutputStream(c.getOutputStream())
            fun reply(code: Int, h: Map<String, String>, body: ByteArray = ByteArray(0), from: Int = 0, len: Int = body.size, cut: Int = -1) {
                out.write("HTTP/1.1 $code X\r\n".toByteArray())
                (h + ("Content-Length" to len.toString()) + ("Connection" to "close")).forEach { (k, v) -> out.write("$k: $v\r\n".toByteArray()) }
                out.write("\r\n".toByteArray())
                out.flush()
                if (head) return
                val stopAt = if (cut >= 0) from + minOf(cut, len) else from + len
                var pos = from
                while (pos < stopAt) {
                    val n = minOf(32 * 1024, stopAt - pos)
                    out.write(body, pos, n)
                    out.flush()
                    pos += n
                    if (delayMs > 0) Thread.sleep(delayMs)
                }
            }
            when {
                path.startsWith("/missing") -> return reply(404, emptyMap())
                path.startsWith("/redirect") -> return reply(302, mapOf("Location" to "/files/report.pdf"))
                path.startsWith("/page") -> return reply(200, mapOf("Content-Type" to "text/html; charset=utf-8"),
                    "<html><head><title>T</title></head></html>".toByteArray())
            }
            if (head && noHead) return reply(405, emptyMap())
            val h = LinkedHashMap<String, String>()
            h["Content-Type"] = "application/octet-stream"
            h["ETag"] = "\"v1\""
            if (ranges || fakeRanges) h["Accept-Ranges"] = "bytes"
            val range = headers["range"]
            var start = 0
            var end = data.size - 1
            var code = 200
            if (ranges && range != null) {
                val m = Regex("bytes=(\\d+)-(\\d*)").find(range)!!
                start = m.groupValues[1].toInt()
                end = m.groupValues[2].toIntOrNull()?.coerceAtMost(data.size - 1) ?: (data.size - 1)
                if (start >= data.size) return reply(416, mapOf("Content-Range" to "bytes */${data.size}"))
                code = 206
                val reported = if (wrongRangeStart) start + 1 else start
                h["Content-Range"] = "bytes $reported-$end/${data.size}"
                if (!head) ranged += range
            }
            if (!head) gets.incrementAndGet()
            val cut = if (!head && cutAt > 0 && cutOnce.compareAndSet(false, true)) cutAt else -1
            reply(code, h, data, start, end - start + 1, cut)
        }
    }

    private val servers = ArrayList<Server>()

    private val dirs = ArrayList<File>()

    @After fun tearDown() {
        servers.forEach { it.stop() }
        dirs.forEach { it.deleteRecursively() }
    }

    private fun human(s: String) = DownloadService.humanError(s)
}
