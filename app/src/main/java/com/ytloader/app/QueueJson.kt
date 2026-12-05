package com.ytloader.app

import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/**
 * JSON-сериализация задач очереди для legacy-миграции и тестов (вынесено из DownloadRepo).
 */
internal object QueueJson {

    fun toJson(t: DownloadTask): JSONObject = JSONObject().apply {
        put("savingSource", t.savingSource.orEmpty())
        put("destinationError", t.destinationError); put("deferredDestinations", JSONArray(t.deferredDestinations))
        put("attempt", t.attempt); put("pendingDest", t.pendingDest.orEmpty()); put("interruptedResume", t.interruptedResume)
        put("id", t.id); put("url", t.url); put("title", t.title); put("thumbnail", t.thumbnail ?: "")
        put("platform", t.platform); put("quality", t.quality); put("selector", t.selector)
        put("audioOnly", t.audioOnly); put("section", t.section ?: ""); put("status", t.status.name); put("stage", t.stage.name)
        put("progress", t.progress.toDouble()); put("part", t.part); put("parts", t.parts)
        put("downloaded", t.downloaded); put("total", t.total); put("message", t.message)
        put("createdAt", t.createdAt); put("startedAt", t.startedAt); put("finishedAt", t.finishedAt)
        put("fileSize", t.fileSize); put("resultUri", t.resultUri ?: ""); put("mime", t.mime ?: "")
        put("savedPath", t.savedPath ?: ""); put("error", t.error ?: "")
        put("folder", t.folder ?: ""); put("prefix", t.prefix ?: "")
        put("referer", t.referer ?: ""); put("startAt", t.startAt); put("job", t.job ?: "")
        put("noSubs", t.noSubs); put("allowMetered", t.allowMetered); put("expectedSize", t.expectedSize)
        put("actual", t.actual ?: ""); put("preciseCut", t.preciseCut); put("userAgent", t.userAgent ?: ""); put("wait", t.wait.name)
        put("sequentialBatch", t.sequentialBatch.orEmpty())
        put("preferredHeight", t.preferredHeight); put("allowBestFallback", t.allowBestFallback)
        put("availableHeights", JSONArray(t.availableHeights))
        put("speedLimitKbps", t.speedLimitKbps); put("requireWifi", t.requireWifi); put("requireCharging", t.requireCharging)
        put("windowStartHour", t.windowStartHour); put("windowEndHour", t.windowEndHour)
        put("fileMissing", t.fileMissing); put("targetSizeMb", t.targetSizeMb); put("originalSizeBytes", t.originalSizeBytes)
    }

    fun fromJson(j: JSONObject): DownloadTask? {
        val url = j.optString("url").takeIf { it.isNotEmpty() } ?: return null
        fun s(k: String) = j.optString(k).takeIf { it.isNotEmpty() }
        return DownloadTask(
            id = j.optString("id", UUID.randomUUID().toString()), url = url,
            title = j.optString("title", url), thumbnail = s("thumbnail"),
            platform = j.optString("platform", str(R.string.home_video)), quality = j.optString("quality"),
            selector = j.optString("selector", "bv*+ba/b"), audioOnly = j.optBoolean("audioOnly"), section = s("section"),
            status = runCatching { Status.valueOf(j.optString("status")) }.getOrDefault(Status.ERROR),
            savingSource = s("savingSource"), destinationError = j.optBoolean("destinationError"),
            deferredDestinations = stringArray(j.optJSONArray("deferredDestinations")),
            attempt = j.optInt("attempt"), pendingDest = s("pendingDest"), interruptedResume = j.optBoolean("interruptedResume"),
            stage = runCatching { Stage.valueOf(j.optString("stage")) }.getOrDefault(Stage.WAITING),
            progress = j.optDouble("progress", 0.0).toFloat(), part = j.optInt("part"), parts = j.optInt("parts", 1),
            downloaded = j.optLong("downloaded"), total = j.optLong("total"), message = j.optString("message"),
            createdAt = j.optLong("createdAt"), startedAt = j.optLong("startedAt"), finishedAt = j.optLong("finishedAt"),
            fileSize = j.optLong("fileSize"), resultUri = s("resultUri"), mime = s("mime"),
            savedPath = s("savedPath"), error = s("error"), folder = s("folder"), prefix = s("prefix"),
            referer = s("referer"), startAt = j.optLong("startAt"), job = s("job"),
            noSubs = j.optBoolean("noSubs"), allowMetered = j.optBoolean("allowMetered"),
            expectedSize = j.optLong("expectedSize"), actual = s("actual"), preciseCut = j.optBoolean("preciseCut"),
            userAgent = s("userAgent"), wait = runCatching { Wait.valueOf(j.optString("wait")) }.getOrDefault(Wait.QUEUE),
            sequentialBatch = s("sequentialBatch"), preferredHeight = j.optInt("preferredHeight"),
            allowBestFallback = j.optBoolean("allowBestFallback"),
            availableHeights = intArray(j.optJSONArray("availableHeights")),
            speedLimitKbps = j.optInt("speedLimitKbps", 0), requireWifi = j.optBoolean("requireWifi", false),
            requireCharging = j.optBoolean("requireCharging", false), windowStartHour = j.optInt("windowStartHour", -1),
            windowEndHour = j.optInt("windowEndHour", -1), fileMissing = j.optBoolean("fileMissing", false),
            targetSizeMb = j.optInt("targetSizeMb", 0), originalSizeBytes = j.optLong("originalSizeBytes", 0L),
        )
    }

    private fun stringArray(a: JSONArray?): List<String> =
        if (a == null) emptyList() else (0 until a.length()).map { a.getString(it) }

    private fun intArray(a: JSONArray?): List<Int> =
        if (a == null) emptyList() else (0 until a.length()).map { a.optInt(it) }.filter { it > 0 }
}
