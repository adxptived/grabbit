package com.ytloader.app

import org.json.JSONObject
import java.io.File

/** Разбор глав из info.json и сборка задач скачивания/резки по главам (Фаза 6 P2). */
internal object ChaptersHelper {

    fun parseFromInfoJson(infoJsonPath: String?): List<Chapter> {
        val path = infoJsonPath?.takeIf { it.isNotBlank() } ?: return emptyList()
        val f = File(path)
        if (!f.isFile || f.length() <= 0L) return emptyList()
        return runCatching {
            val arr = JSONObject(f.readText()).optJSONArray("chapters") ?: return emptyList()
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                val start = o.optDouble("start_time", -1.0).toLong()
                val end = o.optDouble("end_time", -1.0).toLong()
                if (start < 0L || end <= start) null
                else Chapter(o.optString("title").ifBlank { "${i + 1}" }, start, end)
            }
        }.getOrDefault(emptyList())
    }

    fun sectionString(c: Chapter): String = "*${c.startSec}-${c.endSec}"

    fun buildDownloadTasks(
        info: MediaInfo,
        option: QualityOption,
        chapters: List<Chapter>,
        preciseCut: Boolean = false,
    ): List<DownloadTask> = chapters.map { c ->
        DownloadTask(
            url = info.url,
            title = "${info.title} — ${c.title}",
            thumbnail = info.thumbnail,
            platform = info.platform,
            quality = "${option.label} · ${c.title}",
            selector = option.selector,
            audioOnly = option.audioOnly,
            section = sectionString(c),
            infoJson = info.infoJson,
            folder = if (Prefs.seriesFolder) info.title else null,
            preciseCut = preciseCut,
        )
    }

    fun buildSplitTasks(source: DownloadTask, chapters: List<Chapter>): List<DownloadTask> {
        val uri = source.resultUri ?: return emptyList()
        return chapters.map { c ->
            DownloadTask(
                url = uri,
                title = "${source.title} — ${c.title}",
                thumbnail = source.thumbnail,
                platform = source.platform,
                quality = c.title,
                selector = "",
                audioOnly = source.audioOnly,
                section = sectionString(c),
                job = "split_chapter",
                folder = if (Prefs.seriesFolder) source.title else source.folder,
            )
        }
    }
}
