package com.surya.jarvis.ui

import android.Manifest
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.util.Log
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.PopupMenu
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.surya.jarvis.R
import com.surya.jarvis.audio.AudioConfig
import com.surya.jarvis.audio.WavCodec
import com.surya.jarvis.call.CallActionHelper
import com.surya.jarvis.call.CallDirection
import com.surya.jarvis.call.CallLogMerger
import com.surya.jarvis.call.ContactsLookup
import com.surya.jarvis.call.DeviceCallLogRepository
import com.surya.jarvis.call.UnifiedCallLogItem
import com.surya.jarvis.databinding.FragmentCallLogsBinding
import com.surya.jarvis.databinding.ItemCallLogBinding
import com.surya.jarvis.security.AppCallerDataCleaner
import com.surya.jarvis.security.EncryptedCallLogStore
import com.surya.jarvis.security.EncryptedMessageStore
import com.surya.jarvis.security.KeystorePrefs
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

class CallLogsFragment : Fragment() {

    private enum class LogFilter { ALL, SCREENED, SCAM, MESSAGES, MISSED }

    private var _binding: FragmentCallLogsBinding? = null
    private val binding get() = _binding!!

    private var localTrack: AudioTrack? = null
    private var playingFile: String? = null
    private val playbackActive = AtomicBoolean(false)

    private var allItems: List<UnifiedCallLogItem> = emptyList()
    private var activeFilter: LogFilter = LogFilter.ALL

    private val permLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        loadRecords()
    }

    private val adapter = CallLogsAdapter(
        onCallBack = ::handleCallBack,
        onPlayToggle = ::toggleEncryptedAudioPlayback,
        onMoreAction = ::showMoreMenu,
        isPlayingFile = { it == playingFile }
    )

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragmentCallLogsBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        binding.rvCallLogs.layoutManager = LinearLayoutManager(requireContext())
        binding.rvCallLogs.adapter = adapter

        binding.btnGrantCallLogPerm.setOnClickListener {
            permLauncher.launch(arrayOf(Manifest.permission.READ_CALL_LOG))
        }

        binding.btnClearLogsSearch.setOnClickListener {
            binding.etLogsSearch.setText("")
        }
        binding.etLogsSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                val q = s?.toString().orEmpty()
                binding.btnClearLogsSearch.visibility = if (q.isEmpty()) View.GONE else View.VISIBLE
                applyFilters()
            }

            override fun afterTextChanged(s: Editable?) = Unit
        })

        val chips = listOf(
            binding.chipFilterAll to LogFilter.ALL,
            binding.chipFilterScreened to LogFilter.SCREENED,
            binding.chipFilterScam to LogFilter.SCAM,
            binding.chipFilterMessages to LogFilter.MESSAGES,
            binding.chipFilterMissed to LogFilter.MISSED
        )
        for ((chip, filter) in chips) {
            chip.setOnClickListener {
                activeFilter = filter
                refreshFilterChips()
                applyFilters()
            }
        }
        refreshFilterChips()

        binding.btnClearAllLogs.setOnClickListener {
            val ctx = requireContext()
            AlertDialog.Builder(ctx)
                .setTitle("Clear AI Call Logs & Audio?")
                .setMessage("This permanently deletes all Jarvis encrypted call logs, voice messages, and debug transcripts. System phone history is kept.")
                .setPositiveButton("Clear All") { _, _ ->
                    stopAudioPlayback()
                    Thread {
                        AppCallerDataCleaner.clearAllCallerData(ctx.filesDir, ctx.cacheDir)
                        KeystorePrefs(ctx).saveTranscriptsForDebug = false
                        activity?.runOnUiThread {
                            if (_binding != null) {
                                Toast.makeText(
                                    ctx,
                                    "Deleted all AI call logs, audio & transcripts",
                                    Toast.LENGTH_SHORT
                                ).show()
                                loadRecords()
                            }
                        }
                    }.start()
                }
                .setNegativeButton("Cancel", null)
                .show()
        }
    }

    override fun onResume() {
        super.onResume()
        loadRecords()
    }

    override fun onStop() {
        stopAudioPlayback()
        super.onStop()
    }

    override fun onDestroyView() {
        stopAudioPlayback()
        _binding = null
        super.onDestroyView()
    }

    private fun refreshFilterChips() {
        val ctx = context ?: return
        val activeColor = ContextCompat.getColor(ctx, R.color.accent_teal)
        val idleColor = ContextCompat.getColor(ctx, R.color.text_secondary)
        val map: List<Pair<TextView, LogFilter>> = listOf(
            binding.chipFilterAll to LogFilter.ALL,
            binding.chipFilterScreened to LogFilter.SCREENED,
            binding.chipFilterScam to LogFilter.SCAM,
            binding.chipFilterMessages to LogFilter.MESSAGES,
            binding.chipFilterMissed to LogFilter.MISSED
        )
        for ((tv, f) in map) {
            val selected = f == activeFilter
            tv.setBackgroundResource(if (selected) R.drawable.bg_chip_selected else R.drawable.bg_chip)
            tv.setTextColor(if (selected) activeColor else idleColor)
        }
    }

    private fun loadRecords() {
        val ctx = context ?: return
        val hasLogPerm = DeviceCallLogRepository.hasCallLogPermission(ctx)
        binding.cardCallLogPermPrompt.visibility = if (hasLogPerm) View.GONE else View.VISIBLE

        Thread {
            val screened = EncryptedCallLogStore(File(ctx.filesDir, "call_logs")).listRecords()
            val deviceCalls = DeviceCallLogRepository.loadRecentCalls(ctx, limit = 150)
            val contacts = ContactsLookup.loadAllContacts(ctx)
            val lookupMap = HashMap<String, String>()
            for (c in contacts) {
                for (n in c.numbers) {
                    val tail = n.number.filter(Char::isDigit).takeLast(10)
                    if (tail.isNotEmpty()) lookupMap[tail] = c.displayName
                }
            }
            val merged = CallLogMerger.merge(screened, deviceCalls) { num ->
                val tail = num.filter(Char::isDigit).takeLast(10)
                if (tail.isNotEmpty()) lookupMap[tail] else null
            }

            activity?.runOnUiThread {
                if (_binding != null) {
                    allItems = merged
                    applyFilters()
                }
            }
        }.start()
    }

    private fun applyFilters() {
        if (_binding == null) return
        val q = binding.etLogsSearch.text?.toString()?.trim()?.lowercase().orEmpty()
        val filtered = allItems.filter { item ->
            val matchesTab = when (activeFilter) {
                LogFilter.ALL -> true
                LogFilter.SCREENED -> item.isScreenedByJarvis
                LogFilter.SCAM -> item.scamFlagged
                LogFilter.MESSAGES -> !item.audioFileName.isNullOrBlank()
                LogFilter.MISSED -> item.direction == CallDirection.MISSED || item.direction == CallDirection.REJECTED
            }
            if (!matchesTab) return@filter false
            if (q.isEmpty()) return@filter true
            item.contactName.lowercase().contains(q) ||
                item.number.lowercase().contains(q) ||
                item.summary.lowercase().contains(q) ||
                item.categoryLabel.lowercase().contains(q) ||
                item.transcriptLines.any { it.lowercase().contains(q) }
        }

        adapter.submit(filtered)
        binding.tvLogsSubtitle.text = "${filtered.size} calls · ${allItems.count { it.isScreenedByJarvis }} AI screened"
        binding.tvLogsEmpty.visibility = if (filtered.isEmpty()) View.VISIBLE else View.GONE
        binding.rvCallLogs.visibility = if (filtered.isEmpty()) View.GONE else View.VISIBLE
    }

    private fun handleCallBack(item: UnifiedCallLogItem) {
        val ctx = context ?: return
        if (!CallActionHelper.isCallableNumber(item.number)) {
            Toast.makeText(ctx, "Full number unavailable for this call", Toast.LENGTH_SHORT).show()
            return
        }
        if (item.scamFlagged) {
            AlertDialog.Builder(ctx)
                .setTitle("Scam-Flagged Caller")
                .setMessage("Jarvis flagged ${item.number} (${item.scamReason.ifBlank { "OTP / Scam" }}). Do you still want to call back?")
                .setPositiveButton("Call Back") { _, _ ->
                    CallActionHelper.placeCall(ctx, item.number)
                }
                .setNegativeButton("Cancel", null)
                .show()
        } else {
            CallActionHelper.placeCall(ctx, item.number)
        }
    }

    private fun showMoreMenu(anchor: View, item: UnifiedCallLogItem) {
        val ctx = context ?: return
        val popup = PopupMenu(ctx, anchor)
        val callable = CallActionHelper.isCallableNumber(item.number)
        if (callable) {
            popup.menu.add(0, 1, 0, "Edit in Dialer")
            popup.menu.add(0, 2, 1, "Copy Number")
            if (item.contactName.isBlank()) {
                popup.menu.add(0, 3, 2, "Save to Contacts")
            }
            popup.menu.add(0, 4, 3, "Send SMS")
        }
        if (item.screenedRecordId != null) {
            popup.menu.add(0, 5, 4, "Delete AI Log")
        }
        if (popup.menu.size() == 0) return

        popup.setOnMenuItemClickListener { menuItem ->
            when (menuItem.itemId) {
                1 -> (activity as? MainActivity)?.openDialerWithNumber(item.number)
                2 -> CallActionHelper.copyToClipboard(ctx, "Phone number", item.number)
                3 -> CallActionHelper.openAddContact(ctx, item.number)
                4 -> CallActionHelper.openSms(ctx, item.number)
                5 -> deleteSingleAiLog(item.screenedRecordId!!)
            }
            true
        }
        popup.show()
    }

    private fun deleteSingleAiLog(recordId: String) {
        val ctx = context ?: return
        Thread {
            val store = EncryptedCallLogStore(
                directory = File(ctx.filesDir, "call_logs"),
                pairedMessagesDir = File(ctx.filesDir, "messages")
            )
            store.deleteRecord(recordId)
            activity?.runOnUiThread {
                if (_binding != null) {
                    Toast.makeText(ctx, "Deleted log entry", Toast.LENGTH_SHORT).show()
                    loadRecords()
                }
            }
        }.start()
    }

    private fun toggleEncryptedAudioPlayback(audioFileName: String) {
        if (playingFile == audioFileName) {
            stopAudioPlayback()
            adapter.notifyDataSetChanged()
            return
        }
        stopAudioPlayback()
        val ctx = context ?: return
        playingFile = audioFileName
        playbackActive.set(true)
        adapter.notifyDataSetChanged()

        Thread {
            var track: AudioTrack? = null
            var errorMessage: String? = null
            try {
                val decrypted = EncryptedMessageStore(File(ctx.filesDir, "messages")).readDecryptedWavBytes(audioFileName)
                if (decrypted == null || decrypted.size <= 44) {
                    errorMessage = "Encrypted message unavailable"
                    return@Thread
                }
                val pcm = WavCodec.readWavBytesAs16kMono(decrypted)
                decrypted.fill(0)
                if (pcm.isEmpty()) {
                    errorMessage = "Saved message has no audio samples"
                    return@Thread
                }

                try {
                    val minBuf = AudioTrack.getMinBufferSize(
                        AudioConfig.SAMPLE_RATE_HZ,
                        AudioConfig.CHANNEL_OUT_MONO_CONFIG,
                        AudioConfig.ENCODING
                    )
                    if (minBuf <= 0) {
                        errorMessage = "Audio playback unavailable on this device"
                        return@Thread
                    }
                    val built = AudioTrack.Builder()
                        .setAudioAttributes(
                            AudioAttributes.Builder()
                                .setUsage(AudioAttributes.USAGE_MEDIA)
                                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                                .build()
                        )
                        .setAudioFormat(
                            AudioFormat.Builder()
                                .setSampleRate(AudioConfig.SAMPLE_RATE_HZ)
                                .setChannelMask(AudioConfig.CHANNEL_OUT_MONO_CONFIG)
                                .setEncoding(AudioConfig.ENCODING)
                                .build()
                        )
                        .setBufferSizeInBytes(maxOf(minBuf * 2, 4096))
                        .setTransferMode(AudioTrack.MODE_STREAM)
                        .build()

                    if (built.state != AudioTrack.STATE_INITIALIZED) {
                        built.release()
                        errorMessage = "Could not initialize message audio player"
                        return@Thread
                    }
                    track = built
                    localTrack = built
                    built.setVolume(AudioTrack.getMaxVolume())
                    built.play()

                    var offset = 0
                    val chunkShorts = 2048
                    while (playbackActive.get() && playingFile == audioFileName && offset < pcm.size) {
                        val toWrite = minOf(chunkShorts, pcm.size - offset)
                        val written = built.write(pcm, offset, toWrite, AudioTrack.WRITE_BLOCKING)
                        if (written < 0) {
                            Log.w("JarvisCallLogs", "AudioTrack write stopped code=$written")
                            break
                        }
                        offset += written
                    }
                    if (playbackActive.get() && playingFile == audioFileName) {
                        try {
                            built.stop()
                        } catch (_: Exception) {
                        }
                    }
                } finally {
                    pcm.fill(0)
                }
            } catch (t: Throwable) {
                Log.e("JarvisCallLogs", "Encrypted message playback failed for $audioFileName", t)
                errorMessage = "Playback failed"
            } finally {
                localTrack = null
                try {
                    track?.release()
                } catch (_: Exception) {
                }
                activity?.runOnUiThread {
                    if (playingFile == audioFileName) {
                        playingFile = null
                        playbackActive.set(false)
                    }
                    if (_binding != null) adapter.notifyDataSetChanged()
                    if (errorMessage != null && context != null) {
                        Toast.makeText(context, errorMessage, Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }.start()
    }

    private fun stopAudioPlayback() {
        playingFile = null
        playbackActive.set(false)
        val t = localTrack
        localTrack = null
        if (t != null) {
            try {
                t.pause()
                t.flush()
            } catch (_: Exception) {
            }
            try {
                t.release()
            } catch (_: Exception) {
            }
        }
    }

    private class CallLogsAdapter(
        private val onCallBack: (UnifiedCallLogItem) -> Unit,
        private val onPlayToggle: (String) -> Unit,
        private val onMoreAction: (View, UnifiedCallLogItem) -> Unit,
        private val isPlayingFile: (String) -> Boolean
    ) : RecyclerView.Adapter<CallLogsAdapter.VH>() {

        private val items = ArrayList<UnifiedCallLogItem>()
        private val expandedIds = HashSet<String>()
        private val timeFormat = SimpleDateFormat("MMM d, HH:mm", Locale.getDefault())

        fun submit(list: List<UnifiedCallLogItem>) {
            items.clear()
            items.addAll(list)
            notifyDataSetChanged()
        }

        class VH(val b: ItemCallLogBinding) : RecyclerView.ViewHolder(b.root)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH =
            VH(ItemCallLogBinding.inflate(LayoutInflater.from(parent.context), parent, false))

        override fun getItemCount(): Int = items.size

        override fun onBindViewHolder(holder: VH, position: Int) {
            val item = items[position]
            val ctx = holder.itemView.context

            holder.b.cardLogRoot.setBackgroundResource(
                if (item.scamFlagged) R.drawable.bg_card_scam else R.drawable.bg_card
            )

            AvatarHelper.bind(
                tvInitials = holder.b.tvLogAvatar,
                ivPhoto = null,
                name = item.contactName,
                number = item.number,
                isScam = item.scamFlagged
            )

            val primaryTitle = item.contactName.ifBlank {
                if (item.isLegacyMasked) "${item.number} (Masked)" else item.number
            }
            holder.b.tvLogCaller.text = primaryTitle

            val numberLine = buildString {
                append(item.number)
                if (item.isLegacyMasked) append(" (pre-update log)")
                if (item.durationSec > 0L) append(" · ${CallActionHelper.formatDuration(item.durationSec)}")
            }
            holder.b.tvLogNumber.text = numberLine
            holder.b.tvLogTime.text = timeFormat.format(Date(item.timestampMs))

            val dirIcon = when (item.direction) {
                CallDirection.OUTGOING -> R.drawable.ic_call_outgoing
                CallDirection.MISSED, CallDirection.REJECTED -> R.drawable.ic_call_missed
                else -> R.drawable.ic_call_incoming
            }
            val dirTint = when {
                item.scamFlagged -> ContextCompat.getColor(ctx, R.color.scam_red)
                item.direction == CallDirection.MISSED || item.direction == CallDirection.REJECTED ->
                    ContextCompat.getColor(ctx, R.color.scam_red)
                item.direction == CallDirection.OUTGOING ->
                    ContextCompat.getColor(ctx, R.color.outgoing_teal)
                item.isScreenedByJarvis ->
                    ContextCompat.getColor(ctx, R.color.accent_teal)
                else -> ContextCompat.getColor(ctx, R.color.incoming_blue)
            }
            holder.b.ivLogDirection.setImageResource(dirIcon)
            holder.b.ivLogDirection.setColorFilter(dirTint)

            val metaText = if (item.isScreenedByJarvis) {
                "${item.categoryLabel} · ${item.outcome}"
            } else {
                item.outcome
            }
            holder.b.tvLogMeta.text = metaText
            holder.b.tvLogMeta.setTextColor(
                ContextCompat.getColor(
                    ctx,
                    when {
                        item.scamFlagged || item.direction == CallDirection.MISSED || item.direction == CallDirection.REJECTED ->
                            R.color.scam_red
                        item.isScreenedByJarvis -> R.color.accent_teal
                        else -> R.color.text_secondary
                    }
                )
            )

            val summaryText = if (item.scamFlagged && item.scamReason.isNotBlank() && item.summary.isBlank()) {
                item.scamReason
            } else {
                item.summary
            }
            if (summaryText.isNotBlank()) {
                holder.b.tvLogSummary.visibility = View.VISIBLE
                holder.b.tvLogSummary.text = summaryText
            } else {
                holder.b.tvLogSummary.visibility = View.GONE
            }

            val hasTranscript = item.transcriptLines.isNotEmpty()
            holder.b.btnLogToggleTranscript.visibility = if (hasTranscript) View.VISIBLE else View.GONE
            val expanded = expandedIds.contains(item.id)
            holder.b.tvLogTranscript.visibility = if (hasTranscript && expanded) View.VISIBLE else View.GONE
            if (hasTranscript) {
                holder.b.tvLogTranscript.text = item.transcriptLines.joinToString("\n")
                holder.b.btnLogToggleTranscript.text = if (expanded) "Hide" else "Transcript"
                holder.b.btnLogToggleTranscript.setOnClickListener {
                    if (expanded) expandedIds.remove(item.id) else expandedIds.add(item.id)
                    notifyItemChanged(holder.bindingAdapterPosition)
                }
            }

            val audio = item.audioFileName
            if (!audio.isNullOrBlank()) {
                holder.b.btnLogPlayAudio.visibility = View.VISIBLE
                holder.b.btnLogPlayAudio.text = if (isPlayingFile(audio)) "Stop Audio" else "Play Msg"
                holder.b.btnLogPlayAudio.setOnClickListener { onPlayToggle(audio) }
            } else {
                holder.b.btnLogPlayAudio.visibility = View.GONE
            }

            val canCallBack = CallActionHelper.isCallableNumber(item.number)
            holder.b.btnLogCallBack.visibility = if (canCallBack) View.VISIBLE else View.GONE
            holder.b.btnLogCallBack.setOnClickListener { onCallBack(item) }

            holder.b.btnLogMore.setOnClickListener { onMoreAction(it, item) }
        }
    }
}
