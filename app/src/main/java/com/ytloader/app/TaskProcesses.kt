package com.ytloader.app

import java.io.File

/**
 * Все процессы одной загрузки: python (yt-dlp), aria2c, ffmpeg.
 *
 * youtubedl-android знает только процесс python. aria2c и ffmpeg — его дочерние процессы:
 * после destroyProcessById() они продолжают качать и держат открытым stdout, поэтому библиотека
 * ждёт конца потока, воркер занят, а после «Продолжить» второй aria2c пишет в те же .part/.aria2.
 * В командной строке каждого из них есть путь к временной папке задачи (cache/dl/<id>/) —
 * по нему они находятся в /proc (процессы своего UID видны приложению).
 */
object TaskProcesses {
    private const val TAG = "Proc"

    /** PID процессов, в командной строке которых есть [marker]. [proc] и [selfPid] — для тестов. */
    fun find(marker: String, proc: File = File("/proc"), selfPid: Int = myPid()): List<Int> {
        if (marker.length < 8) return emptyList()   // защита от слишком общего шаблона
        val needle = marker.toByteArray(Charsets.UTF_8)
        return proc.listFiles { f -> f.name.isNotEmpty() && f.name.all(Char::isDigit) }.orEmpty().mapNotNull { p ->
            val pid = p.name.toIntOrNull() ?: return@mapNotNull null
            if (pid == selfPid) return@mapNotNull null
            val cmd = runCatching { File(p, "cmdline").readBytes() }.getOrNull() ?: return@mapNotNull null
            if (contains(cmd, needle)) pid else null
        }
    }

    /** Завершает все процессы задачи. Возвращает, сколько процессов было найдено. */
    /** Шаблон поиска: путь папки со слешем — «…/dl/<id>/», чтобы не задеть папку с похожим именем. */
    fun marker(taskDir: File): String = taskDir.absolutePath.trimEnd('/') + "/"

    fun kill(taskDir: File, killer: (Int) -> Unit = ::sigkill): Int {
        val pids = find(marker(taskDir))
        pids.forEach { pid -> runCatching { killer(pid) } }
        if (pids.isNotEmpty()) AppLog.i(TAG, "Остановлены процессы задачи ${taskDir.name}: ${pids.size} шт.")
        return pids.size
    }

    /**
     * Перед стартом/продолжением: процессов прошлой попытки быть не должно, иначе два aria2c
     * будут писать в одни и те же файлы. Добивает оставшиеся и ждёт до [timeoutMs].
     */
    fun ensureGone(taskDir: File, timeoutMs: Long = 3000): Boolean {
        val end = System.currentTimeMillis() + timeoutMs
        var first = true
        var wait = 50L
        while (true) {
            val left = find(marker(taskDir))
            if (left.isEmpty()) return true
            if (first) { AppLog.w(TAG, "От прошлой попытки остались процессы (${left.size}) — завершаю"); first = false }
            left.forEach { runCatching { sigkill(it) } }
            if (System.currentTimeMillis() > end) return false
            // P-07: /proc не сканируется 30 раз в секунду — пауза растёт до 400 мс
            Thread.sleep(wait)
            wait = (wait * 2).coerceAtMost(400)
        }
    }

    private fun myPid(): Int = runCatching { android.os.Process.myPid() }.getOrDefault(-1)

    private fun sigkill(pid: Int) = android.os.Process.killProcess(pid)

    private fun contains(hay: ByteArray, needle: ByteArray): Boolean {
        if (needle.isEmpty() || hay.size < needle.size) return false
        outer@ for (i in 0..hay.size - needle.size) {
            for (j in needle.indices) if (hay[i + j] != needle[j]) continue@outer
            return true
        }
        return false
    }
}
