package com.ytloader.app

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class YtSearchTest {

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

    // ---------- helpers ----------


}
