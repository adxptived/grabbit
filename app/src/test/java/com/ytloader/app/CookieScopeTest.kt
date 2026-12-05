package com.ytloader.app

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
class CookieScopeTest {

    @Test fun cookiesStayOnTheirSite() {
        val h = mapOf("Cookie" to "s=1", "Referer" to "https://a.ru/p", "User-Agent" to "UA")
        assertEquals(h, FileProbe.headersFor("https://a.ru/f.zip", "https://a.ru/get", h))
        assertEquals(h, FileProbe.headersFor("https://dl.a.ru/f.zip", "https://a.ru/get", h))
        val other = FileProbe.headersFor("https://cdn.other.com/f.zip", "https://a.ru/get", h)
        assertNull(other["Cookie"])
        assertEquals("https://a.ru/p", other["Referer"])
        // S-02: cookie поддомена не уходят родительскому домену
        assertNull(FileProbe.headersFor("https://example.com/f", "https://login.example.com/p", h)["Cookie"])
        assertEquals(-1L, FileProbe.totalFromRange(null))
        assertEquals(12345L, FileProbe.totalFromRange("bytes 0-0/12345"))
        assertEquals(-1L, FileProbe.totalFromRange("bytes 0-0/*"))
    }

    @Test fun secretsHeader() {
        val iv = ByteArray(12)
        assertEquals(12, Secrets.parseHeader(byteArrayOf(1, 12) + iv + ByteArray(20)))
        assertTrue(runCatching { Secrets.parseHeader("ghp_plain_token".toByteArray()) }.isFailure)
        assertTrue(runCatching { Secrets.parseHeader(byteArrayOf(1, 12, 0)) }.isFailure)
    }

    @Test fun cookieNames() {
        assertEquals(listOf("SID", "HSID", "__Secure-3PSID"), CookiesExport.names("SID=1; HSID=2;__Secure-3PSID=x=y; SID=3"))
        assertEquals(emptyList<String>(), CookiesExport.names(""))
        assertEquals(listOf("a"), CookiesExport.names("a=; broken"))
    }

    @Test fun cookiesTxtLines() {
        val lines = com.ytloader.app.ui.CookiesExport.lines("SID=abc; LOGIN_INFO=x=y==; broken; =v", ".youtube.com")
        assertEquals(2, lines.size)
        // S-12: срок не выдумывается на год — сессионная cookie (0)
        assertEquals(".youtube.com\tTRUE\t/\tTRUE\t0\tSID\tabc", lines[0])
        assertEquals("x=y==", lines[1].split('\t')[6])
    }

    @Test fun cookiesMerge() {
        val old = "# Netscape HTTP Cookie File\n.youtube.com\tTRUE\t/\tTRUE\t1\tSID\tx\n.vk.com\tTRUE\t/\tTRUE\t1\told\t1\n"
        val fresh = "# Netscape HTTP Cookie File\n.vk.com\tTRUE\t/\tTRUE\t2\tremixsid\tnew\n"
        val merged = com.ytloader.app.ui.CookiesExport.merge(old, fresh, setOf(".vk.com")).lines().filter { it.isNotBlank() }
        assertEquals(3, merged.size)
        assertTrue(merged.any { it.startsWith(".youtube.com") })
        assertTrue(merged.any { it.contains("remixsid") })
        assertFalse(merged.any { it.contains("\told\t") })
    }

    @Test fun netscapeImportValidatesRows() {
        val raw = "# Netscape HTTP Cookie File\n" +
            "youtube.com\tTRUE\t/\tTRUE\t0\tSID\tv\n" +
            "broken line\n" +
            "\tTRUE\t/\tTRUE\t0\tNO\tx\n" +
            "site.ru\tFALSE\t/x\tFALSE\t1700000000\tname\tvalue\n"
        val out = CookiesExport.sanitizeNetscape(raw)
        assertNotNull(out)
        val rows = out!!.lines().filter { it.isNotBlank() && !it.startsWith("#") }
        assertEquals(2, rows.size)
        assertTrue(rows[0].startsWith("youtube.com"))
        assertTrue(rows[1].contains("\tname\tvalue"))
        assertNull(CookiesExport.sanitizeNetscape("not a cookie file"))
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

    private fun v(h: Int, codec: String, size: Long, ext: String = "mp4") = VideoFormat(h, 30, codec, "none", ext, size)
}
