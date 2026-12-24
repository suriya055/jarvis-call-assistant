package com.surya.jarvis.shared.protocol

object ProtocolConstants {
    const val PROTOCOL_VERSION = 1
    const val DEFAULT_BRIDGE_PORT = 18473
    const val NSD_SERVICE_TYPE = "_jarvis-brain._tcp."

    const val SAMPLE_RATE_HZ = 16_000
    const val FRAME_DURATION_MS = 20
    const val AUDIO_FRAME_SAMPLES = 320
    const val AUDIO_FRAME_PCM_BYTES = 640
    const val AUDIO_HEADER_BYTES = 16
    const val AUDIO_PACKET_BYTES = 656

    const val AUDIO_QUEUE_CAPACITY_FRAMES = 25
    const val DOWNLINK_QUEUE_CAPACITY_FRAMES = 512

    const val PING_INTERVAL_MS = 15_000L
    const val PONG_TIMEOUT_MS = 5_000L
    const val COLD_CONNECT_TIMEOUT_MS = 2_500L
    const val BRAIN_READY_TIMEOUT_MS = 6_000L
    const val AUTH_HANDSHAKE_TIMEOUT_MS = 3_000L

    const val PIN_TTL_MS = 120_000L
    const val MAX_PIN_ATTEMPTS = 5
    const val PIN_LOCKOUT_MS = 60_000L
    const val AUTH_TOKEN_BYTES = 32

    const val WS_CLOSE_POLICY_VIOLATION = 1008
    const val WS_CLOSE_REPLACED = 4001
}
