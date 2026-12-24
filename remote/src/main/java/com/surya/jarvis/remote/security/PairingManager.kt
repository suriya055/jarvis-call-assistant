package com.surya.jarvis.remote.security

import com.surya.jarvis.shared.protocol.ProtocolConstants
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64

/**
 * Manages single-use 6-digit pairing PINs and constant-time validation of 32-byte shared tokens.
 */
class PairingManager(
    private val nowMs: () -> Long = { System.currentTimeMillis() }
) {
    sealed class PairOutcome {
        data class Success(
            val rawToken: String,
            val tokenHashHex: String
        ) : PairOutcome()

        data class Rejected(
            val reason: String,
            val retryAfterMs: Long = 0L
        ) : PairOutcome()
    }

    data class PinSnapshot(
        val pin: String,
        val expiresAtMs: Long
    )

    private val random = SecureRandom()
    private val lock = Any()
    private var activePin: String? = null
    private var pinExpiresAtMs: Long = 0L
    private var failedAttempts: Int = 0
    private var lockedUntilMs: Long = 0L

    fun currentPinSnapshot(): PinSnapshot? = synchronized(lock) {
        val p = activePin ?: return@synchronized null
        if (nowMs() >= pinExpiresAtMs) {
            activePin = null
            return@synchronized null
        }
        PinSnapshot(p, pinExpiresAtMs)
    }

    fun generatePin(): PinSnapshot = synchronized(lock) {
        val code = random.nextInt(900_000) + 100_000
        val pinStr = code.toString()
        val exp = nowMs() + ProtocolConstants.PIN_TTL_MS
        activePin = pinStr
        pinExpiresAtMs = exp
        failedAttempts = 0
        lockedUntilMs = 0L
        PinSnapshot(pinStr, exp)
    }

    fun clearPin() = synchronized(lock) {
        activePin = null
        pinExpiresAtMs = 0L
    }

    fun attemptPair(submittedPin: String): PairOutcome = synchronized(lock) {
        val ts = nowMs()
        if (ts < lockedUntilMs) {
            return@synchronized PairOutcome.Rejected("LOCKED_OUT", lockedUntilMs - ts)
        }
        val expected = activePin
        if (expected == null || ts >= pinExpiresAtMs) {
            activePin = null
            return@synchronized PairOutcome.Rejected("PIN_EXPIRED")
        }

        val clean = submittedPin.trim()
        val matches = clean.length == expected.length &&
            MessageDigest.isEqual(clean.toByteArray(Charsets.UTF_8), expected.toByteArray(Charsets.UTF_8))

        if (!matches) {
            failedAttempts++
            if (failedAttempts >= ProtocolConstants.MAX_PIN_ATTEMPTS) {
                lockedUntilMs = ts + ProtocolConstants.PIN_LOCKOUT_MS
                activePin = null
                return@synchronized PairOutcome.Rejected("LOCKED_OUT", ProtocolConstants.PIN_LOCKOUT_MS)
            }
            return@synchronized PairOutcome.Rejected("INVALID_PIN")
        }

        // Valid single-use PIN consumed immediately
        activePin = null
        pinExpiresAtMs = 0L
        failedAttempts = 0

        val rawBytes = ByteArray(ProtocolConstants.AUTH_TOKEN_BYTES)
        random.nextBytes(rawBytes)
        val rawToken = Base64.getUrlEncoder().withoutPadding().encodeToString(rawBytes)
        return@synchronized PairOutcome.Success(
            rawToken = rawToken,
            tokenHashHex = sha256Hex(rawToken)
        )
    }

    companion object {
        fun sha256Hex(token: String): String {
            val digest = MessageDigest.getInstance("SHA-256").digest(token.trim().toByteArray(Charsets.UTF_8))
            return digest.joinToString("") { "%02x".format(it) }
        }

        fun verifyToken(presentedToken: String, expectedTokenHashHex: String): Boolean {
            if (presentedToken.isBlank() || expectedTokenHashHex.isBlank()) return false
            val actualHash = sha256Hex(presentedToken)
            return MessageDigest.isEqual(
                actualHash.toByteArray(Charsets.UTF_8),
                expectedTokenHashHex.trim().lowercase().toByteArray(Charsets.UTF_8)
            )
        }
    }
}
