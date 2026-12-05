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
class DirectDownloadTest {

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

    private fun server(size: Int): Server = Server(Random(size).nextBytes(size)).also { servers += it }

    private fun outFile(name: String = "test.bin"): File = Files.createTempDirectory("g515").toFile().also { dirs += it }.let { File(it, name) }

    private val prefs get() = androidx.preference.PreferenceManager.getDefaultSharedPreferences(App.instance)

    @After fun tearDown() {
        servers.forEach { it.stop() }
        dirs.forEach { it.deleteRecursively() }
    }
}
