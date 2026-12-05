package com.ytloader.app

import java.util.concurrent.ConcurrentHashMap

/**
 * A-01: политика сетевых повторов. Раньше счётчик и решение жили в воркере вместе с
 * переходами статусов; теперь воркер только применяет [Step], а политику можно тестировать.
 */
internal class RetryPolicy(
    private val network: NetworkPolicy = DefaultNetworkPolicy,
    private val forceIpv4Default: () -> Boolean = { Prefs.forceIpv4 },
) {
    sealed interface Step {
        /** Повторы исчерпаны — показываем ошибку. */
        data object Stop : Step

        /** Сеть недоступна (или запрещена политикой) — задача ждёт в очереди. */
        data class Waiting(val reason: String, val kind: Wait) : Step

        /** Сеть есть: пауза перед повтором, при повторных таймаутах — через IPv4. */
        data class Retry(val attempt: Int, val waitSec: Long, val useIpv4: Boolean, val hint: String) : Step
    }

    private val counts = ConcurrentHashMap<String, Int>()

    fun reset(id: String) {
        counts.remove(id)
    }

    /** Сколько раз задача уже вставала в очередь/повторялась из-за сети. */
    fun count(id: String): Int = counts[id] ?: 0

    fun next(
        task: DownloadTask,
        raw: String,
        ipv4: Boolean,
        net: NetworkGate.Net = network.state.value,
        wifiOnly: Boolean = network.wifiOnly,
        forceIpv4: Boolean = forceIpv4Default(),
    ): Step {
        val n = count(task.id) + 1
        if (network.retryDecision(task, n, net, wifiOnly) == NetworkGate.RetryDecision.STOP) return Step.Stop
        counts[task.id] = n
        if (!network.allowedFor(task, net, wifiOnly)) {
            return Step.Waiting(network.waitReason(net, wifiOnly).orEmpty(), network.waitKind(net, wifiOnly))
        }
        // повторные таймауты — следующая попытка через IPv4 (как раньше в сетевом повторе)
        val useIpv4 = ipv4 || (n >= 2 && !forceIpv4 && "timed out" in YtErrors.errorPart(raw).lowercase())
        val hint = if (network.noInternet(net)) str(R.string.xb_net_no_internet) else str(R.string.xb_net_disconnected)
        return Step.Retry(n, n * 3L, useIpv4, hint)
    }
}
