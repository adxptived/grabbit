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
class PlaylistParsingTest {

    @Test fun titleFromFileName() {
        assertEquals("Песня", DownloadService.titleFromFile(java.io.File("/x/Песня [dQw4w9WgXcQ].mp4")))
        assertEquals("Автор — Песня", DownloadService.titleFromFile(java.io.File("/x/Автор — Песня.m4a")))
        assertEquals("[abc]", DownloadService.titleFromFile(java.io.File("/x/[abc].mp4")))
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

    // ---------- helpers ----------


}
