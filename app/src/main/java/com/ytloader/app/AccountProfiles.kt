package com.ytloader.app

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.URI
import java.util.Locale

/** Профили аккаунтов по доменам с отдельными cookies, прокси и сроком действия (Фаза 6 P2). */
data class SiteAccountProfile(
    val id: String,
    val host: String,
    val label: String,
    val cookieFileName: String = "",
    val proxyUrl: String = "",
    val expiresAtMs: Long = 0L,
    val enabled: Boolean = true,
)

internal object AccountProfiles {

    private const val STORE_NAME = "account-profiles.json"
    private const val DIR_COOKIES = "site-cookies"
    private const val SOON_MS = 7L * 24L * 3600_000L

    fun storeFile(ctx: Context): File = File(ctx.noBackupFilesDir, STORE_NAME)

    fun siteCookieFile(ctx: Context, fileName: String): File =
        File(File(ctx.noBackupFilesDir, DIR_COOKIES), fileName)

    fun list(store: File): List<SiteAccountProfile> {
        if (!store.isFile || store.length() <= 0L) return emptyList()
        return runCatching {
            val arr = JSONArray(store.readText())
            (0 until arr.length()).mapNotNull { i -> parseItem(arr.optJSONObject(i)) }
        }.getOrDefault(emptyList())
    }

    fun list(ctx: Context): List<SiteAccountProfile> = list(storeFile(ctx))

    fun saveAll(store: File, profiles: List<SiteAccountProfile>) {
        store.parentFile?.mkdirs()
        val arr = JSONArray()
        profiles.forEach { p ->
            arr.put(
                JSONObject().apply {
                    put("id", p.id)
                    put("host", normalizeHost(p.host))
                    put("label", p.label)
                    put("cookieFileName", p.cookieFileName)
                    put("proxyUrl", p.proxyUrl)
                    put("expiresAtMs", p.expiresAtMs)
                    put("enabled", p.enabled)
                },
            )
        }
        val tmp = File(store.parentFile, "${store.name}.tmp")
        tmp.writeText(arr.toString())
        if (store.exists()) store.delete()
        check(tmp.renameTo(store)) { "rename account profiles failed" }
    }

    fun upsert(ctx: Context, profile: SiteAccountProfile) = upsert(storeFile(ctx), profile)

    fun upsert(store: File, profile: SiteAccountProfile) {
        val norm = profile.copy(host = normalizeHost(profile.host))
        val updated = list(store).filterNot { it.id == norm.id } + norm
        saveAll(store, updated)
    }

    fun delete(ctx: Context, id: String) = delete(storeFile(ctx), id)

    fun delete(store: File, id: String) {
        saveAll(store, list(store).filterNot { it.id == id })
    }

    fun normalizeHost(raw: String): String =
        raw.trim().lowercase(Locale.ROOT).removePrefix("https://").removePrefix("http://")
            .substringBefore('/').substringBefore(':').removePrefix("www.")

    fun hostOfUrl(url: String): String = runCatching {
        URI(url).host.orEmpty().lowercase(Locale.ROOT).removePrefix("www.")
    }.getOrDefault("")

    fun matchForUrl(profiles: List<SiteAccountProfile>, url: String): SiteAccountProfile? {
        val h = hostOfUrl(url)
        if (h.isBlank()) return null
        return profiles.firstOrNull { p ->
            p.enabled && p.host.isNotBlank() && (h == p.host || h.endsWith(".${p.host}"))
        }
    }

    fun matchForUrl(ctx: Context, url: String): SiteAccountProfile? =
        matchForUrl(list(ctx), url)

    fun cookieFileForUrl(ctx: Context, url: String, nowMs: Long = System.currentTimeMillis()): File? {
        val p = matchForUrl(ctx, url) ?: return null
        if (isExpired(p, nowMs) || p.cookieFileName.isBlank()) return null
        val f = siteCookieFile(ctx, p.cookieFileName)
        return f.takeIf { it.isFile && it.length() > 0L }
    }

    fun proxyForUrl(ctx: Context, url: String): NetProxy.Endpoint? {
        val p = matchForUrl(ctx, url) ?: return null
        val route = p.proxyUrl.trim().takeIf { it.isNotBlank() } ?: return null
        return runCatching { NetProxy.endpoint(route) }.getOrNull()
    }

    fun isExpired(p: SiteAccountProfile, nowMs: Long = System.currentTimeMillis()): Boolean =
        p.expiresAtMs > 0L && nowMs >= p.expiresAtMs

    fun isExpiringSoon(p: SiteAccountProfile, nowMs: Long = System.currentTimeMillis()): Boolean =
        p.expiresAtMs > 0L && !isExpired(p, nowMs) && (p.expiresAtMs - nowMs) <= SOON_MS

    private fun parseItem(o: JSONObject?): SiteAccountProfile? {
        o ?: return null
        val id = o.optString("id").takeIf { it.isNotBlank() } ?: return null
        val host = o.optString("host").takeIf { it.isNotBlank() } ?: return null
        return SiteAccountProfile(
            id = id,
            host = normalizeHost(host),
            label = o.optString("label", host),
            cookieFileName = o.optString("cookieFileName", ""),
            proxyUrl = o.optString("proxyUrl", ""),
            expiresAtMs = o.optLong("expiresAtMs", 0L),
            enabled = o.optBoolean("enabled", true),
        )
    }
}
