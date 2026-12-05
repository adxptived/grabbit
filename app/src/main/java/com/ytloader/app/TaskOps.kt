package com.ytloader.app

import android.app.RecoverableSecurityException
import android.content.Context
import android.content.IntentSender
import android.net.Uri
import android.os.Build
import android.provider.DocumentsContract
import android.provider.MediaStore
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.io.File

/**
 * Жизненно-безопасные фоновые операции UI (U-11): работают только с applicationContext
 * в App.scope, не захватывая Activity/Fragment/View, и публикуют итог через Flow.
 */
object TaskOps {

    sealed interface Event {
        data class Toast(val message: String) : Event
        data class NeedDeleteConsent(
            val ids: List<String>,
            val uris: List<Uri>,
            val senders: List<IntentSender>,
        ) : Event
        data class EngineUpdated(val taskId: String?) : Event
        data class CacheCleared(val freedBytes: Long) : Event
    }

    internal class DeletionResult(
        val ok: Boolean,
        val consentUri: Uri? = null,
        val sender: IntentSender? = null,
    )

    private val _events = MutableSharedFlow<Event>(extraBufferCapacity = 16)
    val events = _events.asSharedFlow()

    private val _busyEngineUpdate = MutableStateFlow(false)
    val busyEngineUpdate = _busyEngineUpdate.asStateFlow()

    private val _busyCacheClear = MutableStateFlow(false)
    val busyCacheClear = _busyCacheClear.asStateFlow()

    fun deleteTasks(appCtx: Context, list: List<DownloadTask>) {
        if (list.isEmpty()) return
        val app = appCtx.applicationContext
        App.scope.launch {
            val results = list.map { it to deleteNow(app, it) }
            val deleted = results.filter { it.second.ok }
            deleted.forEach { DownloadRepo.remove(it.first.id) }
            val n = deleted.size
            val needConsent = results.filter { it.second.consentUri != null }
            val failed = list.size - n - needConsent.size
            AppLog.i(
                "UI",
                if (list.size == 1) {
                    val r = results[0].second
                    "Удалён файл «${list[0].title}»: ${when { r.ok -> "да"; r.consentUri != null -> "нужно подтверждение"; else -> "не найден" }}"
                } else {
                    "Удалено файлов: $n из ${list.size}" +
                        if (needConsent.isNotEmpty()) ", ждут подтверждения: ${needConsent.size}" else ""
                },
            )
            emitDeleteFeedback(list.size == 1, n, failed)
            if (needConsent.isNotEmpty()) {
                _events.tryEmit(
                    Event.NeedDeleteConsent(
                        ids = needConsent.map { it.first.id },
                        uris = needConsent.mapNotNull { it.second.consentUri }.distinct(),
                        senders = needConsent.mapNotNull { it.second.sender },
                    ),
                )
            }
        }
    }

    private fun emitDeleteFeedback(single: Boolean, deletedCount: Int, failedCount: Int) {
        val msg = when {
            single && deletedCount == 1 -> str(R.string.task_fayl_udalen)
            single && failedCount > 0 -> str(R.string.del_failed)
            failedCount > 0 -> str(R.string.del_partial, deletedCount, failedCount)
            deletedCount > 0 -> str(R.string.del_udaleno_n, deletedCount)
            else -> null
        }
        msg?.let { _events.tryEmit(Event.Toast(it)) }
    }

    fun finishConsentDeletion(appCtx: Context, ids: List<String>) {
        if (ids.isEmpty()) return
        val app = appCtx.applicationContext
        App.scope.launch {
            DownloadRepo.loaded.first { it }
            val deleted = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) ids else {
                val task = DownloadRepo.get(ids.first())
                if (task != null && deleteNow(app, task).ok) ids.take(1) else emptyList()
            }
            deleted.forEach(DownloadRepo::remove)
            val msg = when (deleted.size) {
                0 -> str(R.string.del_failed)
                1 -> str(R.string.task_fayl_udalen)
                else -> str(R.string.del_udaleno_n, deleted.size)
            }
            _events.tryEmit(Event.Toast(msg))
        }
    }

    fun updateEngineAndRetry(appCtx: Context, taskId: String?) {
        val app = appCtx.applicationContext
        if (_busyEngineUpdate.value) return
        _busyEngineUpdate.update { true }
        App.scope.launch {
            try {
                val res = runCatching { Engine.awaitReady(); Engine.update(app) }
                res.onSuccess { msg ->
                    _events.tryEmit(Event.Toast(msg))
                    if (taskId != null && DownloadRepo.get(taskId)?.status == Status.ERROR) {
                        DownloadRepo.resume(taskId)
                        DownloadService.start(app)
                    }
                }.onFailure { err ->
                    _events.tryEmit(Event.Toast(str(R.string.main_ne_udalos_obnovit, DownloadService.humanError(err.message ?: ""))))
                }
                _events.tryEmit(Event.EngineUpdated(taskId))
            } finally {
                _busyEngineUpdate.value = false
            }
        }
    }

    fun clearCache(appCtx: Context) {
        val app = appCtx.applicationContext
        if (_busyCacheClear.value) return
        _busyCacheClear.value = true
        App.scope.launch {
            try {
                val freed = runCatching { CacheCleaner.clear(app) }.getOrDefault(0L)
                _events.tryEmit(Event.CacheCleared(freed))
                val msg = if (freed > 0) str(R.string.settings_osvobozhdeno, Formats.bytes(freed))
                else str(R.string.settings_kesh_uzhe_pust)
                _events.tryEmit(Event.Toast(msg))
            } finally {
                _busyCacheClear.value = false
            }
        }
    }

    internal fun deleteNow(ctx: Context, t: DownloadTask): DeletionResult {
        val uri = t.resultUri?.let(Uri::parse)
        if (uri != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && uri.authority == "media") {
            val mediaResult = deleteMediaStoreUri(ctx, uri)
            if (mediaResult != null) return mediaResult
        }
        val deletedByDoc = deleteDocumentUri(ctx, uri)
        if (deletedByDoc) return DeletionResult(true)
        return DeletionResult(deleteLegacyPath(ctx, t))
    }

    private fun deleteMediaStoreUri(ctx: Context, uri: Uri): DeletionResult? = try {
        if (ctx.contentResolver.delete(uri, null, null) > 0) DeletionResult(true) else null
    } catch (e: SecurityException) {
        val sender = if (Build.VERSION.SDK_INT == Build.VERSION_CODES.Q) {
            (e as? RecoverableSecurityException)?.userAction?.actionIntent?.intentSender
        } else null
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R || sender != null) {
            DeletionResult(false, uri, sender)
        } else {
            AppLog.e("UI", "Нет доступа к удалению файла", e)
            null
        }
    }

    private fun deleteDocumentUri(ctx: Context, uri: Uri?): Boolean = try {
        uri != null && DocumentsContract.isDocumentUri(ctx, uri) && DocumentsContract.deleteDocument(ctx.contentResolver, uri)
    } catch (e: SecurityException) {
        AppLog.e("UI", "Не удалось удалить документ", e)
        false
    } catch (e: IllegalArgumentException) {
        AppLog.e("UI", "Неверный URI при удалении", e)
        false
    }

    private fun deleteLegacyPath(ctx: Context, t: DownloadTask): Boolean {
        val path = t.savedPath ?: return false
        val f = File(path).takeIf { it.isAbsolute } ?: return false
        return try {
            val ok = f.delete()
            if (ok && Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) forgetMediaRow(ctx, f)
            ok
        } catch (e: SecurityException) {
            AppLog.e("UI", "Не удалось удалить файл", e)
            false
        }
    }

    private fun forgetMediaRow(ctx: Context, f: File) {
        runCatching {
            @Suppress("DEPRECATION")
            ctx.contentResolver.delete(
                MediaStore.Files.getContentUri("external"),
                MediaStore.MediaColumns.DATA + "=?",
                arrayOf(f.absolutePath),
            )
        }.onFailure { AppLog.w("UI", "Запись медиатеки не удалена: ${it.message}") }
        runCatching { android.media.MediaScannerConnection.scanFile(ctx, arrayOf(f.absolutePath), null, null) }
    }
}
