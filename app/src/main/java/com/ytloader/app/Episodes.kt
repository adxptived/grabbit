package com.ytloader.app

/** Выбор серий в плейлисте/сериале: по номерам, по сезонам, «только новые». */
object Episodes {

    /**
     * Разбирает строку вида «1-5, 8, 12-» (номера в списке, с 1) и «с2» / «s2» (весь второй сезон).
     * Возвращает индексы записей (с 0) или null, если строку понять не удалось.
     */
    fun parse(text: String, entries: List<Entry>): Set<Int>? {
        val tokens = text.lowercase().split(',', ';', ' ').map { it.trim() }.filter { it.isNotEmpty() }
        if (tokens.isEmpty()) return null
        val n = entries.size
        val out = sortedSetOf<Int>()
        for (t in tokens) {
            val season = Regex("^(?:s|с|сезон)(\\d+)$").find(t)
            if (season != null) {
                val no = season.groupValues[1].toInt()
                val idx = entries.indices.filter { entries[it].seasonNo == no }
                if (idx.isEmpty()) return null
                out += idx
                continue
            }
            val m = Regex("^(\\d+)?\\s*[-–—]\\s*(\\d+)?$").find(t)
            when {
                t.all { it.isDigit() } -> {
                    val i = t.toInt()
                    if (i !in 1..n) return null
                    out += i - 1
                }
                m != null && (m.groupValues[1].isNotEmpty() || m.groupValues[2].isNotEmpty()) -> {
                    val a = m.groupValues[1].toIntOrNull() ?: 1
                    val b = m.groupValues[2].toIntOrNull() ?: n
                    if (a < 1 || a > n || b < a) return null
                    out += (a - 1) until minOf(b, n)
                }
                else -> return null
            }
        }
        return out
    }

    /** Ссылки, которые уже скачаны (есть в истории со статусом «Готово»). */
    fun downloadedUrls(tasks: List<DownloadTask>): Set<String> =
        tasks.filter { it.status == Status.DONE }.map { normalize(it.url) }.toSet()

    /** youtube.com/watch?v=X&list=… и youtu.be/X — одна и та же серия. */
    fun normalize(url: String): String =
        InfoFetcher.youtubeId(url)?.let { "yt:$it" } ?: url.trim().trimEnd('/').substringBefore('#')
}
