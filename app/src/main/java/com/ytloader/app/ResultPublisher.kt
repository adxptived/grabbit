package com.ytloader.app

import java.io.File
import kotlinx.coroutines.CancellationException

/**
 * A-01/A-06: публикация результата попытки — проверка файла, резерв места, копирование в выбранную
 * папку и финальный переход статуса. Все внешние ресурсы (бюджет места, хранилище, уведомления, часы)
 * передаются через зависимости.
 */
internal class ResultPublisher(
    private val repo: TaskRepository = AndroidTaskRepository,
    private val budget: StorageBudget,
    private val store: DestinationStore,
    private val notifications: NotificationSink,
    private val clock: Clock = SystemClock,
    private val stopped: (DownloadTask) -> Boolean,
) {
    private class ResultFailure(message: String) : IllegalStateException(message)

    fun fail(task: DownloadTask, msg: String, raw: String) {
        if (!repo.transition(task.id, task.attempt) {
            it.copy(
                status = Status.ERROR, message = msg, error = raw, speed = "", speedBps = 0, eta = 0,
                finishedAt = clock.nowMs(),
            )
        }) return
        repo.get(task.id)?.let { notifications.notifyDone(it, false) }
    }

    fun save(task: DownloadTask, file: File): SavedFile {
        ensureRunning(task)
        validateResult(file)
        repo.transition(task.id, task.attempt) { it.copy(stage = Stage.SAVING, savingSource = file.absolutePath) }
        check(repo.flush()) { str(R.string.audit_history_failed) }
        if (!reserveSpace(task, file.length(), file.length(), saving = true)) {
            throw ResultFailure(str(R.string.audit_space_destination))
        }
        ensureRunning(task)
        return store.save(
            file,
            task.folder,
            saveProgress(task),
            isCancelled = { stopped(task) },
            onDestination = { dest ->
                if (!repo.transition(task.id, task.attempt) { it.copy(pendingDest = dest) }) {
                    throw CancellationException("Попытка остановлена")
                }
                check(repo.flush()) { str(R.string.audit_history_failed) }
            },
        )
    }

    fun complete(task: DownloadTask, saved: SavedFile, f: (DownloadTask) -> DownloadTask) {
        if (!repo.transition(task.id, task.attempt) { f(it).copy(pendingDest = null, savingSource = null) }) {
            store.deleteDestination(saved.destination)
            throw CancellationException("Результат остановленной попытки удалён")
        }
        repo.flush()
    }

    fun validateResult(file: File) {
        if (!ProgressParser.validResult(file)) throw ResultFailure(str(R.string.audit_result_empty))
    }

    fun resultFailure(task: DownloadTask, e: Exception): Boolean {
        if (SaverSaf.isDestinationError(e)) {
            repo.transition(task.id, task.attempt) { it.copy(destinationError = true) }
            fail(task, str(R.string.audit_folder_no_access), str(R.string.audit_folder_recovery))
            return true
        }
        val noSpace = budget.isNoSpace(e)
        if (e !is ResultFailure && !noSpace) return false
        fail(task, if (noSpace) str(R.string.audit_space_destination) else e.message.orEmpty(), e.toString())
        return true
    }

    fun reserveSpace(task: DownloadTask, size: Long, have: Long, saving: Boolean = false): Boolean {
        val ok = budget.reserveForTask(task, size, have, saving)
        if (!ok) {
            fail(
                task,
                str(if (saving) R.string.audit_space_destination else R.string.audit_space_required),
                "space reservation failed",
            )
        }
        return ok
    }

    private fun ensureRunning(task: DownloadTask) {
        if (stopped(task)) throw CancellationException("Попытка остановлена")
    }

    private fun saveProgress(task: DownloadTask): (Float) -> Unit {
        val id = task.id
        var last = 0L
        return { f ->
            val now = clock.nowMs()
            if (now - last >= UI_INTERVAL || f >= 1f) {
                last = now
                val pct = (f * 100).toInt().coerceIn(0, 99)
                repo.transition(id, task.attempt) {
                    it.copy(message = str(R.string.xb_saving_progress, pct), partProgress = pct.toFloat())
                }
            }
        }
    }

    private companion object {
        const val UI_INTERVAL = 350L
    }
}
