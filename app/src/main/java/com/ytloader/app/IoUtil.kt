package com.ytloader.app

import java.io.File
import java.io.InputStream
import java.net.HttpURLConnection

/**
 * P-09: чтение ответов и файлов с пределом. `readText()` без лимита позволял одному
 * «бесконечному» ответу сервера съесть память приложения.
 */
internal object IoUtil {
    /** Тело HTTP-ответа не больше [maxBytes]; больше — ошибка, а не OOM. */
    fun readText(c: HttpURLConnection, maxBytes: Int = 4 shl 20): String {
        val declared = c.contentLengthLong
        if (declared > maxBytes) error("response too large: $declared")
        return c.inputStream.use { readText(it, maxBytes) }
    }

    fun readText(input: InputStream, maxBytes: Int = 4 shl 20): String {
        val out = java.io.ByteArrayOutputStream()
        val buf = ByteArray(16 * 1024)
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            if (out.size() + n > maxBytes) error("response too large")
            out.write(buf, 0, n)
        }
        return out.toString("UTF-8")
    }

    /** Файл целиком, но только если он не больше [maxBytes]; иначе null. */
    fun readText(f: File, maxBytes: Long): String? {
        if (!f.isFile || f.length() > maxBytes) return null
        return runCatching { f.readText() }.getOrNull()
    }
}
