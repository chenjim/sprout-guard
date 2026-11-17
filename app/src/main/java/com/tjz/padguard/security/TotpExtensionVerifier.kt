package com.tjz.padguard.security

import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

object TotpExtensionVerifier {

    val SUPPORTED_TIERS_MINUTES = listOf(10, 20, 30)
    private const val STEP_SECONDS = 300L
    private const val ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"

    fun generateRandomSecret(length: Int = 16): String {
        val rng = SecureRandom()
        return buildString(length) {
            repeat(length) {
                append(ALPHABET[rng.nextInt(ALPHABET.length)])
            }
        }
    }

    fun generateSaltHex(): String {
        val bytes = ByteArray(16)
        SecureRandom().nextBytes(bytes)
        return bytes.joinToString("") { "%02x".format(it) }
    }

    fun hashPin(pin: String, saltHex: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val payload = "$saltHex:${pin.trim()}".toByteArray(StandardCharsets.UTF_8)
        return digest.digest(payload).joinToString("") { "%02x".format(it) }
    }

    fun generateCode(secret: String, minutesTier: Int, nowEpochSec: Long): String {
        val step = nowEpochSec / STEP_SECONDS
        return computeCodeForStep(secret, minutesTier, step)
    }

    fun verifyCode(
        secret: String,
        inputCode: String,
        nowEpochSec: Long,
        consumedTokens: Set<String>
    ): Pair<Int, String>? {
        val normalizedInput = inputCode.trim()
        if (normalizedInput.length != 6 || normalizedInput.any { !it.isDigit() }) return null
        val normalizedSecret = secret.trim().uppercase()
        if (normalizedSecret.isEmpty()) return null

        val currentStep = nowEpochSec / STEP_SECONDS
        for (offset in listOf(0L, -1L, 1L)) {
            val step = currentStep + offset
            for (tier in SUPPORTED_TIERS_MINUTES) {
                val expected = computeCodeForStep(normalizedSecret, tier, step)
                if (constantTimeEquals(expected, normalizedInput)) {
                    val replayToken = "$step:$tier:$expected"
                    if (replayToken in consumedTokens) {
                        return null
                    }
                    return tier to replayToken
                }
            }
        }
        return null
    }

    internal fun computeCodeForStep(secret: String, minutesTier: Int, step: Long): String {
        val cleanSecret = secret.trim().uppercase()
        val mac = Mac.getInstance("HmacSHA1")
        mac.init(SecretKeySpec(cleanSecret.toByteArray(StandardCharsets.UTF_8), "HmacSHA1"))
        val msg = "$step:$minutesTier".toByteArray(StandardCharsets.UTF_8)
        val hash = mac.doFinal(msg)
        val offset = hash[hash.size - 1].toInt() and 0x0F
        val binary = ((hash[offset].toInt() and 0x7F) shl 24) or
            ((hash[offset + 1].toInt() and 0xFF) shl 16) or
            ((hash[offset + 2].toInt() and 0xFF) shl 8) or
            (hash[offset + 3].toInt() and 0xFF)
        val otp = binary % 1_000_000
        return "%06d".format(otp)
    }

    private fun constantTimeEquals(a: String, b: String): Boolean {
        if (a.length != b.length) return false
        var diff = 0
        for (i in a.indices) {
            diff = diff or (a[i].code xor b[i].code)
        }
        return diff == 0
    }
}
