package com.ytloader.app

/** Общий для параллельных попыток бюджет; повторная резервация заменяет свою, но не чужую. */
internal object SpaceBudget {
    data class Request(val volume: String, val bytes: Long, val free: Long)
    private val reservations = mutableMapOf<String, Map<String, Long>>()

    @Synchronized
    fun reserve(attempt: String, requests: List<Request>): Boolean {
        val grouped = requests.groupBy { it.volume }
        val wanted = grouped.mapValues { (_, r) -> r.sumOf { it.bytes.coerceAtLeast(0) } }
        val fits = wanted.all { (volume, bytes) ->
            val others = reservations.filterKeys { it != attempt }.values.sumOf { it[volume] ?: 0L }
            bytes <= (grouped.getValue(volume).minOf { it.free } - others).coerceAtLeast(0)
        }
        if (fits) reservations[attempt] = wanted
        return fits
    }

    /** errno может быть завёрнут провайдером/потоком копирования в IOException. */
    fun isNoSpace(error: Throwable): Boolean = generateSequence(error) { it.cause?.takeUnless { cause -> cause === it } }
        .take(16).any { e ->
            val message = e.message.orEmpty()
            message.contains("ENOSPC", ignoreCase = true) || message.contains("No space left", ignoreCase = true)
        }

    @Synchronized
    fun release(attempt: String) { reservations.remove(attempt) }
}
