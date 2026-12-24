package com.surya.jarvis.remote.ui

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.RecyclerView
import com.surya.jarvis.remote.R
import com.surya.jarvis.remote.security.EncryptedRemoteCallLogStore
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class RemoteCallLogAdapter : RecyclerView.Adapter<RemoteCallLogAdapter.LogVH>() {

    private var items: List<EncryptedRemoteCallLogStore.ScreenedRemoteCallRecord> = emptyList()
    private val expandedIds = HashSet<String>()
    private val dateFmt = SimpleDateFormat("dd MMM, hh:mm a", Locale.getDefault())

    fun submitList(records: List<EncryptedRemoteCallLogStore.ScreenedRemoteCallRecord>) {
        items = records
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): LogVH {
        val view = LayoutInflater.from(parent.context).inflate(R.layout.item_call_log, parent, false)
        return LogVH(view)
    }

    override fun onBindViewHolder(holder: LogVH, position: Int) {
        val item = items[position]
        val ctx = holder.itemView.context
        holder.caller.text = "${item.callerDisplay} (${item.callerNumberMasked})"
        holder.time.text = "${dateFmt.format(Date(item.timestampMs))} · ${item.durationSec}s"

        val scamTag = if (item.scamFlagged) " · SCAM ALERT" else ""
        holder.badges.text = "${item.categoryLabel} · ${item.engineUsed} · ${item.outcome}$scamTag"
        holder.badges.setTextColor(
            ContextCompat.getColor(
                ctx,
                if (item.scamFlagged) R.color.hud_red else R.color.hud_cyan
            )
        )

        val summaryText = item.summary.ifBlank { item.scamReason }.ifBlank { "No summary recorded" }
        holder.summary.text = summaryText

        val isExpanded = expandedIds.contains(item.id)
        if (isExpanded) {
            holder.transcript.visibility = View.VISIBLE
            holder.transcript.text = if (item.transcriptLines.isEmpty()) {
                "(No transcript lines captured)"
            } else {
                item.transcriptLines.joinToString("\n")
            }
        } else {
            holder.transcript.visibility = View.GONE
        }

        holder.itemView.setOnClickListener {
            if (expandedIds.contains(item.id)) {
                expandedIds.remove(item.id)
            } else {
                expandedIds.add(item.id)
            }
            notifyItemChanged(holder.bindingAdapterPosition)
        }
    }

    override fun getItemCount(): Int = items.size

    class LogVH(itemView: View) : RecyclerView.ViewHolder(itemView) {
        val caller: TextView = itemView.findViewById(R.id.tvLogCaller)
        val time: TextView = itemView.findViewById(R.id.tvLogTime)
        val badges: TextView = itemView.findViewById(R.id.tvLogBadges)
        val summary: TextView = itemView.findViewById(R.id.tvLogSummary)
        val transcript: TextView = itemView.findViewById(R.id.tvLogTranscriptExpanded)
    }
}
