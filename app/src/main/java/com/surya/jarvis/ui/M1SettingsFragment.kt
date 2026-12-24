package com.surya.jarvis.ui

import android.app.Activity
import android.app.role.RoleManager
import android.content.Intent
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import com.surya.jarvis.JarvisApp
import com.surya.jarvis.R
import com.surya.jarvis.bridge.BridgeEndpointPrefs
import com.surya.jarvis.bridge.JarvisBridgeRuntime
import com.surya.jarvis.bridge.NsdBrainDiscovery
import com.surya.jarvis.call.NetworkUtils
import com.surya.jarvis.call.PermissionAudit
import com.surya.jarvis.call.ScreeningModeReadiness
import com.surya.jarvis.cloud.GreetingMode
import com.surya.jarvis.cloud.SpeechLanguage
import com.surya.jarvis.data.AppThemeMode
import com.surya.jarvis.data.M1Prefs
import com.surya.jarvis.data.ScreeningEngineMode
import com.surya.jarvis.offline.OfflineModelAvailability
import com.surya.jarvis.databinding.FragmentM1SettingsBinding
import com.surya.jarvis.security.AppCallerDataCleaner
import com.surya.jarvis.security.KeystorePrefs
import com.surya.jarvis.shared.protocol.ProtocolConstants
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

class M1SettingsFragment : Fragment() {

    private var _binding: FragmentM1SettingsBinding? = null
    private val binding get() = _binding!!

    private val permLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        refreshAudit()
    }

    private val roleLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            Toast.makeText(requireContext(), "Default Dialer role granted", Toast.LENGTH_SHORT).show()
        }
        refreshAudit()
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragmentM1SettingsBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        val prefs = M1Prefs(requireContext())
        val themeModes = AppThemeMode.entries
        binding.spinnerThemeMode.adapter = ArrayAdapter(
            requireContext(),
            android.R.layout.simple_spinner_dropdown_item,
            themeModes.map { it.label }
        )
        binding.spinnerThemeMode.setSelection(themeModes.indexOf(prefs.appThemeMode).coerceAtLeast(0), false)
        binding.spinnerThemeMode.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, v: View?, position: Int, id: Long) {
                val selected = themeModes.getOrElse(position) { AppThemeMode.SYSTEM }
                if (selected != prefs.appThemeMode) {
                    prefs.appThemeMode = selected
                    JarvisApp.applyThemeMode(selected)
                }
            }

            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
        }

        binding.cbAutoScreen.isChecked = prefs.autoScreenUnknown
        binding.cbSkipContacts.isChecked = prefs.skipContactsAndStarred
        binding.cbAcousticFallback.isChecked = prefs.acousticFallbackEnabled
        binding.cbHalfDuplex.isChecked = prefs.halfDuplexEnabled
        val engineModes = ScreeningEngineMode.entries
        binding.spinnerEngineMode.adapter = ArrayAdapter(
            requireContext(),
            android.R.layout.simple_spinner_dropdown_item,
            engineModes.map { it.label }
        )
        val initialEnginePos = engineModes.indexOf(prefs.engineMode).coerceAtLeast(0)
        binding.spinnerEngineMode.setSelection(initialEnginePos, false)
        var engineSpinnerInitialized = false
        binding.spinnerEngineMode.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, v: View?, position: Int, id: Long) {
                val selected = engineModes.getOrElse(position) { ScreeningEngineMode.OFFLINE_AI }
                if (engineSpinnerInitialized && selected != prefs.engineMode) {
                    prefs.engineMode = selected
                    Toast.makeText(
                        requireContext(),
                        "Engine mode: ${selected.label}",
                        Toast.LENGTH_SHORT
                    ).show()
                }
                engineSpinnerInitialized = true
                refreshEngineReadiness(selected)
            }

            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
        }
        binding.etRingDelay.setText(prefs.ringDelaySec.toString())
        binding.etMaxCallMinutes.setText(prefs.maxCallMinutes.toString())

        binding.btnSaveM1Config.setOnClickListener {
            prefs.autoScreenUnknown = binding.cbAutoScreen.isChecked
            prefs.skipContactsAndStarred = binding.cbSkipContacts.isChecked
            prefs.acousticFallbackEnabled = binding.cbAcousticFallback.isChecked
            prefs.halfDuplexEnabled = binding.cbHalfDuplex.isChecked
            prefs.engineMode = engineModes.getOrElse(binding.spinnerEngineMode.selectedItemPosition) {
                ScreeningEngineMode.OFFLINE_AI
            }
            prefs.ringDelaySec = binding.etRingDelay.text.toString().toIntOrNull() ?: 4
            prefs.maxCallMinutes = binding.etMaxCallMinutes.text.toString().toIntOrNull() ?: 3
            binding.etMaxCallMinutes.setText(prefs.maxCallMinutes.toString())
            refreshEngineReadiness(prefs.engineMode)
            Toast.makeText(
                requireContext(),
                "Config saved (${prefs.engineMode.label}, max ${prefs.maxCallMinutes}m)",
                Toast.LENGTH_SHORT
            ).show()
        }

        binding.btnRequestDialerRole.setOnClickListener {
            val rm = requireContext().getSystemService(RoleManager::class.java) ?: return@setOnClickListener
            if (rm.isRoleAvailable(RoleManager.ROLE_DIALER) && !rm.isRoleHeld(RoleManager.ROLE_DIALER)) {
                roleLauncher.launch(rm.createRequestRoleIntent(RoleManager.ROLE_DIALER))
            } else {
                Toast.makeText(requireContext(), "ROLE_DIALER already held or unavailable", Toast.LENGTH_SHORT).show()
                refreshAudit()
            }
        }

        binding.btnRequestRuntimePerms.setOnClickListener {
            permLauncher.launch(PermissionAudit.RUNTIME_PERMISSIONS.toTypedArray())
        }

        val ksPrefs = KeystorePrefs(requireContext())
        val bridgePrefs = BridgeEndpointPrefs(requireContext())
        binding.etBridgeIp.setText(bridgePrefs.pairedIp)
        binding.etBridgePort.setText(bridgePrefs.pairedPort.toString())
        binding.cbLatencyTestLogging.isChecked = ksPrefs.latencyTestLogging
        binding.cbSaveTranscriptsForDebug.isChecked = ksPrefs.saveTranscriptsForDebug
        binding.etVadPrefixPaddingMs.setText(ksPrefs.vadPrefixPaddingMs.toString())
        binding.etVadSilenceDurationMs.setText(ksPrefs.vadSilenceDurationMs.toString())
        val vadStartOptions = listOf("LOW", "HIGH")
        val vadEndOptions = listOf("DEFAULT", "LOW", "HIGH")
        binding.spinnerVadStartSensitivity.adapter = ArrayAdapter(
            requireContext(),
            android.R.layout.simple_spinner_dropdown_item,
            vadStartOptions
        )
        binding.spinnerVadEndSensitivity.adapter = ArrayAdapter(
            requireContext(),
            android.R.layout.simple_spinner_dropdown_item,
            vadEndOptions
        )
        binding.spinnerVadStartSensitivity.setSelection(vadStartOptions.indexOf(ksPrefs.vadStartSensitivity))
        binding.spinnerVadEndSensitivity.setSelection(vadEndOptions.indexOf(ksPrefs.vadEndSensitivity))
        refreshBridgeSummary(bridgePrefs, ksPrefs)

        binding.btnDiscoverPoco.setOnClickListener {
            binding.btnDiscoverPoco.isEnabled = false
            binding.tvGeminiConnectionStatus.text = "Searching LAN via mDNS…"
            viewLifecycleOwner.lifecycleScope.launch {
                val found = NsdBrainDiscovery.discoverFirst(requireContext())
                if (_binding != null) {
                    binding.btnDiscoverPoco.isEnabled = true
                    if (found != null) {
                        binding.etBridgeIp.setText(found.hostIp)
                        binding.etBridgePort.setText(found.port.toString())
                        bridgePrefs.updateCachedAddress(found.hostIp, found.port)
                        binding.tvGeminiConnectionStatus.text = "Found ${found.serviceName} at ${found.hostIp}:${found.port}"
                    } else {
                        binding.tvGeminiConnectionStatus.text = "No POCO Brain found via mDNS; enter POCO IP directly."
                    }
                }
            }
        }

        binding.btnPairPoco.setOnClickListener {
            val ip = binding.etBridgeIp.text.toString().trim()
            val port = binding.etBridgePort.text.toString().toIntOrNull() ?: ProtocolConstants.DEFAULT_BRIDGE_PORT
            val pin = binding.etBridgePin.text.toString().trim()
            if (ip.isBlank() || pin.length < 4) {
                Toast.makeText(requireContext(), "Enter POCO IP and PIN", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            binding.btnPairPoco.isEnabled = false
            binding.tvGeminiConnectionStatus.text = "Pairing with $ip:$port…"
            viewLifecycleOwner.lifecycleScope.launch {
                val res = withContext(Dispatchers.IO) {
                    JarvisBridgeRuntime.client(requireContext()).pairWithPin(ip, port, pin)
                }
                if (_binding != null) {
                    binding.btnPairPoco.isEnabled = true
                    res.onSuccess { ok ->
                        binding.etBridgePin.setText("")
                        binding.tvGeminiConnectionStatus.text = "Paired with ${ok.serverName} (${ok.serverId})"
                        ksPrefs.lastConnectionError = ""
                        refreshAudit()
                    }.onFailure { err ->
                        val msg = err.message ?: "Pairing failed"
                        binding.tvGeminiConnectionStatus.text = msg
                        ksPrefs.lastConnectionError = msg
                        refreshLastConnectionError(ksPrefs)
                    }
                }
            }
        }

        binding.btnUnpairPoco.setOnClickListener {
            JarvisBridgeRuntime.client(requireContext()).close("User unpaired")
            bridgePrefs.clearPairing()
            binding.tvGeminiConnectionStatus.text = "Unpaired from POCO Brain."
            refreshAudit()
        }

        val languages = SpeechLanguage.entries
        binding.spinnerScreeningLanguage.adapter = ArrayAdapter(
            requireContext(),
            android.R.layout.simple_spinner_dropdown_item,
            languages.map { it.label }
        )
        binding.spinnerScreeningLanguage.setSelection(languages.indexOf(ksPrefs.language).coerceAtLeast(0))

        val voices = KeystorePrefs.PREBUILT_VOICES
        val voiceAdapter = ArrayAdapter(
            requireContext(),
            android.R.layout.simple_spinner_dropdown_item,
            voices
        )
        binding.spinnerVoiceEnglish.adapter = voiceAdapter
        binding.spinnerVoiceTamil.adapter = voiceAdapter
        binding.spinnerVoiceTanglish.adapter = voiceAdapter
        binding.spinnerVoiceEnglish.setSelection(voices.indexOf(ksPrefs.voiceEnglish).coerceAtLeast(0))
        binding.spinnerVoiceTamil.setSelection(voices.indexOf(ksPrefs.voiceTamil).coerceAtLeast(0))
        binding.spinnerVoiceTanglish.setSelection(voices.indexOf(ksPrefs.voiceTanglish).coerceAtLeast(0))

        binding.btnSaveGeminiSettings.setOnClickListener {
            val enteredIp = binding.etBridgeIp.text.toString().trim()
            val enteredPort = binding.etBridgePort.text.toString().toIntOrNull() ?: ProtocolConstants.DEFAULT_BRIDGE_PORT
            if (enteredIp.isNotBlank()) {
                bridgePrefs.updateCachedAddress(enteredIp, enteredPort)
            }
            ksPrefs.latencyTestLogging = binding.cbLatencyTestLogging.isChecked
            ksPrefs.saveTranscriptsForDebug = binding.cbSaveTranscriptsForDebug.isChecked
            ksPrefs.vadStartSensitivity = vadStartOptions.getOrElse(
                binding.spinnerVadStartSensitivity.selectedItemPosition
            ) { "LOW" }
            ksPrefs.vadEndSensitivity = vadEndOptions.getOrElse(
                binding.spinnerVadEndSensitivity.selectedItemPosition
            ) { "DEFAULT" }
            ksPrefs.vadPrefixPaddingMs = binding.etVadPrefixPaddingMs.text.toString().toIntOrNull() ?: 120
            ksPrefs.vadSilenceDurationMs = binding.etVadSilenceDurationMs.text.toString().toIntOrNull() ?: 600
            ksPrefs.language = languages.getOrElse(binding.spinnerScreeningLanguage.selectedItemPosition) {
                SpeechLanguage.AUTO
            }
            ksPrefs.voiceEnglish = voices.getOrElse(binding.spinnerVoiceEnglish.selectedItemPosition) {
                KeystorePrefs.DEFAULT_VOICE_ENGLISH
            }
            ksPrefs.voiceTamil = voices.getOrElse(binding.spinnerVoiceTamil.selectedItemPosition) {
                KeystorePrefs.DEFAULT_VOICE_TAMIL
            }
            ksPrefs.voiceTanglish = voices.getOrElse(binding.spinnerVoiceTanglish.selectedItemPosition) {
                KeystorePrefs.DEFAULT_VOICE_TANGLISH
            }
            val activeVoice = ksPrefs.resolvedVoiceFor()
            val selectedEngine = engineModes.getOrElse(binding.spinnerEngineMode.selectedItemPosition) {
                prefs.engineMode
            }
            refreshEngineReadiness(selectedEngine)
            Toast.makeText(
                requireContext(),
                "Language saved (${ksPrefs.language.label} -> $activeVoice)",
                Toast.LENGTH_SHORT
            ).show()
        }

        binding.btnDeleteAllDebugTranscripts.setOnClickListener {
            val ctx = requireContext()
            val result = AppCallerDataCleaner.clearAllCallerData(ctx.filesDir, ctx.cacheDir)
            ksPrefs.saveTranscriptsForDebug = false
            binding.cbSaveTranscriptsForDebug.isChecked = false
            Toast.makeText(
                ctx,
                "Deleted all caller data (${result.deletedFiles} files removed; Keystore keys preserved until uninstall)",
                Toast.LENGTH_LONG
            ).show()
        }

        binding.btnTestGeminiConnection.setOnClickListener {
            val ctx = requireContext()
            val enteredIp = binding.etBridgeIp.text.toString().trim()
            val enteredPort = binding.etBridgePort.text.toString().toIntOrNull() ?: ProtocolConstants.DEFAULT_BRIDGE_PORT
            if (enteredIp.isNotBlank()) bridgePrefs.updateCachedAddress(enteredIp, enteredPort)
            if (!bridgePrefs.isPaired) {
                binding.tvGeminiConnectionStatus.text = "Not paired yet — enter POCO IP + PIN and tap Pair PIN."
                return@setOnClickListener
            }
            binding.btnTestGeminiConnection.isEnabled = false
            binding.tvGeminiConnectionStatus.text = "Connecting to POCO Brain (${bridgePrefs.pairedIp}:${bridgePrefs.pairedPort})…"
            viewLifecycleOwner.lifecycleScope.launch {
                val res = withContext(Dispatchers.IO) {
                    JarvisBridgeRuntime.client(ctx).ensureConnected(
                        timeoutMs = TEST_CONNECTION_TIMEOUT_MS,
                        forceRefresh = true
                    )
                }
                if (_binding != null) {
                    binding.btnTestGeminiConnection.isEnabled = true
                    res.onSuccess { authOk ->
                        val activeMode = M1Prefs(ctx).engineMode.label
                        val msg = "Connected to ${authOk.serverName} (${authOk.activeIpHint}:${authOk.port}) · POCO Brain=${if (authOk.brainReady) "ready" else "STT missing"} · Mode=$activeMode"
                        binding.tvGeminiConnectionStatus.text = msg
                        ksPrefs.lastConnectionError = ""
                        refreshLastConnectionError(ksPrefs)
                    }.onFailure { err ->
                        val msg = err.message ?: "Failed to reach POCO Brain"
                        binding.tvGeminiConnectionStatus.text = msg
                        ksPrefs.lastConnectionError = msg
                        refreshLastConnectionError(ksPrefs)
                    }
                }
            }
        }

        binding.btnOpenSimulator.setOnClickListener {
            startActivity(Intent(requireContext(), SimulatorActivity::class.java))
        }

        binding.btnRunCoexistenceSelfTest.setOnClickListener {
            binding.btnRunCoexistenceSelfTest.isEnabled = false
            binding.tvSelfTestStatus.visibility = View.VISIBLE
            binding.tvSelfTestStatus.text = "Running STT + Router Self-Test..."
            viewLifecycleOwner.lifecycleScope.launch {
                val summary = com.surya.jarvis.offline.CoexistenceSelfTest.run(
                    requireContext(),
                    noRepack = true
                )
                if (_binding != null) {
                    binding.tvSelfTestStatus.text = summary
                    binding.btnRunCoexistenceSelfTest.isEnabled = true
                }
            }
        }

        refreshAudit()
    }

    private fun refreshAudit() {
        val ctx = context ?: return
        binding.tvM1AuditOutput.text = PermissionAudit.auditAll(ctx, "M1Settings").toDisplayString()
        val selectedEngine = ScreeningEngineMode.entries.getOrElse(
            binding.spinnerEngineMode.selectedItemPosition
        ) { M1Prefs(ctx).engineMode }
        refreshEngineReadiness(selectedEngine)
    }

    private fun refreshEngineReadiness(mode: ScreeningEngineMode) {
        val ctx = context ?: return
        val appFiles = ctx.applicationContext.filesDir
        val modelStatus = OfflineModelAvailability.resolve(appFiles)
        val hasZipformer = OfflineModelAvailability.hasVerifiedZipformer(appFiles)
        val ksPrefs = KeystorePrefs(ctx)
        val selectedLang = SpeechLanguage.entries.getOrElse(
            binding.spinnerScreeningLanguage.selectedItemPosition
        ) { ksPrefs.language }
        val bridgePaired = BridgeEndpointPrefs(ctx).isPaired
        val report = ScreeningModeReadiness.evaluate(
            mode = mode,
            language = selectedLang,
            greetingMode = ksPrefs.greetingMode,
            hasNetwork = NetworkUtils.isNetworkAvailable(ctx),
            hasApiKey = bridgePaired,
            offlineModelReady = modelStatus.ready,
            offlineModelDetail = modelStatus.detail,
            hasZipformerFallback = hasZipformer
        )
        binding.tvOfflineModelStatus.text = report.toDisplayText()
        val colorRes = when {
            !report.ready -> R.color.scam_red
            report.warnings.isNotEmpty() -> R.color.text_primary
            else -> R.color.accent_teal
        }
        binding.tvOfflineModelStatus.setTextColor(ContextCompat.getColor(ctx, colorRes))
    }

    private fun refreshBridgeSummary(bridgePrefs: BridgeEndpointPrefs, ksPrefs: KeystorePrefs) {
        val ep = bridgePrefs.currentEndpoint()
        binding.tvGeminiConnectionStatus.text = if (ep.isPaired) {
            "Paired: ${ep.serverName} (${ep.ip}:${ep.port})"
        } else {
            "Not paired to POCO Brain yet"
        }
        refreshLastConnectionError(ksPrefs)
    }

    private fun refreshLastConnectionError(prefs: KeystorePrefs) {
        val error = prefs.lastConnectionError
        binding.tvLastGeminiConnectionError.text = if (error.isBlank()) {
            "Last bridge error: none"
        } else {
            "Last bridge error: $error"
        }
    }

    override fun onDestroyView() {
        _binding = null
        super.onDestroyView()
    }

    companion object {
        private const val TEST_CONNECTION_TIMEOUT_MS = 5_000L
    }
}
