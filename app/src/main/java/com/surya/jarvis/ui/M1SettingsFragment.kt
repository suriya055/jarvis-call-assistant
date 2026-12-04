package com.surya.jarvis.ui

import android.app.Activity
import android.app.role.RoleManager
import android.content.Intent
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.fragment.app.Fragment
import com.surya.jarvis.call.PermissionAudit
import com.surya.jarvis.cloud.SpeechLanguage
import com.surya.jarvis.data.M1Prefs
import com.surya.jarvis.databinding.FragmentM1SettingsBinding
import com.surya.jarvis.security.KeystorePrefs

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
        binding.cbAutoScreen.isChecked = prefs.autoScreenUnknown
        binding.cbSkipContacts.isChecked = prefs.skipContactsAndStarred
        binding.cbAcousticFallback.isChecked = prefs.acousticFallbackEnabled
        binding.cbHalfDuplex.isChecked = prefs.halfDuplexEnabled
        binding.etRingDelay.setText(prefs.ringDelaySec.toString())

        binding.btnSaveM1Config.setOnClickListener {
            prefs.autoScreenUnknown = binding.cbAutoScreen.isChecked
            prefs.skipContactsAndStarred = binding.cbSkipContacts.isChecked
            prefs.acousticFallbackEnabled = binding.cbAcousticFallback.isChecked
            prefs.halfDuplexEnabled = binding.cbHalfDuplex.isChecked
            prefs.ringDelaySec = binding.etRingDelay.text.toString().toIntOrNull() ?: 4
            Toast.makeText(requireContext(), "M1 config saved", Toast.LENGTH_SHORT).show()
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
            ksPrefs.geminiModelId = binding.etGeminiModelId.text.toString().trim()
            ksPrefs.reduceGeminiThinking = binding.cbReduceGeminiThinking.isChecked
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
            Toast.makeText(
                requireContext(),
                "Gemini settings saved (${ksPrefs.language.label} -> $activeVoice)",
                Toast.LENGTH_SHORT
            ).show()
        }

        binding.btnOpenSimulator.setOnClickListener {
            startActivity(Intent(requireContext(), SimulatorActivity::class.java))
        }

        refreshAudit()
    }

    private fun refreshAudit() {
        val ctx = context ?: return
        binding.tvM1AuditOutput.text = PermissionAudit.auditAll(ctx, "M1Settings").toDisplayString()
    }

    override fun onDestroyView() {
        _binding = null
        super.onDestroyView()
    }
}
