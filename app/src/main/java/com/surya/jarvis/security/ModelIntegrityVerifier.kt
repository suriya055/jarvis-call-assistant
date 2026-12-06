package com.surya.jarvis.security

import java.io.File
import java.security.MessageDigest

/**
 * Verifies SHA-256 checksums for all required files inside an offline STT model directory
 * before any native engine loads the graph/weights from app storage.
 */
object ModelIntegrityVerifier {

    data class VerificationResult(
        val ok: Boolean,
        val failureReason: String? = null,
        val verifiedFiles: Int = 0
    )

    fun verify(
        modelDir: File,
        expectedSha256ByRelPath: Map<String, String>
    ): VerificationResult {
        if (!modelDir.exists() || !modelDir.isDirectory) {
            return VerificationResult(false, "Model directory missing: ${modelDir.name}")
        }
        if (expectedSha256ByRelPath.isEmpty()) {
            return VerificationResult(false, "Checksum manifest is empty")
        }

        val canonicalBase = modelDir.canonicalPath
        var verified = 0
        for ((relPath, expectedHex) in expectedSha256ByRelPath) {
            val normalizedExpected = expectedHex.trim().lowercase()
            if (normalizedExpected.length != 64 || normalizedExpected.any { it !in '0'..'9' && it !in 'a'..'f' }) {
                return VerificationResult(false, "Invalid SHA-256 manifest entry for $relPath")
            }
            val target = File(modelDir, relPath)
            val canonicalTarget = target.canonicalPath
            if (!canonicalTarget.startsWith(canonicalBase + File.separator)) {
                return VerificationResult(false, "Path traversal blocked for $relPath")
            }
            if (!target.exists() || !target.isFile) {
                return VerificationResult(false, "Missing model file: $relPath")
            }
            val actualHex = sha256Hex(target)
            if (actualHex != normalizedExpected) {
                return VerificationResult(
                    false,
                    "Checksum mismatch for $relPath (expected=${normalizedExpected.take(12)}…, actual=${actualHex.take(12)}…)"
                )
            }
            verified++
        }
        return VerificationResult(true, null, verified)
    }

    fun sha256Hex(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(16 * 1024)
        file.inputStream().use { input ->
            while (true) {
                val read = input.read(buffer)
                if (read <= 0) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}
