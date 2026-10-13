package com.ytloader.app

import org.json.JSONArray
import org.json.JSONObject

/** Недавние запросы и ссылки для стартового экрана. Хранятся в настройках, новые — сверху. */
object Recents {
    data class Item(
        /** Текст запроса или ссылка — то, что подставляется в поле при нажатии */
        val query: String,
        /** Название видео для ссылки (для запроса пусто) */
        val title: String? = null,
    ) {
        val isLink get() = query.startsWith("http://") || query.startsWith("https://")
    }

    private const val MAX = 5

    @Synchronized
    fun list(): List<Item> = runCatching {
        val arr = JSONArray(Prefs.recentJson.ifEmpty { "[]" })
        (0 until arr.length()).mapNotNull { i ->
            arr.optJSONObject(i)?.let { o ->
                o.optString("q").takeIf { it.isNotBlank() }?.let { Item(it, o.optString("t").ifBlank { null }) }
            }
        }
    }.getOrDefault(emptyList())

    fun addSearch(query: String) = add(Item(query.trim()))

    fun addLink(url: String, title: String?) = add(Item(url.trim(), title?.trim()?.ifBlank { null }))

    @Synchronized
    private fun add(item: Item) {
        if (item.query.isEmpty()) return
        val key = item.query.lowercase()
        val rest = list().filterNot { it.query.lowercase() == key }
        save(listOf(item) + rest)
    }

    @Synchronized
    fun remove(query: String) = save(list().filterNot { it.query == query })

    @Synchronized
    fun clear() = save(emptyList())

    private fun save(items: List<Item>) {
        val arr = JSONArray()
        items.take(MAX).forEach { arr.put(JSONObject().put("q", it.query).put("t", it.title ?: "")) }
        Prefs.recentJson = arr.toString()
    }
}
