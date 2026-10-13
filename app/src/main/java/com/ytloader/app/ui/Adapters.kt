package com.ytloader.app.ui

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import coil.load
import com.google.android.material.progressindicator.LinearProgressIndicator
import com.ytloader.app.DownloadTask
import com.ytloader.app.Entry
import com.ytloader.app.R
import com.ytloader.app.Status
import com.ytloader.app.databinding.ItemEntryBinding
import com.ytloader.app.databinding.ItemTaskBinding

fun formatDuration(sec: Long): String {
    if (sec <= 0) return ""
    val h = sec / 3600
    val m = (sec % 3600) / 60
    val s = sec % 60
    return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%d:%02d".format(m, s)
}

/** Список эпизодов плейлиста / сериала с галочками. */
class EntriesAdapter(
    private val items: List<Entry>,
    private val onChanged: () -> Unit,
) : RecyclerView.Adapter<EntriesAdapter.VH>() {

    class VH(val b: ItemEntryBinding) : RecyclerView.ViewHolder(b.root)

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
        VH(ItemEntryBinding.inflate(LayoutInflater.from(parent.context), parent, false))

    override fun getItemCount() = items.size

    override fun onBindViewHolder(h: VH, position: Int) {
        val e = items[position]
        h.b.title.text = "${position + 1}. ${e.title}"
        h.b.check.isChecked = e.checked
        val d = formatDuration(e.duration)
        h.b.duration.text = d
        h.b.duration.visibility = if (d.isEmpty()) View.GONE else View.VISIBLE
        h.b.thumb.load(e.thumbnail) { crossfade(true) }
        h.b.root.setOnClickListener {
            e.checked = !e.checked
            h.b.check.isChecked = e.checked
            onChanged()
        }
    }

    fun setAll(checked: Boolean) {
        items.forEach { it.checked = checked }
        notifyDataSetChanged()
        onChanged()
    }
}

/** Список загрузок с прогрессом. */
class TasksAdapter(
    private val onAction: (DownloadTask) -> Unit,
    private val onClick: (DownloadTask) -> Unit,
    private val onLongClick: (DownloadTask) -> Unit,
) : ListAdapter<DownloadTask, TasksAdapter.VH>(DIFF) {

    class VH(val b: ItemTaskBinding) : RecyclerView.ViewHolder(b.root)

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
        VH(ItemTaskBinding.inflate(LayoutInflater.from(parent.context), parent, false))

    override fun onBindViewHolder(h: VH, position: Int) {
        val t = getItem(position)
        val b = h.b
        b.title.text = t.title
        b.quality.text = "${t.platform} · ${t.quality}"
        if (b.thumb.tag != t.thumbnail) {
            b.thumb.tag = t.thumbnail
            b.thumb.load(t.thumbnail) { crossfade(true) }
        }
        b.status.text = t.message
        b.status.setTextColor(
            com.google.android.material.color.MaterialColors.getColor(
                b.status,
                when (t.status) {
                    Status.ERROR -> com.google.android.material.R.attr.colorError
                    Status.DONE -> com.google.android.material.R.attr.colorPrimary
                    else -> com.google.android.material.R.attr.colorOnSurfaceVariant
                }
            )
        )

        when (t.status) {
            Status.QUEUED -> {
                b.progress.visibility = View.VISIBLE
                b.progress.setMode(indeterminate = true)
            }
            Status.RUNNING -> {
                b.progress.visibility = View.VISIBLE
                if (t.progress > 0f) {
                    b.progress.setMode(indeterminate = false)
                    b.progress.setProgressCompat(t.progress.toInt(), true)
                } else b.progress.setMode(indeterminate = true)
            }
            else -> b.progress.visibility = View.GONE
        }

        val (icon, desc) = when (t.status) {
            Status.QUEUED, Status.RUNNING -> R.drawable.ic_close to "Отменить"
            Status.DONE -> R.drawable.ic_play to "Открыть"
            Status.ERROR, Status.CANCELED -> R.drawable.ic_retry to "Повторить"
        }
        b.actionBtn.setIconResource(icon)
        b.actionBtn.contentDescription = desc
        b.actionBtn.setOnClickListener { onAction(t) }
        b.root.setOnClickListener { onClick(t) }
        b.root.setOnLongClickListener { onLongClick(t); true }
    }

    private fun LinearProgressIndicator.setMode(indeterminate: Boolean) {
        if (isIndeterminate == indeterminate) return
        val v = visibility
        visibility = View.INVISIBLE
        isIndeterminate = indeterminate
        visibility = v
    }

    companion object {
        val DIFF = object : DiffUtil.ItemCallback<DownloadTask>() {
            override fun areItemsTheSame(a: DownloadTask, b: DownloadTask) = a.id == b.id
            override fun areContentsTheSame(a: DownloadTask, b: DownloadTask) = a == b
        }
    }
}
