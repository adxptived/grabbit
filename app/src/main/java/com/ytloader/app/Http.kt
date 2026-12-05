package com.ytloader.app

import java.net.HttpURLConnection

/**
 * A-04: один вход в сеть для всех Java-запросов — прокси, таймауты, User-Agent, Accept и
 * отключённое сжатие (размер файла и докачка считаются по байтам самого файла).
 *
 * Редиректы по умолчанию не следуются: у подсистем разные политики (CDN-ссылки, GitHub,
 * страницы с относительными картинками), поэтому цепочку ведёт вызывающий код.
 */
internal object Http {
    data class Request(
        val headers: Map<String, String> = emptyMap(),
        val connectTimeoutMs: Int = 10_000,
        val readTimeoutMs: Int = 15_000,
        val followRedirects: Boolean = false,
    )

    fun open(
        url: String,
        request: Request = Request(),
        endpoint: NetProxy.Endpoint? = NetProxy.endpoint(),
    ): HttpURLConnection {
        val c = NetProxy.open(url, endpoint)
        c.instanceFollowRedirects = request.followRedirects
        c.connectTimeout = request.connectTimeoutMs
        c.readTimeout = request.readTimeoutMs
        c.setRequestProperty("User-Agent", header(request.headers, "User-Agent") ?: DownloadService.BROWSER_UA)
        c.setRequestProperty("Accept", header(request.headers, "Accept") ?: "*/*")
        c.setRequestProperty("Accept-Encoding", "identity")
        request.headers.forEach { (k, v) ->
            if (v.isNotBlank() && !managed(k)) c.setRequestProperty(k, v)
        }
        return c
    }

    /** Заголовки, которые выставляет [open] сам. */
    private fun managed(name: String): Boolean =
        name.equals("User-Agent", true) || name.equals("Accept", true) || name.equals("Accept-Encoding", true)

    private fun header(headers: Map<String, String>, name: String): String? =
        headers.entries.firstOrNull { it.key.equals(name, true) }?.value?.takeIf { it.isNotBlank() }
}
