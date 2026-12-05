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
class NetworkPolicyTest {

    @Test fun retryDecisionHonorsPerTaskMeteredPermissionAndCapsEveryPath() {
        val mobile = NetworkGate.Net(true, false)
        val offline = NetworkGate.Net(false, false)
        val task = taskS58()
        val permitted = task.copy(allowMetered = true)
        assertEquals(NetworkGate.RetryDecision.RETRY, NetworkGate.retryDecision(permitted, 1, mobile, true))
        assertEquals(NetworkGate.RetryDecision.WAIT_WIFI, NetworkGate.retryDecision(task, 1, mobile, true))
        assertEquals(NetworkGate.RetryDecision.WAIT_NETWORK, NetworkGate.retryDecision(permitted, 1, offline, true))
        listOf(task, permitted).forEach { t ->
            listOf(mobile, offline).forEach { n ->
                assertEquals(NetworkGate.RetryDecision.STOP, NetworkGate.retryDecision(t, 6, n, true))
            }
        }
    }

    @Test fun enablingWifiOnlyBlocksRunningMobileTasksExceptOverrides() {
        val mobile = NetworkGate.Net(true, false)
        assertTrue(NetworkGate.allowedFor(taskS58(), mobile, false))
        assertFalse(NetworkGate.allowedFor(taskS58(), mobile, true))
        assertTrue(NetworkGate.allowedFor(taskS58(allowMetered = true), mobile, true))
        assertEquals(Wait.WAIT_WIFI, NetworkGate.waitKind(mobile, true))
    }


    @Test fun proxyAddressCannotSilentlyLoseItsSchemeOrCredentials() {
        assertNull(NetProxy.parse("https://proxy.example:8080"))
        assertNull(NetProxy.parse("http://user:password@proxy.example:8080"))
        assertEquals(java.net.Proxy.Type.HTTP, NetProxy.parse("proxy.example:8080")?.type())
        assertEquals(java.net.Proxy.Type.SOCKS, NetProxy.parse("socks5://[::1]:1080")?.type())
    }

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
        assertFalse(NetworkGate.allowedFor(taskS58(), mobile, wifiOnly = true))
        assertTrue("«Скачать по мобильной сети»", NetworkGate.allowedFor(taskS58(allowMetered = true), mobile, wifiOnly = true))
        assertFalse("без сети не помогает", NetworkGate.allowedFor(taskS58(allowMetered = true), none, wifiOnly = true))
        assertFalse(NetworkGate.allowedFor(taskS58(allowMetered = true), captive, wifiOnly = false))
        assertTrue("конвертация — без сети", NetworkGate.allowedFor(taskS58(job = "mp3"), none, wifiOnly = true))
        assertTrue(NetworkGate.allowedFor(taskS58(), mobile, wifiOnly = false))
    }

    // ---------- Причина ожидания — enum, а не сравнение строк ----------
    @Test fun waitKindFromNetwork() {
        val wifi = NetworkGate.Net(connected = true, unmetered = true, wifi = true)
        val mobile = NetworkGate.Net(connected = true, unmetered = false)
        assertEquals(Wait.QUEUE, NetworkGate.waitKind(wifi, wifiOnly = true))
        assertEquals(Wait.WAIT_WIFI, NetworkGate.waitKind(mobile, wifiOnly = true))
        assertEquals(Wait.QUEUE, NetworkGate.waitKind(mobile, wifiOnly = false))
        assertEquals(Wait.NO_NETWORK, NetworkGate.waitKind(NetworkGate.Net(false, false), wifiOnly = false))
        assertEquals(Wait.CAPTIVE, NetworkGate.waitKind(NetworkGate.Net(true, true, captive = true), wifiOnly = false))
    }

    // ---------- D4: короткие обрывы сети ----------
    @Test fun networkGraceDelays() {
        val wifi = NetworkGate.Net(connected = true, unmetered = true)
        val mobile = NetworkGate.Net(connected = true, unmetered = false)
        val none = NetworkGate.Net(connected = false, unmetered = false)
        val portal = NetworkGate.Net(connected = true, unmetered = true, validated = false, captive = true)
        assertEquals(0L, NetworkGate.stopDelay(wifi, wifiOnly = true))
        assertEquals(0L, NetworkGate.stopDelay(mobile, wifiOnly = false))
        assertEquals(NetworkGate.WIFI_ONLY_GRACE, NetworkGate.stopDelay(mobile, wifiOnly = true))
        assertEquals(NetworkGate.LOST_GRACE, NetworkGate.stopDelay(none, wifiOnly = false))
        assertFalse(NetworkGate.allowed(portal, wifiOnly = false))
        assertTrue(NetworkGate.waitReason(portal, wifiOnly = false)!!.contains(str(R.string.xa_wait_captive)))
        assertNull(NetworkGate.waitReason(mobile, wifiOnly = false))
        assertTrue(NetworkGate.waitReason(mobile, wifiOnly = true)!!.startsWith(str(R.string.xa_wait_wifi_off)))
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

    // ---------- D5: VPN и Wi-Fi ----------
    private fun taskS58(allowMetered: Boolean = false, job: String? = null) = DownloadTask(
        url = "https://youtu.be/x", title = "x", thumbnail = null, platform = "YouTube",
        quality = "720p", selector = "b", audioOnly = false, allowMetered = allowMetered, job = job,
    )
}
