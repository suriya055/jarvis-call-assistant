package com.surya.jarvis.audio

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull

object PlaybackDrainAwaiter {
    suspend fun await(drained: CompletableDeferred<Unit>, timeoutMs: Long): Boolean =
        withTimeoutOrNull(timeoutMs) {
            drained.await()
            true
        } ?: false
}
