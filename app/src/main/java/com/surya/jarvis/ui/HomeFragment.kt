package com.surya.jarvis.ui

import android.content.Intent
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import com.surya.jarvis.R
import com.surya.jarvis.bridge.BridgeEndpointPrefs
import com.surya.jarvis.call.NetworkUtils
import com.surya.jarvis.call.PermissionAudit
import com.surya.jarvis.call.ScreeningModeReadiness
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
        binding.btnHomeOpenDialer.setOnClickListener {
            (activity as? MainActivity)?.openTab(2)
        }
        binding.btnHomeOpenContacts.setOnClickListener {
            (activity as? MainActivity)?.openTab(3)
        }
        binding.btnHomeOpenSettings.setOnClickListener {
            (activity as? MainActivity)?.openTab(4)
        }
        binding.btnHomeFixAlignment.setOnClickListener {
            (activity as? MainActivity)?.openTab(4)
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
        val bridgePrefs = BridgeEndpointPrefs(ctx)

        // Bridge Status Pill
        if (bridgePrefs.isPaired) {
            binding.tvBridgeStatusPill.text = "POCO BRAIN: PAIRED"
            binding.dotBridgeStatus.backgroundTintList = android.content.res.ColorStateList.valueOf(
                ContextCompat.getColor(ctx, R.color.call_green)
            )
        } else {
            binding.tvBridgeStatusPill.text = "POCO BRAIN: STANDALONE"
            binding.dotBridgeStatus.backgroundTintList = android.content.res.ColorStateList.valueOf(
                ContextCompat.getColor(ctx, R.color.star_gold)
            )
        }

        // RAM Headroom Bar (Redmi 7A)
        val am = ctx.getSystemService(android.content.Context.ACTIVITY_SERVICE) as? android.app.ActivityManager
        if (am != null) {
            val mi = android.app.ActivityManager.MemoryInfo()
            am.getMemoryInfo(mi)
            val totalMb = (mi.totalMem / (1024L * 1024L)).coerceAtLeast(1L)
            val availMb = mi.availMem / (1024L * 1024L)
            val usedMb = (totalMb - availMb).coerceAtLeast(0L)
            val pct = ((usedMb * 100L) / totalMb).toInt().coerceIn(0, 100)
            binding.tvRamHeadroom.text = String.format("%d MB / %.2f GB", availMb, totalMb / 1024.0)
            binding.pbRamHeadroom.progress = pct
        }
        val modelStatus = OfflineModelAvailability.check(ctx)
        val hasZipformer = OfflineModelAvailability.hasVerifiedZipformer(ctx.applicationContext.filesDir)
        val readiness = ScreeningModeReadiness.evaluate(
            mode = prefs.engineMode,
            language = ksPrefs.language,
            greetingMode = ksPrefs.greetingMode,
            hasNetwork = NetworkUtils.isNetworkAvailable(ctx),
            hasApiKey = BridgeEndpointPrefs(ctx).isPaired,
            offlineModelReady = modelStatus.ready,
            offlineModelDetail = modelStatus.detail,
            hasZipformerFallback = hasZipformer
        )

        val missingCount = audit.missingPrivileged.size + audit.missingRuntime.size + if (audit.holdsDialerRole) 0 else 1
        val healthy = missingCount == 0 && readiness.ready

        binding.tvProtectionBadge.text = when {
            missingCount > 0 -> "ALIGNMENT NEEDED ($missingCount ISSUE${if (missingCount == 1) "" else "S"})"
            !readiness.ready -> "ENGINE PREREQUISITE MISSING"
            prefs.autoScreenUnknown -> "PROTECTION ACTIVE"
            else -> "READY (AUTO-SCREEN OFF)"
        }
        val badgeColor = ContextCompat.getColor(ctx, if (healthy) R.color.accent_teal else R.color.scam_red)
        binding.tvProtectionBadge.setTextColor(badgeColor)
        binding.ivProtectionShield.setColorFilter(badgeColor)
        binding.btnHomeFixAlignment.visibility = if (healthy) View.GONE else View.VISIBLE

        binding.tvHomeSummary.text = buildString {
            appendLine("Engine: ${prefs.engineMode.label}")
            appendLine("Mode: ${ksPrefs.greetingMode.label} · Language: ${ksPrefs.language.label}")
            appendLine("Dialer Role: ${if (audit.holdsDialerRole) "Held" else "Missing"} · Auto-Screen: ${if (prefs.autoScreenUnknown) "ON (${prefs.ringDelaySec}s)" else "OFF"}")
            append("Skip Contacts: ${if (prefs.skipContactsAndStarred) "ON" else "OFF"} · AES-GCM Encrypted")
        }
        binding.tvHomeModelStatus.text = readiness.toDisplayText()
        val statusColor = ContextCompat.getColor(
            ctx,
            if (!readiness.ready) R.color.scam_red else if (readiness.warnings.isNotEmpty()) R.color.text_primary else R.color.accent_teal
        )
        binding.tvHomeModelStatus.setTextColor(statusColor)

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
