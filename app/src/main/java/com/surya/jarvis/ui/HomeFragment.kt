package com.surya.jarvis.ui

import android.content.Intent
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import com.surya.jarvis.R
import com.surya.jarvis.call.PermissionAudit
import com.surya.jarvis.data.M1Prefs
import com.surya.jarvis.databinding.FragmentHomeBinding
import com.surya.jarvis.offline.OfflineModelAvailability
import com.surya.jarvis.security.EncryptedCallLogStore
import com.surya.jarvis.security.EncryptedMessageStore
import com.surya.jarvis.security.KeystorePrefs
import java.io.File

class HomeFragment : Fragment() {

    private var _binding: FragmentHomeBinding? = null
    private val binding get() = _binding!!

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragmentHomeBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        binding.btnHomeOpenLogs.setOnClickListener {
            (activity as? MainActivity)?.openTab(1)
        }
        binding.btnHomeOpenSettings.setOnClickListener {
            (activity as? MainActivity)?.openTab(3)
        }
        binding.btnHomeOpenAudioLab.setOnClickListener {
            startActivity(Intent(requireContext(), AudioLabActivity::class.java))
        }
        binding.btnHomeOpenSimulator.setOnClickListener {
            startActivity(Intent(requireContext(), SimulatorActivity::class.java))
        }
    }

    override fun onResume() {
        super.onResume()
        refreshDashboard()
    }

    private fun refreshDashboard() {
        val ctx = context ?: return
        val audit = PermissionAudit.auditAll(ctx, "HomeFragment")
        val prefs = M1Prefs(ctx)
        val ksPrefs = KeystorePrefs(ctx)
        val modelStatus = OfflineModelAvailability.check(ctx)

        val healthy = audit.holdsDialerRole &&
            audit.missingPrivileged.isEmpty() &&
            audit.missingRuntime.isEmpty()

        binding.tvProtectionBadge.text = if (healthy) {
            if (prefs.autoScreenUnknown) "PROTECTION ACTIVE" else "READY (AUTO-SCREEN OFF)"
        } else {
            "ACTION NEEDED (${audit.missingPrivileged.size + audit.missingRuntime.size} PERMS)"
        }
        binding.tvProtectionBadge.setTextColor(
            ContextCompat.getColor(ctx, if (healthy) R.color.accent_teal else R.color.scam_red)
        )

        binding.tvHomeSummary.text = buildString {
            appendLine("Engine: ${prefs.engineMode.label}")
            appendLine("Mode: ${ksPrefs.greetingMode.label} · Language: ${ksPrefs.language.label}")
            appendLine("Dialer Role: ${if (audit.holdsDialerRole) "Held" else "Missing"} · Auto-Screen: ${if (prefs.autoScreenUnknown) "ON (${prefs.ringDelaySec}s)" else "OFF"}")
            append("Skip Contacts: ${if (prefs.skipContactsAndStarred) "ON" else "OFF"} · Storage: Keystore AES-GCM")
        }
        binding.tvHomeModelStatus.text = "Offline STT Model: ${modelStatus.detail}"

        Thread {
            val logs = EncryptedCallLogStore(File(ctx.filesDir, "call_logs")).listRecords()
            val msgs = EncryptedMessageStore(File(ctx.filesDir, "messages")).listMessages()
            val scams = logs.count { it.scamFlagged }
            activity?.runOnUiThread {
                if (_binding != null) {
                    binding.tvStatScreened.text = logs.size.toString()
                    binding.tvStatScams.text = scams.toString()
                    binding.tvStatMessages.text = msgs.size.toString()
                }
            }
        }.start()
    }

    override fun onDestroyView() {
        _binding = null
        super.onDestroyView()
    }
}
