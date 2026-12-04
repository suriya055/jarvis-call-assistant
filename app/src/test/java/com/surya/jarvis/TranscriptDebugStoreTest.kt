package com.surya.jarvis

import com.surya.jarvis.security.TranscriptDebugStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.json.JSONObject
import java.io.File
import java.nio.file.Files

class TranscriptDebugStoreTest {

    @Test
    fun transcriptCaptureIsOptInAndDeleteAllClearsThePrivateStore() {
        val directory = Files.createTempDirectory("jarvis-transcript-test").toFile()
        try {
            val store = TranscriptDebugStore(File(directory, "debug-transcripts.log"))
            assertFalse(store.append(enabled = false, speaker = "caller", text = "sample", timestampMs = 10L))
            assertFalse(store.file.exists())

            assertTrue(store.append(enabled = true, speaker = "caller", text = "sample", timestampMs = 10L))
            assertTrue(store.file.exists())
            val saved = JSONObject(store.file.readText().trim())
            assertEquals(10L, saved.getLong("timestampMs"))
            assertEquals("caller", saved.getString("speaker"))
            assertEquals("sample", saved.getString("text"))

            store.clear()
            assertFalse(store.file.exists())
        } finally {
            directory.deleteRecursively()
        }
    }
}
