package com.ytloader.app

import java.io.File
import java.util.Locale

/** Общие ограничения FAT/ext4: бюджет в байтах UTF-8, без разрыва суррогатной пары. */
internal object SaverNames {
    private const val NAME_BYTES = 255

    fun truncate(value: String, bytes: Int): String {
        val out = StringBuilder()
        var used = 0
        var offset = 0
        while (offset < value.length) {
            val cp = value.codePointAt(offset)
            val part = String(Character.toChars(cp))
            val size = part.toByteArray(Charsets.UTF_8).size
            if (used + size > bytes) break
            out.append(part)
            used += size
            offset += Character.charCount(cp)
        }
        return out.toString()
    }

    fun candidate(name: String, index: Int = 0): String {
        val dot = name.lastIndexOf('.').takeIf { it > 0 && name.length - it <= 32 }
        val ext = dot?.let { name.substring(it) }.orEmpty()
        val base = dot?.let { name.substring(0, it) } ?: name
        val suffix = if (index == 0) "" else " ($index)"
        return truncate(base, NAME_BYTES - (ext + suffix).toByteArray(Charsets.UTF_8).size) + suffix + ext
    }

    fun unique(name: String, occupied: Set<String>): String {
        val names = occupied.map { it.lowercase(Locale.ROOT) }.toHashSet()
        var index = 0
        while (true) {
            val next = candidate(name, index++)
            if (next.lowercase(Locale.ROOT) !in names) return next
        }
    }

    fun folders(path: String?): List<String> = path.orEmpty().split('/', '\\')
        .filter { it.isNotBlank() && it != "." && it != ".." }
        .mapNotNull { Saver.safeFolderName(it) }.map { truncate(it, NAME_BYTES) }

    /** createNewFile резервирует имя атомарно, в том числе при параллельных загрузках. */
    fun reserve(dir: File, name: String): File {
        check(dir.isDirectory || dir.mkdirs()) { dir.toString() }
        var index = 0
        while (true) {
            val file = File(dir, candidate(name, index++))
            if (file.createNewFile()) return file
        }
    }
}
