package com.tjz.padguard.security

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TotpWebExporterTest {

    @Test
    fun encryptAndDecryptRoundTrip_succeedsWithCorrectPassphraseAndRejectsWrongOne() {
        val secret = "ABCD2345EFGH6789"
        val passphrase = "ExportPass2026Ab"
        val payload = TotpWebExporter.encryptSecretWithPassphrase(
            secret = secret,
            passphrase = passphrase,
            saltHex = "00112233445566778899aabbccddeeff",
            iterations = 20_000
        )

        assertEquals(secret, TotpWebExporter.decryptSecretWithPassphrase(payload, passphrase))
        assertNull(TotpWebExporter.decryptSecretWithPassphrase(payload, "WrongPass2026Ab"))
        assertNull(TotpWebExporter.decryptSecretWithPassphrase(payload, "12345"))
    }

    @Test
    fun buildStandaloneHtml_embedsVersionAndNeverLeaksPlaintextSecret() {
        val secret = "ZXCV9876QWER4321"
        val pass = "ExportSafe2026Xy"
        val html = TotpWebExporter.buildStandaloneHtml(
            secret = secret,
            exportPassphrase = pass,
            appVersionName = "3.26.1",
            exportedDate = "2026-11-22",
            iterations = 20_000
        )

        assertFalse("Plaintext secret must never appear in exported HTML", html.contains(secret))
        assertFalse("Export passphrase must never appear in exported HTML", html.contains(pass))
        assertTrue(html.contains("v3.26.1"))
        assertTrue(html.contains("2026-11-22"))
        assertTrue(html.contains("maxlength=\"32\""))
        assertFalse(html.contains("__SALT_HEX__"))
        assertFalse(html.contains("__CIPHER_HEX__"))
        assertFalse(html.contains("__MAC_HEX__"))
    }
}
