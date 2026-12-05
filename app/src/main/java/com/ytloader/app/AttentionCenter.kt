package com.ytloader.app

import java.util.Locale

/** Группировка проблемных или ожидающих условий задач для «Центра внимания» (Фаза 6 P1). */
internal object AttentionCenter {

    enum class Category {
        AUTH_EXPIRED,
        NO_SPACE,
        DEST_ERROR,
        WAIT_WIFI,
        WAIT_CONDITION,
        MISSING_FILE,
        OTHER_ERROR,
    }

    data class Item(val task: DownloadTask, val category: Category)

    data class Summary(
        val byCategory: Map<Category, List<DownloadTask>>,
        val items: List<Item>,
    ) {
        val totalCount: Int get() = items.size
    }

    fun classify(t: DownloadTask, waitsForWifi: Boolean): Category? = when {
        t.status == Status.DONE && t.fileMissing -> Category.MISSING_FILE
        t.status == Status.ERROR -> classifyError(t)
        t.status == Status.QUEUED && (t.wait == Wait.WAIT_WIFI || waitsForWifi) -> Category.WAIT_WIFI
        t.status == Status.QUEUED && (t.wait == Wait.WAIT_CHARGING || t.wait == Wait.WAIT_WINDOW) ->
            Category.WAIT_CONDITION
        else -> null
    }

    private fun classifyError(t: DownloadTask): Category {
        if (t.destinationError) return Category.DEST_ERROR
        val raw = (t.error.orEmpty() + "\n" + t.message).lowercase(Locale.ROOT)
        return when {
            NO_SPACE_HINTS.any { it in raw } -> Category.NO_SPACE
            AUTH_HINTS.any { it in raw } -> Category.AUTH_EXPIRED
            else -> Category.OTHER_ERROR
        }
    }

    fun summarize(
        tasks: List<DownloadTask>,
        waitsForWifi: (DownloadTask) -> Boolean = { DownloadRepo.waitsForWifi(it) },
    ): Summary {
        val items = tasks.mapNotNull { t -> classify(t, waitsForWifi(t))?.let { Item(t, it) } }
        return Summary(items.groupBy({ it.category }, { it.task }), items)
    }

    private val AUTH_HINTS = listOf("403", "401", "sign in", "login", "cookie", "not a bot", "private video")
    private val NO_SPACE_HINTS = listOf("enospc", "no space", "мало места", "недостаточно места")
}
