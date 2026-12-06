package com.surya.jarvis.ui

import android.view.Gravity
import android.view.LayoutInflater
import android.view.ViewGroup
import android.widget.LinearLayout
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.RecyclerView
import com.surya.jarvis.R
import com.surya.jarvis.databinding.ItemTranscriptBubbleBinding

data class SimBubble(
    val id: Long,
    val fromJarvis: Boolean,
    val text: String,
    val isPartial: Boolean = false,
    val latencyMs: Long? = null,
    val reducedThinking: Boolean? = null
)

class SimulatorTranscriptAdapter : RecyclerView.Adapter<SimulatorTranscriptAdapter.VH>() {

    private val items = ArrayList<SimBubble>()

    fun addOrUpdate(bubble: SimBubble) {
        if (bubble.text.isBlank()) return

        val idx = items.indexOfFirst { it.id == bubble.id }
        if (idx >= 0) {
            items[idx] = bubble
            notifyItemChanged(idx)
        } else {
            items.add(bubble)
            notifyItemInserted(items.size - 1)
        }
    }

    fun submitAll(list: List<SimBubble>) {
        if (items == list) return
        items.clear()
        items.addAll(list)
        notifyDataSetChanged()
    }

    fun clear() {
        items.clear()
        notifyDataSetChanged()
    }

    class VH(val b: ItemTranscriptBubbleBinding) : RecyclerView.ViewHolder(b.root)

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val b = ItemTranscriptBubbleBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        return VH(b)
    }

    override fun getItemCount(): Int = items.size

    override fun onBindViewHolder(holder: VH, position: Int) {
        val item = items[position]
        val ctx = holder.itemView.context
        val lp = holder.b.bubbleContainer
        lp.gravity = if (item.fromJarvis) Gravity.END else Gravity.START

        val textViewLp = holder.b.tvBubbleText.layoutParams as LinearLayout.LayoutParams
        textViewLp.gravity = if (item.fromJarvis) Gravity.END else Gravity.START
        holder.b.tvBubbleText.layoutParams = textViewLp

        val senderLp = holder.b.tvBubbleSender.layoutParams as LinearLayout.LayoutParams
        senderLp.gravity = if (item.fromJarvis) Gravity.END else Gravity.START
        holder.b.tvBubbleSender.layoutParams = senderLp

        val suffix = if (item.isPartial) " (partial)" else ""
        holder.b.tvBubbleSender.text = if (item.fromJarvis) "Jarvis$suffix" else "Caller$suffix"
        holder.b.tvBubbleText.text = item.text
        val latency = item.latencyMs
        holder.b.tvBubbleLatency.visibility = if (item.fromJarvis && latency != null) {
            android.view.View.VISIBLE
        } else {
            android.view.View.GONE
        }
        if (item.fromJarvis && latency != null) {
            val thinkingLabel = if (item.reducedThinking == true) "Reduced thinking" else "Standard thinking"
            holder.b.tvBubbleLatency.text = "${latency} ms · $thinkingLabel"
        }
        holder.b.tvBubbleText.setBackgroundColor(
            ContextCompat.getColor(
                ctx,
                if (item.fromJarvis) R.color.surface_elevated else R.color.surface_dark
            )
        )
    }
}
