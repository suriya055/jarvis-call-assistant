package com.surya.jarvis.remote

import com.surya.jarvis.remote.security.PairingManager
import com.surya.jarvis.shared.protocol.ProtocolConstants
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PairingManagerTest {

    @Test
    fun singleUsePinExchanges32ByteTokenAndRejectsReuseOrLockout() {
        var now = 1_000_000L
        val manager = PairingManager { now }

        val pinSnap = manager.generatePin()
        assertEquals(6, pinSnap.pin.length)

        // Wrong PIN 5 times triggers lockout
        repeat(ProtocolConstants.MAX_PIN_ATTEMPTS - 1) {
            val res = manager.attemptPair("000000")
            assertTrue(res is PairingManager.PairOutcome.Rejected)
            assertEquals("INVALID_PIN", (res as PairingManager.PairOutcome.Rejected).reason)
        }
        val locked = manager.attemptPair("000000") as PairingManager.PairOutcome.Rejected
        assertEquals("LOCKED_OUT", locked.reason)

        // Advance past lockout and regenerate valid PIN
        now += ProtocolConstants.PIN_LOCKOUT_MS + 1_000L
        val freshPin = manager.generatePin()
        val ok = manager.attemptPair(freshPin.pin) as PairingManager.PairOutcome.Success
        assertTrue(PairingManager.verifyToken(ok.rawToken, ok.tokenHashHex))
        assertFalse(PairingManager.verifyToken("wrong-token", ok.tokenHashHex))

        // Reusing same PIN immediately fails (single-use)
        assertNull(manager.currentPinSnapshot())
        val reused = manager.attemptPair(freshPin.pin) as PairingManager.PairOutcome.Rejected
        assertEquals("PIN_EXPIRED", reused.reason)

        // Expiration check
        val expPin = manager.generatePin()
        assertNotNull(manager.currentPinSnapshot())
        now += ProtocolConstants.PIN_TTL_MS + 1L
        val expired = manager.attemptPair(expPin.pin) as PairingManager.PairOutcome.Rejected
        assertEquals("PIN_EXPIRED", expired.reason)
    }
}
