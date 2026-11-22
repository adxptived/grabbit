package com.ytloader.app

import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

import com.ytloader.app.ui.ThumbPlan
import com.ytloader.app.ui.ThumbPlan.Act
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
import java.io.File
import java.io.IOException
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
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

/** Проверки 5.15: файлы по прямой ссылке, картинки страниц, субтитры, сжатие, задачи без yt-dlp. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class Stage515Test {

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

    @Test fun fileNames() {
        assertEquals("Отчёт.pdf", FileProbe.nameFrom("attachment; filename*=UTF-8''%D0%9E%D1%82%D1%87%D1%91%D1%82.pdf", "https://a.ru/get", null))
        assertEquals("report.pdf", FileProbe.nameFrom("attachment; filename=\"report.pdf\"", "https://a.ru/get", null))
        // RFC 5987 главнее простого имени
        assertEquals("Новый.zip", FileProbe.nameFrom("attachment; filename=\"new.zip\"; filename*=UTF-8''%D0%9D%D0%BE%D0%B2%D1%8B%D0%B9.zip", "https://a.ru/", null))
        assertEquals("£ rates.txt", FileProbe.dispositionName("attachment; filename*=iso-8859-1'en'%A3%20rates.txt"))
        assertEquals("a \"b\".txt", FileProbe.dispositionName("inline; filename=\"a \\\"b\\\".txt\""))
        assertNull(FileProbe.dispositionName("attachment"))
        // скрипт с типом PDF — это PDF
        assertEquals("download.pdf", FileProbe.nameFrom(null, "https://a.ru/download.php?id=5", "application/pdf"))
        assertEquals("archive.zip", FileProbe.nameFrom(null, "https://a.ru/files/archive", "application/zip"))
        assertEquals("Мой файл.zip", FileProbe.nameFrom(null, "https://a.ru/files/%D0%9C%D0%BE%D0%B9%20%D1%84%D0%B0%D0%B9%D0%BB.zip", null))
        // имени в ссылке нет — по сайту, «.com» не расширение
        assertEquals("example.com.zip", FileProbe.nameFrom(null, "https://www.example.com/", "application/zip"))
        assertEquals("a+b.txt", FileProbe.nameFromUrl("https://a.ru/a+b.txt"))
    }

    @Test fun latin1Mojibake() {
        val utf8AsLatin1 = String("Файл.txt".toByteArray(Charsets.UTF_8), Charsets.ISO_8859_1)
        assertEquals("Файл.txt", FileProbe.fixLatin1(utf8AsLatin1))
        assertEquals("café.txt", FileProbe.fixLatin1("café.txt"))
        assertEquals("plain.txt", FileProbe.fixLatin1("plain.txt"))
        assertEquals("Файл.txt", FileProbe.dispositionName("attachment; filename=\"$utf8AsLatin1\""))
    }

    @Test fun sanitizeAndExt() {
        assertEquals("a_b_c__.zip", FileProbe.sanitize("a/b:c*?.zip"))
        assertEquals("", FileProbe.sanitize("..."))
        assertEquals("", FileProbe.sanitize("///"))
        val long = FileProbe.sanitize("я".repeat(300) + ".docx")
        assertTrue(long.endsWith(".docx"))
        assertTrue(long.toByteArray(Charsets.UTF_8).size <= 180)
        assertEquals("pdf", FileProbe.extOf("Отчёт.PDF"))
        assertEquals("gz", FileProbe.extOf("archive.tar.gz"))
        assertEquals("", FileProbe.extOf(".bashrc"))
        assertEquals("", FileProbe.extOf("file."))
        assertEquals("", FileProbe.extOf("version 1.2"))
        assertEquals("", FileProbe.extOf("name.verylongext"))
        assertEquals("zip", FileProbe.extForMime("application/zip; charset=binary"))
        assertNull(FileProbe.extForMime("application/octet-stream"))
        assertTrue(FileProbe.isImage("image/webp", "x"))
        assertTrue(FileProbe.isImage(null, "photo.JPG"))
        assertFalse(FileProbe.isImage("application/pdf", "a.pdf"))
    }

    @Test fun typeLabels() {
        assertEquals(R.string.ft_archive, FileProbe.typeLabel("a.7z", null))
        assertEquals(R.string.ft_app, FileProbe.typeLabel("app.apk", null))
        assertEquals(R.string.ft_doc, FileProbe.typeLabel("x", "application/pdf"))
        assertEquals(R.string.ft_image, FileProbe.typeLabel("x", "image/png"))
        assertEquals(R.string.ft_book, FileProbe.typeLabel("b.fb2", null))
        assertEquals(R.string.ft_file, FileProbe.typeLabel("data", "application/octet-stream"))
    }

    @Test fun normalizeLinks() {
        val n = FileProbe.normalize("https://пример.рф/файл 1.zip#top")
        assertEquals("https://" + java.net.IDN.toASCII("пример.рф") + "/%D1%84%D0%B0%D0%B9%D0%BB%201.zip", n)
        assertEquals("https://a.ru/x?q=%7Cy", FileProbe.normalize("https://a.ru/x?q=|y"))
        assertEquals("https://a.ru/x%20y.pdf", FileProbe.normalize("  https://a.ru/x%20y.pdf "))
    }

    @Test fun cookiesStayOnTheirSite() {
        val h = mapOf("Cookie" to "s=1", "Referer" to "https://a.ru/p", "User-Agent" to "UA")
        assertEquals(h, FileProbe.headersFor("https://a.ru/f.zip", "https://a.ru/get", h))
        assertEquals(h, FileProbe.headersFor("https://dl.a.ru/f.zip", "https://a.ru/get", h))
        val other = FileProbe.headersFor("https://cdn.other.com/f.zip", "https://a.ru/get", h)
        assertNull(other["Cookie"])
        assertEquals("https://a.ru/p", other["Referer"])
        assertEquals(-1L, FileProbe.totalFromRange(null))
        assertEquals(12345L, FileProbe.totalFromRange("bytes 0-0/12345"))
        assertEquals(-1L, FileProbe.totalFromRange("bytes 0-0/*"))
    }

    @Test fun fileErrorTexts() {
        assertEquals(R.string.file_err_403, FileErrors.textFor(HttpStatusException(403, "x")))
        assertEquals(R.string.file_err_404, FileErrors.textFor(HttpStatusException(410, "x")))
        assertEquals(R.string.file_err_429, FileErrors.textFor(HttpStatusException(429, "x")))
        assertEquals(R.string.file_err_5xx, FileErrors.textFor(HttpStatusException(503, "x")))
        assertEquals(R.string.file_err_http, FileErrors.textFor(HttpStatusException(418, "x")))
        assertEquals(R.string.file_err_incomplete, FileErrors.textFor(FileDownloader.Incomplete(1, 2)))
        assertNull(FileErrors.textFor(IOException("reset")))
        assertTrue(FileErrors.retryable(503))
        assertTrue(FileErrors.retryable(429))
        assertFalse(FileErrors.retryable(404))
    }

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

    private fun server(size: Int): Server = Server(Random(size).nextBytes(size)).also { servers += it }
    private fun outFile(name: String = "test.bin"): File = Files.createTempDirectory("g515").toFile().also { dirs += it }.let { File(it, name) }

    private val prefs get() = androidx.preference.PreferenceManager.getDefaultSharedPreferences(App.instance)

    @Test fun fileCardAndDownloaderReuseProbeOnlyOnSameRoute() {
        val s = server(100)
        val url = s.url()
        assertEquals(100L, InfoFetcher.fileInfo(url)?.file?.size)
        assertEquals(100L, FileProbe.probeCached(url, mapOf("User-Agent" to DownloadService.BROWSER_UA)).size)
        assertEquals(1, s.heads.get())

        prefs.edit().putBoolean("proxy_enabled", true).commit()
        try {
            org.junit.Assert.assertThrows(IOException::class.java) { FileProbe.probeCached(url) }
            assertEquals(1, s.heads.get())
        } finally {
            prefs.edit().remove("proxy_enabled").commit()
        }
    }

    @Test fun proxyAddressCannotSilentlyLoseItsSchemeOrCredentials() {
        assertNull(NetProxy.parse("https://proxy.example:8080"))
        assertNull(NetProxy.parse("http://user:password@proxy.example:8080"))
        assertEquals(java.net.Proxy.Type.HTTP, NetProxy.parse("proxy.example:8080")?.type())
        assertEquals(java.net.Proxy.Type.SOCKS, NetProxy.parse("socks5://[::1]:1080")?.type())
    }

    @Test fun httpProxyIsUsedForProbeAndDownloadEvenIfSettingChangesMidAttempt() {
        val origin = server(100)
        val proxy = server(200)
        val url = origin.url()
        assertEquals(100L, FileProbe.probeCached(url).size)

        prefs.edit().putString("proxy_url", proxy.url().substringBefore("/files")).putBoolean("proxy_enabled", true).commit()
        val endpoint = NetProxy.endpoint()
        val info = FileProbe.probeCached(url, endpoint = endpoint)
        assertEquals(200L, info.size)
        val output = outFile()
        val downloader = FileDownloader(output, emptyMap(), endpoint = endpoint)

        prefs.edit().remove("proxy_enabled").remove("proxy_url").commit()
        downloader.run(info)
        assertArrayEquals(proxy.data, output.readBytes())
        assertEquals(0, origin.gets.get())
        assertEquals(1, proxy.gets.get())
        assertEquals(100L, FileProbe.probeCached(url).size)
    }

    @Test fun retrySettingAndDiskSpaceArePreservedInTurbo() {
        prefs.edit().putString("speed_profile", "turbo").putString("retries", "3").commit()
        try {
            val request = com.yausername.youtubedl_android.YoutubeDLRequest("https://example.com")
            Engine.applyCommon(request)
            val command = request.buildCommand()
            assertEquals("3", command[command.indexOf("--retries") + 1])
            assertEquals(2_309_715_200L, DownloadService.requiredSpace(1_000_000_000L))
        } finally {
            prefs.edit().remove("speed_profile").remove("retries").commit()
        }
    }

    @Test fun sourceTilesAndIframeRecognition() {
        assertTrue(BrowserStore.SITES.any { it.title == "Dailymotion" })
        assertTrue(BrowserStore.SITES.any { it.title == "Facebook" })
        assertNull(MediaSniffer.embedKind("https://example.org/?next=https://kick.com/"))
        assertNull(MediaSniffer.embedKind("https://kick.com/channel"))
        assertNull(MediaSniffer.embedKind("https://streamable.com.evil.test/e/sample"))
        assertEquals(str(R.string.xa_player_prefix, "Streamable"), MediaSniffer.embedKind("https://streamable.com/e/sample"))
    }

    @After fun tearDown() {
        servers.forEach { it.stop() }
        dirs.forEach { it.deleteRecursively() }
    }

    @Test fun probeHeadersOfFile() {
        val s = server(300_000)
        val rf = FileProbe.probe(s.url(), timeoutMs = 5000)
        assertEquals(FileKind.FILE, rf.kind)
        assertEquals(300_000L, rf.size)
        assertTrue(rf.ranges)
        assertEquals("test.bin", rf.name)
        assertEquals("\"v1\"", rf.validator)
        // переадресация — имя по конечной ссылке
        val r = FileProbe.probe(s.url("/redirect"), timeoutMs = 5000)
        assertTrue(r.url.endsWith("/files/report.pdf"))
        assertEquals("report.pdf", r.name)
        assertEquals(FileKind.PAGE, FileProbe.probe(s.url("/page"), timeoutMs = 5000).kind)
        try {
            FileProbe.probe(s.url("/missing/a.zip"), timeoutMs = 5000)
            fail("404 должен быть ошибкой")
        } catch (e: HttpStatusException) {
            assertEquals(404, e.code)
        }
    }

    @Test fun probeWithoutHeadUsesFirstByte() {
        val s = server(200_000).apply { noHead = true }
        val rf = FileProbe.probe(s.url(), timeoutMs = 5000)
        assertEquals(200_000L, rf.size)
        assertTrue(rf.ranges)
        assertEquals(FileKind.FILE, rf.kind)
    }

    @Test fun fileChangesSizeBetweenProbeAndGet() {
        val old = server(16_384)
        val current = server(24_576)
        val metadata = FileProbe.probe(old.url()).copy(url = current.url())
        val target = outFile()
        val seen = mutableListOf<Pair<Long, Long>>()
        FileDownloader(target, emptyMap(), retries = 0) { have, total, _ -> seen += have to total }.run(metadata)
        assertEquals(24_576L to 24_576L, seen.last())
        assertArrayEquals(current.data, target.readBytes())
    }

    @Test fun unversionedPartialFileRestartsFromBeginning() {
        val current = server(16_384).apply { data.fill(1) }
        val metadata = FileProbe.probe(current.url()).copy(validator = null)
        val target = outFile()
        val loader = FileDownloader(target, emptyMap(), retries = 0)
        loader.part.writeBytes(ByteArray(8192))
        loader.state.writeText("grabbit-parts 1\n16384 -\n")
        loader.run(metadata)
        assertArrayEquals(current.data, target.readBytes())
    }

    @Test fun downloadSmallFile() {
        val s = server(150_000)
        val out = outFile()
        val rf = FileProbe.probe(s.url(), timeoutMs = 5000)
        var last = 0L
        FileDownloader(out, emptyMap(), connections = 4) { done, _, _ -> last = done }.run(rf)
        assertArrayEquals(s.data, out.readBytes())
        assertEquals(150_000L, last)
        assertFalse(File(out.path + ".part").exists())
        assertFalse(File(out.path + ".parts").exists())
        assertTrue("маленький файл — одним соединением", s.ranged.isEmpty())
    }

    @Test fun bigFileInSeveralConnections() {
        val s = server(9 shl 20)
        val out = outFile()
        val rf = FileProbe.probe(s.url(), timeoutMs = 5000)
        FileDownloader(out, emptyMap(), connections = 4).run(rf)
        assertArrayEquals(s.data, out.readBytes())
        // 9 МБ — четыре куска по своим соединениям
        assertEquals(4, s.ranged.size)
        assertFalse(File(out.path + ".parts").exists())
    }

    @Test fun serverIgnoringRangesFallsBackToOneStream() {
        val s = server(5 shl 20).apply { ranges = false; fakeRanges = true }
        val out = outFile()
        val rf = FileProbe.probe(s.url(), timeoutMs = 5000)
        assertTrue("сервер обещает части", rf.ranges)
        FileDownloader(out, emptyMap(), connections = 4).run(rf)
        assertArrayEquals(s.data, out.readBytes())
    }

    @Test fun resumeAfterBrokenConnection() {
        val s = server(2_000_000).apply { cutAt = 700_000 }
        val out = outFile()
        val rf = FileProbe.probe(s.url(), timeoutMs = 5000)
        try {
            FileDownloader(out, emptyMap(), connections = 1, retries = 0).run(rf)
            fail("обрыв без повторов — ошибка")
        } catch (e: IOException) {
            // ожидаемо
        }
        val part = File(out.path + ".part")
        assertTrue(part.exists())
        val have = part.length()
        assertTrue("недокачанное сохранено: $have", have in 1..700_000)
        FileDownloader(out, emptyMap(), connections = 1).run(FileProbe.probe(s.url(), timeoutMs = 5000))
        assertArrayEquals(s.data, out.readBytes())
        assertEquals("продолжение с того же места", listOf("bytes=$have-"), s.ranged.toList())
    }

    @Test fun invalidResumeRangeRestartsFromBeginning() {
        val s = server(1_500_000).apply { cutAt = 400_000; wrongRangeStart = true }
        val out = outFile()
        FileDownloader(out, emptyMap(), connections = 1, retries = 2).run(FileProbe.probe(s.url(), timeoutMs = 5000))
        assertArrayEquals(s.data, out.readBytes())
        assertEquals(1, s.ranged.size)
        assertEquals(3, s.gets.get())
    }

    @Test fun retriesInsideOneRun() {
        val s = server(1_500_000).apply { cutAt = 400_000 }
        val out = outFile()
        FileDownloader(out, emptyMap(), connections = 1, retries = 2).run(FileProbe.probe(s.url(), timeoutMs = 5000))
        assertArrayEquals(s.data, out.readBytes())
        assertEquals(1, s.ranged.size)
    }

    @Test fun stopKeepsPartAndResumes() {
        val s = server(6 shl 20).apply { delayMs = 15 }
        val out = outFile()
        val rf = FileProbe.probe(s.url(), timeoutMs = 5000)
        val d = FileDownloader(out, emptyMap(), connections = 3)
        var error: Throwable? = null
        val t = Thread { try { d.run(rf) } catch (e: Throwable) { error = e } }
        t.start()
        Thread.sleep(400)
        d.stop()
        t.join(10_000)
        assertFalse(t.isAlive)
        assertTrue("пауза — Stopped, а не ошибка: $error", error is FileDownloader.Stopped)
        assertTrue(File(out.path + ".part").exists())
        assertTrue(File(out.path + ".parts").exists())
        assertFalse(out.exists())
        s.delayMs = 0
        s.ranged.clear()
        FileDownloader(out, emptyMap(), connections = 3).run(FileProbe.probe(s.url(), timeoutMs = 5000))
        assertArrayEquals(s.data, out.readBytes())
        // продолжили куски, а не начали заново: ни один кусок не с нуля
        assertTrue(s.ranged.toList().toString(), s.ranged.none { it == "bytes=0-" || it.startsWith("bytes=0-") })
    }

    @Test fun changedFileStartsOver() {
        val s = server(1_000_000).apply { cutAt = 300_000 }
        val out = outFile()
        runCatching { FileDownloader(out, emptyMap(), retries = 0).run(FileProbe.probe(s.url(), timeoutMs = 5000)) }
        assertTrue(File(out.path + ".part").length() > 0)
        // на сервере другой файл (другой ETag) — старый кусок не годится
        val rf = FileProbe.probe(s.url(), timeoutMs = 5000).copy(validator = "\"v2\"")
        s.ranged.clear()
        FileDownloader(out, emptyMap()).run(rf)
        assertArrayEquals(s.data, out.readBytes())
        assertTrue(s.ranged.isEmpty())
    }

    @Test fun missingFileIsHttpError() {
        val s = server(10)
        val out = outFile()
        val rf = RemoteFile(s.url("/missing/x.zip"), "x.zip", null, -1, false, FileKind.FILE)
        try {
            FileDownloader(out, emptyMap()).run(rf)
            fail("404 — ошибка")
        } catch (e: HttpStatusException) {
            assertEquals(404, e.code)
        }
    }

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
        val j = JSONObject("""
            {"subtitles": {"en": [{"ext":"vtt"}], "ru": [{"ext":"vtt"}], "live_chat": [{"ext":"json"}], "de": []},
             "automatic_captions": {"en-orig": [{"ext":"vtt"}], "ru": [{"ext":"vtt"}], "fr": [{"ext":"vtt"}]}}
        """)
        val t = Subtitles.tracks(j)
        assertEquals(listOf("sub:ru", "sub:en", "auto:en-orig"), t.map { it.selector })
        val ruName = java.util.Locale.forLanguageTag("ru").getDisplayName(java.util.Locale.getDefault()).replaceFirstChar { it.uppercaseChar() }
        assertEquals(ruName, t[0].name)
        assertEquals(str(R.string.xa_sub_auto, Subtitles.langName("en")), t[2].name)
        val auto = Subtitles.tracks(JSONObject("""{"automatic_captions": {"de-orig": [{"ext":"vtt"}], "ru": [{"ext":"vtt"}], "en": [{"ext":"vtt"}]}}"""))
        assertEquals(listOf("auto:de-orig", "auto:ru"), auto.map { it.selector })
        assertEquals(str(R.string.xa_sub_ru_autotrans), auto[1].name)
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

    // ---------- Ссылка без видео, задачи без yt-dlp ----------

    @Test fun noVideoErrors() {
        assertTrue(YtErrors.isNoVideo("ERROR: Unsupported URL: https://example.com/a"))
        assertTrue(YtErrors.isNoVideo("WARNING: x\nERROR: [Instagram] Cx1: No video formats found!; please report"))
        assertTrue(YtErrors.isNoVideo("ERROR: [twitter] 123: No video could be found in this tweet"))
        assertFalse(YtErrors.isNoVideo("ERROR: [generic] Unable to download webpage: HTTP Error 404: Not Found"))
        assertFalse(YtErrors.isNoVideo("ERROR: [youtube] x: Private video"))
    }

    private fun task(job: String?, stage: Stage = Stage.VIDEO) = DownloadTask(
        url = "https://a.ru/f.zip", title = "f", thumbnail = null, platform = "Сайт",
        quality = "Архив · ZIP", selector = "", audioOnly = false, job = job, stage = stage,
    )

    @Test fun jobKinds() {
        assertTrue(task("file").isFileJob)
        assertFalse(task("file").isLocalJob)
        assertTrue(task("subs").isSubsJob && task("text").isSubsJob)
        assertFalse(task("subs").isLocalJob)
        listOf("mp3", "m4a", "trim", "compress").forEach { assertTrue(it, task(it).isLocalJob) }
        assertFalse(task(null).isLocalJob)
        assertEquals(str(R.string.xa_stage_file), task("file").stageTitle)
        assertEquals(str(R.string.xa_stage_subs), task("subs").stageTitle)
        assertEquals(str(R.string.adapter_obrabotka), task("compress", Stage.POSTPROCESS).stageTitle)
        assertEquals(Stage.VIDEO.title, task(null).stageTitle)
    }

    @Test fun filesNeedNetworkLocalJobsDoNot() {
        val none = NetworkGate.Net(connected = false, unmetered = false)
        val mobile = NetworkGate.Net(connected = true, unmetered = false)
        assertFalse("файлу нужна сеть", NetworkGate.allowedFor(task("file"), none, wifiOnly = false))
        assertFalse("и Wi-Fi, если так настроено", NetworkGate.allowedFor(task("file"), mobile, wifiOnly = true))
        assertTrue(NetworkGate.allowedFor(task("file").copy(allowMetered = true), mobile, wifiOnly = true))
        assertFalse(NetworkGate.allowedFor(task("subs"), none, wifiOnly = false))
        assertTrue("сжатие — без сети", NetworkGate.allowedFor(task("compress"), none, wifiOnly = true))
    }

    @Test fun fileTaskPersists() {
        val t = task("file").copy(referer = "https://a.ru/page", userAgent = "UA/1", expectedSize = 4096)
        val back = DownloadRepo.fromJson(DownloadRepo.toJson(t))!!
        assertEquals("file", back.job)
        assertEquals("", back.selector)
        assertEquals("https://a.ru/page", back.referer)
        assertEquals("UA/1", back.userAgent)
        assertEquals(4096L, back.expectedSize)
        assertTrue(back.isFileJob)
    }

    @Test fun placeholderIconIsNotAdoptedAsPicture() {
        val file = File("/data/thumbs/t1.jpg")
        // в строке значок файла, появилось превью картинки — показать его, а не «принять» значок
        assertNotEquals(Act.ADOPT, ThumbPlan.decide(true, R.drawable.thumb_file, R.drawable.thumb_file, loading = false, model = file))
        assertEquals(Act.ADOPT, ThumbPlan.decide(true, "https://a.ru/i.jpg", "https://a.ru/i.jpg", loading = false, model = file))
    }
}
