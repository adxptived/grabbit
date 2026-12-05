package com.ytloader.app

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
class SubtitlesTest {

    // ---------- Субтитры ----------
    @Test fun parseVtt() {
        val vtt = """
            WEBVTT
            Kind: captions
            Language: en

            00:00:01.000 --> 00:00:03.500 align:start position:0%
            Hello <c.colorE5E5E5>world</c>&amp;co

            00:01:02.250 --> 00:01:04.000
            Second line
            continues
        """.trimIndent()
        val cues = Subtitles.parse(vtt)
        assertEquals(2, cues.size)
        assertEquals(Subtitles.Cue(1000, 3500, "Hello world&co"), cues[0])
        assertEquals(62_250L, cues[1].start)
        assertEquals("Second line\ncontinues", cues[1].text)
    }

    @Test fun parseSrtAndWrite() {
        val srt = "\uFEFF1\r\n00:00:01,500 --> 00:00:03,000\r\n<i>Привет</i>\r\n\r\n2\r\n01:00:00,000 --> 01:00:02,010\r\nМир\r\n"
        val cues = Subtitles.parse(srt)
        assertEquals(listOf(Subtitles.Cue(1500, 3000, "Привет"), Subtitles.Cue(3_600_000, 3_602_010, "Мир")), cues)
        assertEquals("1\n00:00:01,500 --> 00:00:03,000\nПривет\n\n2\n01:00:00,000 --> 01:00:02,010\nМир\n\n", Subtitles.toSrt(cues))
    }

    @Test fun rollingAutoCaptionsDeduped() {
        val cues = listOf(
            Subtitles.Cue(0, 2000, "hello there"),
            Subtitles.Cue(2000, 2010, "hello there"),
            Subtitles.Cue(2010, 4000, "hello there\nhow are you"),
            Subtitles.Cue(4000, 4010, "how are you"),
            Subtitles.Cue(4010, 6000, "how are you\nfine thanks"),
        )
        val d = Subtitles.dedupeRolling(cues)
        assertEquals(listOf("hello there", "how are you", "fine thanks"), d.map { it.text })
        assertEquals(4010L, d[1].end)
    }

    @Test fun plainTextParagraphs() {
        val cues = listOf(
            Subtitles.Cue(0, 1000, "[Музыка]"),
            Subtitles.Cue(1000, 2000, "Первая фраза."),
            Subtitles.Cue(2000, 3000, "Вторая фраза."),
            Subtitles.Cue(9000, 10_000, "После паузы."),
            Subtitles.Cue(10_000, 11_000, "После паузы."),
        )
        assertEquals("Первая фраза. Вторая фраза.\n\nПосле паузы.\n", Subtitles.toText(cues))
    }

    @Test fun subtitleTracksFromJson() {
        val prev = java.util.Locale.getDefault()
        java.util.Locale.setDefault(java.util.Locale.forLanguageTag("ru"))
        try {
            val j = JSONObject("""
                {"subtitles": {"en": [{"ext":"vtt"}], "ru": [{"ext":"vtt"}], "live_chat": [{"ext":"json"}], "de": []},
                 "automatic_captions": {"en-orig": [{"ext":"vtt"}], "ru": [{"ext":"vtt"}], "fr": [{"ext":"vtt"}]}}
            """)
            val t = Subtitles.tracks(j)
            assertEquals(listOf("sub:ru", "sub:en", "auto:en-orig"), t.map { it.selector })
            val ruName = java.util.Locale.forLanguageTag("ru").getDisplayName(java.util.Locale.getDefault()).replaceFirstChar { it.uppercaseChar() }
            assertEquals(ruName, t[0].name)
            assertEquals(str(R.string.xa_sub_auto, Subtitles.langName("en")), t[2].name)
            // N-17: автоперевод — на язык интерфейса (здесь ru), а не всегда на русский
            val auto = Subtitles.tracks(JSONObject("""{"automatic_captions": {"de-orig": [{"ext":"vtt"}], "ru": [{"ext":"vtt"}], "en": [{"ext":"vtt"}]}}"""))
            assertEquals(listOf("auto:de-orig", "auto:ru", "auto:en"), auto.map { it.selector })
            assertEquals(str(R.string.xa_sub_auto, Subtitles.langName("ru")), auto[1].name)
        } finally {
            java.util.Locale.setDefault(prev)
        }
        assertTrue(Subtitles.tracks(JSONObject("{}")).isEmpty())
    }

    @Test fun subtitleSelectors() {
        assertEquals(Subtitles.Selector(true, "en-orig"), Subtitles.parseSelector("auto:en-orig"))
        assertEquals(Subtitles.Selector(false, "pt-BR"), Subtitles.parseSelector("sub:pt-BR"))
        assertNull(Subtitles.parseSelector("x:en"))
        assertNull(Subtitles.parseSelector("sub:"))
        assertNull(Subtitles.parseSelector("bv*+ba/b"))
        assertEquals("zh-Hans", Subtitles.langPattern("zh-Hans"))
        assertEquals("a\\.b\\+", Subtitles.langPattern("a.b+"))
        assertEquals("auto:ru", SubTrack("ru", "Русский", true).selector)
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
