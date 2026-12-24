package com.surya.jarvis.remote.ui

import android.Manifest
import android.annotation.SuppressLint
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.IBinder
import android.os.SystemClock
import android.util.Log
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.button.MaterialButton
import com.surya.jarvis.remote.R
import com.surya.jarvis.remote.audio.PocoPttStreamer
import com.surya.jarvis.remote.audio.PocoTtsSynthesizer
import com.surya.jarvis.remote.cloud.SuggestedReplyGenerator
import com.surya.jarvis.remote.databinding.ActivityRemoteMainBinding
import com.surya.jarvis.remote.offline.PocoReplyLanguagePolicy
import com.surya.jarvis.remote.security.RemoteKeystorePrefs
import com.surya.jarvis.remote.server.BrainCallCoordinator
import com.surya.jarvis.remote.server.BrainServerService
import com.surya.jarvis.shared.model.CallCategory
import com.surya.jarvis.shared.model.GreetingMode
import com.surya.jarvis.shared.model.SpeechLanguage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class RemoteMainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityRemoteMainBinding
    private lateinit var prefs: RemoteKeystorePrefs
    private val transcriptAdapter = TranscriptAdapter()
    private val callLogAdapter = RemoteCallLogAdapter()
    private var pttStreamer: PocoPttStreamer? = null

    private var serverService: BrainServerService? = null
    private var uiCollectJob: Job? = null
    private var timerJob: Job? = null
    private var isBound = false
    private var hadActiveCallPreviously = false
    private var lastTranscriptCount = -1
    private var isUpdatingVoiceControls = false
    private var maleVoiceOptionIds: List<String> = emptyList()

    private val notifPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) {
        refreshHyperOsChecklist()
    }

    private val micPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        refreshHyperOsChecklist()
        Toast.makeText(
            this,
            if (granted) "Mic permission granted — hold Push-to-Talk during a call" else "Mic permission denied for PTT",
            Toast.LENGTH_SHORT
        ).show()
    }

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            val svc = (service as? BrainServerService.LocalBinder)?.service() ?: return
            serverService = svc
            svc.refreshNetworkIps()
            refreshMaleVoicePicker()
            refreshCallHistory()
            uiCollectJob?.cancel()
            uiCollectJob = lifecycleScope.launch {
                svc.coordinator.uiState.collect { st -> renderUi(st) }
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            serverService = null
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityRemoteMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        prefs = RemoteKeystorePrefs(this)

        BrainServerService.start(this)
        applyEdgeToEdgeInsets()
        setupNavigation()
        setupRecyclerViews()
        setupSpinnersAndSettings()
        bindLiveControls()
        bindSetupControls()
        refreshHyperOsChecklist()
    }

    override fun onStart() {
        super.onStart()
        val intent = Intent(this, BrainServerService::class.java)
        isBound = bindService(intent, serviceConnection, Context.BIND_AUTO_CREATE)
        startTimerTicker()
    }

    override fun onResume() {
        super.onResume()
        serverService?.refreshNetworkIps()
        refreshHyperOsChecklist()
        refreshCallHistory()
    }

    override fun onStop() {
        super.onStop()
        stopPttCapture()
        timerJob?.cancel()
        uiCollectJob?.cancel()
        if (isBound) {
            runCatching { unbindService(serviceConnection) }
            isBound = false
        }
    }

    private fun applyEdgeToEdgeInsets() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, window.decorView).apply {
            isAppearanceLightStatusBars = false
            isAppearanceLightNavigationBars = false
        }

        val density = resources.displayMetrics.density
        val pad16 = (16 * density).toInt()
        val pad10 = (10 * density).toInt()

        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { _, windowInsets ->
            val safeInsets = windowInsets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            val imeInsets = windowInsets.getInsets(WindowInsetsCompat.Type.ime())
            val imeVisible = windowInsets.isVisible(WindowInsetsCompat.Type.ime())

            binding.topHudBar.setPadding(
                safeInsets.left + pad16,
                safeInsets.top + pad10,
                safeInsets.right + pad16,
                pad10
            )
            if (imeVisible) {
                binding.bottomNavDivider.visibility = View.GONE
                binding.bottomNav.visibility = View.GONE
                binding.hudViewFlipper.setPadding(
                    safeInsets.left,
                    0,
                    safeInsets.right,
                    imeInsets.bottom
                )
            } else {
                binding.bottomNavDivider.visibility = View.VISIBLE
                binding.bottomNav.visibility = View.VISIBLE
                binding.hudViewFlipper.setPadding(safeInsets.left, 0, safeInsets.right, 0)
                binding.bottomNav.setPadding(safeInsets.left, 0, safeInsets.right, safeInsets.bottom)
            }
            windowInsets
        }
    }

    private fun setupNavigation() {
        binding.bottomNav.setOnItemSelectedListener { item ->
            val targetIdx = when (item.itemId) {
                R.id.nav_calls -> 1
                R.id.nav_setup -> 2
                else -> 0
            }
            if (binding.hudViewFlipper.displayedChild != targetIdx) {
                binding.hudViewFlipper.displayedChild = targetIdx
            }
            if (targetIdx == 1) {
                refreshCallHistory()
            } else if (targetIdx == 2) {
                serverService?.refreshNetworkIps()
                refreshMaleVoicePicker()
                refreshHyperOsChecklist()
            }
            true
        }
    }

    private fun setupRecyclerViews() {
        binding.tabLive.rvTranscripts.apply {
            layoutManager = LinearLayoutManager(this@RemoteMainActivity).apply {
                stackFromEnd = true
            }
            adapter = transcriptAdapter
        }
        binding.tabCalls.rvCallHistory.apply {
            layoutManager = LinearLayoutManager(this@RemoteMainActivity)
            adapter = callLogAdapter
        }
        binding.tabCalls.btnClearCallLogs.setOnClickListener {
            val store = serverService?.callLogStore
                ?: com.surya.jarvis.remote.security.EncryptedRemoteCallLogStore.defaultForContext(this)
            store.clearAll()
            refreshCallHistory()
            Toast.makeText(this, "Cleared encrypted call history", Toast.LENGTH_SHORT).show()
        }
    }

    private fun darkSpinnerAdapter(items: List<String>): ArrayAdapter<String> =
        ArrayAdapter(this, R.layout.spinner_dark_item, items).apply {
            setDropDownViewResource(R.layout.spinner_dark_item)
        }

    private fun setupSpinnersAndSettings() {
        val setup = binding.tabSetup
        setup.etRemoteOwnerName.setText(prefs.ownerName)

        val languages = SpeechLanguage.entries
        setup.spinnerRemoteLanguage.adapter = darkSpinnerAdapter(
            languages.map { lang ->
                when (lang) {
                    SpeechLanguage.AUTO -> "Reply Lang: Auto (Tamil/Tanglish -> ta-IN Male, EN -> English Male)"
                    SpeechLanguage.ENGLISH_IN -> "Reply Lang: English Only (Male)"
                    SpeechLanguage.TAMIL -> "Reply Lang: தமிழ் / Tamil Only (ta-IN Male)"
                    SpeechLanguage.TANGLISH -> "Reply Lang: Bilingual Smart (Tamil/EN Male)"
                }
            }
        )
        setup.spinnerRemoteLanguage.setSelection(languages.indexOf(prefs.language).coerceAtLeast(0))

        val modes = GreetingMode.entries
        setup.spinnerRemoteMode.adapter = darkSpinnerAdapter(
            modes.map { "Default Mode: ${it.label}" }
        )
        setup.spinnerRemoteMode.setSelection(modes.indexOf(prefs.greetingMode).coerceAtLeast(0))

        setup.btnSaveBrainSettings.setOnClickListener {
            prefs.ownerName = setup.etRemoteOwnerName.text.toString().trim()
            prefs.language = languages.getOrElse(setup.spinnerRemoteLanguage.selectedItemPosition) { SpeechLanguage.AUTO }
            prefs.greetingMode = modes.getOrElse(setup.spinnerRemoteMode.selectedItemPosition) { GreetingMode.DEFAULT }

            val ready = serverService?.notifySettingsUpdated() == true
            refreshMaleVoicePicker()
            val statusMsg = "Saved local brain settings (STT=${if (ready) "READY" else "NEEDS_MODELS"})"
            Toast.makeText(this, statusMsg, Toast.LENGTH_SHORT).show()
        }

        setupVoiceTuningControls()
    }

    private fun setupVoiceTuningControls() {
        val setup = binding.tabSetup
        refreshMaleVoicePicker()
        setup.spinnerMaleVoice.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                if (isUpdatingVoiceControls) return
                val pickedId = maleVoiceOptionIds.getOrNull(position).orEmpty()
                if (PocoReplyLanguagePolicy.isTamilUnicodeMode(prefs.language)) {
                    prefs.preferredTamilMaleVoiceId = pickedId
                } else {
                    prefs.preferredEnglishMaleVoiceId = pickedId
                }
                applyLiveVoiceTuning()
            }

            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
        }

        bindVoiceSlider(
            seekBar = setup.seekSpeechRate,
            valueView = setup.tvSpeechRateValue,
            min = PocoTtsSynthesizer.MIN_SPEECH_RATE,
            max = PocoTtsSynthesizer.MAX_SPEECH_RATE,
            initial = prefs.ttsSpeechRate,
            label = "Rate"
        ) { value ->
            prefs.ttsSpeechRate = value
            applyLiveVoiceTuning()
        }

        bindVoiceSlider(
            seekBar = setup.seekPitch,
            valueView = setup.tvPitchValue,
            min = PocoTtsSynthesizer.MIN_PITCH,
            max = PocoTtsSynthesizer.MAX_PITCH,
            initial = prefs.ttsPitch,
            label = "Pitch"
        ) { value ->
            prefs.ttsPitch = value
            applyLiveVoiceTuning()
        }

        bindVoiceSlider(
            seekBar = setup.seekOutputGain,
            valueView = setup.tvOutputGainValue,
            min = PocoTtsSynthesizer.MIN_OUTPUT_GAIN,
            max = PocoTtsSynthesizer.MAX_OUTPUT_GAIN,
            initial = prefs.callOutputGain,
            label = "Gain"
        ) { value ->
            prefs.callOutputGain = value
            applyLiveVoiceTuning()
        }
    }

    private fun bindVoiceSlider(
        seekBar: SeekBar,
        valueView: TextView,
        min: Float,
        max: Float,
        initial: Float,
        label: String,
        onUserChanged: (Float) -> Unit
    ) {
        val steps = kotlin.math.round((max - min) * 100f).toInt().coerceAtLeast(1)
        seekBar.max = steps
        isUpdatingVoiceControls = true
        seekBar.progress = kotlin.math.round((initial.coerceIn(min, max) - min) * 100f).toInt()
        valueView.text = "$label: ${"%.2f".format(initial.coerceIn(min, max))}x"
        isUpdatingVoiceControls = false

        seekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                val value = (min + progress / 100f).coerceIn(min, max)
                valueView.text = "$label: ${"%.2f".format(value)}x"
                if (fromUser && !isUpdatingVoiceControls) {
                    onUserChanged(value)
                }
            }

            override fun onStartTrackingTouch(sb: SeekBar?) = Unit
            override fun onStopTrackingTouch(sb: SeekBar?) = Unit
        })
    }

    private fun refreshMaleVoicePicker() {
        val setup = binding.tabSetup
        val replyLang = PocoReplyLanguagePolicy.resolveReplyLanguage(prefs.language)
        val installed = serverService?.availableMaleVoicesFor(replyLang).orEmpty()
        val ids = buildList {
            add("") // Auto best male voice
            if (installed.isNotEmpty()) {
                installed.forEach { add(it.name) }
            } else if (PocoReplyLanguagePolicy.isTamilUnicodeMode(replyLang)) {
                add("ta-in-x-tad-local")
            } else {
                addAll(listOf("en-gb-x-rjs-local", "en-gb-x-gbd-local", "en-in-x-end-local"))
            }
        }.distinct()
        val labels = ids.map { id ->
            if (id.isBlank()) {
                "Male Voice: Auto Best (${if (PocoReplyLanguagePolicy.isTamilUnicodeMode(replyLang)) "Tamil" else "English"} Male)"
            } else {
                "Male Voice: $id"
            }
        }
        val selectedId = if (PocoReplyLanguagePolicy.isTamilUnicodeMode(replyLang)) {
            prefs.preferredTamilMaleVoiceId
        } else {
            prefs.preferredEnglishMaleVoiceId
        }
        isUpdatingVoiceControls = true
        maleVoiceOptionIds = ids
        setup.spinnerMaleVoice.adapter = darkSpinnerAdapter(labels)
        setup.spinnerMaleVoice.setSelection(ids.indexOf(selectedId).coerceAtLeast(0))
        isUpdatingVoiceControls = false
    }

    private fun applyLiveVoiceTuning() {
        val snap = prefs.voiceTuningSnapshot()
        serverService?.applyVoiceTuning(snap)
        serverService?.voiceStatusSummary()?.let { binding.tabSetup.tvVoiceStatus.text = it }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun bindLiveControls() {
        val live = binding.tabLive
        live.switchAutoReply.isChecked = prefs.autoReplyEnabled
        live.switchAutoReply.setOnCheckedChangeListener { _, isChecked ->
            if (prefs.autoReplyEnabled != isChecked) {
                Log.i(TAG, "[CTRL_CLICK] autoReply=$isChecked")
                prefs.autoReplyEnabled = isChecked
                serverService?.coordinator?.setAutoReplyEnabled(isChecked)
            }
        }

        live.switchListenCaller.isChecked = false
        live.switchListenCaller.setOnCheckedChangeListener { _, isChecked ->
            Log.i(TAG, "[CTRL_CLICK] listenCaller=$isChecked")
            serverService?.coordinator?.setListenEnabled(isChecked)
        }

        val chipButtons = listOf(live.chipReply1, live.chipReply2, live.chipReply3, live.chipReply4)
        chipButtons.forEach { chip ->
            chip.setOnClickListener {
                val replyText = (it as Button).text.toString().trim()
                if (serverService?.coordinator?.sendQuickReply(replyText) != true) {
                    Toast.makeText(this, "No active call for suggested reply", Toast.LENGTH_SHORT).show()
                }
            }
        }

        live.btnSendQuickReply.setOnClickListener {
            val text = live.etQuickReply.text.toString().trim()
            if (text.isBlank()) return@setOnClickListener
            if (serverService?.coordinator?.sendQuickReply(text) == true) {
                live.etQuickReply.setText("")
            } else {
                Toast.makeText(this, "No active call to reply to", Toast.LENGTH_SHORT).show()
            }
        }

        live.btnRemoteSilence.setOnClickListener {
            if (serverService?.coordinator?.sendSilenceJarvis() != true) {
                Toast.makeText(this, "No active call to silence", Toast.LENGTH_SHORT).show()
            }
        }

        live.btnSwitchModeSheet.setOnClickListener {
            showModePickerSheet()
        }

        live.btnRemoteHangUp.setOnClickListener {
            if (serverService?.coordinator?.sendRemoteHangUp() != true) {
                Toast.makeText(this, "No active call to hang up", Toast.LENGTH_SHORT).show()
            }
        }

        live.btnHoldToTalk.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    startPttCapture()
                    true
                }
                MotionEvent.ACTION_UP,
                MotionEvent.ACTION_CANCEL -> {
                    stopPttCapture()
                    true
                }
                else -> false
            }
        }
    }

    private fun bindSetupControls() {
        val setup = binding.tabSetup
        setup.btnGeneratePin.setOnClickListener {
            val snap = serverService?.generatePairingPin()
            if (snap == null) {
                Toast.makeText(this, "Server still starting...", Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(this, "PIN valid for 120s: ${snap.pin}", Toast.LENGTH_SHORT).show()
            }
        }
        setup.btnRefreshIp.setOnClickListener {
            serverService?.refreshNetworkIps()
        }
        setup.btnUnpairRedmi.setOnClickListener {
            serverService?.unpairClient()
            Toast.makeText(this, "Redmi unpaired; token cleared", Toast.LENGTH_SHORT).show()
        }
        setup.btnImportOfflineModels.setOnClickListener {
            lifecycleScope.launch {
                setup.btnImportOfflineModels.isEnabled = false
                val status = withContext(Dispatchers.IO) {
                    serverService?.importOfflineModels()
                        ?: com.surya.jarvis.remote.offline.PocoOfflineModelAvailability.importVerifiedModelsToInternal(this@RemoteMainActivity)
                }
                setup.btnImportOfflineModels.isEnabled = true
                Toast.makeText(this@RemoteMainActivity, status.detail, Toast.LENGTH_LONG).show()
            }
        }
        setup.btnRunLlmBenchmark.setOnClickListener {
            val svc = serverService
            if (svc == null) {
                Toast.makeText(this, "BrainService still binding...", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            lifecycleScope.launch {
                setup.btnRunLlmBenchmark.isEnabled = false
                setup.btnRunLlmBenchmark.text = "Running..."
                setup.tvLlmBenchmarkResult.visibility = View.VISIBLE
                setup.tvLlmBenchmarkResult.text = "Loading GGUF & running 2 benchmark turns..."
                val report = withContext(Dispatchers.IO) {
                    svc.runLlmBenchmark()
                }
                setup.btnRunLlmBenchmark.isEnabled = true
                setup.btnRunLlmBenchmark.text = "Run LLM Benchmark"
                setup.tvLlmBenchmarkResult.text = buildString {
                    appendLine(report.formatSummary())
                    report.cases.forEach { c ->
                        val r = c.result
                        if (r != null) {
                            appendLine("• ${c.label}: ${c.totalMs}ms | prefill=${"%.0f".format(r.promptMs)}ms | gen=${"%.0f".format(r.predictedMs)}ms (${"%.1f".format(r.tokensPerSecond)} tok/s)")
                            appendLine("  JSON: ${r.rawJson}")
                        } else {
                            appendLine("• ${c.label}: FAILED (${c.error ?: "fallback"}) in ${c.totalMs}ms")
                        }
                    }
                }.trim()
                Toast.makeText(this@RemoteMainActivity, report.formatSummary(), Toast.LENGTH_LONG).show()
            }
        }
        setup.btnTestJarvisVoice.setOnClickListener {
            val svc = serverService
            if (svc == null) {
                Toast.makeText(this, "BrainService still binding...", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            lifecycleScope.launch {
                setup.btnTestJarvisVoice.isEnabled = false
                setup.btnTestJarvisVoice.text = "Speaking..."
                val summary = withContext(Dispatchers.IO) {
                    svc.testJarvisVoice()
                }
                setup.btnTestJarvisVoice.isEnabled = true
                setup.btnTestJarvisVoice.text = "Test Jarvis Voice"
                setup.tvVoiceStatus.text = svc.voiceStatusSummary()
                Toast.makeText(this@RemoteMainActivity, summary, Toast.LENGTH_LONG).show()
            }
        }
        setup.btnResetVoiceTuning.setOnClickListener {
            val defaults = serverService?.resetVoiceTuning() ?: prefs.resetVoiceTuningDefaults()
            isUpdatingVoiceControls = true
            setup.seekSpeechRate.progress = kotlin.math.round((defaults.speechRate - PocoTtsSynthesizer.MIN_SPEECH_RATE) * 100f).toInt()
            setup.tvSpeechRateValue.text = "Rate: ${"%.2f".format(defaults.speechRate)}x"
            setup.seekPitch.progress = kotlin.math.round((defaults.pitch - PocoTtsSynthesizer.MIN_PITCH) * 100f).toInt()
            setup.tvPitchValue.text = "Pitch: ${"%.2f".format(defaults.pitch)}x"
            setup.seekOutputGain.progress = kotlin.math.round((defaults.outputGain - PocoTtsSynthesizer.MIN_OUTPUT_GAIN) * 100f).toInt()
            setup.tvOutputGainValue.text = "Gain: ${"%.2f".format(defaults.outputGain)}x"
            isUpdatingVoiceControls = false
            refreshMaleVoicePicker()
            serverService?.voiceStatusSummary()?.let { setup.tvVoiceStatus.text = it }
            Toast.makeText(this, "Reset voice tuning to Jarvis defaults", Toast.LENGTH_SHORT).show()
        }
        setup.btnFixBattery.setOnClickListener {
            HyperOsSetupHelper.openIgnoreBatteryOptimizations(this)
        }
        setup.btnFixAutostart.setOnClickListener {
            HyperOsSetupHelper.openHyperOsAutostart(this)
        }
        setup.btnFixNotifications.setOnClickListener {
            notifPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    private fun startPttCapture() {
        val granted = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
        if (!granted) {
            micPermLauncher.launch(Manifest.permission.RECORD_AUDIO)
            return
        }
        val coord = serverService?.coordinator
        if (coord == null || coord.uiState.value.activeCall == null) {
            Toast.makeText(this, "No active call for Push-to-Talk", Toast.LENGTH_SHORT).show()
            return
        }
        if (!coord.startPtt()) return
        val streamer = PocoPttStreamer(
            onPcmFrame640 = { chunk -> coord.sendPttAudioFrame(chunk) },
            onCaptureError = { err ->
                runOnUiThread {
                    stopPttCapture()
                    Toast.makeText(this, err, Toast.LENGTH_SHORT).show()
                }
            }
        )
        pttStreamer = streamer
        if (!streamer.start()) {
            coord.stopPtt()
            pttStreamer = null
        }
    }

    private fun stopPttCapture() {
        pttStreamer?.stop()
        pttStreamer = null
        serverService?.coordinator?.stopPtt()
    }

    private fun showModePickerSheet() {
        val sheet = BottomSheetDialog(this)
        val view = LayoutInflater.from(this).inflate(R.layout.bottom_sheet_mode, null)
        val listContainer = view.findViewById<LinearLayout>(R.id.modeSheetList)
        GreetingMode.entries.forEach { mode ->
            val btn = MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
                text = mode.label
                isAllCaps = false
                setTextColor(ContextCompat.getColor(context, R.color.hud_text_primary))
                setOnClickListener {
                    val sent = serverService?.coordinator?.sendSwitchMode(mode) == true
                    Toast.makeText(
                        this@RemoteMainActivity,
                        if (sent) "Switched active call to ${mode.label}" else "No active call to switch mode",
                        Toast.LENGTH_SHORT
                    ).show()
                    sheet.dismiss()
                }
            }
            listContainer.addView(btn)
        }
        view.findViewById<Button>(R.id.btnCloseModeSheet).setOnClickListener { sheet.dismiss() }
        sheet.setContentView(view)
        sheet.show()
    }

    private fun startTimerTicker() {
        timerJob?.cancel()
        timerJob = lifecycleScope.launch {
            while (isActive) {
                val activeCall = serverService?.coordinator?.uiState?.value?.activeCall
                if (activeCall != null && activeCall.startedAtElapsedMs > 0L) {
                    val elapsedSec = ((SystemClock.elapsedRealtime() - activeCall.startedAtElapsedMs).coerceAtLeast(0L)) / 1_000L
                    val mins = elapsedSec / 60L
                    val secs = elapsedSec % 60L
                    binding.tabLive.tvCallTimer.text = "%02d:%02d".format(mins, secs)
                } else {
                    binding.tabLive.tvCallTimer.text = "00:00"
                }
                delay(1_000L)
            }
        }
    }

    private fun refreshHyperOsChecklist() {
        val status = HyperOsSetupHelper.inspect(this)
        val setup = binding.tabSetup
        setup.tvHyperOsBattery.text = "• Battery (No restrictions): ${if (status.batteryUnrestricted) "OK" else "ACTION NEEDED"}"
        setup.tvHyperOsBattery.setTextColor(
            ContextCompat.getColor(this, if (status.batteryUnrestricted) R.color.hud_green else R.color.hud_amber)
        )
        setup.tvHyperOsNotif.text = "• Notifications: ${if (status.notificationsGranted) "OK" else "ACTION NEEDED"}"
        setup.tvHyperOsNotif.setTextColor(
            ContextCompat.getColor(this, if (status.notificationsGranted) R.color.hud_green else R.color.hud_amber)
        )
        setup.tvHyperOsMic.text = "• PTT Mic Permission: ${if (status.micPermissionGranted) "GRANTED" else "LAZY (requested on Hold)"}"
        setup.tvHyperOsMic.setTextColor(
            ContextCompat.getColor(this, if (status.micPermissionGranted) R.color.hud_green else R.color.hud_text_secondary)
        )
    }

    private fun refreshCallHistory() {
        lifecycleScope.launch {
            val records = withContext(Dispatchers.IO) {
                val store = serverService?.callLogStore
                    ?: com.surya.jarvis.remote.security.EncryptedRemoteCallLogStore.defaultForContext(this@RemoteMainActivity)
                store.listRecords()
            }
            callLogAdapter.submitList(records)
            binding.tabCalls.tvCallHistorySummary.text = "Screened Call Logs (${records.size})"
            binding.tabCalls.tvCallHistoryEmpty.visibility = if (records.isEmpty()) View.VISIBLE else View.GONE
        }
    }

    private fun renderUi(state: BrainCallCoordinator.BrainUiState) {
        val hasActive = state.activeCall != null
        if (hadActiveCallPreviously && !hasActive) {
            refreshCallHistory()
        }
        hadActiveCallPreviously = hasActive

        // Top HUD badge
        val topBadgeText = when {
            state.pttActive -> "PTT LIVE"
            hasActive -> "IN CALL"
            state.clientConnected -> "CONNECTED"
            state.serverRunning -> "READY"
            else -> "OFFLINE"
        }
        binding.tvTopBrainBadge.text = topBadgeText
        binding.tvTopBrainBadge.setTextColor(
            ContextCompat.getColor(
                this,
                when {
                    state.pttActive || hasActive || state.clientConnected -> R.color.hud_green
                    state.serverRunning -> R.color.hud_cyan
                    else -> R.color.hud_text_secondary
                }
            )
        )

        // Setup tab details
        val ips = if (state.localIps.isEmpty()) "(Connect Wi-Fi or turn on Hotspot)" else state.localIps.joinToString(", ")
        binding.tabSetup.tvEndpointInfo.text = buildString {
            appendLine("LAN IPs: $ips")
            append("Port: ${state.listenPort} · Paired: ${state.pairedClientName.ifBlank { "None" }} · POCO Brain=${if (state.brainReady) "READY" else "STT MISSING"}")
        }
        binding.tabSetup.tvOfflineModelStatus.text = state.offlineModelDetail
        binding.tabSetup.tvOfflineModelStatus.setTextColor(
            ContextCompat.getColor(this, if (state.offlineModelReady) R.color.hud_green else R.color.hud_amber)
        )
        binding.tabSetup.tvLocalLlmStatus.text = state.llmDetail
        binding.tabSetup.tvLocalLlmStatus.setTextColor(
            ContextCompat.getColor(this, if (state.llmReady) R.color.hud_green else R.color.hud_text_secondary)
        )
        serverService?.voiceStatusSummary()?.let { summary ->
            binding.tabSetup.tvVoiceStatus.text = summary
        }
        binding.tabSetup.tvPairingPin.text = if (state.activePin != null) {
            "One-Time Pairing PIN: ${state.activePin}  (expires in 120s)"
        } else if (state.pairedClientName.isNotBlank()) {
            "Paired: ${state.pairedClientName} (${if (state.clientConnected) "ONLINE" else "OFFLINE"})"
        } else {
            "Tap Generate PIN to pair your Redmi 7A"
        }

        // Live tab switches & connection status
        val live = binding.tabLive
        live.tvConnectionPill.text = when {
            hasActive -> "In Call · ${state.pairedClientName.ifBlank { "Redmi" }}"
            state.clientConnected -> "Redmi Connected (${state.pairedClientName})"
            state.serverRunning -> "Waiting for Redmi · ${state.localIps.firstOrNull() ?: "No IP"}"
            else -> state.statusMessage
        }
        live.tvConnectionPill.setTextColor(
            ContextCompat.getColor(
                this,
                if (state.clientConnected || hasActive) R.color.hud_green else R.color.hud_amber
            )
        )
        if (live.switchAutoReply.isChecked != state.autoReplyEnabled) {
            live.switchAutoReply.isChecked = state.autoReplyEnabled
        }
        if (live.switchListenCaller.isChecked != state.listenEnabled) {
            live.switchListenCaller.isChecked = state.listenEnabled
        }

        // PTT button active visual state
        if (state.pttActive) {
            live.btnHoldToTalk.text = "Speaking Live..."
            live.btnHoldToTalk.setBackgroundColor(ContextCompat.getColor(this, R.color.hud_cyan))
            live.btnHoldToTalk.setTextColor(ContextCompat.getColor(this, R.color.hud_on_cyan))
        } else {
            live.btnHoldToTalk.text = "Hold to Talk"
            live.btnHoldToTalk.setBackgroundColor(ContextCompat.getColor(this, R.color.hud_cyan_soft))
            live.btnHoldToTalk.setTextColor(ContextCompat.getColor(this, R.color.hud_text_primary))
        }

        // Suggested chips
        val call = state.activeCall
        val chipButtons = listOf(live.chipReply1, live.chipReply2, live.chipReply3, live.chipReply4)
        val defaultChips = SuggestedReplyGenerator.defaultChipsFor(
            call?.category ?: CallCategory.UNKNOWN,
            call?.greetingMode ?: prefs.greetingMode,
            call?.language ?: prefs.language
        )
        val chipsToShow = call?.suggestedReplies?.takeIf { it.isNotEmpty() } ?: defaultChips
        chipButtons.forEachIndexed { idx, btn ->
            val label = chipsToShow.getOrNull(idx)
            if (label.isNullOrBlank()) {
                btn.visibility = View.GONE
            } else {
                btn.visibility = View.VISIBLE
                btn.text = label
            }
        }

        if (call == null) {
            lastTranscriptCount = -1
            live.tvActiveCallerTitle.text = "No active screened call"
            val engineLabel = if (state.llmReady) "Local LLM + Whisper" else "Local Rules + Whisper"
            live.tvActiveCallMeta.text = "Idle · $engineLabel"
            live.tvCallCategoryBadge.text = "READY"
            live.tvCallEngineBadge.text = if (state.llmReady) "POCO LLM" else "POCO LOCAL"
            live.tvScamBanner.visibility = View.GONE
            transcriptAdapter.submitList(emptyList())
            live.tvTranscriptEmpty.visibility = View.VISIBLE
        } else {
            val copilotTag = if (state.autoReplyEnabled) "Auto-Reply" else "Copilot"
            live.tvActiveCallerTitle.text = "${call.callerDisplay} (${call.callerNumberMasked})"
            live.tvActiveCallMeta.text = "${call.engineState} · $copilotTag · ${call.greetingMode.label}"
            live.tvCallCategoryBadge.text = call.category.displayLabel.uppercase()
            live.tvCallEngineBadge.text = call.activeEngineTag
            if (call.scamFlagged) {
                live.tvScamBanner.visibility = View.VISIBLE
                live.tvScamBanner.text = "SCAM ALERT: ${call.scamReason}"
            } else {
                live.tvScamBanner.visibility = View.GONE
            }

            transcriptAdapter.submitList(call.transcripts)
            live.tvTranscriptEmpty.visibility = if (call.transcripts.isEmpty()) View.VISIBLE else View.GONE
            if (call.transcripts.isNotEmpty() && call.transcripts.size != lastTranscriptCount) {
                lastTranscriptCount = call.transcripts.size
                live.rvTranscripts.post {
                    live.rvTranscripts.scrollToPosition(call.transcripts.lastIndex)
                }
            }
        }
    }

    companion object {
        private const val TAG = "RemoteMainActivity"
    }
}
