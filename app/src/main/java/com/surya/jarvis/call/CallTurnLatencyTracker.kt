package com.surya.jarvis.call

class CallTurnLatencyTracker {

    data class Snapshot(
        val turn: Int,
        val vadEndMs: Long?,
        val lastForwardedFrameMs: Long?,
        val firstServerMessageType: String?,
        val firstServerMessageMs: Long?,
        val firstToolCallName: String?,
        val firstToolCallMs: Long?,
        val firstAudioMs: Long?,
        val firstServerMessageByType: Map<String, Long>,
        val inputTranscriptionEndMs: Long?,
        val audioQueueSizeBytes: Long?,
        val lastAudioFrameSentMs: Long?
    )

    private var turnNumber = 0
    private var vadEndMs: Long? = null
    private var lastForwardedFrameMs: Long? = null
    private var firstServerMessageType: String? = null
    private var firstServerMessageMs: Long? = null
    private var firstToolCallName: String? = null
    private var firstToolCallMs: Long? = null
    private var firstAudioMs: Long? = null
    private val firstServerMessageByType = LinkedHashMap<String, Long>()
    private var inputTranscriptionEndMs: Long? = null
    private var audioQueueSizeBytes: Long? = null
    private var lastAudioFrameSentMs: Long? = null

    @Synchronized
    fun beginTurn() {
        turnNumber++
        vadEndMs = null
        lastForwardedFrameMs = null
        firstServerMessageType = null
        firstServerMessageMs = null
        firstToolCallName = null
        firstToolCallMs = null
        firstAudioMs = null
        firstServerMessageByType.clear()
        inputTranscriptionEndMs = null
        audioQueueSizeBytes = null
        lastAudioFrameSentMs = null
    }

    @Synchronized
    fun markForwardedFrame(atMs: Long) {
        lastForwardedFrameMs = atMs
    }

    @Synchronized
    fun markVadEnd(atMs: Long) {
        vadEndMs = atMs
    }

    @Synchronized
    fun markServerMessage(type: String, atMs: Long) {
        firstServerMessageByType.putIfAbsent(type, atMs)
        if (firstServerMessageType == null) {
            firstServerMessageType = type
            firstServerMessageMs = atMs
        }
    }

    @Synchronized
    fun markInputTranscriptionEnd(atMs: Long) {
        inputTranscriptionEndMs = atMs
    }

    @Synchronized
    fun markAudioSendStats(queueSizeBytes: Long, lastFrameSentMs: Long?) {
        audioQueueSizeBytes = queueSizeBytes
        lastAudioFrameSentMs = lastFrameSentMs
    }

    @Synchronized
    fun markToolCall(name: String, atMs: Long) {
        if (firstToolCallName == null) {
            firstToolCallName = name
            firstToolCallMs = atMs
        }
    }

    @Synchronized
    fun markAudio(atMs: Long) {
        if (firstAudioMs == null) firstAudioMs = atMs
    }

    @Synchronized
    fun snapshot(): Snapshot = Snapshot(
        turn = turnNumber,
        vadEndMs = vadEndMs,
        lastForwardedFrameMs = lastForwardedFrameMs,
        firstServerMessageType = firstServerMessageType,
        firstServerMessageMs = firstServerMessageMs,
        firstToolCallName = firstToolCallName,
        firstToolCallMs = firstToolCallMs,
        firstAudioMs = firstAudioMs,
        firstServerMessageByType = firstServerMessageByType.toMap(),
        inputTranscriptionEndMs = inputTranscriptionEndMs,
        audioQueueSizeBytes = audioQueueSizeBytes,
        lastAudioFrameSentMs = lastAudioFrameSentMs
    )
}
