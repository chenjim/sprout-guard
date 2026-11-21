package com.tjz.padguard.security

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TotpWebExporterTest {

    @Test
    fun encryptAndDecryptRoundTrip_succeedsWithCorrectPinAndRejectsWrongPin() {
        val secret = "ABCD2345EFGH6789"
        val pin = "123456"
        val payload = TotpWebExporter.encryptSecretWithPin(secret, pin, "00112233445566778899aabbccddeeff")

        assertEquals(secret, TotpWebExporter.decryptSecretWithPin(payload, pin))
        assertNull(TotpWebExporter.decryptSecretWithPin(payload, "654321"))
        assertNull(TotpWebExporter.decryptSecretWithPin(payload, "12345"))
    }

    @Test
    fun buildStandaloneHtml_embedsVersionAndNeverLeaksPlaintextSecret() {
        val secret = "ZXCV9876QWER4321"
        val html = TotpWebExporter.buildStandaloneHtml(
            secret = secret,
            parentPin = "246810",
            appVersionName = "3.8.0",
            exportedDate = "2026-11-21"
        )

        assertFalse("Plaintext secret must never appear in exported HTML", html.contains(secret))
        assertTrue(html.contains("v3.8.0"))
        assertTrue(html.contains("2026-11-21"))
        assertFalse(html.contains("__SALT_HEX__"))
        assertFalse(html.contains("__CIPHER_HEX__"))
        assertFalse(html.contains("__MAC_HEX__"))
    }
}
