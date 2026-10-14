package com.ytloader.app

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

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
        assertEquals("Видео приватное", DownloadService.humanError("ERROR: [youtube] abc: Private video"))
        assertTrue(DownloadService.humanError("ERROR: HTTP Error 403: Forbidden").contains("403"))
        assertEquals("Ошибка: something odd", DownloadService.humanError("noise\nERROR: something odd"))
    }

    @Test fun ytDlpAge() {
        val cal = java.util.Calendar.getInstance().apply { clear(); set(2026, 0, 31) }
        assertEquals(30L, Engine.versionAgeDays("2026.01.01", cal.timeInMillis))
        assertNull(Engine.versionAgeDays("nightly", cal.timeInMillis))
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
}
