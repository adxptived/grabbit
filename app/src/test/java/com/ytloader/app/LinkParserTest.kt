package com.ytloader.app

import com.yausername.youtubedl_android.YoutubeDLRequest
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
class LinkParserTest {

    // ---------- Одно видео — одна запись кэша, как бы ни выглядела ссылка ----------
    @Test fun infoKeyJoinsLinkForms() {
        val k = "yt:dQw4w9WgXcQ"
        assertEquals(k, InfoFetcher.key("https://youtu.be/dQw4w9WgXcQ?si=abc", noPlaylist = false))
        assertEquals(k, InfoFetcher.key("https://www.youtube.com/watch?v=dQw4w9WgXcQ", noPlaylist = false))
        assertEquals(k, InfoFetcher.key("https://www.youtube.com/shorts/dQw4w9WgXcQ", noPlaylist = false))
        // ссылка с плейлистом — отдельная запись, если плейлисты не отключены
        val list = "https://www.youtube.com/watch?v=dQw4w9WgXcQ&list=PL123"
        assertEquals(list, InfoFetcher.key(list, noPlaylist = false))
        assertEquals(k, InfoFetcher.key(list, noPlaylist = true))
        assertEquals("https://vk.com/video1_2", InfoFetcher.key("https://vk.com/video1_2", noPlaylist = false))
    }

    // ---------- Что по ссылке: страница, видео или файл ----------
    @Test fun classifyByTypeAndName() {
        assertEquals(FileKind.FILE, FileProbe.classify("application/zip", null, "https://a.ru/get?id=1"))
        assertEquals(FileKind.PAGE, FileProbe.classify("text/html; charset=utf-8", null, "https://a.ru/news/1"))
        // страница, отданная «на скачивание», — файл
        assertEquals(FileKind.FILE, FileProbe.classify("text/html", "attachment; filename=\"page.html\"", "https://a.ru/x"))
        assertEquals(FileKind.MEDIA, FileProbe.classify("video/mp4", null, "https://a.ru/v"))
        assertEquals(FileKind.MEDIA, FileProbe.classify("audio/mpeg", null, "https://a.ru/a"))
        assertEquals(FileKind.MEDIA, FileProbe.classify("application/vnd.apple.mpegurl", null, "https://a.ru/live"))
        assertEquals(FileKind.MEDIA, FileProbe.classify("application/octet-stream", null, "https://a.ru/movie.mkv"))
        assertEquals(FileKind.FILE, FileProbe.classify("application/octet-stream", null, "https://a.ru/setup.exe"))
        assertEquals(FileKind.FILE, FileProbe.classify("image/jpeg", null, "https://a.ru/i"))
        assertEquals(FileKind.PAGE, FileProbe.classify(null, null, "https://a.ru/page"))
        assertEquals(FileKind.FILE, FileProbe.classify(null, null, "https://a.ru/book.epub"))
    }

    @Test fun linksWorthChecking() {
        assertFalse("видеосайт — сразу yt-dlp", FileProbe.worthProbing("https://www.youtube.com/watch?v=x"))
        assertFalse(FileProbe.worthProbing("https://m.vk.com/video1_2"))
        assertTrue("явный файл и на видеосайте", FileProbe.worthProbing("https://vk.com/doc1_2/report.pdf"))
        assertTrue(FileProbe.worthProbing("https://example.com/page"))
        assertFalse(FileProbe.worthProbing("ftp://example.com/a.zip"))
        assertTrue(FileProbe.looksLikeFile("https://site.ru/files/doc.pdf?x=1#p2"))
        assertTrue(FileProbe.looksLikeFile("https://site.ru/app-release.APK"))
        assertFalse("видео качает yt-dlp", FileProbe.looksLikeFile("https://site.ru/video.mp4"))
        assertFalse(FileProbe.looksLikeFile("https://site.ru/page"))
        assertFalse(FileProbe.looksLikeFile("https://site.ru/"))
    }

    @Test fun normalizeLinks() {
        val n = FileProbe.normalize("https://пример.рф/файл 1.zip#top")
        assertEquals("https://" + java.net.IDN.toASCII("пример.рф") + "/%D1%84%D0%B0%D0%B9%D0%BB%201.zip", n)
        assertEquals("https://a.ru/x?q=%7Cy", FileProbe.normalize("https://a.ru/x?q=|y"))
        assertEquals("https://a.ru/x%20y.pdf", FileProbe.normalize("  https://a.ru/x%20y.pdf "))
    }

    @Test fun sourceTilesAndIframeRecognition() {
        assertTrue(BrowserStore.SITES.any { it.title == "Dailymotion" })
        assertTrue(BrowserStore.SITES.any { it.title == "Facebook" })
        assertNull(MediaSniffer.embedKind("https://example.org/?next=https://kick.com/"))
        assertNull(MediaSniffer.embedKind("https://kick.com/channel"))
        assertNull(MediaSniffer.embedKind("https://streamable.com.evil.test/e/sample"))
        assertEquals(str(R.string.xa_player_prefix, "Streamable"), MediaSniffer.embedKind("https://streamable.com/e/sample"))
    }

    // ---------- Links.platform по границе домена ----------
    @Test fun platformsByDomainBoundary() {
        assertEquals("Netflix", Links.platform("https://www.netflix.com/watch/1"))
        assertEquals("Dropbox", Links.platform("https://www.dropbox.com/s/1/v.mp4"))
        assertEquals("Vkusvill", Links.platform("https://vkusvill.ru/video"))
        assertEquals("Book", Links.platform("https://book.ru/v"))
        assertEquals("Notyoutube", Links.platform("https://notyoutube.com/v"))
        assertEquals("YouTube", Links.platform("https://music.youtube.com/watch?v=1"))
        assertEquals("YouTube", Links.platform("https://youtu.be/abc"))
        assertEquals("VK", Links.platform("https://m.vk.com/video-1_2"))
        assertEquals("X", Links.platform("https://mobile.twitter.com/a/status/1"))
        assertEquals("Twitch", Links.platform("https://www.twitch.tv/x"))
        assertEquals(str(R.string.xa_platform_dzen), Links.platform("https://zen.yandex.ru/video/1"))
        assertEquals("OK", Links.platform("https://ok.ru/video/1"))
    }

    // ---------- Браузер, конвертация ----------
    @Test fun sniffMedia() {
        assertEquals("HLS", MediaSniffer.kindOf("https://cdn.site.ru/v/abc/master.m3u8?token=1"))
        assertEquals("DASH", MediaSniffer.kindOf("https://cdn.site.ru/v/manifest.mpd"))
        assertEquals("MP4", MediaSniffer.kindOf("https://cdn.site.ru/files/video.mp4?range=0-100"))
        assertEquals("MP4", MediaSniffer.kindOf("https://cdn.site.ru/get?file=clip.mp4"))
        assertEquals(str(R.string.xa_kind_audio_ext, "MP3"), MediaSniffer.kindOf("https://x.ru/a/song.mp3"))
        assertNull(MediaSniffer.kindOf("https://cdn.site.ru/v/seg-12-v1.ts"))
        assertNull(MediaSniffer.kindOf("https://cdn.site.ru/v/chunk-5.m4s"))
        assertNull(MediaSniffer.kindOf("https://cdn.site.ru/v/init.mp4"))
        assertNull(MediaSniffer.kindOf("https://site.ru/page.html"))
        assertNull(MediaSniffer.kindOf("blob:https://site.ru/123"))
        assertNull(MediaSniffer.kindOf("https://site.ru/style.css"))

        val s = MediaSniffer()
        assertTrue(s.offer("https://cdn.site.ru/files/video.mp4?range=0-100"))
        assertFalse(s.offer("https://cdn.site.ru/files/video.mp4?range=100-200"))
        assertTrue(s.offer("https://cdn.site.ru/hls/master.m3u8?t=1"))
        assertFalse(s.offer("https://cdn.site.ru/hls/seg1.ts"))
        assertEquals(2, s.items().size)
        assertTrue(s.items()[1].label.startsWith("HLS · cdn.site.ru"))
        s.clear()
        assertEquals(0, s.items().size)
    }

    // ---------- Браузер: плееры на странице, история; ссылки ----------
    @Test fun pageScan() {
        assertEquals(str(R.string.xa_player_prefix, "YouTube"), MediaSniffer.embedKind("https://www.youtube.com/embed/abcdefghijk?rel=0"))
        assertEquals(str(R.string.xa_player_prefix, "VK"), MediaSniffer.embedKind("https://vk.com/video_ext.php?oid=-1&id=2"))
        assertNull(MediaSniffer.embedKind("https://ads.example.com/frame.html"))
        val raw = org.json.JSONObject.quote("""[["https://cdn.x.ru/v/stream","video"],["https://rutube.ru/play/embed/abc","iframe"],["https://ads.x.ru/f","iframe"],["blob:https://x.ru/1","video"]]""")
        val pairs = MediaSniffer.parseScan(raw)
        assertEquals(4, pairs.size)
        val s = MediaSniffer()
        pairs.forEach { (u, h) -> s.offerFromPage(u, h) }
        assertEquals(2, s.items().size)
        assertEquals(str(R.string.home_video), s.items()[0].kind)
        assertTrue(s.items()[1].embed)
        assertEquals(emptyList<Pair<String, String>>(), MediaSniffer.parseScan("null"))
    }

    @Test fun linksAndPlatforms() {
        assertEquals(listOf("https://youtu.be/abc", "https://vk.com/video-1_2"),
            Links.urls("смотри https://youtu.be/abc, и (https://vk.com/video-1_2) https://youtu.be/abc"))
        assertEquals("YouTube", Links.platform("https://m.youtube.com/watch?v=1"))
        assertEquals("VK", Links.platform("https://vkvideo.ru/video-1_2"))
        assertEquals("X", Links.platform("https://x.com/a/status/1"))
        assertEquals("Example", Links.platform("https://www.example.com/v"))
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
