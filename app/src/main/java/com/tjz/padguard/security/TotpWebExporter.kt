package com.tjz.padguard.security

import com.tjz.padguard.remote.LanRemoteCrypto
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.LocalDate

/**
 * 离线远程 6 位口令生成器 HTML 导出引擎（VULN-12 加固版）：
 * - 停止复用家长 6 位短 PIN，强制采用独立高熵导出保护口令（默认生成 12 位字母+数字，支持 10-32 位）；
 * - 采用 PBKDF2-HMAC-SHA256（150,000 轮）+ 16 字节随机盐 + 12 字节随机 IV + HMAC-SHA256 认证加密；
 * - 移除默认写入平板公共 Download 目录的逻辑，统一通过系统文件选择器导出并提示切勿留在孩子平板本地；
 * - HTML 内解锁框支持 maxlength="32" 字母数字口令，零外联、零 Math.random。
 */
object TotpWebExporter {

    const val DEFAULT_KDF_ITERATIONS = 150_000
    const val MIN_EXPORT_PASSPHRASE_LENGTH = 10
    const val MAX_EXPORT_PASSPHRASE_LENGTH = 32
    private const val EXPORT_ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZabcdefghjkmnpqrstuvwxyz23456789"

    data class EncryptedPayload(
        val saltHex: String,
        val ivHex: String,
        val cipherHex: String,
        val macHex: String,
        val iterations: Int = DEFAULT_KDF_ITERATIONS
    )

    fun generateExportPassphrase(length: Int = 12): String {
        val safeLen = length.coerceIn(MIN_EXPORT_PASSPHRASE_LENGTH, MAX_EXPORT_PASSPHRASE_LENGTH)
        val rng = SecureRandom()
        while (true) {
            val candidate = buildString(safeLen) {
                repeat(safeLen) {
                    append(EXPORT_ALPHABET[rng.nextInt(EXPORT_ALPHABET.length)])
                }
            }
            if (candidate.any { it.isLetter() } && candidate.any { it.isDigit() }) {
                return candidate
            }
        }
    }

    fun validateExportPassphrase(raw: String): String? {
        val clean = raw.trim()
        if (clean.length !in MIN_EXPORT_PASSPHRASE_LENGTH..MAX_EXPORT_PASSPHRASE_LENGTH) {
            return "导出保护口令长度需为 $MIN_EXPORT_PASSPHRASE_LENGTH 到 $MAX_EXPORT_PASSPHRASE_LENGTH 位"
        }
        if (clean.any { it.isWhitespace() }) {
            return "导出保护口令不能包含空格"
        }
        if (!clean.any { it.isLetter() } || !clean.any { it.isDigit() }) {
            return "导出保护口令须同时包含字母和数字"
        }
        return null
    }

    fun encryptSecretWithPassphrase(
        secret: String,
        passphrase: String,
        saltHex: String = TotpExtensionVerifier.generateSaltHex(),
        ivHex: String = LanRemoteCrypto.randomHex(12),
        iterations: Int = DEFAULT_KDF_ITERATIONS
    ): EncryptedPayload {
        val cleanSecret = secret.trim().uppercase()
        val cleanPass = passphrase.trim()
        require(cleanSecret.isNotEmpty()) { "TOTP secret cannot be empty" }
        require(cleanPass.isNotEmpty()) { "Export passphrase cannot be empty" }
        val cleanSalt = saltHex.trim().lowercase()
        val cleanIv = ivHex.trim().lowercase()
        require(cleanSalt.length == 32 && LanRemoteCrypto.hexToBytes(cleanSalt) != null) { "Invalid 16-byte saltHex" }
        require(cleanIv.length == 24 && LanRemoteCrypto.hexToBytes(cleanIv) != null) { "Invalid 12-byte ivHex" }

        val safeIter = iterations.coerceAtLeast(10_000)
        val rootKey = LanRemoteCrypto.pbkdf2HmacSha256(
            passwordUtf8 = cleanPass,
            saltUtf8 = "SproutTotpExport-v2:$cleanSalt",
            iterations = safeIter,
            keyBits = 256
        )
        val encKey = LanRemoteCrypto.hmacSha256Bytes(rootKey, "SproutTotp-v2-enc")
        val macKey = LanRemoteCrypto.hmacSha256Bytes(rootKey, "SproutTotp-v2-mac")
        val plain = cleanSecret.toByteArray(StandardCharsets.UTF_8)
        val cipher = xorKeystream(encKey, cleanIv, plain)
        val cipherHex = LanRemoteCrypto.bytesToHex(cipher)
        val aad = "v2|$cleanSalt|$safeIter|$cleanIv|$cipherHex"
        val macHex = LanRemoteCrypto.hmacSha256Hex(macKey, aad)
        return EncryptedPayload(
            saltHex = cleanSalt,
            ivHex = cleanIv,
            cipherHex = cipherHex,
            macHex = macHex,
            iterations = safeIter
        )
    }

    fun decryptSecretWithPassphrase(payload: EncryptedPayload, passphrase: String): String? {
        val cleanPass = passphrase.trim()
        if (cleanPass.isEmpty()) return null
        val cleanSalt = payload.saltHex.trim().lowercase()
        val cleanIv = payload.ivHex.trim().lowercase()
        val cleanCipherHex = payload.cipherHex.trim().lowercase()
        val cleanMacHex = payload.macHex.trim().lowercase()
        if (cleanSalt.length != 32 || cleanIv.length != 24 || cleanMacHex.length != 64) return null
        if (LanRemoteCrypto.hexToBytes(cleanSalt) == null || LanRemoteCrypto.hexToBytes(cleanIv) == null) return null
        val cipherBytes = LanRemoteCrypto.hexToBytes(cleanCipherHex) ?: return null

        val safeIter = payload.iterations.coerceAtLeast(10_000)
        val rootKey = LanRemoteCrypto.pbkdf2HmacSha256(
            passwordUtf8 = cleanPass,
            saltUtf8 = "SproutTotpExport-v2:$cleanSalt",
            iterations = safeIter,
            keyBits = 256
        )
        val macKey = LanRemoteCrypto.hmacSha256Bytes(rootKey, "SproutTotp-v2-mac")
        val aad = "v2|$cleanSalt|$safeIter|$cleanIv|$cleanCipherHex"
        val expectedMac = LanRemoteCrypto.hmacSha256Hex(macKey, aad)
        if (!TotpExtensionVerifier.constantTimeEquals(expectedMac, cleanMacHex)) {
            return null
        }
        val encKey = LanRemoteCrypto.hmacSha256Bytes(rootKey, "SproutTotp-v2-enc")
        val plain = xorKeystream(encKey, cleanIv, cipherBytes)
        return String(plain, StandardCharsets.UTF_8)
    }

    /** 兼容方法签名转发至 PBKDF2 15万轮实现 */
    fun encryptSecretWithPin(
        secret: String,
        pin: String,
        saltHex: String = TotpExtensionVerifier.generateSaltHex()
    ): EncryptedPayload = encryptSecretWithPassphrase(secret = secret, passphrase = pin, saltHex = saltHex)

    fun decryptSecretWithPin(payload: EncryptedPayload, pin: String): String? =
        decryptSecretWithPassphrase(payload = payload, passphrase = pin)

    private fun xorKeystream(encKey: ByteArray, ivHex: String, data: ByteArray): ByteArray {
        val out = ByteArray(data.size)
        var offset = 0
        var counter = 0
        val ivBytes = ivHex.toByteArray(StandardCharsets.UTF_8)
        while (offset < data.size) {
            val md = MessageDigest.getInstance("SHA-256")
            md.update(encKey)
            md.update(ivBytes)
            md.update(":$counter".toByteArray(StandardCharsets.UTF_8))
            val block = md.digest()
            val take = minOf(block.size, data.size - offset)
            for (i in 0 until take) {
                out[offset + i] = (data[offset + i].toInt() xor block[i].toInt()).toByte()
            }
            offset += take
            counter++
        }
        return out
    }

    fun buildStandaloneHtml(
        secret: String,
        exportPassphrase: String,
        appVersionName: String,
        exportedDate: String = LocalDate.now().toString(),
        iterations: Int = DEFAULT_KDF_ITERATIONS
    ): String {
        val encrypted = encryptSecretWithPassphrase(
            secret = secret,
            passphrase = exportPassphrase,
            iterations = iterations
        )
        val verDisplay = "v${appVersionName.trim().removePrefix("v")}"
        return HTML_TEMPLATE
            .replace("__SALT_HEX__", encrypted.saltHex)
            .replace("__IV_HEX__", encrypted.ivHex)
            .replace("__CIPHER_HEX__", encrypted.cipherHex)
            .replace("__MAC_HEX__", encrypted.macHex)
            .replace("__APP_VERSION__", verDisplay)
            .replace("__EXPORTED_DATE__", exportedDate)
            .replace("__KDF_ROUNDS__", encrypted.iterations.toString())
    }

    private const val HTML_TEMPLATE = """<!DOCTYPE html>
<html lang="zh-CN">
<head>
<meta charset="UTF-8" />
<meta name="viewport" content="width=device-width, initial-scale=1.0, maximum-scale=1.0, user-scalable=no" />
<meta http-equiv="Content-Security-Policy" content="default-src 'self'; style-src 'unsafe-inline'; script-src 'unsafe-inline'; object-src 'none'; base-uri 'none'" />
<title>青芽守护 · 离线口令生成器 (__APP_VERSION__)</title>
<style>
  :root {
    --bg: #F2F2F7;
    --card: #FFFFFF;
    --ink: #1C1C1E;
    --muted: #6C6C70;
    --subtle: #8E8E93;
    --blue: #007AFF;
    --blue-soft: #E8F2FF;
    --green: #34C759;
    --orange: #FF9500;
    --red: #FF3B30;
    --divider: #E5E5EA;
  }
  * { box-sizing: border-box; -webkit-tap-highlight-color: transparent; }
  body {
    margin: 0;
    padding: 20px 16px 36px;
    background: var(--bg);
    color: var(--ink);
    font-family: -apple-system, BlinkMacSystemFont, "SF Pro Text", "PingFang SC", "Helvetica Neue", sans-serif;
    display: flex;
    justify-content: center;
  }
  .wrap { width: 100%; max-width: 440px; }
  .card {
    background: var(--card);
    border-radius: 22px;
    padding: 22px 20px;
    box-shadow: 0 4px 20px rgba(0,0,0,0.05);
    margin-bottom: 14px;
  }
  .badge-row {
    display: flex;
    align-items: center;
    justify-content: space-between;
    margin-bottom: 10px;
  }
  .ver-pill {
    display: inline-block;
    background: var(--blue-soft);
    color: var(--blue);
    font-size: 12px;
    font-weight: 700;
    padding: 4px 10px;
    border-radius: 999px;
  }
  .date-text { font-size: 12px; color: var(--subtle); }
  h1 { margin: 0 0 6px; font-size: 21px; font-weight: 700; letter-spacing: -0.02em; }
  .sub { margin: 0; font-size: 13px; color: var(--muted); line-height: 1.5; }
  .warn-tip {
    margin-top: 14px;
    padding: 10px 12px;
    border-radius: 12px;
    background: #FFF7E8;
    color: #9A5B00;
    font-size: 12px;
    line-height: 1.5;
  }
  .pin-input {
    width: 100%;
    margin-top: 16px;
    padding: 14px 16px;
    font-size: 17px;
    font-weight: 600;
    letter-spacing: 1.5px;
    text-align: center;
    border: 1.5px solid var(--divider);
    border-radius: 14px;
    outline: none;
    background: #FAFAFC;
    color: var(--ink);
  }
  .pin-input:focus { border-color: var(--blue); background: #FFFFFF; }
  .btn-primary {
    width: 100%;
    margin-top: 12px;
    padding: 14px;
    border: none;
    border-radius: 14px;
    background: var(--blue);
    color: #FFFFFF;
    font-size: 15.5px;
    font-weight: 700;
    cursor: pointer;
  }
  .btn-primary:active { opacity: 0.85; }
  .err { margin-top: 10px; font-size: 13px; color: var(--red); text-align: center; min-height: 18px; }
  .hidden { display: none !important; }
  .top-bar {
    display: flex;
    align-items: center;
    justify-content: space-between;
    margin-bottom: 12px;
  }
  .lock-btn {
    border: none;
    background: var(--card);
    color: var(--muted);
    font-size: 12.5px;
    font-weight: 600;
    padding: 6px 12px;
    border-radius: 999px;
    cursor: pointer;
  }
  .hero {
    background: linear-gradient(135deg, #007AFF 0%, #2B8CFF 100%);
    color: #FFFFFF;
    border-radius: 22px;
    padding: 20px 20px 18px;
    margin-bottom: 14px;
    text-align: center;
    box-shadow: 0 8px 24px rgba(0,122,255,0.22);
  }
  .hero-label { font-size: 13.5px; opacity: 0.92; font-weight: 600; }
  .hero-code {
    font-size: 42px;
    font-weight: 800;
    letter-spacing: 6px;
    margin: 10px 0 6px;
    font-variant-numeric: tabular-nums;
  }
  .hero-timer-wrap { margin: 10px auto 14px; max-width: 240px; }
  .hero-timer-text { font-size: 12px; opacity: 0.88; margin-bottom: 6px; }
  .timer-track {
    height: 4px;
    border-radius: 999px;
    background: rgba(255,255,255,0.28);
    overflow: hidden;
  }
  .timer-fill {
    height: 100%;
    background: #FFFFFF;
    border-radius: 999px;
    transition: width 0.4s linear;
  }
  .copy-btn {
    border: none;
    background: rgba(255,255,255,0.22);
    color: #FFFFFF;
    font-size: 14px;
    font-weight: 700;
    padding: 10px 22px;
    border-radius: 999px;
    cursor: pointer;
  }
  .sec-title { font-size: 13px; font-weight: 700; color: var(--muted); margin: 4px 4px 10px; }
  .quick-grid { display: grid; grid-template-columns: 1fr 1fr; gap: 10px; margin-bottom: 14px; }
  .quick-btn {
    border: 1.5px solid transparent;
    background: var(--card);
    border-radius: 16px;
    padding: 16px 12px;
    text-align: center;
    cursor: pointer;
    box-shadow: 0 2px 10px rgba(0,0,0,0.03);
  }
  .quick-btn.active { border-color: var(--blue); background: var(--blue-soft); }
  .quick-min { font-size: 19px; font-weight: 800; color: var(--ink); }
  .quick-btn.active .quick-min { color: var(--blue); }
  .quick-desc { font-size: 11.5px; color: var(--subtle); margin-top: 4px; }
  .more-toggle {
    width: 100%;
    border: none;
    background: var(--card);
    color: var(--ink);
    font-size: 14px;
    font-weight: 600;
    padding: 14px 16px;
    border-radius: 16px;
    display: flex;
    align-items: center;
    justify-content: space-between;
    cursor: pointer;
    margin-bottom: 10px;
  }
  .more-group { background: var(--card); border-radius: 16px; overflow: hidden; margin-bottom: 12px; }
  .more-head { font-size: 12px; font-weight: 700; color: var(--subtle); padding: 12px 16px 6px; }
  .more-item {
    width: 100%;
    border: none;
    border-top: 1px solid var(--divider);
    background: transparent;
    padding: 13px 16px;
    text-align: left;
    font-size: 14.5px;
    color: var(--ink);
    display: flex;
    align-items: center;
    justify-content: space-between;
    cursor: pointer;
  }
  .more-item.active { color: var(--blue); font-weight: 700; background: #F5F9FF; }
  .footer { text-align: center; font-size: 11.5px; color: var(--subtle); margin-top: 16px; line-height: 1.6; }
</style>
</head>
<body>
<div class="wrap">
  <div id="lockScreen" class="card">
    <div class="badge-row">
      <span class="ver-pill">绑定版本 __APP_VERSION__</span>
      <span class="date-text">导出于 __EXPORTED_DATE__</span>
    </div>
    <h1>离线远程口令生成器</h1>
    <p class="sub">本文件已通过 PBKDF2 15万轮强加密保护，请输入导出时生成的专属保护口令解锁。</p>
    <input id="pinInput" class="pin-input" type="password" maxlength="32" placeholder="输入导出保护口令" autocomplete="current-password" />
    <button id="btnUnlock" class="btn-primary">验证并解锁</button>
    <div id="lockError" class="err"></div>
    <div class="warn-tip">
      安全提示：请将本文件发送至家长手机保存，并从孩子受控平板本地彻底删除副本。绑定版本 <b>__APP_VERSION__</b>。
    </div>
  </div>

  <div id="mainScreen" class="hidden">
    <div class="top-bar">
      <span class="ver-pill">已绑定 __APP_VERSION__</span>
      <button id="btnLock" class="lock-btn">重新锁定</button>
    </div>

    <div class="hero">
      <div id="heroLabel" class="hero-label">单次临时放行 +15 分钟</div>
      <div id="heroCode" class="hero-code">000 000</div>
      <div class="hero-timer-wrap">
        <div id="heroTimerText" class="hero-timer-text">当前 5 分钟窗口剩余 --:--</div>
        <div class="timer-track"><div id="timerFill" class="timer-fill" style="width:100%"></div></div>
      </div>
      <button id="btnCopy" class="copy-btn">一键复制 6 位口令</button>
    </div>

    <div class="sec-title">常用：临时放行任意应用（同时跳过冷却 / 睡眠 / 日限）</div>
    <div class="quick-grid">
      <button class="quick-btn" data-key="10" data-label="单次临时放行 +10 分钟">
        <div class="quick-min">+10 分钟</div>
        <div class="quick-desc">短时临时放行</div>
      </button>
      <button class="quick-btn active" data-key="15" data-label="单次临时放行 +15 分钟">
        <div class="quick-min">+15 分钟</div>
        <div class="quick-desc">最常用推荐</div>
      </button>
      <button class="quick-btn" data-key="20" data-label="单次临时放行 +20 分钟">
        <div class="quick-min">+20 分钟</div>
        <div class="quick-desc">延长单次使用</div>
      </button>
      <button class="quick-btn" data-key="30" data-label="单次临时放行 +30 分钟">
        <div class="quick-min">+30 分钟</div>
        <div class="quick-desc">长时临时放行</div>
      </button>
    </div>

    <button id="btnToggleMore" class="more-toggle">
      <span>更多远程控制指令（睡眠 / 情景 / 娱乐总限）</span>
      <span id="moreArrow">展开 ▾</span>
    </button>

    <div id="morePanel" class="hidden">
      <div class="more-group">
        <div class="more-head">睡眠与单应用专注</div>
        <button class="more-item" data-key="SLEEP_BYPASS" data-label="临时跳过今晚睡眠限制"><span>临时跳过今晚睡眠限制</span><span>›</span></button>
        <button class="more-item" data-key="EXIT_SINGLE_FOCUS" data-label="结束单应用专注锁定"><span>结束单应用专注锁定</span><span>›</span></button>
      </div>
      <div class="more-group">
        <div class="more-head">切换今日情景</div>
        <button class="more-item" data-key="SCENARIO_HOLIDAY" data-label="今日切为「节假日居家」"><span>今日切为「节假日居家」</span><span>›</span></button>
        <button class="more-item" data-key="SCENARIO_TRAVEL" data-label="今日切为「出行旅游」"><span>今日切为「出行旅游」</span><span>›</span></button>
        <button class="more-item" data-key="SCENARIO_AUTO" data-label="今日恢复「日常自动」"><span>今日恢复「日常自动」</span><span>›</span></button>
      </div>
      <div class="more-group">
        <div class="more-head">调整今日娱乐总时长（保留单次休息）</div>
        <button class="more-item" data-key="REWARD_QUOTA_60" data-label="今日娱乐总时长设为 60 分钟"><span>今日娱乐总限 60 分钟</span><span>›</span></button>
        <button class="more-item" data-key="REWARD_QUOTA_90" data-label="今日娱乐总时长设为 90 分钟"><span>今日娱乐总限 90 分钟</span><span>›</span></button>
        <button class="more-item" data-key="REWARD_QUOTA_120" data-label="今日娱乐总时长设为 120 分钟"><span>今日娱乐总限 2 小时 (120分)</span><span>›</span></button>
        <button class="more-item" data-key="REWARD_QUOTA_180" data-label="今日娱乐总时长设为 180 分钟"><span>今日娱乐总限 3 小时 (180分)</span><span>›</span></button>
        <button class="more-item" data-key="REWARD_QUOTA_0" data-label="今日娱乐总时不限（单次休息保留）"><span>今日娱乐总时不限</span><span>›</span></button>
      </div>
    </div>

    <div class="footer">
      绑定版本 __APP_VERSION__ · 导出于 __EXPORTED_DATE__<br/>
      纯本地离线计算，不联网不上传，关闭页面自动重新锁定
    </div>
  </div>
</div>

<script>
(function() {
  const SALT_HEX = "__SALT_HEX__";
  const IV_HEX = "__IV_HEX__";
  const CIPHER_HEX = "__CIPHER_HEX__";
  const MAC_HEX = "__MAC_HEX__";
  const KDF_ROUNDS = __KDF_ROUNDS__;
  const STEP_SEC = 300;

  let unlockedSecret = null;
  let currentActionKey = "15";
  let currentActionLabel = "单次临时放行 +15 分钟";
  let currentRawCode = "";
  let timerId = null;

  function strToBytes(str) { return new TextEncoder().encode(str); }
  function bytesToStr(bytes) { return new TextDecoder().decode(bytes); }
  function concatAll() {
    let total = 0;
    for (let i = 0; i < arguments.length; i++) total += arguments[i].length;
    const out = new Uint8Array(total);
    let off = 0;
    for (let i = 0; i < arguments.length; i++) { out.set(arguments[i], off); off += arguments[i].length; }
    return out;
  }
  function toHex(bytes) {
    let s = "";
    for (let i = 0; i < bytes.length; i++) s += bytes[i].toString(16).padStart(2, "0");
    return s;
  }
  function fromHex(hex) {
    const out = new Uint8Array(hex.length / 2);
    for (let i = 0; i < out.length; i++) out[i] = parseInt(hex.substr(i * 2, 2), 16);
    return out;
  }

  const K256 = new Uint32Array([
    0x428a2f98,0x71374491,0xb5c0fbcf,0xe9b5dba5,0x3956c25b,0x59f111f1,0x923f82a4,0xab1c5ed5,
    0xd807aa98,0x12835b01,0x243185be,0x550c7dc3,0x72be5d74,0x80deb1fe,0x9bdc06a7,0xc19bf174,
    0xe49b69c1,0xefbe4786,0x0fc19dc6,0x240ca1cc,0x2de92c6f,0x4a7484aa,0x5cb0a9dc,0x76f988da,
    0x983e5152,0xa831c66d,0xb00327c8,0xbf597fc7,0xc6e00bf3,0xd5a79147,0x06ca6351,0x14292967,
    0x27b70a85,0x2e1b2138,0x4d2c6dfc,0x53380d13,0x650a7354,0x766a0abb,0x81c2c92e,0x92722c85,
    0xa2bfe8a1,0xa81a664b,0xc24b8b70,0xc76c51a3,0xd192e819,0xd6990624,0xf40e3585,0x106aa070,
    0x19a4c116,0x1e376c08,0x2748774c,0x34b0bcb5,0x391c0cb3,0x4ed8aa4a,0x5b9cca4f,0x682e6ff3,
    0x748f82ee,0x78a5636f,0x84c87814,0x8cc70208,0x90befffa,0xa4506ceb,0xbef9a3f7,0xc67178f2
  ]);
  function sha256(msg) {
    const len = msg.length, bitLen = len * 8, totalLen = Math.ceil((len + 9) / 64) * 64;
    const buf = new Uint8Array(totalLen);
    buf.set(msg, 0); buf[len] = 0x80;
    const dv = new DataView(buf.buffer);
    dv.setUint32(totalLen - 8, Math.floor(bitLen / 0x100000000), false);
    dv.setUint32(totalLen - 4, bitLen >>> 0, false);
    let h0=0x6a09e667,h1=0xbb67ae85,h2=0x3c6ef372,h3=0xa54ff53a,h4=0x510e527f,h5=0x9b05688c,h6=0x1f83d9ab,h7=0x5be0cd19;
    const w = new Uint32Array(64);
    for (let off = 0; off < totalLen; off += 64) {
      for (let i = 0; i < 16; i++) w[i] = dv.getUint32(off + i * 4, false);
      for (let i = 16; i < 64; i++) {
        const s0 = ((w[i-15]>>>7)|(w[i-15]<<25)) ^ ((w[i-15]>>>18)|(w[i-15]<<14)) ^ (w[i-15]>>>3);
        const s1 = ((w[i-2]>>>17)|(w[i-2]<<15)) ^ ((w[i-2]>>>19)|(w[i-2]<<13)) ^ (w[i-2]>>>10);
        w[i] = (w[i-16] + s0 + w[i-7] + s1) >>> 0;
      }
      let a=h0,b=h1,c=h2,d=h3,e=h4,f=h5,g=h6,h=h7;
      for (let i = 0; i < 64; i++) {
        const S1 = ((e>>>6)|(e<<26)) ^ ((e>>>11)|(e<<21)) ^ ((e>>>25)|(e<<7));
        const ch = (e & f) ^ ((~e) & g);
        const t1 = (h + S1 + ch + K256[i] + w[i]) >>> 0;
        const S0 = ((a>>>2)|(a<<30)) ^ ((a>>>13)|(a<<19)) ^ ((a>>>22)|(a<<10));
        const maj = (a & b) ^ (a & c) ^ (b & c);
        const t2 = (S0 + maj) >>> 0;
        h=g; g=f; f=e; e=(d+t1)>>>0; d=c; c=b; b=a; a=(t1+t2)>>>0;
      }
      h0=(h0+a)>>>0; h1=(h1+b)>>>0; h2=(h2+c)>>>0; h3=(h3+d)>>>0;
      h4=(h4+e)>>>0; h5=(h5+f)>>>0; h6=(h6+g)>>>0; h7=(h7+h)>>>0;
    }
    const out = new Uint8Array(32), odv = new DataView(out.buffer);
    [h0,h1,h2,h3,h4,h5,h6,h7].forEach((v, idx) => odv.setUint32(idx*4, v, false));
    return out;
  }

  function hmacSha256(keyBytes, msgBytes) {
    const k = keyBytes.length > 64 ? sha256(keyBytes) : keyBytes;
    const oPad = new Uint8Array(64), iPad = new Uint8Array(64);
    for (let i = 0; i < 64; i++) {
      const kb = i < k.length ? k[i] : 0;
      iPad[i] = kb ^ 0x36; oPad[i] = kb ^ 0x5c;
    }
    return sha256(concatAll(oPad, sha256(concatAll(iPad, msgBytes))));
  }

  async function pbkdf2Sha256(passStr, saltStr, iter) {
    if (window.crypto && window.crypto.subtle) {
      const keyMat = await crypto.subtle.importKey("raw", strToBytes(passStr), "PBKDF2", false, ["deriveBits"]);
      const bits = await crypto.subtle.deriveBits({ name: "PBKDF2", salt: strToBytes(saltStr), iterations: iter, hash: "SHA-256" }, keyMat, 256);
      return new Uint8Array(bits);
    }
    const pB = strToBytes(passStr), sB = concatAll(strToBytes(saltStr), new Uint8Array([0, 0, 0, 1]));
    let u = hmacSha256(pB, sB), t = new Uint8Array(u);
    for (let i = 1; i < iter; i++) { u = hmacSha256(pB, u); for (let j = 0; j < 32; j++) t[j] ^= u[j]; }
    return t;
  }

  function xorStream(encKey, ivHex, data) {
    const out = new Uint8Array(data.length), ivB = strToBytes(ivHex);
    let off = 0, ctr = 0;
    while (off < data.length) {
      const blk = sha256(concatAll(encKey, ivB, strToBytes(":" + ctr)));
      const take = Math.min(blk.length, data.length - off);
      for (let i = 0; i < take; i++) out[off + i] = data[off + i] ^ blk[i];
      off += take; ctr++;
    }
    return out;
  }

  function sha1(msg) {
    const len = msg.length, bitLen = len * 8, totalLen = Math.ceil((len + 9) / 64) * 64;
    const buf = new Uint8Array(totalLen);
    buf.set(msg, 0); buf[len] = 0x80;
    const dv = new DataView(buf.buffer);
    dv.setUint32(totalLen - 8, Math.floor(bitLen / 0x100000000), false);
    dv.setUint32(totalLen - 4, bitLen >>> 0, false);
    let h0=0x67452301, h1=0xEFCDAB89, h2=0x98BADCFE, h3=0x10325476, h4=0xC3D2E1F0;
    const w = new Uint32Array(80);
    for (let off = 0; off < totalLen; off += 64) {
      for (let i = 0; i < 16; i++) w[i] = dv.getUint32(off + i * 4, false);
      for (let i = 16; i < 80; i++) {
        const x = w[i-3] ^ w[i-8] ^ w[i-14] ^ w[i-16];
        w[i] = ((x << 1) | (x >>> 31)) >>> 0;
      }
      let a=h0, b=h1, c=h2, d=h3, e=h4;
      for (let i = 0; i < 80; i++) {
        let f, k;
        if (i < 20) { f = (b & c) | ((~b) & d); k = 0x5A827999; }
        else if (i < 40) { f = b ^ c ^ d; k = 0x6ED9EBA1; }
        else if (i < 60) { f = (b & c) | (b & d) | (c & d); k = 0x8F1BBCDC; }
        else { f = b ^ c ^ d; k = 0xCA62C1D6; }
        const tmp = (((a << 5) | (a >>> 27)) + f + e + k + w[i]) >>> 0;
        e=d; d=c; c=((b << 30) | (b >>> 2)) >>> 0; b=a; a=tmp;
      }
      h0=(h0+a)>>>0; h1=(h1+b)>>>0; h2=(h2+c)>>>0; h3=(h3+d)>>>0; h4=(h4+e)>>>0;
    }
    const out = new Uint8Array(20), odv = new DataView(out.buffer);
    [h0,h1,h2,h3,h4].forEach((v, idx) => odv.setUint32(idx*4, v, false));
    return out;
  }

  function hmacSha1(keyBytes, msgBytes) {
    let k = keyBytes.length > 64 ? sha1(keyBytes) : keyBytes;
    const oPad = new Uint8Array(64).fill(0x5c), iPad = new Uint8Array(64).fill(0x36);
    for (let i = 0; i < k.length; i++) { oPad[i] ^= k[i]; iPad[i] ^= k[i]; }
    return sha1(concatAll(oPad, sha1(concatAll(iPad, msgBytes))));
  }

  function computeCode(secret, actionKey, step) {
    const hash = hmacSha1(strToBytes(secret.trim().toUpperCase()), strToBytes(step + ":" + actionKey));
    const offset = hash[hash.length - 1] & 0x0f;
    const bin = ((hash[offset] & 0x7f) << 24) |
      ((hash[offset + 1] & 0xff) << 16) |
      ((hash[offset + 2] & 0xff) << 8) |
      (hash[offset + 3] & 0xff);
    return String(bin % 1000000).padStart(6, "0");
  }

  async function tryDecryptSecret(passphrase) {
    const rootKey = await pbkdf2Sha256(passphrase.trim(), "SproutTotpExport-v2:" + SALT_HEX, KDF_ROUNDS);
    const macKey = hmacSha256(rootKey, strToBytes("SproutTotp-v2-mac"));
    const aad = "v2|" + SALT_HEX + "|" + KDF_ROUNDS + "|" + IV_HEX + "|" + CIPHER_HEX;
    const mac = toHex(hmacSha256(macKey, strToBytes(aad)));
    if (mac !== MAC_HEX) return null;
    const encKey = hmacSha256(rootKey, strToBytes("SproutTotp-v2-enc"));
    const plain = xorStream(encKey, IV_HEX, fromHex(CIPHER_HEX));
    return bytesToStr(plain);
  }

  function refreshCodeDisplay() {
    if (!unlockedSecret) return;
    const nowSec = Math.floor(Date.now() / 1000);
    const step = Math.floor(nowSec / STEP_SEC);
    const remain = STEP_SEC - (nowSec % STEP_SEC);
    currentRawCode = computeCode(unlockedSecret, currentActionKey, step);
    document.getElementById("heroLabel").textContent = currentActionLabel;
    document.getElementById("heroCode").textContent = currentRawCode.slice(0, 3) + " " + currentRawCode.slice(3);
    const m = Math.floor(remain / 60);
    const s = String(remain % 60).padStart(2, "0");
    document.getElementById("heroTimerText").textContent = "本轮 5 分钟口令剩余 " + m + "分" + s + "秒";
    document.getElementById("timerFill").style.width = ((remain / STEP_SEC) * 100).toFixed(1) + "%";
  }

  function selectAction(key, label, btnEl) {
    currentActionKey = key;
    currentActionLabel = label;
    document.querySelectorAll(".quick-btn, .more-item").forEach(el => el.classList.remove("active"));
    if (btnEl) btnEl.classList.add("active");
    refreshCodeDisplay();
    window.scrollTo({ top: 0, behavior: "smooth" });
  }

  async function unlock() {
    const pin = document.getElementById("pinInput").value.trim();
    const errEl = document.getElementById("lockError");
    const btn = document.getElementById("btnUnlock");
    if (pin.length < 4) {
      errEl.textContent = "请输入完整的导出保护口令";
      return;
    }
    errEl.textContent = "";
    btn.textContent = "正在验证解密...";
    btn.disabled = true;
    try {
      const secret = await tryDecryptSecret(pin);
      if (!secret) {
        errEl.textContent = "导出保护口令不正确，请重试";
        document.getElementById("pinInput").value = "";
        return;
      }
      unlockedSecret = secret;
      document.getElementById("pinInput").value = "";
      document.getElementById("lockScreen").classList.add("hidden");
      document.getElementById("mainScreen").classList.remove("hidden");
      refreshCodeDisplay();
      if (timerId) clearInterval(timerId);
      timerId = setInterval(refreshCodeDisplay, 1000);
    } finally {
      btn.textContent = "验证并解锁";
      btn.disabled = false;
    }
  }

  document.getElementById("btnUnlock").addEventListener("click", unlock);
  document.getElementById("pinInput").addEventListener("keydown", function(e) {
    if (e.key === "Enter") unlock();
  });
  document.getElementById("btnLock").addEventListener("click", function() {
    unlockedSecret = null;
    if (timerId) clearInterval(timerId);
    document.getElementById("mainScreen").classList.add("hidden");
    document.getElementById("lockScreen").classList.remove("hidden");
  });

  document.querySelectorAll(".quick-btn, .more-item").forEach(btn => {
    btn.addEventListener("click", function() {
      selectAction(this.dataset.key, this.dataset.label, this);
    });
  });

  document.getElementById("btnToggleMore").addEventListener("click", function() {
    const panel = document.getElementById("morePanel");
    const arrow = document.getElementById("moreArrow");
    const isHidden = panel.classList.toggle("hidden");
    arrow.textContent = isHidden ? "展开 ▾" : "收起 ▴";
  });

  document.getElementById("btnCopy").addEventListener("click", function() {
    if (!currentRawCode) return;
    const btn = this;
    const done = () => {
      btn.textContent = "已复制：" + currentRawCode;
      setTimeout(() => { btn.textContent = "一键复制 6 位口令"; }, 1800);
    };
    if (navigator.clipboard && navigator.clipboard.writeText) {
      navigator.clipboard.writeText(currentRawCode).then(done).catch(() => fallbackCopy(currentRawCode, done));
    } else {
      fallbackCopy(currentRawCode, done);
    }
  });

  function fallbackCopy(text, cb) {
    const ta = document.createElement("textarea");
    ta.value = text;
    ta.style.position = "fixed";
    ta.style.opacity = "0";
    document.body.appendChild(ta);
    ta.select();
    try { document.execCommand("copy"); } catch (_) {}
    document.body.removeChild(ta);
    cb();
  }
})();
</script>
</body>
</html>
"""
}
