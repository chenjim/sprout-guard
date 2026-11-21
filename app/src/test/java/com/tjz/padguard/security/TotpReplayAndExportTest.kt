package com.tjz.padguard.security

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TotpReplayAndExportTest {

    @Test
    fun replayLedgerWithOver65HistoricalEntriesNeverEvictsActiveWindowToken() {
        val secret = "JBSWY3DPEHPK3PXP"
        val nowEpochSec = 1_795_320_000L
        val currentStep = nowEpochSec / TotpExtensionVerifier.STEP_SECONDS

        val ledger = TotpExtensionVerifier.ReplayLedger()
        // 先插入 70 条较早时间步的已过期消费记录（旧版满 64 条无序删 first() 会误删刚消费的有效令牌）
        for (i in 1..70) {
            val oldStep = currentStep - 5L - i
            ledger.insertRawTokenForTest("$oldStep:15:123456")
        }

        val codeBonus15 = TotpExtensionVerifier.generateCodeForAction(
            secret = secret,
            action = TotpAction.AppBonus(15),
            nowEpochSec = nowEpochSec
        )
        val codeSleepBypass = TotpExtensionVerifier.generateCodeForAction(
            secret = secret,
            action = TotpAction.BypassSleepOnce,
            nowEpochSec = nowEpochSec
        )

        // 当前时间步依次消费 2 个合法口令
        val firstAction = ledger.verifyAndConsume(secret, codeBonus15, nowEpochSec)
        val secondAction = ledger.verifyAndConsume(secret, codeSleepBypass, nowEpochSec)
        assertEquals(TotpAction.AppBonus(15), firstAction)
        assertEquals(TotpAction.BypassSleepOnce, secondAction)

        // 模拟持久化并重新加载账本后立即重放第 1 个刚消费的口令 -> 必须返回 null（拒绝重放）！
        val persisted = ledger.toJsonArrayString()
        val reloaded = TotpExtensionVerifier.ReplayLedger.fromJsonOrLegacySet(persisted)
        assertNull(reloaded.verifyAndConsume(secret, codeBonus15, nowEpochSec + 10L))
        assertNull(reloaded.verifyAndConsume(secret, codeSleepBypass, nowEpochSec + 15L))
    }

    @Test
    fun longAlphanumericExportPassphraseRoundTripAndTamperRejection() {
        val secret = "KRSXG5CTMVRXEZLU"
        val pass16 = "ParentSafe2026Xy"
        assertNull(TotpWebExporter.validateExportPassphrase(pass16))
        // 6 位短数字 PIN 不允许作为离线导出保护口令
        assertNotNull(TotpWebExporter.validateExportPassphrase("123456"))

        val payload = TotpWebExporter.encryptSecretWithPassphrase(
            secret = secret,
            passphrase = pass16,
            iterations = 20_000
        )
        assertEquals(secret, TotpWebExporter.decryptSecretWithPassphrase(payload, pass16))
        assertNull(TotpWebExporter.decryptSecretWithPassphrase(payload, "WrongPass2026Xy"))

        // 篡改任意 1 字节密文 -> 认证解密必须返回 null
        val flippedCipherChar = if (payload.cipherHex[0] == '0') '1' else '0'
        val tamperedCipher = payload.copy(cipherHex = flippedCipherChar + payload.cipherHex.substring(1))
        assertNull(TotpWebExporter.decryptSecretWithPassphrase(tamperedCipher, pass16))

        // 篡改任意 1 字节盐值 -> 认证解密必须返回 null
        val flippedSaltChar = if (payload.saltHex[0] == 'a') 'b' else 'a'
        val tamperedSalt = payload.copy(saltHex = flippedSaltChar + payload.saltHex.substring(1))
        assertNull(TotpWebExporter.decryptSecretWithPassphrase(tamperedSalt, pass16))

        // 导出的单文件 HTML 必须支持 maxlength="32" 长口令，移除纯数字键盘限制，且不含 Math.random
        val html = TotpWebExporter.buildStandaloneHtml(
            secret = secret,
            exportPassphrase = pass16,
            appVersionName = "3.26.1",
            iterations = 20_000
        )
        assertTrue(html.contains("maxlength=\"32\""))
        assertFalse(html.contains("maxlength=\"8\""))
        assertFalse(html.contains("inputmode=\"numeric\""))
        assertFalse(html.contains("Math.random"))
        assertFalse(html.contains(secret))
        assertFalse(html.contains(pass16))
    }
}
