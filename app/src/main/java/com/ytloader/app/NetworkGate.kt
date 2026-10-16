package com.ytloader.app

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Есть ли сеть, подходящая для загрузок: любая или, если включено «Только по Wi-Fi»,
 * безлимитная (Wi-Fi, Ethernet). Загрузки ждут её, а не падают с ошибкой.
 */
object NetworkGate {
    data class Net(val connected: Boolean, val unmetered: Boolean)

    private val _state = MutableStateFlow(Net(connected = true, unmetered = true))
    val state = _state.asStateFlow()

    fun init(ctx: Context) {
        val cm = ctx.getSystemService(ConnectivityManager::class.java) ?: return
        // без разрешения на состояние сети не падаем: считаем, что сеть есть, и не задерживаем загрузки
        _state.value = runCatching { read(cm, cm.activeNetwork) }
            .onFailure { AppLog.w("Net", "Состояние сети недоступно: ${it.message}") }
            .getOrDefault(Net(connected = true, unmetered = true))
        runCatching {
            cm.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
                override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                    _state.value = Net(
                        connected = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET),
                        unmetered = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED),
                    )
                }

                override fun onLost(network: Network) {
                    _state.value = Net(connected = false, unmetered = false)
                }
            })
        }.onFailure { AppLog.w("Net", "Не удалось следить за сетью: ${it.message}") }
    }

    private fun read(cm: ConnectivityManager, n: Network?): Net {
        val caps = n?.let { runCatching { cm.getNetworkCapabilities(it) }.getOrNull() } ?: return Net(false, false)
        return Net(
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET),
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED),
        )
    }

    fun allowed(n: Net = _state.value): Boolean = n.connected && (!Prefs.wifiOnly || n.unmetered)

    /** Почему загрузки ждут (null — не ждут). */
    fun waitReason(n: Net = _state.value): String? = when {
        !n.connected -> "Нет сети — продолжу, когда появится"
        Prefs.wifiOnly && !n.unmetered -> "Жду Wi-Fi — загрузка по мобильной сети выключена"
        else -> null
    }

    /** Дождаться подходящей сети. Настройку «Только по Wi-Fi» перечитывает раз в несколько секунд. */
    suspend fun awaitAllowed() {
        while (!allowed()) {
            withTimeoutOrNull(5_000) { _state.first { allowed(it) } }
        }
    }
}
