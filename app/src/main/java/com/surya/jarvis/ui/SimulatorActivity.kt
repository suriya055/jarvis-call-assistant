package com.surya.jarvis.ui

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Toast
import android.util.Log
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.surya.jarvis.bridge.BridgeEndpointPrefs
import com.surya.jarvis.bridge.RemoteBrainSpeechEngine
import com.surya.jarvis.call.CallScreeningState
import com.surya.jarvis.call.CallScreeningTransitionTable
import com.surya.jarvis.call.NetworkUtils
import com.surya.jarvis.call.ScamBlockStateReducer
import com.surya.jarvis.call.ScreeningPolicy
import com.surya.jarvis.call.ScreeningSessionBootstrap
import com.surya.jarvis.call.ScreeningEvent
import com.surya.jarvis.call.LiveCallCategoryClassifier
import com.surya.jarvis.call.PhoneNumberMask
import com.surya.jarvis.cloud.CallCategory
import com.surya.jarvis.cloud.EngineEvent
import com.surya.jarvis.cloud.GreetingMode
import com.surya.jarvis.cloud.LiveSpeechEngine
import com.surya.jarvis.cloud.ScriptedCallSimulator
import com.surya.jarvis.cloud.SpeechLanguage
import com.surya.jarvis.data.M1Prefs
import com.surya.jarvis.databinding.ActivitySimulatorBinding
import com.surya.jarvis.offline.OfflineSpeechEngine
import com.surya.jarvis.offline.StreamingSttEngine
import com.surya.jarvis.offline.SttUpdate
import com.surya.jarvis.security.KeystoreCrypto
import com.surya.jarvis.security.KeystorePrefs
import com.surya.jarvis.security.TranscriptDebugStore
import com.surya.jarvis.security.ScamGuard
import com.surya.jarvis.security.ScamBannerText
import kotlinx.coroutines.Job
import java.io.File

/**
 * Text-only Milestone 2 simulator for testing GeminiLiveEngine, ScamGuard, and CallScreeningState
 * without placing a cellular call.
 */
class SimulatorActivity : AppCompatActivity() {

    private lateinit var binding: ActivitySimulatorBinding
    private lateinit var prefs: KeystorePrefs
    private lateinit var transcriptDebugStore: TranscriptDebugStore
    private val adapter = SimulatorTranscriptAdapter()

    private enum class SimEngineOption(val label: String) {
        SCRIPTED("Scripted Sim"),
        OFFLINE_AI("Offline AI"),
        REMOTE_BRAIN("Remote Brain (POCO)"),
        AUTO_HYBRID("Auto Hybrid")
    }

    private var offlineSim = ScriptedCallSimulator()
    private var liveEngine: LiveSpeechEngine? = null
    private var liveEventJob: Job? = null
    private var simAutoHybridFallbackActive = false
    private var cachedGreetingText = ""
    private var cachedGreetingDisplayed = false
    private var configuredLanguage = SpeechLanguage.AUTO
    private var resolvedLanguage = SpeechLanguage.ENGLISH_IN
    private var autoLanguageResolved = false
    private var pendingCallerTurnStartedAtMs: Long? = null
    private var pendingCallerTurnReduceThinking: Boolean? = null
    private var activeReplyLatencyMs: Long? = null
    private var activeReplyReducedThinking: Boolean? = null
    private var liveScamGuard = ScamGuard()
    private var liveState: CallScreeningState = CallScreeningState.Listening
    private var liveCategory: CallCategory = CallCategory.UNKNOWN
    private var bubbleSeq = 1L
    private var activePartialCallerId: Long? = null
    private var activeJarvisId: Long? = null
    private val activeJarvisText = StringBuilder()
    private var isLiveConnected = false
    private val pendingLiveTurns = ArrayDeque<String>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivitySimulatorBinding.inflate(layoutInflater)
        setContentView(binding.root)

        prefs = KeystorePrefs(this)
        transcriptDebugStore = TranscriptDebugStore(
            file = File(filesDir, "debug-transcripts.log"),
            encryptLine = KeystoreCrypto::encryptBase64
        )
        binding.rvSimTranscript.layoutManager = androidx.recyclerview.widget.LinearLayoutManager(this)
        binding.rvSimTranscript.adapter = adapter

        val modes = GreetingMode.entries.map { it.label }
        binding.spinnerSimMode.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, modes)
        binding.spinnerSimMode.setSelection(prefs.greetingMode.ordinal)

        val simEngines = SimEngineOption.entries
        binding.spinnerSimEngineMode.adapter = ArrayAdapter(
            this,
            android.R.layout.simple_spinner_dropdown_item,
            simEngines.map { it.label }
        )
        binding.spinnerSimEngineMode.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                val selected = simEngines.getOrElse(position) { SimEngineOption.SCRIPTED }
                val showRemote = selected == SimEngineOption.REMOTE_BRAIN || selected == SimEngineOption.AUTO_HYBRID
                binding.layoutGeminiConfig.visibility = if (showRemote) View.VISIBLE else View.GONE
                val bridgePrefs = BridgeEndpointPrefs(this@SimulatorActivity)
                binding.tvSimRemoteEndpoint.text = if (bridgePrefs.isPaired) {
                    "POCO: ${bridgePrefs.serverName} (${bridgePrefs.pairedIp}:${bridgePrefs.pairedPort})"
                } else {
                    "POCO not paired — pair in Settings first"
                }
                resetSession()
            }

            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
        }

        binding.btnSimConnect.setOnClickListener { connectSelectedEngine() }
        binding.btnResetSim.setOnClickListener { resetSession() }
        binding.btnRun20Scenarios.setOnClickListener { runTwentyScenarios() }
        binding.btnSimSend.setOnClickListener { sendCallerTurn() }
        binding.btnSimCallBack.setOnClickListener {
            val dialIntent = Intent(Intent.ACTION_DIAL, Uri.parse("tel:"))
            startActivity(dialIntent)
        }

        resetSession()
    }

    private fun selectedMode(): GreetingMode =
        GreetingMode.entries.getOrElse(binding.spinnerSimMode.selectedItemPosition) { GreetingMode.DEFAULT }

    private fun selectedSimEngine(): SimEngineOption =
        SimEngineOption.entries.getOrElse(binding.spinnerSimEngineMode.selectedItemPosition) { SimEngineOption.SCRIPTED }

    private fun resetSession() {
        liveEngine?.close("Reset")
        liveEventJob?.cancel()
        liveEventJob = null
        liveEngine = null
        simAutoHybridFallbackActive = false
        cachedGreetingText = ""
        cachedGreetingDisplayed = false
        pendingCallerTurnStartedAtMs = null
        pendingCallerTurnReduceThinking = null
        activeReplyLatencyMs = null
        activeReplyReducedThinking = null
        val mode = selectedMode()
        prefs.greetingMode = mode
        configuredLanguage = prefs.language
        resolvedLanguage = if (configuredLanguage == SpeechLanguage.AUTO) {
            SpeechLanguage.ENGLISH_IN
        } else {
            configuredLanguage
        }
        autoLanguageResolved = configuredLanguage != SpeechLanguage.AUTO
        offlineSim = ScriptedCallSimulator(mode, prefs.userScamKeywords()).apply { startFromRinging() }
        liveScamGuard = ScamGuard(prefs.userScamKeywords())
        liveState = CallScreeningState.Listening
        liveCategory = CallCategory.UNKNOWN
        activePartialCallerId = null
        activeJarvisId = null
        activeJarvisText.clear()
        isLiveConnected = false
        pendingLiveTurns.clear()
        adapter.clear()
        binding.bannerScamAlert.visibility = View.GONE
        binding.tvSoftFlagBanner.visibility = View.GONE
        updateBadges(liveState, liveCategory)
        updateLanguageBadge()
        if (selectedSimEngine() == SimEngineOption.OFFLINE_AI) {
            startOfflineAiEngineSession(isHybridFallback = false)
        }
    }

    private fun connectSelectedEngine() {
        val selected = selectedSimEngine()
        if (selected == SimEngineOption.OFFLINE_AI) {
            resetSession()
            return
        }
        val bridgePrefs = BridgeEndpointPrefs(this)
        if (selected == SimEngineOption.AUTO_HYBRID &&
            (!bridgePrefs.isPaired || !NetworkUtils.isNetworkAvailable(this))
        ) {
            resetSession()
            appendJarvis("Auto Hybrid: POCO link unavailable -> routing directly to Offline AI.")
            startOfflineAiEngineSession(isHybridFallback = true)
            return
        }
        if (!bridgePrefs.isPaired) {
            Toast.makeText(this, "Pair POCO Brain in Settings first", Toast.LENGTH_SHORT).show()
            return
        }
        resetSession()

        val engine = RemoteBrainSpeechEngine(
            context = applicationContext,
            callerNumberMasked = "+91xxxxxx0000",
            callerDisplay = "Simulator Caller"
        )
        liveEngine = engine
        val language = configuredLanguage
        val mode = selectedMode()
        val voice = prefs.resolvedVoiceFor(language)
        cachedGreetingText = ScreeningPolicy.greetingText(mode, language)
        val config = ScreeningSessionBootstrap.buildConfig(
            apiKey = "",
            modelId = "",
            ownerName = prefs.ownerName,
            language = language,
            greetingMode = mode,
            voiceName = voice,
            customMissionText = prefs.customMissionText,
            simulatorDiagnostics = true,
            reduceGeminiThinking = prefs.reduceGeminiThinking,
            endSilenceMs = prefs.vadSilenceDurationMs,
            startOfSpeechSensitivity = prefs.vadStartSensitivity,
            prefixPaddingMs = prefs.vadPrefixPaddingMs,
            endOfSpeechSensitivity = prefs.vadEndSensitivity.takeUnless { it == "DEFAULT" },
            halfDuplexGateEnabled = M1Prefs(this).halfDuplexEnabled
        )
        liveEventJob = ScreeningSessionBootstrap.start(
            scope = lifecycleScope,
            engine = engine,
            config = config,
            greetingText = cachedGreetingText
        ) { ev -> handleLiveEvent(ev, engine) }
        appendJarvis("Connecting to POCO Brain (${bridgePrefs.pairedIp}:${bridgePrefs.pairedPort})...")
    }

    private fun startOfflineAiEngineSession(isHybridFallback: Boolean) {
        liveEngine?.close("Switching simulator to Offline AI")
        liveEventJob?.cancel()
        isLiveConnected = false
        simAutoHybridFallbackActive = isHybridFallback
        val mode = selectedMode()
        val language = configuredLanguage
        cachedGreetingText = ScreeningPolicy.greetingText(mode, language)
        val engine = OfflineSpeechEngine(
            modelDir = File(filesDir, "stt_models"),
            promptPcmLoader = { kind, m, lang ->
                OfflineSpeechEngine.loadAssetPromptPcm16kLe(applicationContext, kind, m, lang)
            },
            sttFactory = {
                object : StreamingSttEngine {
                    override val name: String = "SimulatorTextStub"
                    override fun init(modelDir: File) = Unit
                    override fun resetStream() = Unit
                    override fun acceptPcm16k(pcm16Le: ByteArray, length: Int): SttUpdate? = null
                    override fun finalizeUtterance(): String = ""
                    override fun release() = Unit
                }
            },
            customScamKeywords = prefs.userScamKeywords(),
            hasPromptAsset = { kind, m, lang ->
                OfflineSpeechEngine.assetExists(applicationContext, kind, m, lang)
            }
        )
        liveEngine = engine
        val config = ScreeningSessionBootstrap.buildConfig(
            apiKey = "",
            modelId = "",
            ownerName = prefs.ownerName,
            language = language,
            greetingMode = mode,
            voiceName = prefs.resolvedVoiceFor(language),
            customMissionText = prefs.customMissionText,
            halfDuplexGateEnabled = M1Prefs(this).halfDuplexEnabled
        )
        liveEventJob = ScreeningSessionBootstrap.start(
            scope = lifecycleScope,
            engine = engine,
            config = config,
            greetingText = ""
        ) { ev -> handleLiveEvent(ev, engine) }
    }

    private fun handleLiveEvent(ev: EngineEvent, engine: LiveSpeechEngine) {
        if (ev is EngineEvent.JarvisTranscript || ev is EngineEvent.AudioOut || ev is EngineEvent.ToolCall) {
            val sentAt = pendingCallerTurnStartedAtMs
            val reducedThinking = pendingCallerTurnReduceThinking
            if (sentAt != null && reducedThinking != null) {
                val elapsed = SystemClock.elapsedRealtime() - sentAt
                Log.i(TAG, "SIMULATOR_TURN_LATENCY reduceThinkingConfig=$reducedThinking firstResponseChunkMs=$elapsed")
                activeReplyLatencyMs = elapsed
                activeReplyReducedThinking = reducedThinking
                pendingCallerTurnStartedAtMs = null
                pendingCallerTurnReduceThinking = null
            }
        }

        when (ev) {
            EngineEvent.ConnectionRetrying -> {
                isLiveConnected = false
                appendJarvis("Retrying POCO Brain connection...")
            }

            EngineEvent.Connected -> {
                isLiveConnected = true
                val modeLabel = if (engine.isCloudEngine) {
                    "Connected to POCO Brain (text simulator ready)."
                } else if (simAutoHybridFallbackActive) {
                    "Auto Hybrid fallback -> Offline AI active."
                } else {
                    "Offline AI Engine ready (OfflineDialogManager + ScamGuard)."
                }
                appendJarvis(modeLabel)
                if (!cachedGreetingDisplayed) {
                    appendJarvis("Greeting (cached): $cachedGreetingText")
                    cachedGreetingDisplayed = true
                }
                while (pendingLiveTurns.isNotEmpty()) {
                    sendLiveCallerTurn(engine, pendingLiveTurns.removeFirst())
                }
            }

            is EngineEvent.JarvisTranscript -> {
                transcriptDebugStore.append(
                    enabled = prefs.saveTranscriptsForDebug,
                    speaker = "jarvis",
                    text = ev.text,
                    timestampMs = System.currentTimeMillis()
                )
                val id = activeJarvisId ?: (bubbleSeq++).also {
                    activeJarvisId = it
                    activeJarvisText.clear()
                }
                val incoming = ev.text
                if (incoming.isNotEmpty()) {
                    if (activeJarvisText.isNotEmpty() && incoming.startsWith(activeJarvisText.toString())) {
                        activeJarvisText.clear()
                    }
                    activeJarvisText.append(incoming)
                }
                adapter.addOrUpdate(
                    SimBubble(
                        id,
                        fromJarvis = true,
                        text = activeJarvisText.toString(),
                        isPartial = !ev.isFinal,
                        latencyMs = activeReplyLatencyMs,
                        reducedThinking = activeReplyReducedThinking
                    )
                )
                if (ev.isFinal) {
                    activeJarvisId = null
                    activeJarvisText.clear()
                    activeReplyLatencyMs = null
                    activeReplyReducedThinking = null
                }
                binding.rvSimTranscript.scrollToPosition(adapter.itemCount - 1)
            }

            is EngineEvent.ToolCall -> {
                when (ev.name) {
                    "flag_scam" -> {
                        Log.w(
                            TAG,
                            "Engine flag_scam id=${ev.callId} reason=${PhoneNumberMask.maskText(ev.args.optString("reason"))}"
                        )
                        markScamBlocked(null)
                    }

                    "scam_refusal_warn" -> {
                        showScamBanner(ev.args.optString("reason", "Offline Tier-2 scam warning"))
                    }

                    "record_message" -> {
                        appendJarvis("[record_message: ${ev.args.optString("reason")}]")
                    }

                    "switch_mode" -> {
                        val switched = GreetingMode.fromName(ev.args.optString("greetingMode"))
                        Log.i(TAG, "[SIM_EXEC] switch_mode -> $switched")
                        appendJarvis("[Remote switched mode -> ${switched.label}]")
                    }

                    "end_call" -> {
                        Log.i(TAG, "[SIM_EXEC] end_call reason=${ev.args.optString("reason")}")
                        liveState = CallScreeningTransitionTable.apply(liveState, ScreeningEvent.EndCall).next
                        updateBadges(liveState, liveCategory)
                        appendJarvis("[end_call: ${ev.args.optString("reason")}]")
                        isLiveConnected = false
                        engine.close("Remote end_call")
                    }

                }
                val result = org.json.JSONObject().put("ok", true)
                val sent = engine.sendToolResponse(ev.callId, ev.name, result)
                Log.i(TAG, "TOOL_RESPONSE id=${ev.callId} name=${ev.name} sentAt=${System.currentTimeMillis()} result=$result accepted=$sent")
            }

            EngineEvent.Interrupted -> {
                Log.i(TAG, "[SIM_EXEC] Interrupted (silenced by POCO controller)")
                appendJarvis("[Silenced by POCO controller]")
            }

            EngineEvent.TurnComplete -> {
                activeJarvisId?.let { id ->
                    if (activeJarvisText.isNotEmpty()) {
                        adapter.addOrUpdate(
                            SimBubble(
                                id,
                                fromJarvis = true,
                                text = activeJarvisText.toString(),
                                isPartial = false,
                                latencyMs = activeReplyLatencyMs,
                                reducedThinking = activeReplyReducedThinking
                            )
                        )
                    }
                }
                activeJarvisId = null
                activeJarvisText.clear()
                activeReplyLatencyMs = null
                activeReplyReducedThinking = null
                liveState = CallScreeningTransitionTable.apply(liveState, ScreeningEvent.ResponseFinished).next
                updateBadges(liveState, liveCategory)
            }

            is EngineEvent.Error -> {
                isLiveConnected = false
                if (engine.isCloudEngine && selectedSimEngine() == SimEngineOption.AUTO_HYBRID && !simAutoHybridFallbackActive) {
                    appendJarvis("[Cloud error: ${ev.message}] -> Switching to Offline AI...")
                    startOfflineAiEngineSession(isHybridFallback = true)
                } else {
                    appendJarvis("[Error: ${ev.message}]")
                }
            }
            is EngineEvent.Closed -> {
                isLiveConnected = false
                if (engine.isCloudEngine && selectedSimEngine() == SimEngineOption.AUTO_HYBRID && !simAutoHybridFallbackActive) {
                    appendJarvis("[Cloud closed: ${ev.reason}] -> Switching to Offline AI...")
                    startOfflineAiEngineSession(isHybridFallback = true)
                } else {
                    appendJarvis("[Closed: ${ev.reason}]")
                }
            }
            else -> {}
        }
    }

    private fun sendCallerTurn() {
        val text = binding.etSimInput.text.toString().trim()
        if (text.isEmpty()) return
        val isFinal = binding.cbIsFinal.isChecked
        binding.etSimInput.setText("")

        if (isFinal && configuredLanguage == SpeechLanguage.AUTO && !autoLanguageResolved) {
            resolvedLanguage = ScreeningPolicy.detectAutoLanguage(text)
            autoLanguageResolved = true
            updateLanguageBadge()
        }

        val callerId = activePartialCallerId ?: (bubbleSeq++).also { activePartialCallerId = it }
        adapter.addOrUpdate(SimBubble(callerId, fromJarvis = false, text = text, isPartial = !isFinal))
        if (isFinal) activePartialCallerId = null
        binding.rvSimTranscript.scrollToPosition(adapter.itemCount - 1)

        val activeSimOption = selectedSimEngine()
        if (activeSimOption != SimEngineOption.SCRIPTED) {
            if (activeSimOption == SimEngineOption.AUTO_HYBRID && liveEngine == null) {
                pendingLiveTurns.addLast(text)
                connectSelectedEngine()
                return
            }
            val currentEngine = liveEngine
            if (currentEngine != null) {
                val scam = liveScamGuard.evaluate(text, isFinal, selectedMode())
                liveCategory = if (scam.tier != ScamGuard.Tier.NONE) {
                    CallCategory.SCAM
                } else {
                    LiveCallCategoryClassifier.classify(text).takeIf { it != CallCategory.UNKNOWN } ?: liveCategory
                }
                updateBadges(liveState, liveCategory)
                if (currentEngine.isCloudEngine && scam.action == ScamGuard.Action.CONFIRM_SCAM_HANGUP) {
                    markScamBlocked(scam.matchedRule)
                    currentEngine.close("Scam blocked")
                    return
                }
                applyScamResult(scam)
                if (isFinal && (!currentEngine.isCloudEngine || scam.action != ScamGuard.Action.PAUSE_AND_WARN)) {
                    liveState = CallScreeningTransitionTable.apply(liveState, ScreeningEvent.UtteranceCaptured).next
                    updateBadges(liveState, liveCategory)
                    if (isLiveConnected) {
                        sendLiveCallerTurn(currentEngine, text)
                    } else {
                        pendingLiveTurns.addLast(text)
                    }
                }
                return
            }
        }
        run {
            val res = offlineSim.processCallerTurn(text, isFinal = isFinal)
            liveState = res.state
            liveCategory = res.category
            applyScamResult(res.scamResult)
            updateBadges(liveState, liveCategory)
            res.jarvisReply?.let { appendJarvis(it) }
        }
    }

    private fun applyScamResult(res: ScamGuard.DetectionResult) {
        when (res.action) {
            ScamGuard.Action.PAUSE_AND_WARN -> {
                binding.bannerScamAlert.visibility = View.VISIBLE
                binding.tvScamBannerText.text = ScamBannerText.forRule(res.matchedRule)
            }

            ScamGuard.Action.CONFIRM_SCAM_HANGUP -> {
                binding.bannerScamAlert.visibility = View.VISIBLE
                binding.tvScamBannerText.text = ScamBannerText.forRule(res.matchedRule)
            }

            ScamGuard.Action.SOFT_FLAG -> {
                binding.tvSoftFlagBanner.visibility = View.VISIBLE
                binding.tvSoftFlagBanner.text = ScamBannerText.forRule(res.matchedRule)
            }

            ScamGuard.Action.NONE -> {}
        }
    }

    private fun runTwentyScenarios() {
        adapter.clear()
        var passed = 0
        for (sc in ScriptedCallSimulator.TWENTY_SCENARIOS) {
            val sim = ScriptedCallSimulator(sc.mode)
            sim.startFromRinging()
            val out = sim.processCallerTurn(sc.callerLine, isFinal = true)
            val ok = out.category == sc.expectedCategory
            if (ok) passed++
            appendJarvis("#${sc.id} [${if (ok) "PASS" else "FAIL"}] expected=${sc.expectedCategory.displayLabel} got=${out.category.displayLabel}: \"${sc.callerLine}\"")
        }
        Toast.makeText(this, "20 Scenarios: $passed / 20 passed", Toast.LENGTH_LONG).show()
    }

    private fun appendJarvis(text: String) {
        adapter.addOrUpdate(SimBubble(bubbleSeq++, fromJarvis = true, text = text, isPartial = false))
        binding.rvSimTranscript.scrollToPosition(adapter.itemCount - 1)
    }

    private fun showScamBanner(msg: String) {
        binding.bannerScamAlert.visibility = View.VISIBLE
        binding.tvScamBannerText.text = msg
    }

    private fun markScamBlocked(ruleId: String?) {
        val result = ScamBlockStateReducer.apply(liveState)
        liveState = result.state
        liveCategory = result.category
        Log.w(TAG, "ScamGuard blocked simulator call rule=$ruleId")
        showScamBanner(ScamBannerText.forRule(ruleId))
        updateBadges(liveState, liveCategory)
    }

    private fun updateBadges(state: CallScreeningState, category: CallCategory) {
        binding.tvSimStateBadge.text = state.label
        binding.tvSimCategoryBadge.text = category.displayLabel
    }

    private fun updateLanguageBadge() {
        val source = if (configuredLanguage == SpeechLanguage.AUTO) {
            if (autoLanguageResolved) "Auto" else "Auto; waiting for caller"
        } else {
            "forced"
        }
        binding.tvSimLanguageBadge.text = "Language: ${resolvedLanguage.label} ($source)"
    }

    private fun sendLiveCallerTurn(engine: LiveSpeechEngine, text: String) {
        pendingCallerTurnStartedAtMs = SystemClock.elapsedRealtime()
        pendingCallerTurnReduceThinking = false
        transcriptDebugStore.append(
            enabled = prefs.saveTranscriptsForDebug,
            speaker = "caller",
            text = text,
            timestampMs = System.currentTimeMillis()
        )
        Log.i(
            TAG,
            "SIMULATOR_CALLER_TURN_SENT reduceThinkingConfig=$pendingCallerTurnReduceThinking"
        )
        engine.sendText(text)
    }

    companion object {
        private const val TAG = "JarvisGeminiLive"
    }

    override fun onDestroy() {
        liveEngine?.close("Activity destroyed")
        super.onDestroy()
    }
}
