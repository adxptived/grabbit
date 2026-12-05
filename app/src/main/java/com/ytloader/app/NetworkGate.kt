package com.ytloader.app

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap

/**
 * Есть ли сеть, подходящая для загрузок: любая или, если включено «Только по Wi-Fi»,
 * безлимитная (Wi-Fi, Ethernet). Загрузки ждут её, а не падают с ошибкой.
 *
 * D5: при VPN сеть по умолчанию — сам VPN, и Android считает его лимитным, если VPN-приложение
 * не сказало обратного. Поэтому Wi-Fi и Ethernet отслеживаются отдельно: VPN поверх безлимитного
 * Wi-Fi считается Wi-Fi.
 */
object NetworkGate {
    /**
     * [validated] — система проверила, что через сеть есть интернет (только для текстов: в некоторых
     * сетях проверка Google недоступна, хотя интернет работает); [captive] — сеть требует входа
     * на своей странице (кафе, метро) — загрузки ждут, а не падают с сетевой ошибкой.
     * [vpn] — сеть по умолчанию идёт через VPN; [wifi] — подключён безлимитный Wi-Fi/Ethernet
     * (виден и под VPN); [meteredWifi] — Wi-Fi есть, но помечен лимитным (раздача с телефона).
     */
    data class Net(
        val connected: Boolean,
        val unmetered: Boolean,
        val validated: Boolean = connected,
        val captive: Boolean = false,
        val vpn: Boolean = false,
        val wifi: Boolean = false,
        val meteredWifi: Boolean = false,
    )

    /** Почему загрузки не идут. Текст для экрана собирается из причины, а не наоборот. */
    enum class Block { NONE, NO_NETWORK, CAPTIVE, WIFI_ONLY }

    private val _state = MutableStateFlow(Net(connected = true, unmetered = true))
    val state = _state.asStateFlow()

    /** Подключённые Wi-Fi/Ethernet: сеть → безлимитная ли она. */
    private val wifiNets = ConcurrentHashMap<Network, Boolean>()
    private var cm: ConnectivityManager? = null

    fun init(ctx: Context) {
        val cm = ctx.getSystemService(ConnectivityManager::class.java) ?: return
        this.cm = cm
        // без разрешения на состояние сети не падаем: считаем, что сеть есть, и не задерживаем загрузки
        _state.value = runCatching { read(cm, cm.activeNetwork) }
            .onFailure { AppLog.w("Net", "Состояние сети недоступно: ${it.message}") }
            .getOrDefault(Net(connected = true, unmetered = true))
        runCatching {
            cm.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
                override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                    _state.value = withWifi(fromCaps(caps))
                }

                override fun onLost(network: Network) {
                    // новая сеть по умолчанию могла уже появиться (Wi-Fi → мобильная)
                    _state.value = runCatching { read(cm, cm.activeNetwork) }.getOrDefault(withWifi(Net(connected = false, unmetered = false)))
                }
            })
        }.onFailure { AppLog.w("Net", "Не удалось следить за сетью: ${it.message}") }
        // Wi-Fi и Ethernet — отдельно от сети по умолчанию: под VPN их иначе не видно
        runCatching {
            val req = NetworkRequest.Builder()
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .addTransportType(NetworkCapabilities.TRANSPORT_ETHERNET)
                .build()
            cm.registerNetworkCallback(req, object : ConnectivityManager.NetworkCallback() {
                override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                    wifiNets[network] = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
                    _state.value = withWifi(_state.value)
                }

                override fun onLost(network: Network) {
                    wifiNets.remove(network)
                    _state.value = withWifi(_state.value)
                }
            })
        }.onFailure { AppLog.w("Net", "Не удалось следить за Wi-Fi: ${it.message}") }
    }

    private fun withWifi(n: Net) = n.copy(
        wifi = wifiNets.values.any { it },
        meteredWifi = wifiNets.isNotEmpty() && wifiNets.values.none { it },
    )

    private fun read(cm: ConnectivityManager, n: Network?): Net {
        val caps = n?.let { runCatching { cm.getNetworkCapabilities(it) }.getOrNull() } ?: return withWifi(Net(false, false))
        return withWifi(fromCaps(caps))
    }

    private fun fromCaps(caps: NetworkCapabilities) = Net(
        connected = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET),
        unmetered = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED),
        validated = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED),
        captive = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL),
        vpn = caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN),
    )

    fun block(n: Net = _state.value, wifiOnly: Boolean = Prefs.wifiOnly): Block = when {
        !n.connected -> Block.NO_NETWORK
        n.captive -> Block.CAPTIVE
        // VPN поверх безлимитного Wi-Fi — это Wi-Fi, даже если VPN помечен лимитным
        wifiOnly && !n.unmetered && !(n.vpn && n.wifi) -> Block.WIFI_ONLY
        else -> Block.NONE
    }

    fun allowed(n: Net = _state.value): Boolean = allowed(n, Prefs.wifiOnly)

    fun allowed(n: Net, wifiOnly: Boolean): Boolean = block(n, wifiOnly) == Block.NONE

    /** Можно ли качать эту задачу сейчас: «Скачать по мобильной сети» снимает только запрет «Только по Wi-Fi». */
    fun allowedFor(t: DownloadTask, n: Net = _state.value, wifiOnly: Boolean = Prefs.wifiOnly): Boolean {
        if (t.isLocalJob) return true   // конвертация, обрезка и сжатие файла на телефоне — без сети
        val effectiveWifiOnly = wifiOnly || t.requireWifi
        val b = block(n, effectiveWifiOnly)
        return b == Block.NONE || b == Block.WIFI_ONLY && t.allowMetered
    }

    enum class RetryDecision { STOP, WAIT_NETWORK, WAIT_WIFI, RETRY }

    internal fun retryDecision(t: DownloadTask, n: Int, net: Net = _state.value, wifiOnly: Boolean = Prefs.wifiOnly): RetryDecision = when {
        n > 5 -> RetryDecision.STOP
        allowedFor(t, net, wifiOnly) -> RetryDecision.RETRY
        block(net, wifiOnly) == Block.WIFI_ONLY -> RetryDecision.WAIT_WIFI
        else -> RetryDecision.WAIT_NETWORK
    }

    /** Причина ожидания для интерфейса (5.9). */
    fun waitKind(n: Net = _state.value, wifiOnly: Boolean = Prefs.wifiOnly): Wait = when (block(n, wifiOnly)) {
        Block.NONE -> Wait.QUEUE
        Block.NO_NETWORK -> Wait.NO_NETWORK
        Block.CAPTIVE -> Wait.CAPTIVE
        Block.WIFI_ONLY -> Wait.WAIT_WIFI
    }

    /** Почему загрузки ждут (null — не ждут). */
    fun waitReason(n: Net = _state.value): String? = waitReason(n, Prefs.wifiOnly)

    fun waitReason(n: Net, wifiOnly: Boolean): String? = when (block(n, wifiOnly)) {
        Block.NONE -> null
        Block.NO_NETWORK -> str(R.string.xa_wait_no_network)
        Block.CAPTIVE -> str(R.string.xa_wait_captive)
        Block.WIFI_ONLY -> when {
            n.meteredWifi -> str(R.string.xa_wait_wifi_metered)
            n.vpn -> str(R.string.xa_wait_wifi_vpn)
            else -> str(R.string.xa_wait_wifi_off)
        }
    }

    /**
     * Сколько ждать, прежде чем остановить идущие загрузки (D4). Короткий обрыв (лифт, метро,
     * переход между сетями) переживут повторы yt-dlp и aria2c — перезапуск с анализом страницы
     * обошёлся бы дороже. Переход на мобильную при «Только по Wi-Fi» бывает ложным — 4 с.
     */
    fun stopDelay(n: Net, wifiOnly: Boolean = Prefs.wifiOnly): Long = when (block(n, wifiOnly)) {
        Block.NONE -> 0L
        Block.WIFI_ONLY -> WIFI_ONLY_GRACE
        else -> LOST_GRACE
    }

    const val LOST_GRACE = 8_000L
    const val WIFI_ONLY_GRACE = 4_000L

    /** Для сообщений об ошибке: сеть есть, но система не подтвердила доступ в интернет. */
    fun noInternet(n: Net = _state.value): Boolean = n.connected && !n.validated

    /** Дождаться сети, подходящей хотя бы одной задаче. Настройку «Только по Wi-Fi» перечитывает раз в несколько секунд. */
    suspend fun awaitAllowed(ok: (Net) -> Boolean = { allowed(it) }) {
        while (!ok(_state.value)) {
            withTimeoutOrNull(5_000) { _state.first { ok(it) } }
        }
    }
}
