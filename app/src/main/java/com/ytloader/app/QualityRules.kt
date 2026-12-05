package com.ytloader.app

import org.json.JSONArray
import org.json.JSONObject

/** Автоправила выбора качества по домену и длительности с объяснением перед загрузкой (Фаза 6 P2). */
data class QualityRule(
    val id: String,
    val domainPattern: String,
    val minDurationSec: Long = 0L,
    val maxDurationSec: Long = 0L,
    val audioOnly: Boolean = false,
    val preferredHeight: Int = 720,
    val preferH264: Boolean = true,
    val enabled: Boolean = true,
)

internal object QualityRules {

    data class Match(val optionIndex: Int, val rule: QualityRule, val explanation: String)

    fun parse(json: String = Prefs.qualityRulesJson): List<QualityRule> = runCatching {
        val arr = JSONArray(json.ifBlank { "[]" })
        (0 until arr.length()).mapNotNull { i ->
            val o = arr.optJSONObject(i) ?: return@mapNotNull null
            val id = o.optString("id").takeIf { it.isNotBlank() } ?: return@mapNotNull null
            QualityRule(
                id = id,
                domainPattern = o.optString("domainPattern", ""),
                minDurationSec = o.optLong("minDurationSec", 0L),
                maxDurationSec = o.optLong("maxDurationSec", 0L),
                audioOnly = o.optBoolean("audioOnly", false),
                preferredHeight = o.optInt("preferredHeight", 720),
                preferH264 = o.optBoolean("preferH264", true),
                enabled = o.optBoolean("enabled", true),
            )
        }
    }.getOrDefault(emptyList())

    fun encode(rules: List<QualityRule>): String {
        val arr = JSONArray()
        rules.forEach { r ->
            arr.put(
                JSONObject().apply {
                    put("id", r.id)
                    put("domainPattern", r.domainPattern)
                    put("minDurationSec", r.minDurationSec)
                    put("maxDurationSec", r.maxDurationSec)
                    put("audioOnly", r.audioOnly)
                    put("preferredHeight", r.preferredHeight)
                    put("preferH264", r.preferH264)
                    put("enabled", r.enabled)
                },
            )
        }
        return arr.toString()
    }

    fun evaluate(
        url: String,
        durationSec: Long,
        options: List<QualityOption>,
        rules: List<QualityRule> = parse(),
    ): Match? {
        if (options.isEmpty()) return null
        val host = AccountProfiles.hostOfUrl(url)
        val matched = rules.firstOrNull { r -> matchesRule(r, host, durationSec) } ?: return null
        val idx = pickOption(options, matched) ?: return null
        return Match(idx, matched, describe(matched))
    }

    private fun matchesRule(r: QualityRule, host: String, durationSec: Long): Boolean {
        if (!r.enabled) return false
        val domOk = r.domainPattern.isBlank() || host.contains(r.domainPattern.trim().lowercase())
        val minOk = r.minDurationSec <= 0L || durationSec >= r.minDurationSec
        val maxOk = r.maxDurationSec <= 0L || (durationSec in 1L..r.maxDurationSec)
        return domOk && minOk && maxOk
    }

    private fun pickOption(options: List<QualityOption>, rule: QualityRule): Int? {
        if (rule.audioOnly) {
            return options.indexOfFirst { it.audioOnly }.takeIf { it >= 0 }
        }
        val videos = options.withIndex().filter { !it.value.audioOnly }
        if (videos.isEmpty()) return null
        val withinCap = videos.filter { it.value.height in 1..rule.preferredHeight }
        val pool = withinCap.ifEmpty { videos }
        val chosen = if (rule.preferH264) {
            pool.firstOrNull { it.value.codec == "H.264" } ?: pool.first()
        } else {
            pool.first()
        }
        return chosen.index
    }

    fun describe(r: QualityRule): String {
        val site = r.domainPattern.ifBlank { "*" }
        val dur = when {
            r.minDurationSec > 0 && r.maxDurationSec > 0 -> "${r.minDurationSec}..${r.maxDurationSec}s"
            r.maxDurationSec > 0 -> "<=${r.maxDurationSec}s"
            r.minDurationSec > 0 -> ">=${r.minDurationSec}s"
            else -> ""
        }
        val target = if (r.audioOnly) "Audio" else "${r.preferredHeight}p"
        return listOf(site, dur, target).filter { it.isNotBlank() }.joinToString(" · ")
    }
}
