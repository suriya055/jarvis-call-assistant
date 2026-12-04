package com.surya.jarvis.ui

import org.junit.Assert.assertEquals
import org.junit.Test

class SimulatorTranscriptAdapterTest {

    @Test
    fun blankBubblesAreIgnored() {
        val adapter = SimulatorTranscriptAdapter()

        adapter.addOrUpdate(SimBubble(id = 1L, fromJarvis = false, text = ""))
        adapter.addOrUpdate(SimBubble(id = 2L, fromJarvis = false, text = " \t\n "))

        assertEquals(0, adapter.itemCount)
    }
}
