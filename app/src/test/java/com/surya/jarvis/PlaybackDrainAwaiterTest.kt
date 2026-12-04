package com.surya.jarvis

import com.surya.jarvis.audio.PlaybackDrainAwaiter
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaybackDrainAwaiterTest {

    @Test
    fun returnsTrueWhenPlaybackDrains() = runBlocking {
        val drained = CompletableDeferred<Unit>()
        drained.complete(Unit)

        assertTrue(PlaybackDrainAwaiter.await(drained, timeoutMs = 4_000L))
    }

    @Test
    fun returnsFalseWhenTheConfiguredSafetyTimeoutExpires() = runBlocking {
        assertFalse(
            PlaybackDrainAwaiter.await(
                CompletableDeferred(),
                timeoutMs = 10L
            )
        )
    }
}
