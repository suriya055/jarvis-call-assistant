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
        val firstAudioMs: Long?
    )

    private var turnNumber = 0
    private var vadEndMs: Long? = null
    private var lastForwardedFrameMs: Long? = null
    private var firstServerMessageType: String? = null
    private var firstServerMessageMs: Long? = null
    private var firstToolCallName: String? = null
    private var firstToolCallMs: Long? = null
    private var firstAudioMs: Long? = null

    fun beginTurn() {
        turnNumber++
        vadEndMs = null
        lastForwardedFrameMs = null
        firstServerMessageType = null
        firstServerMessageMs = null
        firstToolCallName = null
        firstToolCallMs = null
        firstAudioMs = null
    }

    fun markForwardedFrame(atMs: Long) {
        lastForwardedFrameMs = atMs
    }

    fun markVadEnd(atMs: Long) {
        vadEndMs = atMs
    }

    fun markServerMessage(type: String, atMs: Long) {
        if (firstServerMessageType == null) {
            firstServerMessageType = type
            firstServerMessageMs = atMs
        }
    }

    fun markToolCall(name: String, atMs: Long) {
        if (firstToolCallName == null) {
            firstToolCallName = name
            firstToolCallMs = atMs
        }
    }

    fun markAudio(atMs: Long) {
        if (firstAudioMs == null) firstAudioMs = atMs
    }

    fun snapshot(): Snapshot = Snapshot(
        turn = turnNumber,
        vadEndMs = vadEndMs,
        lastForwardedFrameMs = lastForwardedFrameMs,
        firstServerMessageType = firstServerMessageType,
        firstServerMessageMs = firstServerMessageMs,
        firstToolCallName = firstToolCallName,
        firstToolCallMs = firstToolCallMs,
        firstAudioMs = firstAudioMs
    )
}
