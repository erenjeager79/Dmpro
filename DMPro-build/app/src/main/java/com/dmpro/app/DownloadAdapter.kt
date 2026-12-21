package com.dmpro.app

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.ProgressBar
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import ir.amirab.downloader.downloaditem.DownloadStatus
import ir.amirab.downloader.downloaditem.IDownloadItem

data class Row(
    val id: Long,
    val name: String,
    val status: DownloadStatus,
    val downloaded: Long,
    val total: Long,          // IDownloadItem.LENGTH_UNKNOWN when the server never told us
    val speedBps: Long,
    val parts: Int,
    val activeParts: Int,
    val conns: Int?,          // null = Auto
    val error: String? = null,
    val isStreamMode: Boolean = false,
    val statusMessage: String? = null,
    val progressPercent: Int? = null,
    val integrityChecked: Boolean = false,
    /** REFINED Phase 3: real per-part progress for the expandable parts bar. */
    val partPercents: List<Int> = emptyList(),
)

class DownloadAdapter(
    private val onToggle: (Long) -> Unit,
    private val onRemove: (Long) -> Unit,
    private val onLongPress: (Row) -> Unit,
    private val onPlay: (Long) -> Unit,
) : RecyclerView.Adapter<DownloadAdapter.VH>() {

    private val rows = mutableListOf<Row>()

    /** REFINED Phase 3: which row shows its details (parts bar) right now. */
    private var expandedId: Long? = null

    fun submit(newRows: List<Row>) {
        // SpeedPass2 B3: the 2s UI poll lands here constantly. When the
        // list shape (ids in order) is unchanged, rebind only rows whose
        // data-class value changed instead of invalidating everything
        // (the old notifyDataSetChanged caused full re-layout + flicker).
        val sameShape = rows.size == newRows.size &&
            rows.indices.all { rows[it].id == newRows[it].id }
        val old = rows.toList()
        rows.clear()
        rows.addAll(newRows)
        if (!sameShape) {
            notifyDataSetChanged()
            return
        }
        for (i in newRows.indices) {
            if (old[i] != newRows[i]) notifyItemChanged(i)
        }
    }

    /** Item 13: drag-reorder support. */
    fun moveRow(from: Int, to: Int) {
        val r = rows.removeAt(from)
        rows.add(to, r)
        notifyItemMoved(from, to)
    }

    fun snapshotRows(): List<Row> = rows.toList()

    /** Set by the activity so the grip handle can start an ItemTouchHelper drag. */
    var onStartDrag: ((androidx.recyclerview.widget.RecyclerView.ViewHolder) -> Unit)? = null

    class VH(view: View) : RecyclerView.ViewHolder(view) {
        val nameText: TextView = view.findViewById(R.id.nameText)
        val statusText: TextView = view.findViewById(R.id.statusText)
        val progressBar: ProgressBar = view.findViewById(R.id.progressBar)
        val pauseButton: Button = view.findViewById(R.id.pauseButton)
        val deleteButton: Button = view.findViewById(R.id.deleteButton)
        val playButton: Button = view.findViewById(R.id.playButton)
        val dragHandle: TextView = view.findViewById(R.id.dragHandle)
        val detailsBox: View = view.findViewById(R.id.detailsBox)
        val partsBar: android.widget.LinearLayout = view.findViewById(R.id.partsBar)
        val detailText: TextView = view.findViewById(R.id.detailText)
        val detailsButton: Button = view.findViewById(R.id.detailsButton)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH =
        VH(LayoutInflater.from(parent.context).inflate(R.layout.item_download, parent, false))

    override fun getItemCount(): Int = rows.size

    override fun onBindViewHolder(holder: VH, position: Int) {
        val r = rows[position]
        holder.nameText.text = r.name

        val unknownTotal = r.total == IDownloadItem.LENGTH_UNKNOWN || r.total <= 0
        val percent = if (unknownTotal) null
        else (r.downloaded * 100.0 / r.total).coerceIn(0.0, 100.0)

        holder.statusText.text = buildString {
            append(humanBytes(r.downloaded))
            if (!unknownTotal) {
                append(" / ").append(humanBytes(r.total))
                percent?.let {
                    append(" (")
                    append(if (it < 10) "%.1f%%".format(it) else "%.0f%%".format(it))
                    append(")")
                }
            } else {
                append(" · size unknown")
            }
            when (r.status) {
                DownloadStatus.Downloading -> {
                    append(" · ")
                    append(if (r.speedBps > 0) humanBytes(r.speedBps) + "/s" else "…")
                    append(" · Downloading")
                }
                DownloadStatus.Added -> append(" · Queued")
                DownloadStatus.Paused -> append(" · Paused")
                DownloadStatus.Error -> {
                    append(" · Error")
                    r.error?.let { append(": ").append(it) }
                }
                DownloadStatus.Completed -> {
                    if (!unknownTotal && r.downloaded == r.total) append(" · Completed ✓")
                    else if (unknownTotal) {
                        append(" · ")
                        append(if (r.integrityChecked) "Completed · integrity checked" else "Completed (size check)")
                    }
                    else append(" · Completed (size mismatch!)")
                }
            }
            r.statusMessage?.let {
                append(" · ").append(it)
            }
            // honest diagnostics: how parallel this download actually is
            if (r.status != DownloadStatus.Completed) {
                append(" · ")
                if (r.downloaded == 0L && (r.status == DownloadStatus.Error || r.status == DownloadStatus.Added)) {
                    append("not started yet")
                } else if (r.parts <= 1) {
                    if (r.isStreamMode) append("1 part (stream mode · in-order)")
                    else append("1 part (server: single stream)")
                } else {
                    if (r.status == DownloadStatus.Downloading) {
                        append("${r.activeParts}/${r.parts} parts active · ")
                    } else {
                        append("${r.parts} parts · ")
                    }
                    append(r.conns?.let { "$it conns" } ?: "auto conns")
                }
            }
        }

        if (r.progressPercent != null) {
            holder.progressBar.isIndeterminate = false
            holder.progressBar.visibility = View.VISIBLE
            holder.progressBar.progress = (r.progressPercent.coerceIn(0, 100) * 10).toInt()
        } else if (percent != null) {
            holder.progressBar.isIndeterminate = false
            holder.progressBar.visibility = View.VISIBLE
            holder.progressBar.progress = (percent * 10).toInt()
        } else if (r.status == DownloadStatus.Downloading) {
            // size unknown but bytes are flowing → activity bar
            holder.progressBar.isIndeterminate = true
            holder.progressBar.visibility = View.VISIBLE
        } else {
            // nothing to show: hide (no stray sliver), keep layout space
            holder.progressBar.isIndeterminate = false
            holder.progressBar.progress = 0
            holder.progressBar.visibility = View.INVISIBLE
        }

        // REFINED Phase 3: expandable details with a real per-part bar.
        val expanded = expandedId == r.id
        holder.detailsBox.visibility = if (expanded) View.VISIBLE else View.GONE
        holder.detailsButton.text = if (expanded) "Hide" else "Details"
        val toggleDetails = {
            expandedId = if (expanded) null else r.id
            notifyDataSetChanged()
        }
        holder.detailsButton.setOnClickListener { toggleDetails() }
        holder.itemView.setOnClickListener { toggleDetails() }
        if (expanded) {
            holder.partsBar.removeAllViews()
            if (r.partPercents.isEmpty()) {
                holder.partsBar.visibility = View.GONE
            } else {
                holder.partsBar.visibility = View.VISIBLE
                val ctx = holder.itemView.context
                val segH = (10 * ctx.resources.displayMetrics.density).toInt()
                r.partPercents.forEach { pct ->
                    val seg = View(ctx)
                    seg.layoutParams = android.widget.LinearLayout.LayoutParams(
                        0, segH, 1f
                    ).apply { setMargins(1, 0, 1, 0) }
                    seg.setBackgroundColor(
                        when {
                            pct >= 100 -> 0xFFF6B83D.toInt()
                            pct > 0 -> android.graphics.Color.argb(
                                90 + (pct * 140 / 100), 246, 184, 61
                            )
                            else -> 0xFF242C37.toInt()
                        }
                    )
                    holder.partsBar.addView(seg)
                }
            }
            holder.detailText.text = buildString {
                append("Status: ").append(r.status.name)
                if (r.partPercents.isNotEmpty()) {
                    append(" · Parts: ").append(r.partPercents.size)
                    append(" (").append(r.partPercents.count { it >= 100 })
                    append(" done)")
                }
                append(" · Active parts: ").append(r.activeParts)
                append("\nConnections: ").append(r.conns?.toString() ?: "Auto")
                append(if (r.isStreamMode) " · Stream mode (in-order)" else " · Normal mode")
                if (r.speedBps > 0) append("\nSpeed now: ").append(humanBytes(r.speedBps)).append("/s")
                r.error?.let { append("\nError: ").append(it) }
            }
        }

        val externalStream = r.id < 0
        holder.pauseButton.visibility = if (externalStream) View.GONE else View.VISIBLE
        holder.deleteButton.visibility = if (externalStream) View.GONE else View.VISIBLE
        holder.pauseButton.text = when (r.status) {
            DownloadStatus.Downloading -> "Pause"
            DownloadStatus.Added -> "Start now"
            else -> "Resume"
        }
        holder.pauseButton.isEnabled = r.status != DownloadStatus.Completed
        holder.pauseButton.setOnClickListener { onToggle(r.id) }
        holder.deleteButton.setOnClickListener { onRemove(r.id) }
        // Play: stream-mode rows (watch while downloading) + any finished file
        holder.playButton.visibility =
            if (!externalStream && (r.isStreamMode || r.status == DownloadStatus.Completed)) View.VISIBLE else View.GONE
        holder.playButton.setOnClickListener { onPlay(r.id) }
        // grip handle: visible on queued rows; touch starts the drag
        if (r.status == DownloadStatus.Added) {
            holder.dragHandle.visibility = View.VISIBLE
            holder.dragHandle.setOnTouchListener { _, event ->
                if (event.actionMasked == android.view.MotionEvent.ACTION_DOWN) {
                    onStartDrag?.invoke(holder)
                    true
                } else false
            }
        } else {
            holder.dragHandle.visibility = View.GONE
            holder.dragHandle.setOnTouchListener(null)
        }
        holder.itemView.setOnLongClickListener {
            if (externalStream) false else {
                onLongPress(r)
                true
            }
        }
    }

    private fun humanBytes(v: Long): String {
        if (v < 0) return "?"
        val kb = 1024.0
        return when {
            v >= kb * kb * kb -> "%.2f GB".format(v / (kb * kb * kb))
            v >= kb * kb -> "%.1f MB".format(v / (kb * kb))
            v >= kb -> "%.0f KB".format(v / kb)
            else -> "$v B"
        }
    }
}




