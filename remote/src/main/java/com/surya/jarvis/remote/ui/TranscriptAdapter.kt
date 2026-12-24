package com.surya.jarvis.remote.ui

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import com.surya.jarvis.remote.R
import com.surya.jarvis.remote.server.BrainCallCoordinator
import com.surya.jarvis.shared.model.BrainTranscriptSpeaker

class TranscriptAdapter : RecyclerView.Adapter<TranscriptAdapter.BubbleVH>() {

    private var items: List<BrainCallCoordinator.TranscriptEntry> = emptyList()

    fun submitList(newItems: List<BrainCallCoordinator.TranscriptEntry>) {
        items = newItems
        notifyDataSetChanged()
    }

    override fun getItemViewType(position: Int): Int {
        return if (items[position].speaker == BrainTranscriptSpeaker.CALLER) TYPE_CALLER else TYPE_JARVIS
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): BubbleVH {
        val layoutRes = if (viewType == TYPE_CALLER) {
            R.layout.item_transcript_caller
        } else {
            R.layout.item_transcript_jarvis
        }
        val view = LayoutInflater.from(parent.context).inflate(layoutRes, parent, false)
        return BubbleVH(view)
    }

    override fun onBindViewHolder(holder: BubbleVH, position: Int) {
        val entry = items[position]
        holder.speaker.text = if (entry.speaker == BrainTranscriptSpeaker.CALLER) "Caller" else "Jarvis / You"
        holder.body.text = if (entry.isFinal) entry.text else "${entry.text} ..."
    }

    override fun getItemCount(): Int = items.size

    class BubbleVH(itemView: View) : RecyclerView.ViewHolder(itemView) {
        val speaker: TextView = itemView.findViewById(R.id.tvBubbleSpeaker)
        val body: TextView = itemView.findViewById(R.id.tvBubbleBody)
    }

    companion object {
        private const val TYPE_CALLER = 0
        private const val TYPE_JARVIS = 1
    }
}
