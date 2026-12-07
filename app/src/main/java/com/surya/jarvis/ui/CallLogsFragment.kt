package com.surya.jarvis.ui

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Bundle
import android.util.Log
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import java.util.concurrent.atomic.AtomicBoolean
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.surya.jarvis.R
import com.surya.jarvis.audio.AudioConfig
import com.surya.jarvis.audio.WavCodec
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

class CallLogsFragment : Fragment() {

    private var _binding: FragmentCallLogsBinding? = null
    private val binding get() = _binding!!

    private var localTrack: AudioTrack? = null
    private var playingFile: String? = null
    private val playbackActive = AtomicBoolean(false)
    private val adapter = CallLogsAdapter(
        onPlayToggle = ::toggleEncryptedAudioPlayback,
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

        binding.btnClearAllLogs.setOnClickListener {
            val ctx = requireContext()
            stopAudioPlayback()
            Thread {
                AppCallerDataCleaner.clearAllCallerData(ctx.filesDir, ctx.cacheDir)
                KeystorePrefs(ctx).saveTranscriptsForDebug = false
                activity?.runOnUiThread {
                    if (_binding != null) {
                        Toast.makeText(
                            ctx,
                            "Deleted all call logs, audio, debug transcripts & captures",
                            Toast.LENGTH_SHORT
                        ).show()
                        loadRecords()
                    }
                }
            }.start()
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

    private fun loadRecords() {
        val ctx = context ?: return
        Thread {
            val records = EncryptedCallLogStore(File(ctx.filesDir, "call_logs")).listRecords()
            activity?.runOnUiThread {
                if (_binding != null) {
                    adapter.submit(records)
                    binding.tvLogsEmpty.visibility = if (records.isEmpty()) View.VISIBLE else View.GONE
                    binding.rvCallLogs.visibility = if (records.isEmpty()) View.GONE else View.VISIBLE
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
        private val onPlayToggle: (String) -> Unit,
        private val isPlayingFile: (String) -> Boolean
    ) : RecyclerView.Adapter<CallLogsAdapter.VH>() {

        private val items = ArrayList<EncryptedCallLogStore.ScreenedCallRecord>()
        private val expandedIds = HashSet<String>()
        private val timeFormat = SimpleDateFormat("MMM d, HH:mm", Locale.getDefault())

        fun submit(list: List<EncryptedCallLogStore.ScreenedCallRecord>) {
            items.clear()
            items.addAll(list)
            notifyDataSetChanged()
        }

        class VH(val b: ItemCallLogBinding) : RecyclerView.ViewHolder(b.root)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val b = ItemCallLogBinding.inflate(LayoutInflater.from(parent.context), parent, false)
            return VH(b)
        }

        override fun getItemCount(): Int = items.size

        override fun onBindViewHolder(holder: VH, position: Int) {
            val rec = items[position]
            val ctx = holder.itemView.context
            holder.b.tvLogCaller.text = rec.contactName.ifBlank { rec.maskedNumber }
            holder.b.tvLogTime.text = timeFormat.format(Date(rec.timestampMs))
            holder.b.tvLogMeta.text = "${rec.categoryLabel} · ${rec.outcome} · ${rec.engineMode}"
            holder.b.tvLogMeta.setTextColor(
                ContextCompat.getColor(
                    ctx,
                    if (rec.scamFlagged) R.color.scam_red else R.color.accent_teal
                )
            )
            holder.b.tvLogSummary.text = rec.summary

            val hasTranscript = rec.transcriptLines.isNotEmpty()
            holder.b.btnLogToggleTranscript.visibility = if (hasTranscript) View.VISIBLE else View.GONE
            val expanded = expandedIds.contains(rec.id)
            holder.b.tvLogTranscript.visibility = if (hasTranscript && expanded) View.VISIBLE else View.GONE
            if (hasTranscript) {
                holder.b.tvLogTranscript.text = rec.transcriptLines.joinToString("\n")
                holder.b.btnLogToggleTranscript.text = if (expanded) "Hide Transcript" else "Transcript"
                holder.b.btnLogToggleTranscript.setOnClickListener {
                    if (expanded) expandedIds.remove(rec.id) else expandedIds.add(rec.id)
                    notifyItemChanged(holder.bindingAdapterPosition)
                }
            }

            val audio = rec.audioFileName
            if (!audio.isNullOrBlank()) {
                holder.b.btnLogPlayAudio.visibility = View.VISIBLE
                holder.b.btnLogPlayAudio.text = if (isPlayingFile(audio)) "Stop Audio" else "Play Message"
                holder.b.btnLogPlayAudio.setOnClickListener { onPlayToggle(audio) }
            } else {
                holder.b.btnLogPlayAudio.visibility = View.GONE
            }
        }
    }
}
