package com.surya.jarvis.ui

import android.app.Activity
import android.app.role.RoleManager
import android.content.Intent
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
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
import com.surya.jarvis.call.GeminiSetupPreflight
import com.surya.jarvis.call.NetworkUtils
import com.surya.jarvis.call.PermissionAudit
import com.surya.jarvis.call.ScreeningModeReadiness
import com.surya.jarvis.call.ScreeningSessionBootstrap
import com.surya.jarvis.cloud.GreetingMode
import com.surya.jarvis.cloud.GeminiLiveEngine
import com.surya.jarvis.cloud.SpeechLanguage
import com.surya.jarvis.data.AppThemeMode
import com.surya.jarvis.data.M1Prefs
import com.surya.jarvis.data.ScreeningEngineMode
import com.surya.jarvis.offline.OfflineModelAvailability
import com.surya.jarvis.databinding.FragmentM1SettingsBinding
import com.surya.jarvis.security.AppCallerDataCleaner
import com.surya.jarvis.security.GeminiModelIdValidator
import com.surya.jarvis.security.KeystorePrefs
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
        binding.spinnerEngineMode.setSelection(engineModes.indexOf(prefs.engineMode).coerceAtLeast(0), false)
        binding.spinnerEngineMode.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, v: View?, position: Int, id: Long) {
                refreshEngineReadiness(engineModes.getOrElse(position) { ScreeningEngineMode.OFFLINE_AI })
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
        binding.etGeminiApiKey.setText(ksPrefs.geminiApiKey)
        binding.etGeminiModelId.setText(ksPrefs.geminiModelId)
        binding.cbReduceGeminiThinking.isChecked = ksPrefs.reduceGeminiThinking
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
        refreshModelWarning(binding.etGeminiModelId.text.toString())
        refreshLastConnectionError(ksPrefs)
        binding.etGeminiModelId.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                refreshModelWarning(s?.toString().orEmpty())
            }
            override fun afterTextChanged(s: Editable?) = Unit
        })

        binding.btnResetGeminiModelId.setOnClickListener {
            binding.etGeminiModelId.setText(KeystorePrefs.DEFAULT_GEMINI_LIVE_MODEL)
            binding.etGeminiModelId.setSelection(binding.etGeminiModelId.text.length)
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
            ksPrefs.geminiApiKey = binding.etGeminiApiKey.text.toString().trim()
            val modelValidation = GeminiModelIdValidator.validate(binding.etGeminiModelId.text.toString())
            ksPrefs.geminiModelId = modelValidation.normalized
            binding.etGeminiModelId.setText(modelValidation.normalized)
            ksPrefs.reduceGeminiThinking = binding.cbReduceGeminiThinking.isChecked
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
                "Gemini settings saved (${ksPrefs.language.label} -> $activeVoice)",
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
                "Deleted all caller data (${result.deletedFiles} files removed; Keystore key preserved until uninstall)",
                Toast.LENGTH_LONG
            ).show()
        }

        binding.btnTestGeminiConnection.setOnClickListener {
            val apiKey = binding.etGeminiApiKey.text.toString().trim()
            val modelId = GeminiModelIdValidator.normalize(binding.etGeminiModelId.text.toString())
            val testPrefs = KeystorePrefs(requireContext())
            val resultWithoutNetwork = when {
                apiKey.isBlank() -> GeminiSetupPreflight.Result(
                    GeminiSetupPreflight.Outcome.INVALID_KEY,
                    "Gemini API key is empty"
                )
                !NetworkUtils.isNetworkAvailable(requireContext()) -> GeminiSetupPreflight().noNetwork()
                else -> null
            }
            if (resultWithoutNetwork != null) {
                showConnectionTestResult(testPrefs, resultWithoutNetwork)
                return@setOnClickListener
            }

            val selectedLanguage = SpeechLanguage.entries.getOrElse(
                binding.spinnerScreeningLanguage.selectedItemPosition
            ) { SpeechLanguage.AUTO }
            val selectedMode = GreetingMode.fromName(testPrefs.greetingMode.name)
            val voice = testPrefs.resolvedVoiceFor(selectedLanguage)
            val config = ScreeningSessionBootstrap.buildConfig(
                apiKey = apiKey,
                modelId = modelId,
                ownerName = testPrefs.ownerName,
                language = selectedLanguage,
                greetingMode = selectedMode,
                voiceName = voice,
                customMissionText = testPrefs.customMissionText,
                reduceGeminiThinking = binding.cbReduceGeminiThinking.isChecked,
                endSilenceMs = (binding.etVadSilenceDurationMs.text.toString().toIntOrNull()
                    ?: testPrefs.vadSilenceDurationMs).coerceIn(100, 5_000),
                startOfSpeechSensitivity = vadStartOptions.getOrElse(
                    binding.spinnerVadStartSensitivity.selectedItemPosition
                ) { testPrefs.vadStartSensitivity },
                prefixPaddingMs = (binding.etVadPrefixPaddingMs.text.toString().toIntOrNull()
                    ?: testPrefs.vadPrefixPaddingMs).coerceIn(0, 1_000),
                endOfSpeechSensitivity = vadEndOptions.getOrElse(
                    binding.spinnerVadEndSensitivity.selectedItemPosition
                ) { testPrefs.vadEndSensitivity }.takeUnless { it == "DEFAULT" },
                halfDuplexGateEnabled = M1Prefs(requireContext()).halfDuplexEnabled
            )
            binding.btnTestGeminiConnection.isEnabled = false
            binding.tvGeminiConnectionStatus.text = "Connecting and waiting for setupComplete…"
            viewLifecycleOwner.lifecycleScope.launch {
                val engine = GeminiLiveEngine()
                val result = withContext(Dispatchers.IO) {
                    GeminiSetupPreflight().await(engine, config, TEST_CONNECTION_TIMEOUT_MS)
                }
                if (result.isConnected) engine.close("Settings connection test complete")
                if (_binding != null) {
                    binding.btnTestGeminiConnection.isEnabled = true
                    showConnectionTestResult(testPrefs, result)
                }
            }
        }

        binding.btnOpenSimulator.setOnClickListener {
            startActivity(Intent(requireContext(), SimulatorActivity::class.java))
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
        val apiKeyPresent = binding.etGeminiApiKey.text?.toString()?.trim()?.isNotEmpty()
            ?: ksPrefs.geminiApiKey.isNotBlank()
        val report = ScreeningModeReadiness.evaluate(
            mode = mode,
            language = selectedLang,
            greetingMode = ksPrefs.greetingMode,
            hasNetwork = NetworkUtils.isNetworkAvailable(ctx),
            hasApiKey = apiKeyPresent,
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

    private fun refreshModelWarning(value: String) {
        val warning = GeminiModelIdValidator.validate(value).warning
        binding.tvGeminiModelWarning.text = warning.orEmpty()
        binding.tvGeminiModelWarning.visibility = if (warning == null) View.GONE else View.VISIBLE
    }

    private fun refreshLastConnectionError(prefs: KeystorePrefs) {
        val error = prefs.lastConnectionError
        binding.tvLastGeminiConnectionError.text = if (error.isBlank()) {
            "Last connection error: none"
        } else {
            "Last connection error: $error"
        }
    }

    private fun showConnectionTestResult(
        prefs: KeystorePrefs,
        result: GeminiSetupPreflight.Result
    ) {
        val message = if (result.isConnected) {
            "connected: setupComplete received"
        } else {
            result.message()
        }
        binding.tvGeminiConnectionStatus.text = message
        prefs.lastConnectionError = if (result.isConnected) "" else message
        refreshLastConnectionError(prefs)
    }

    override fun onDestroyView() {
        _binding = null
        super.onDestroyView()
    }

    companion object {
        private const val TEST_CONNECTION_TIMEOUT_MS = 15_000L
    }
}
