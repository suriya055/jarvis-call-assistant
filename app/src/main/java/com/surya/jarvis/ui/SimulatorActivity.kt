package com.surya.jarvis.ui

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.view.View
import android.widget.ArrayAdapter
import android.widget.Toast
import android.util.Log
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.surya.jarvis.call.CallScreeningState
import com.surya.jarvis.call.CallScreeningTransitionTable
import com.surya.jarvis.call.ScamBlockStateReducer
import com.surya.jarvis.call.ScreeningPolicy
import com.surya.jarvis.call.ScreeningSessionBootstrap
import com.surya.jarvis.call.ScreeningEvent
import com.surya.jarvis.call.LiveCallCategoryClassifier
import com.surya.jarvis.call.PhoneNumberMask
import com.surya.jarvis.cloud.CallCategory
import com.surya.jarvis.cloud.EngineEvent
import com.surya.jarvis.cloud.GeminiLiveEngine
import com.surya.jarvis.cloud.GreetingMode
import com.surya.jarvis.cloud.ScriptedCallSimulator
import com.surya.jarvis.cloud.SpeechLanguage
import com.surya.jarvis.data.M1Prefs
import com.surya.jarvis.databinding.ActivitySimulatorBinding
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

    private var offlineSim = ScriptedCallSimulator()
    private var liveEngine: GeminiLiveEngine? = null
    private var liveEventJob: Job? = null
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

        binding.etSimApiKey.setText(prefs.geminiApiKey)
        binding.etSimModelId.setText(prefs.geminiModelId)

        binding.cbUseLiveGemini.setOnCheckedChangeListener { _, checked ->
            binding.layoutGeminiConfig.visibility = if (checked) View.VISIBLE else View.GONE
        }

        binding.btnSimConnect.setOnClickListener { connectLiveGemini() }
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

    private fun resetSession() {
        liveEngine?.close("Reset")
        liveEventJob?.cancel()
        liveEventJob = null
        liveEngine = null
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
    }

    private fun connectLiveGemini() {
        val key = binding.etSimApiKey.text.toString().trim()
        val model = binding.etSimModelId.text.toString().trim().ifBlank { KeystorePrefs.DEFAULT_GEMINI_LIVE_MODEL }
        if (key.isEmpty()) {
            Toast.makeText(this, "Enter Gemini API key", Toast.LENGTH_SHORT).show()
            return
        }
        prefs.geminiApiKey = key
        prefs.geminiModelId = model
        resetSession()

        val engine = GeminiLiveEngine()
        liveEngine = engine
        val language = configuredLanguage
        val mode = selectedMode()
        val voice = prefs.resolvedVoiceFor(language)
        cachedGreetingText = ScreeningPolicy.greetingText(mode, language)
        val config = ScreeningSessionBootstrap.buildConfig(
            apiKey = key,
            modelId = model,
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
        appendJarvis("Connecting to Gemini Live ($model)...")
    }

    private fun handleLiveEvent(ev: EngineEvent, engine: GeminiLiveEngine) {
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
                appendJarvis("Retrying Gemini with default thinking settings...")
            }

            EngineEvent.Connected -> {
                isLiveConnected = true
                appendJarvis("Connected to Gemini Live (text simulator ready).")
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
                            "Gemini flag_scam id=${ev.callId} reason=${PhoneNumberMask.maskText(ev.args.optString("reason"))}"
                        )
                        markScamBlocked(null)
                    }

                    "end_call" -> {
                        liveState = CallScreeningTransitionTable.apply(liveState, ScreeningEvent.EndCall).next
                        updateBadges(liveState, liveCategory)
                        appendJarvis("[end_call: ${ev.args.optString("reason")}]")
                    }

                }
                val result = org.json.JSONObject().put("ok", true)
                val sent = engine.sendToolResponse(ev.callId, ev.name, result)
                Log.i(TAG, "TOOL_RESPONSE id=${ev.callId} name=${ev.name} sentAt=${System.currentTimeMillis()} result=$result accepted=$sent")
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
                appendJarvis("[Error: ${ev.message}]")
            }
            is EngineEvent.Closed -> {
                isLiveConnected = false
                appendJarvis("[Closed: ${ev.reason}]")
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

        if (binding.cbUseLiveGemini.isChecked && liveEngine != null) {
            val scam = liveScamGuard.evaluate(text, isFinal, selectedMode())
            liveCategory = if (scam.tier != ScamGuard.Tier.NONE) {
                CallCategory.SCAM
            } else {
                LiveCallCategoryClassifier.classify(text).takeIf { it != CallCategory.UNKNOWN } ?: liveCategory
            }
            updateBadges(liveState, liveCategory)
            if (scam.action == ScamGuard.Action.CONFIRM_SCAM_HANGUP) {
                markScamBlocked(scam.matchedRule)
                liveEngine?.close("Scam blocked")
                return
            }
            applyScamResult(scam)
            if (isFinal && scam.action != ScamGuard.Action.PAUSE_AND_WARN) {
                liveState = CallScreeningTransitionTable.apply(liveState, ScreeningEvent.UtteranceCaptured).next
                updateBadges(liveState, liveCategory)
                if (isLiveConnected) {
                    liveEngine?.let { sendLiveCallerTurn(it, text) }
                } else {
                    pendingLiveTurns.addLast(text)
                }
            }
        } else {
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

    private fun sendLiveCallerTurn(engine: GeminiLiveEngine, text: String) {
        pendingCallerTurnStartedAtMs = SystemClock.elapsedRealtime()
        pendingCallerTurnReduceThinking = engine.isThinkingConfigActive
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
