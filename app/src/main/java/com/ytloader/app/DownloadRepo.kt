package com.ytloader.app

import com.yausername.youtubedl_android.YoutubeDL
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.util.UUID

enum class Status { QUEUED, RUNNING, DONE, ERROR, CANCELED }

data class DownloadTask(
    val id: String = UUID.randomUUID().toString(),
    val url: String,
    val title: String,
    val thumbnail: String?,
    val platform: String,
    val quality: String,
    val selector: String,
    val audioOnly: Boolean,
    val status: Status = Status.QUEUED,
    val progress: Float = 0f,
    val speed: String = "",
    val eta: Long = 0,
    val message: String = "В очереди",
    val resultUri: String? = null,
    val mime: String? = null,
    val savedPath: String? = null,
    val error: String? = null,
)

/** Очередь загрузок, общая для экрана и сервиса. */
object DownloadRepo {
    private val _tasks = MutableStateFlow<List<DownloadTask>>(emptyList())
    val tasks = _tasks.asStateFlow()

    fun add(list: List<DownloadTask>) {
        _tasks.update { it + list }
        list.forEach { AppLog.i("Queue", "Добавлено: «${it.title}» [${it.quality}] ${it.url}") }
    }

    fun get(id: String) = _tasks.value.find { it.id == id }

    fun update(id: String, f: (DownloadTask) -> DownloadTask) {
        _tasks.update { l -> l.map { if (it.id == id) f(it) else it } }
    }

    fun nextQueued() = _tasks.value.firstOrNull { it.status == Status.QUEUED }

    fun activeCount() = _tasks.value.count { it.status == Status.QUEUED || it.status == Status.RUNNING }

    fun cancel(id: String) {
        val t = get(id) ?: return
        if (t.status == Status.RUNNING) {
            runCatching { YoutubeDL.getInstance().destroyProcessById(id) }
        }
        if (t.status == Status.RUNNING || t.status == Status.QUEUED) {
            update(id) { it.copy(status = Status.CANCELED, message = "Отменено") }
            AppLog.i("Queue", "Отменено: «${t.title}»")
        }
    }

    fun cancelAll() = _tasks.value.forEach { cancel(it.id) }

    fun retry(id: String) {
        update(id) { it.copy(status = Status.QUEUED, progress = 0f, message = "В очереди", error = null) }
    }

    fun remove(id: String) {
        cancel(id)
        _tasks.update { l -> l.filterNot { it.id == id } }
    }

    fun clearFinished() {
        _tasks.update { l -> l.filter { it.status == Status.QUEUED || it.status == Status.RUNNING } }
    }
}
