package com.ytloader.app

import java.io.IOException
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.SocketAddress
import java.net.URI
import java.net.URL

/** Общий адрес прокси для загрузок и метаданных. */
object NetProxy {
    class InvalidConfiguration : IOException(str(R.string.pref_proxy_invalid))

    internal data class Endpoint(val url: String, val proxy: Proxy) {
        val infoPrefix: String get() = "proxy-" + java.security.MessageDigest.getInstance("SHA-256")
            .digest(url.toByteArray()).joinToString("") { "%02x".format(it) } + "-"
    }

    fun parse(value: String): Proxy? = parseEndpoint(value)?.proxy

    private fun parseEndpoint(value: String): Endpoint? {
        val raw = value.trim()
        val uri = runCatching { URI(if ("://" in raw) raw else "http://$raw") }.getOrNull() ?: return null
        val type = when (uri.scheme?.lowercase()) {
            "http" -> Proxy.Type.HTTP
            "socks", "socks5" -> Proxy.Type.SOCKS
            else -> return null
        }
        val host = uri.host ?: return null
        if (uri.port !in 1..65535 || uri.rawUserInfo != null || uri.rawQuery != null || uri.rawFragment != null ||
            (uri.rawPath != "" && uri.rawPath != "/")
        ) return null
        val scheme = if (type == Proxy.Type.HTTP) "http" else "socks5"
        val address = InetSocketAddress.createUnresolved(host.removePrefix("[").removeSuffix("]"), uri.port)
        return Endpoint("$scheme://${uri.rawAuthority}", Proxy(type, address))
    }

    internal fun routeKey(): String? = Prefs.proxyUrl.takeIf { Prefs.proxyEnabled }

    internal fun endpoint(route: String? = routeKey()): Endpoint? =
        route?.let { parseEndpoint(it) ?: throw InvalidConfiguration() }

    internal val imageProxySelector = object : ProxySelector() {
        override fun select(uri: URI): List<Proxy> =
            endpoint()?.let { listOf(it.proxy) } ?: ProxySelector.getDefault()?.select(uri) ?: listOf(Proxy.NO_PROXY)

        override fun connectFailed(uri: URI, address: SocketAddress, failure: IOException) = Unit
    }

    fun open(url: String): HttpURLConnection = open(url, endpoint())

    internal fun open(url: String, endpoint: Endpoint?): HttpURLConnection {
        val target = URL(url)
        return (if (endpoint == null) target.openConnection() else target.openConnection(endpoint.proxy)) as HttpURLConnection
    }
}
