package com.ytloader.app

import android.content.Context
import java.io.File
import java.security.MessageDigest

/**
 * Хранение и верификация резервной копии yt-dlp с контролем SHA-256 (Фаза 6 P2).
 */
internal object EngineBackup {
    private const val BACKUP_DIR_NAME = "ytdlp-backup"
    private const val BACKUP_FILE_NAME = "yt-dlp.bak"

    fun findActiveBinary(ctx: Context): File? {
        val base = File(ctx.noBackupFilesDir, "youtubedl-android")
        val candidates = listOf(
            File(base, "packages/yt-dlp/yt-dlp"),
            File(base, "yt-dlp/yt-dlp"),
        )
        return candidates.firstOrNull { it.isFile && it.length() > 0L }
    }

    fun backupFile(ctx: Context): File =
        File(File(ctx.noBackupFilesDir, BACKUP_DIR_NAME), BACKUP_FILE_NAME)

    fun snapshot(ctx: Context, version: String): Boolean {
        if (version.isBlank()) return false
        val active = findActiveBinary(ctx) ?: return false
        return snapshotBinary(
            source = active,
            dest = backupFile(ctx),
            version = version,
            onSaved = { ver, sha ->
                Prefs.ytdlpBackupVersion = ver
                Prefs.ytdlpBackupSha256 = sha
            },
        )
    }

    fun snapshotBinary(
        source: File,
        dest: File,
        version: String,
        onSaved: (version: String, sha256: String) -> Unit,
    ): Boolean {
        if (!source.isFile || source.length() <= 0L || version.isBlank()) return false
        return runCatching {
            dest.parentFile?.mkdirs()
            val tmp = File(dest.parentFile, "${dest.name}.tmp")
            source.inputStream().use { input ->
                tmp.outputStream().use { output -> input.copyTo(output, 64 * 1024) }
            }
            val digest = sha256(tmp)
            if (dest.exists()) dest.delete()
            check(tmp.renameTo(dest)) { "rename failed" }
            onSaved(version, digest)
            true
        }.getOrDefault(false)
    }

    fun hasValidBackup(ctx: Context): Boolean =
        isBackupValid(backupFile(ctx), Prefs.ytdlpBackupVersion, Prefs.ytdlpBackupSha256)

    fun isBackupValid(backup: File, version: String, expectedSha: String): Boolean {
        if (version.isBlank() || expectedSha.isBlank()) return false
        if (!backup.isFile || backup.length() <= 0L) return false
        return runCatching { sha256(backup) == expectedSha }.getOrDefault(false)
    }

    fun restore(ctx: Context): String {
        val target = findActiveBinary(ctx)
            ?: File(ctx.noBackupFilesDir, "youtubedl-android/packages/yt-dlp/yt-dlp")
        val version = Prefs.ytdlpBackupVersion
        val expectedSha = Prefs.ytdlpBackupSha256
        restoreBinary(backupFile(ctx), target, version, expectedSha)
        return version
    }

    fun restoreBinary(backup: File, target: File, version: String, expectedSha: String): String {
        check(version.isNotBlank() && backup.isFile && backup.length() > 0L) {
            str(R.string.engine_rollback_no_backup)
        }
        check(sha256(backup) == expectedSha) { str(R.string.engine_rollback_corrupt) }
        target.parentFile?.mkdirs()
        val tmp = File(target.parentFile, "${target.name}.tmp")
        backup.inputStream().use { input ->
            tmp.outputStream().use { output -> input.copyTo(output, 64 * 1024) }
        }
        tmp.setExecutable(true)
        if (target.exists()) target.delete()
        check(tmp.renameTo(target)) { "restore rename failed" }
        return version
    }

    fun sha256(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(16 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }
}
