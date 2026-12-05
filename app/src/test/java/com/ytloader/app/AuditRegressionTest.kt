package com.ytloader.app

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Регрессии по аудиту 2026-11-30: разбор ссылок, плейлисты, кодирование URL и лимиты. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AuditRegressionTest {

    // ---------- N-01 / N-02: ID видео только с настоящего хоста YouTube ----------
    @Test fun youtubeIdRequiresRealHost() {
        assertEquals("dQw4w9WgXcQ", LinkParser.youtubeId("https://www.youtube.com/watch?v=dQw4w9WgXcQ"))
        assertEquals("dQw4w9WgXcQ", LinkParser.youtubeId("https://youtu.be/dQw4w9WgXcQ?si=1"))
        assertEquals("dQw4w9WgXcQ", LinkParser.youtubeId("https://m.youtube.com/shorts/dQw4w9WgXcQ"))
        assertEquals("dQw4w9WgXcQ", LinkParser.youtubeId("https://music.youtube.com/watch?v=dQw4w9WgXcQ"))
        assertEquals("dQw4w9WgXcQ", LinkParser.youtubeId("https://www.youtube-nocookie.com/embed/dQw4w9WgXcQ"))
        assertEquals("dQw4w9WgXcQ", LinkParser.youtubeId("HTTPS://WWW.YOUTUBE.COM/watch?v=dQw4w9WgXcQ"))
        // чужие хосты и подстроки — не YouTube
        assertNull(LinkParser.youtubeId("https://notyoutube.com/watch?v=dQw4w9WgXcQ"))
        assertNull(LinkParser.youtubeId("https://evil.test/?next=https://youtube.com/watch?v=dQw4w9WgXcQ"))
        // слишком длинный ID не обрезается до 11 символов
        assertNull(LinkParser.youtubeId("https://www.youtube.com/watch?v=dQw4w9WgXcQextra"))
        assertNull(LinkParser.youtubeId("https://www.youtube.com/playlist?list=PL123"))
    }

    @Test fun youtubeLinkParts() {
        val p = LinkParser.parse("https://www.youtube.com/watch?v=dQw4w9WgXcQ&list=PLabc&index=3&t=1m30s")!!
        assertEquals("youtube", p.site)
        assertEquals("dQw4w9WgXcQ", p.mediaId)
        assertEquals("PLabc", p.playlistId)
        assertEquals(3, p.playlistIndex)
        assertEquals(90L, p.startAt)
        assertFalse(p.isPlaylist)
        val list = LinkParser.parse("https://www.youtube.com/playlist?list=PLabc")!!
        assertTrue(list.isPlaylist)
        assertEquals(45L, LinkParser.parse("https://youtu.be/dQw4w9WgXcQ?t=45")!!.startAt)
        assertEquals(45L, LinkParser.parse("https://youtu.be/dQw4w9WgXcQ#t=45")!!.startAt)
    }

    // ---------- N-03: схема в верхнем регистре и легальная «)» ----------
    @Test fun linksFromText() {
        val text = "Смотри HTTPS://example.com/a (wiki) https://ru.wikipedia.org/wiki/Foo_(bar) https://x.ru/b)."
        val urls = Links.urls(text)
        assertTrue(urls.contains("HTTPS://example.com/a"))
        assertTrue(urls.contains("https://ru.wikipedia.org/wiki/Foo_(bar)"))
        assertTrue(urls.contains("https://x.ru/b"))
        assertEquals(urls.size, urls.distinct().size)
    }

    // ---------- N-04: emoji в ссылке кодируется целой кодовой точкой ----------
    @Test fun emojiUrlEncodedByCodePoint() {
        val n = FileProbe.normalize("https://site.ru/😀/файл.bin")
        assertTrue(n, n.contains("%F0%9F%98%80"))
        assertFalse(n, n.contains("%3F"))
        assertTrue(n, n.contains("%D1%84%D0%B0%D0%B9%D0%BB.bin"))
    }

    // ---------- N-14: счётчики просмотров ----------
    @Test fun viewCounts() {
        assertEquals(1_234_567L, YtSearch.parseViews("1 234 567 просмотров"))
        assertEquals(1_234_567L, YtSearch.parseViews("1,234,567 views"))
        assertEquals(1_200_000L, YtSearch.parseViews("1.2M views"))
        assertEquals(1_200_000L, YtSearch.parseViews("1,2 млн просмотров"))
        assertEquals(12_000L, YtSearch.parseViews("12 тыс. просмотров"))
        assertEquals(0L, YtSearch.parseViews(null))
    }

    // ---------- N-15 / N-16: субтитры ----------
    @Test fun invalidEntityAndRealRepeats() {
        val cues = Subtitles.parse(
            "WEBVTT\n\n00:00:01.000 --> 00:00:02.000\nbad &#1114112; text\n\n" +
                "00:00:05.000 --> 00:00:06.000\nПовтор\n\n00:00:09.000 --> 00:00:10.000\nПовтор\n"
        )
        assertEquals(3, cues.size)
        assertTrue(cues[0].text.contains("&#1114112;"))
        // одинаковые фразы в разное время — настоящие повторы, не «катящиеся»
        assertEquals(listOf("Повтор", "Повтор"), Subtitles.dedupeRolling(cues.drop(1)).map { it.text })
    }

    // ---------- N-25: находки браузера ----------
    @Test fun sniffKeepsMeaningfulQueryAndUsesAccept() {
        assertNotEquals(MediaSniffer.dedupKey("https://site.ru/download?id=1"), MediaSniffer.dedupKey("https://site.ru/download?id=2"))
        assertEquals(MediaSniffer.dedupKey("https://site.ru/v.mp4?range=0-100"), MediaSniffer.dedupKey("https://site.ru/v.mp4?range=100-200"))
        assertEquals(str(R.string.home_video), MediaSniffer.kindOf("https://site.ru/stream", "video/mp4"))
        assertNull(MediaSniffer.kindOf("https://site.ru/api", "application/json"))
    }

    // ---------- N-19 / N-22 / N-23 / N-24: разбор плейлистов ----------
    @Test fun playlistMetadata() {
        val json = JSONObject(
            """{"_type":"playlist","title":"Сезон","playlist_count":800,"live_status":"is_upcoming","release_timestamp":1700000000,
               "entries":[{"_type":"url","id":"a","url":"https://a/1","title":"A","playlist_index":2},
                          {"_type":"url","id":"b","url":"https://a/2","title":"B","episode_number":7}]}"""
        )
        val info = InfoFetcher.parse(json, "https://example.com/list")
        assertEquals(800, info.total)
        assertTrue(info.truncated)
        assertEquals(listOf(2, 7), info.entries.map { it.episodeNo })
        assertEquals("is_upcoming", info.liveStatus)
        assertEquals(1_700_000_000_000L, info.releaseAt)

        val multi = InfoFetcher.parse(JSONObject("""{"_type":"multi_video","title":"Части","entries":[{"url":"https://a/1","title":"1"}]}"""), "https://a/p")
        assertTrue(multi.isPlaylist)
        assertEquals(1, multi.entries.size)
    }

    // ---------- N-29: SemVer с предрелизом ----------
    @Test fun semanticVersions() {
        assertTrue(AppUpdater.isNewer("5.20-beta", "5.19"))
        assertTrue(AppUpdater.isNewer("5.20", "5.20-beta"))
        assertFalse(AppUpdater.isNewer("5.20-beta", "5.20"))
        assertFalse(AppUpdater.isNewer("5.20-beta", "5.20-rc"))
    }

    // ---------- F-01: лимит скорости ----------
    @Test fun rateLimitParsing() {
        assertEquals(0L, RateLimit.parse("0"))
        assertEquals(0L, RateLimit.parse(""))
        assertEquals(1_048_576L, RateLimit.parse("1M"))
        assertEquals(512_000L, RateLimit.parse("500K"))
        assertEquals(1_572_864L, RateLimit.parse("1.5M"))
    }

    // ---------- S-08: предел числа ссылок за одно действие ----------
    @Test fun shareLimitsUrls() {
        val text = (1..50).joinToString(" ") { "https://site.ru/v/$it" }
        assertEquals(50, Links.urls(text).size)
        assertEquals(Links.MAX_SHARE_LINKS, Links.shareUrls(text).size)
    }

    // ---------- A-03: очередь в Room и соответствие модели ----------
    @Test fun roomQueueRoundTripAndAttempts() {
        val ctx = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
        val db = androidx.room.Room.inMemoryDatabaseBuilder(ctx, com.ytloader.app.data.QueueDatabase::class.java)
            .allowMainThreadQueries().build()
        try {
            val t = DownloadTask(
                url = "https://example.com/v", title = "T", thumbnail = null, platform = "YouTube",
                quality = "720p", selector = "bv*+ba/b", audioOnly = false,
            ).copy(preferredHeight = 720, availableHeights = listOf(720, 480), deferredDestinations = listOf("content://a", "/b"))
            db.queue().upsert(listOf(t.toEntity()))
            val back = db.queue().tasks().single().toTask()
            assertEquals(t.id, back.id)
            assertEquals(720, back.preferredHeight)
            assertEquals(listOf(720, 480), back.availableHeights)
            assertEquals(listOf("content://a", "/b"), back.deferredDestinations)

            db.queue().upsertAttempt(com.ytloader.app.data.AttemptEntity(t.id, 1, 100, 0, "RUNNING", null))
            db.queue().finishAttempt(t.id, 1, 200, "DONE", null)
            val attempt = db.queue().attempts(t.id).single()
            assertEquals(200, attempt.endedAt)
            assertEquals("DONE", attempt.status)

            db.queue().delete(listOf(t.id))
            assertTrue(db.queue().tasks().isEmpty())
            // внешний ключ с ON DELETE CASCADE убирает историю попыток вместе с задачей
            assertTrue(db.queue().attempts(t.id).isEmpty())
        } finally {
            db.close()
        }
    }

    // ---------- A-01: политика сетевых повторов ----------
    @Test fun retryPolicySteps() {
        val t = taskForRetry()
        val online = NetworkGate.Net(connected = true, unmetered = true)
        val offline = NetworkGate.Net(connected = false, unmetered = false)
        val policy = RetryPolicy()

        repeat(5) { i ->
            val step = policy.next(t, "Connection timed out", ipv4 = false, net = online, wifiOnly = false, forceIpv4 = false)
            assertTrue("шаг ${i + 1}: $step", step is RetryPolicy.Step.Retry)
            // повторные таймауты со второй попытки идут через IPv4
            assertEquals(i >= 1, (step as RetryPolicy.Step.Retry).useIpv4)
        }
        assertEquals(RetryPolicy.Step.Stop, policy.next(t, "timed out", false, online, false, false))

        val other = taskForRetry()
        val waiting = RetryPolicy().next(other, "timeout", false, offline, wifiOnly = false, forceIpv4 = false)
        assertTrue(waiting is RetryPolicy.Step.Waiting)
        assertEquals(Wait.NO_NETWORK, (waiting as RetryPolicy.Step.Waiting).kind)
    }

    private fun taskForRetry() = DownloadTask(
        url = "https://example.com/r", title = "R", thumbnail = null, platform = "YouTube",
        quality = "720p", selector = "bv*+ba/b", audioOnly = false,
    )
}
