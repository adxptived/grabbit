package com.ytloader.app

import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ParsingTest {

    @Test fun versionCompare() {
        assertTrue(AppUpdater.isNewer("4.5", "4.4"))
        assertTrue(AppUpdater.isNewer("4.10", "4.9"))
        assertTrue(AppUpdater.isNewer("5", "4.9.9"))
        assertFalse(AppUpdater.isNewer("4.4", "4.4"))
        assertFalse(AppUpdater.isNewer("4.4", "4.4.0"))
        assertFalse(AppUpdater.isNewer("4.3", "4.4"))
    }

    @Test fun digest() {
        val h = "a".repeat(64)
        assertEquals(h, AppUpdater.sha256FromDigest("sha256:$h"))
        assertEquals(h, AppUpdater.sha256FromDigest("SHA256:${h.uppercase()}"))
        assertNull(AppUpdater.sha256FromDigest("sha1:abc"))
        assertNull(AppUpdater.sha256FromDigest("sha256:xyz"))
        assertNull(AppUpdater.sha256FromDigest(null))
        assertNull(AppUpdater.sha256FromDigest(""))
    }

    @Test fun speedAndSections() {
        assertEquals(1024L * 1024 * 3 / 2, DownloadService.parseSpeed("1.5MiB/s"))
        assertEquals(500L * 1024, DownloadService.parseSpeed("500KiB/s"))
        assertEquals(0L, DownloadService.parseSpeed("Unknown B/s"))
        assertEquals(60L to 150L, DownloadService.sectionBounds("*60-150"))
        assertEquals("1:05", DownloadService.durationText(65))
        assertEquals("1:01:01", DownloadService.durationText(3661))
    }

    @Test fun humanErrors() {
        assertEquals(str(R.string.xa_err_private), DownloadService.humanError("ERROR: [youtube] abc: Private video"))
        assertTrue(DownloadService.humanError("ERROR: HTTP Error 403: Forbidden").contains("403"))
        assertEquals(str(R.string.home_oshibka) + "something odd", DownloadService.humanError("noise\nERROR: something odd"))
    }

    @Test fun ytDlpAge() {
        val cal = java.util.Calendar.getInstance().apply { clear(); set(2026, 0, 31) }
        assertEquals(30L, Engine.versionAgeDays("2026.01.01", cal.timeInMillis))
        assertNull(Engine.versionAgeDays("nightly", cal.timeInMillis))
    }

    @Test fun quickYoutubeFormats() {
        val json = """
        {"playabilityStatus":{"status":"OK"},
         "videoDetails":{"title":"Клип","author":"Канал","lengthSeconds":"200","viewCount":"1234",
           "thumbnail":{"thumbnails":[{"url":"https://i.ytimg.com/a.jpg"},{"url":"https://i.ytimg.com/b.jpg"}]}},
         "streamingData":{
           "formats":[{"mimeType":"video/mp4; codecs=\"avc1.42001E, mp4a.40.2\"","height":360,"fps":30,"bitrate":500000}],
           "adaptiveFormats":[
             {"mimeType":"video/mp4; codecs=\"avc1.640028\"","height":1080,"fps":60,"contentLength":"50000000"},
             {"mimeType":"video/webm; codecs=\"vp9\"","height":2160,"fps":30,"contentLength":"200000000"},
             {"mimeType":"audio/mp4; codecs=\"mp4a.40.2\"","contentLength":"3000000"},
             {"mimeType":"audio/webm; codecs=\"opus\"","contentLength":"2500000"}]}}
        """
        val i = YtQuick.parse(JSONObject(json), "abcdefghijk")!!
        assertEquals("Клип", i.title)
        assertEquals("Канал", i.uploader)
        assertEquals(200L, i.duration)
        assertEquals(3_000_000L, i.audioSize)
        assertEquals(setOf(360, 1080, 2160), i.formats.map { it.height }.toSet())
        val hd = i.formats.first { it.height == 1080 }
        assertEquals("avc1.640028", hd.vcodec); assertEquals("none", hd.acodec); assertEquals(60, hd.fps)
        assertEquals("mp4a.40.2", i.formats.first { it.height == 360 }.acodec)
        assertEquals("https://i.ytimg.com/b.jpg", i.thumbnail)
        assertNull(YtQuick.parse(JSONObject("""{"playabilityStatus":{"status":"LOGIN_REQUIRED"}}"""), "x"))
    }

    @Test fun titleFromFileName() {
        assertEquals("Песня", DownloadService.titleFromFile(java.io.File("/x/Песня [dQw4w9WgXcQ].mp4")))
        assertEquals("Автор — Песня", DownloadService.titleFromFile(java.io.File("/x/Автор — Песня.m4a")))
        assertEquals("[abc]", DownloadService.titleFromFile(java.io.File("/x/[abc].mp4")))
    }

    @Test fun cookiesTxtLines() {
        val lines = com.ytloader.app.ui.CookiesExport.lines("SID=abc; LOGIN_INFO=x=y==; broken; =v", ".youtube.com", 123)
        assertEquals(2, lines.size)
        assertEquals(".youtube.com\tTRUE\t/\tTRUE\t123\tSID\tabc", lines[0])
        assertEquals("x=y==", lines[1].split('\t')[6])
    }

    @Test fun ytDlpVersionGate() {
        assertTrue(Engine.versionAtLeast("2026.08.19", "2024.08.01"))
        assertTrue(Engine.versionAtLeast("2024.08.01", "2024.08.01"))
        assertTrue(Engine.versionAtLeast("2024.10.7", "2024.08.01"))
        assertFalse(Engine.versionAtLeast("2024.07.30", "2024.08.01"))
        assertFalse(Engine.versionAtLeast("", "2024.08.01"))
        assertFalse(Engine.versionAtLeast("nightly", "2024.08.01"))
    }

    @Test fun searchDurationsAndViews() {
        assertEquals(3723L, YtSearch.parseDuration("1:02:03"))
        assertEquals(65L, YtSearch.parseDuration("1:05"))
        assertEquals(0L, YtSearch.parseDuration("LIVE"))
        assertEquals(1234567L, YtSearch.parseViews("1 234 567 просмотров"))
        assertEquals(1234567L, YtSearch.parseViews("1,234,567 views"))
        assertEquals(0L, YtSearch.parseViews(null))
    }

    @Test fun searchResponse() {
        val json = """
        {"contents":{"twoColumnSearchResultsRenderer":{"primaryContents":{"sectionListRenderer":{"contents":[
          {"itemSectionRenderer":{"contents":[
            {"videoRenderer":{"videoId":"dQw4w9WgXcQ",
              "title":{"runs":[{"text":"Rick "},{"text":"Astley"}]},
              "ownerText":{"runs":[{"text":"RickAstleyVEVO"}]},
              "lengthText":{"simpleText":"3:33"},
              "viewCountText":{"simpleText":"1 600 000 000 просмотров"},
              "thumbnail":{"thumbnails":[{"url":"//i.ytimg.com/a.jpg"},{"url":"https://i.ytimg.com/b.jpg"}]}}},
            {"adSlotRenderer":{}},
            {"videoRenderer":{"videoId":"short","title":{"simpleText":"bad id"}}},
            {"videoRenderer":{"videoId":"dQw4w9WgXcQ","title":{"simpleText":"duplicate"}}},
            {"videoRenderer":{"videoId":"abcdefghijk","title":{"simpleText":"Second"}}}
          ]}}
        ]}}}}}
        """
        val list = YtSearch.parse(JSONObject(json))
        assertEquals(2, list.size)
        val e = list[0]
        assertEquals("https://www.youtube.com/watch?v=dQw4w9WgXcQ", e.url)
        assertEquals("Rick Astley", e.title)
        assertEquals("RickAstleyVEVO", e.uploader)
        assertEquals(213L, e.duration)
        assertEquals(1_600_000_000L, e.views)
        assertEquals("https://i.ytimg.com/b.jpg", e.thumbnail)
        assertEquals("https://i.ytimg.com/vi/abcdefghijk/mqdefault.jpg", list[1].thumbnail)
        assertEquals(1, YtSearch.parse(JSONObject(json), limit = 1).size)
    }

    // ---------- Сериалы ----------

    @Test fun nestedEntries() {
        assertTrue(InfoFetcher.isNestedEntry(JSONObject("""{"_type":"url","ie_key":"YoutubeTab","url":"https://www.youtube.com/playlist?list=PL1"}""")))
        assertTrue(InfoFetcher.isNestedEntry(JSONObject("""{"_type":"url","ie_key":"","url":"https://rutube.ru/metainfo/tv/123/?season=2"}""")))
        assertTrue(InfoFetcher.isNestedEntry(JSONObject("""{"_type":"playlist","title":"Сезон 1"}""")))
        assertFalse(InfoFetcher.isNestedEntry(JSONObject("""{"_type":"url","ie_key":"Youtube","url":"https://www.youtube.com/watch?v=abcdefghijk&list=PL1"}""")))
        assertFalse(InfoFetcher.isNestedEntry(JSONObject("""{"_type":"url","ie_key":"Rutube","url":"https://rutube.ru/video/abc/"}""")))
    }

    @Test fun unavailableEpisodesSkipped() {
        val json = """{"_type":"playlist","title":"Сериал","entries":[
            {"_type":"url","ie_key":"Youtube","id":"aaaaaaaaaaa","title":"Серия 1"},
            {"_type":"url","ie_key":"Youtube","id":"bbbbbbbbbbb","title":"[Private video]"},
            {"_type":"url","ie_key":"Youtube","id":"ccccccccccc","title":"[Deleted video]"},
            {"_type":"url","ie_key":"Youtube","id":"ddddddddddd","title":"Серия 2"}]}"""
        val i = InfoFetcher.parse(JSONObject(json), "")
        assertEquals(listOf("Серия 1", "Серия 2"), i.entries.map { it.title })
        assertEquals(listOf(1, 2), i.entries.map { it.episodeNo })
    }

    @Test fun seasonsExpanded() {
        val show = InfoFetcher.parse(JSONObject("""{"_type":"playlist","title":"Шоу","entries":[
            {"_type":"url","ie_key":"YoutubeTab","id":"PLs1","title":"Сезон 1"},
            {"_type":"url","ie_key":"YoutubeTab","id":"PLs2","title":"Сезон 2"},
            {"_type":"url","ie_key":"YoutubeTab","id":"PLs3","title":"Сезон 3"}]}"""), "")
        assertTrue(show.entries.all { it.nested })
        assertEquals("https://www.youtube.com/playlist?list=PLs1", show.entries[0].url)
        fun season(vararg ids: String) = InfoFetcher.parse(JSONObject(
            """{"_type":"playlist","title":"s","entries":[""" +
                ids.joinToString(",") { """{"_type":"url","ie_key":"Youtube","id":"$it","title":"Эп $it"}""" } + "]}"), "")
        val subs = listOf(season("aaaaaaaaaa1", "aaaaaaaaaa2"), null, season("ccccccccccc"))
        val merged = InfoFetcher.mergeSeasons(show.entries, show.entries, subs, 100)
        assertEquals(3, merged.size)
        assertEquals(listOf(1, 1, 2), merged.map { it.seasonNo })
        assertEquals(listOf(1, 2, 1), merged.map { it.episodeNo })
        assertEquals("Сезон 3", merged[2].season)
        assertEquals(2, InfoFetcher.mergeSeasons(show.entries, show.entries, subs, 2).size)
    }

    @Test fun playlistSearch() {
        val json = """{"contents":[
            {"playlistRenderer":{"playlistId":"PLold","title":{"simpleText":"Аниме 1 сезон"},"videoCount":"12",
                "shortBylineText":{"runs":[{"text":"Канал"}]},"thumbnails":[{"thumbnails":[{"url":"https://i.ytimg.com/a.jpg"}]}]}},
            {"playlistRenderer":{"playlistId":"RDmix","title":{"simpleText":"Микс"}}},
            {"lockupViewModel":{"contentType":"LOCKUP_CONTENT_TYPE_PLAYLIST","contentId":"PLnew",
                "contentImage":{"collectionThumbnailViewModel":{"primaryThumbnail":{"thumbnailViewModel":{
                    "image":{"sources":[{"url":"https://i.ytimg.com/b.jpg"}]},
                    "overlays":[{"thumbnailOverlayBadgeViewModel":{"thumbnailBadges":[{"thumbnailBadgeViewModel":{"text":"24 видео"}}]}}]}}}},
                "metadata":{"lockupMetadataViewModel":{"title":{"content":"Сериал целиком"},
                    "metadata":{"contentMetadataViewModel":{"metadataRows":[{"metadataParts":[{"text":{"content":"Студия"}}]}]}}}}}},
            {"lockupViewModel":{"contentType":"LOCKUP_CONTENT_TYPE_VIDEO","contentId":"abcdefghijk"}}]}"""
        val list = YtSearch.parsePlaylists(JSONObject(json))
        assertEquals(2, list.size)
        assertEquals("https://www.youtube.com/playlist?list=PLold", list[0].url)
        assertEquals(12, list[0].count)
        assertEquals("Канал", list[0].uploader)
        assertEquals("Сериал целиком", list[1].title)
        assertEquals(24, list[1].count)
        assertEquals("Студия", list[1].uploader)
        assertEquals("https://i.ytimg.com/b.jpg", list[1].thumbnail)
        assertTrue(list.all { it.nested })
    }

    @Test fun seriesFolderName() {
        assertEquals("Атака титанов_ Финал", Saver.safeFolderName("Атака титанов: Финал"))
        assertEquals("a_b_c", Saver.safeFolderName("a/b%c"))
        assertNull(Saver.safeFolderName(" ... "))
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

    @Test fun cookiesMerge() {
        val old = "# Netscape HTTP Cookie File\n.youtube.com\tTRUE\t/\tTRUE\t1\tSID\tx\n.vk.com\tTRUE\t/\tTRUE\t1\told\t1\n"
        val fresh = "# Netscape HTTP Cookie File\n.vk.com\tTRUE\t/\tTRUE\t2\tremixsid\tnew\n"
        val merged = com.ytloader.app.ui.CookiesExport.merge(old, fresh, ".vk.com").lines().filter { it.isNotBlank() }
        assertEquals(3, merged.size)
        assertTrue(merged.any { it.startsWith(".youtube.com") })
        assertTrue(merged.any { it.contains("remixsid") })
        assertFalse(merged.any { it.contains("\told\t") })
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

    @Test fun browserHistory() {
        val a = BrowserStore.Page("https://a.ru/", "A")
        val b = BrowserStore.Page("https://b.ru", "B")
        val list = BrowserStore.pushHistory(listOf(b, a), BrowserStore.Page("https://a.ru", "A2"), 30)
        assertEquals(listOf("A2", "B"), list.map { it.title })
        assertEquals(1, BrowserStore.pushHistory(list, b, 1).size)
        val enc = BrowserStore.encode(list)
        assertEquals(list, BrowserStore.parse(enc))
        assertEquals(emptyList<BrowserStore.Page>(), BrowserStore.parse("garbage"))
    }

    @Test fun linksAndPlatforms() {
        assertEquals(listOf("https://youtu.be/abc", "https://vk.com/video-1_2"),
            Links.urls("смотри https://youtu.be/abc, и (https://vk.com/video-1_2) https://youtu.be/abc"))
        assertEquals("YouTube", Links.platform("https://m.youtube.com/watch?v=1"))
        assertEquals("VK", Links.platform("https://vkvideo.ru/video-1_2"))
        assertEquals("X", Links.platform("https://x.com/a/status/1"))
        assertEquals("Example", Links.platform("https://www.example.com/v"))
    }

    /** Разрешения, без которых приложение падает при запуске (5.1–5.5.1: пропал ACCESS_NETWORK_STATE). */
    @Test fun manifestPermissions() {
        val f = listOf("src/main/AndroidManifest.xml", "app/src/main/AndroidManifest.xml").map { java.io.File(it) }.first { it.exists() }
        val m = f.readText()
        listOf("INTERNET", "ACCESS_NETWORK_STATE", "FOREGROUND_SERVICE", "FOREGROUND_SERVICE_DATA_SYNC", "POST_NOTIFICATIONS")
            .forEach { assertTrue("нет разрешения $it", m.contains("android.permission.$it\"")) }
    }
}
