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
class PageImagesTest {

    // ---------- Картинки страниц ----------
    @Test fun pageImagesFromMeta() {
        val html = """
            <html><head>
            <title>Запасной заголовок</title>
            <meta property="og:title" content="Пост &amp; фото">
            <meta property="og:image" content="/img/photo.jpg?w=1200">
            <meta content='https://cdn.site.ru/b.png' property='og:image'>
            <meta name="twitter:image" content="https://cdn.site.ru/tw.jpg">
            <link rel="icon" href="/favicon.ico">
            <meta property="og:image" content="https://site.ru/logo.svg">
            </head></html>
        """.trimIndent()
        val p = PageImages.parse(html, "https://site.ru/post/1")
        assertEquals("Пост & фото", p.title)
        assertEquals(listOf("https://site.ru/img/photo.jpg?w=1200", "https://cdn.site.ru/b.png"), p.images)
    }

    @Test fun pageImagesFallbacks() {
        val tw = PageImages.parse("<meta name=\"twitter:image:src\" content=\"//cdn.x.ru/a.jpg\"><title> Заголовок\n страницы </title>", "https://x.ru/p")
        assertEquals(listOf("https://cdn.x.ru/a.jpg"), tw.images)
        assertEquals("Заголовок страницы", tw.title)
        val none = PageImages.parse("<html><title>Пусто</title></html>", "https://x.ru/")
        assertTrue(none.images.isEmpty())
        val src = PageImages.parse("<link rel=\"image_src\" href=\"pic.webp\">", "https://x.ru/dir/page.html")
        assertEquals(listOf("https://x.ru/dir/pic.webp"), src.images)
        assertEquals("https://pbs.twimg.com/media/AbC?format=jpg&name=orig",
            PageImages.upgrade("https://pbs.twimg.com/media/AbC?format=jpg&name=small"))
        assertEquals("https://a.ru/x.jpg", PageImages.upgrade("https://a.ru/x.jpg"))
        assertEquals("a & b <c> ©", PageImages.unescape("a &amp; b &lt;c&gt; &#169;"))
    }

    @Test fun placeholderIconIsNotAdoptedAsPicture() {
        val file = File("/data/thumbs/t1.jpg")
        // в строке значок файла, появилось превью картинки — показать его, а не «принять» значок
        assertNotEquals(Act.ADOPT, ThumbPlan.decide(true, R.drawable.thumb_file, R.drawable.thumb_file, loading = false, model = file))
        assertEquals(Act.ADOPT, ThumbPlan.decide(true, "https://a.ru/i.jpg", "https://a.ru/i.jpg", loading = false, model = file))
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
