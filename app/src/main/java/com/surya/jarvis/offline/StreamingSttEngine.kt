package com.surya.jarvis.offline

import java.io.File

/**
 * Engine-agnostic contract for offline streaming speech-to-text on 16 kHz mono PCM16 frames.
 */
interface StreamingSttEngine {
    val name: String

    fun init(modelDir: File)
    fun resetStream()

    /**
     * Feeds 16 kHz mono PCM16 little-endian audio bytes and returns any updated partial or endpoint text.
     */
    fun acceptPcm16k(pcm16Le: ByteArray, length: Int = pcm16Le.size): SttUpdate?

    fun finalizeUtterance(): String
    fun release()
}

data class SttUpdate(
    val text: String,
    val isEndpoint: Boolean
)
