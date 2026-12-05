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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class FfmpegArgsTest {

    // ---------- Сжатие видео ----------
    @Test fun compressArgs() {
        val a = FFmpegTool.args("compress", File("/in/a.webm"), File("/out/a (480p).mp4"), null, null, 480)
        assertTrue(a.containsAll(listOf("libx264", "veryfast", "+faststart", "yuv420p", "aac")))
        assertEquals("28", a[a.indexOf("-crf") + 1])
        assertEquals(FFmpegTool.scaleFilter(480), a[a.indexOf("-vf") + 1])
        assertEquals("0:a:0?", a[a.indexOf("0:v:0") + 2])
        val m = FFmpegTool.args("compress", File("/in/a.mp4"), File("/out/b.mp4"), null, null, 720, encoder = "mpeg4")
        assertFalse(m.contains("libx264"))
        assertEquals("mpeg4", m[m.indexOf("-c:v") + 1])
        assertEquals("5", m[m.indexOf("-q:v") + 1])
        assertEquals("mp4", FFmpegTool.outExt("compress", "clip.webm"))
        val f = FFmpegTool.scaleFilter(720)
        assertTrue(f.contains("min(720,iw)") && f.contains("min(720,ih)") && f.contains("-2"))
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

    @Test fun ffmpegArgs() {
        val inp = java.io.File("/c/input.mp4")
        val out = java.io.File("/c/out.mp3")
        val mp3 = FFmpegTool.args("mp3", inp, out, null)
        assertTrue(mp3.containsAll(listOf("-vn", "libmp3lame")))
        assertEquals(out.absolutePath, mp3.last())
        val trim = FFmpegTool.args("trim", inp, java.io.File("/c/t.mp4"), 60L to 90L)
        assertEquals(listOf("-ss", "60", "-i", inp.absolutePath, "-t", "30"), trim.subList(2, 8))
        assertTrue(trim.containsAll(listOf("-c", "copy")))
        assertEquals("mp3", FFmpegTool.outExt("mp3", "input.webm"))
        assertEquals("webm", FFmpegTool.outExt("trim", "input.webm"))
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
}
