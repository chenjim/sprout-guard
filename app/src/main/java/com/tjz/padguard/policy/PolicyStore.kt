package com.tjz.padguard.policy

import android.content.Context
import android.content.SharedPreferences
import android.content.pm.ApplicationInfo
import com.tjz.padguard.engine.AppEvaluation
import com.tjz.padguard.engine.MultiChildSessionPolicy
import com.tjz.padguard.engine.NearTimeoutSimulator
import com.tjz.padguard.engine.RuntimeStateMerger
import com.tjz.padguard.engine.SessionStateMachine
import com.tjz.padguard.kiosk.EssentialPackagePolicy
import com.tjz.padguard.kiosk.OemCompatibility
import com.tjz.padguard.remote.LanRemoteCrypto
import com.tjz.padguard.remote.LanRemoteServer
import com.tjz.padguard.remote.MqttRemoteConfig
import com.tjz.padguard.remote.PairedRemoteGrant
import com.tjz.padguard.remote.WeChatPushConfig
import com.tjz.padguard.security.ChildFaceProfile
import com.tjz.padguard.security.ChildFaceStore
import com.tjz.padguard.security.ParentAuthSessionManager
import com.tjz.padguard.security.PinInputMode
import com.tjz.padguard.security.SecurityQuestionManager
import com.tjz.padguard.security.StoredSecurityQuestion
import com.tjz.padguard.security.TotpAction
import com.tjz.padguard.security.TotpExtensionVerifier
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import kotlin.math.abs

enum class GuardMode {
    /** 正常受控锁定：KidsLauncher 为默认桌面 + LockTaskMode + 全部控时规则生效 */
    LOCKED,
    /** 1. 临时回桌面（一次性解锁：息屏或下次进入本应用均自动恢复受控锁定） */
    TEMP_DESKTOP_UNLOCKED,
    /** 2. 永久解开（带可反复切换开关，息屏或再次进入 App 均保持解开） */
    PERMANENT_UNLOCKED;

    companion object {
        fun fromName(raw: String?): GuardMode? {
            if (raw == "TEMP_DESKTOP_KEEP_GUARD") return LOCKED
            return entries.firstOrNull { it.name == raw }
        }
    }
}

sealed class TotpVerifyOutcome {
    data class Success(val action: TotpAction) : TotpVerifyOutcome()
    data class LockedOut(val remainingSec: Int) : TotpVerifyOutcome()
    data object Invalid : TotpVerifyOutcome()
}

sealed class PinVerifyOutcome {
    data object Success : PinVerifyOutcome()
    data class Invalid(val remainingAttempts: Int) : PinVerifyOutcome()
    data class LockedOut(val remainingSec: Int) : PinVerifyOutcome()
}

data class EmergencyContact(
    val name: String,
    val phone: String
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("name", name)
        put("phone", phone)
    }

    companion object {
        fun fromJson(obj: JSONObject): EmergencyContact? {
            val n = obj.optString("name", "").trim()
            val p = obj.optString("phone", "").trim()
            if (n.isEmpty() || p.isEmpty()) return null
            return EmergencyContact(n, p)
        }
    }
}

class PolicyStore private constructor(appContext: Context) {

    private val storageContext: Context =
        appContext.createDeviceProtectedStorageContext()

    private val prefs: SharedPreferences =
        storageContext.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)

    private val lock = Any()
    private var mqttReplayWindowCache: LanRemoteCrypto.MqttReplayWindow? = null
    private var lastObservedElapsedMs: Long = -1L
    private var bootEpochOffsetBaselineMs: Long? = null
    private var stateResetGeneration: Long = 1L
    private val childLeaseTracker = MultiChildSessionPolicy.ChildSessionLeaseTracker()

    data class TickStatesSnapshot(
        val storageKey: String?,
        val resetGeneration: Long,
        val states: Map<String, AppRuntimeState>
    )

    init {
        synchronized(lock) {
            if (prefs.getString(KEY_TOTP_SECRET, null).isNullOrBlank()) {
                prefs.edit()
                    .putString(KEY_TOTP_SECRET, TotpExtensionVerifier.generateRandomSecret(16))
                    .apply()
            }
            if (prefs.getString(KEY_CATEGORIES_JSON, null).isNullOrBlank()) {
                persistCategoriesLocked(CategoryConfig.defaults())
            }
            if (prefs.getString(KEY_TIME_PRESETS_JSON, null).isNullOrBlank()) {
                persistTimePresetsLocked(TimePreset.defaults())
            }
            if (prefs.getString(KEY_SPECIAL_SCENARIOS_JSON, null).isNullOrBlank()) {
                persistSpecialScenariosLocked(SpecialScenario.defaults())
            }
            val epoch = prefs.getLong(KEY_CREDENTIAL_EPOCH, 1L).coerceAtLeast(1L)
            ParentAuthSessionManager.global.syncCredentialEpoch(epoch)
        }
    }

    fun getCredentialEpoch(): Long = synchronized(lock) {
        prefs.getLong(KEY_CREDENTIAL_EPOCH, 1L).coerceAtLeast(1L)
    }

    private fun bumpCredentialEpochLocked(): Long {
        val next = ParentAuthSessionManager.global.bumpCredentialEpoch()
        val persisted = maxOf(next, prefs.getLong(KEY_CREDENTIAL_EPOCH, 1L) + 1L)
        prefs.edit().putLong(KEY_CREDENTIAL_EPOCH, persisted).apply()
        ParentAuthSessionManager.global.syncCredentialEpoch(persisted)
        LanRemoteServer.clearAllActiveSessions()
        return persisted
    }

    fun isPinConfigured(): Boolean = synchronized(lock) {
        !prefs.getString(KEY_PIN_HASH, null).isNullOrBlank()
    }

    fun setupOrUpdatePin(
        newPin: String,
        mode: PinInputMode = inferPinMode(newPin)
    ) = synchronized(lock) {
        val clean = newPin.trim()
        val salt = TotpExtensionVerifier.generateSaltHex()
        val hash = TotpExtensionVerifier.hashPin(clean, salt)
        prefs.edit()
            .putString(KEY_PIN_SALT, salt)
            .putString(KEY_PIN_HASH, hash)
            .putString(KEY_PIN_MODE, mode.name)
            .putInt(KEY_PIN_LENGTH, clean.length)
            .putInt(KEY_PIN_FAIL_COUNT, 0)
            .putLong(KEY_PIN_LOCKOUT_UNTIL, 0L)
            .putInt(KEY_LAN_LOGIN_FAIL_COUNT, 0)
            .putLong(KEY_LAN_LOGIN_LOCKOUT_UNTIL, 0L)
            .remove(KEY_PAIRED_REMOTE_GRANTS_JSON)
            .apply()
        clearHookLinkPairedGrantIdLocked()
        bumpCredentialEpochLocked()
    }

    private fun inferPinMode(pin: String): PinInputMode {
        val clean = pin.trim()
        return if (clean.length in 4..8 && clean.all { it.isDigit() }) PinInputMode.PIN6 else PinInputMode.CUSTOM
    }

    fun getPinInputMode(): PinInputMode = synchronized(lock) {
        PinInputMode.fromName(prefs.getString(KEY_PIN_MODE, null))
    }

    /** 已记录的密码长度（0 表示旧版本未记录长度，首次验证通过后自动回填） */
    fun getStoredPinLength(): Int = synchronized(lock) {
        prefs.getInt(KEY_PIN_LENGTH, 0)
    }

    fun getSecurityQuestions(): List<StoredSecurityQuestion> = synchronized(lock) {
        SecurityQuestionManager.parseJsonArrayString(prefs.getString(KEY_SECURITY_QUESTIONS_JSON, null))
    }

    fun isSecurityQuestionsConfigured(): Boolean = synchronized(lock) {
        getSecurityQuestions().size >= SecurityQuestionManager.REQUIRED_QUESTION_COUNT
    }

    fun saveSecurityQuestions(entries: List<StoredSecurityQuestion>) = synchronized(lock) {
        prefs.edit()
            .putString(KEY_SECURITY_QUESTIONS_JSON, SecurityQuestionManager.toJsonArrayString(entries))
            .putInt(KEY_SEC_Q_FAIL_COUNT, 0)
            .putLong(KEY_SEC_Q_LOCKOUT_UNTIL, 0L)
            .putInt(KEY_SEC_Q_ESCALATION_TIER, 0)
            .apply()
        bumpCredentialEpochLocked()
    }

    fun verifySecurityQuestionsWithLockout(
        rawAnswers: List<String>,
        nowEpochSec: Long = System.currentTimeMillis() / 1000L
    ): PinVerifyOutcome = synchronized(lock) {
        val lockoutUntil = prefs.getLong(KEY_SEC_Q_LOCKOUT_UNTIL, 0L)
        if (lockoutUntil > nowEpochSec) {
            return PinVerifyOutcome.LockedOut((lockoutUntil - nowEpochSec).toInt())
        }
        val entries = getSecurityQuestions()
        if (SecurityQuestionManager.verifyAnswers(entries, rawAnswers)) {
            prefs.edit()
                .putInt(KEY_SEC_Q_FAIL_COUNT, 0)
                .putLong(KEY_SEC_Q_LOCKOUT_UNTIL, 0L)
                .putInt(KEY_SEC_Q_ESCALATION_TIER, 0)
                .apply()
            return PinVerifyOutcome.Success
        }
        val fails = prefs.getInt(KEY_SEC_Q_FAIL_COUNT, 0) + 1
        if (fails >= MAX_PIN_ATTEMPTS) {
            val nextTier = (prefs.getInt(KEY_SEC_Q_ESCALATION_TIER, 0) + 1).coerceAtMost(10)
            val lockoutSec = SecurityQuestionManager.computeEscalatingLockoutSeconds(nextTier)
            prefs.edit()
                .putInt(KEY_SEC_Q_FAIL_COUNT, 0)
                .putInt(KEY_SEC_Q_ESCALATION_TIER, nextTier)
                .putLong(KEY_SEC_Q_LOCKOUT_UNTIL, nowEpochSec + lockoutSec)
                .apply()
            return PinVerifyOutcome.LockedOut(lockoutSec.toInt())
        }
        prefs.edit().putInt(KEY_SEC_Q_FAIL_COUNT, fails).apply()
        return PinVerifyOutcome.Invalid(MAX_PIN_ATTEMPTS - fails)
    }

    private fun verifyPin(inputPin: String): Boolean = synchronized(lock) {
        val salt = prefs.getString(KEY_PIN_SALT, null) ?: return false
        val expectedHash = prefs.getString(KEY_PIN_HASH, null) ?: return false
        TotpExtensionVerifier.constantTimeEquals(TotpExtensionVerifier.hashPin(inputPin, salt), expectedHash)
    }

    /** 供局域网/远程 Challenge-Response 认证使用（绝不暴露明文密码） */
    fun getPinSaltAndHash(): Pair<String, String>? = synchronized(lock) {
        val salt = prefs.getString(KEY_PIN_SALT, null)?.takeIf { it.isNotBlank() } ?: return null
        val hash = prefs.getString(KEY_PIN_HASH, null)?.takeIf { it.isNotBlank() } ?: return null
        salt to hash
    }

    /** 局域网 /api/login Challenge-Response 统一防爆破锁定（连错 5 次锁定 60 秒） */
    fun verifyLanLoginProofWithLockout(
        nonce: String,
        proofHex: String,
        nowEpochSec: Long = System.currentTimeMillis() / 1000L
    ): PinVerifyOutcome = synchronized(lock) {
        val lockoutUntil = prefs.getLong(KEY_LAN_LOGIN_LOCKOUT_UNTIL, 0L)
        if (lockoutUntil > nowEpochSec) {
            return PinVerifyOutcome.LockedOut((lockoutUntil - nowEpochSec).toInt())
        }
        val (_, expectedPinHash) = getPinSaltAndHash() ?: return PinVerifyOutcome.Invalid(0)
        val lanSecret = getLanRemoteSecret()
        val expectedProof = LanRemoteCrypto.computeLoginProof(expectedPinHash, nonce, lanSecret)
        if (LanRemoteCrypto.constantTimeEquals(expectedProof, proofHex)) {
            prefs.edit()
                .putInt(KEY_LAN_LOGIN_FAIL_COUNT, 0)
                .putLong(KEY_LAN_LOGIN_LOCKOUT_UNTIL, 0L)
                .apply()
            return PinVerifyOutcome.Success
        }
        val fails = prefs.getInt(KEY_LAN_LOGIN_FAIL_COUNT, 0) + 1
        if (fails >= MAX_PIN_ATTEMPTS) {
            prefs.edit()
                .putInt(KEY_LAN_LOGIN_FAIL_COUNT, 0)
                .putLong(KEY_LAN_LOGIN_LOCKOUT_UNTIL, nowEpochSec + PIN_LOCKOUT_SECONDS)
                .apply()
            return PinVerifyOutcome.LockedOut(PIN_LOCKOUT_SECONDS.toInt())
        }
        prefs.edit().putInt(KEY_LAN_LOGIN_FAIL_COUNT, fails).apply()
        return PinVerifyOutcome.Invalid(MAX_PIN_ATTEMPTS - fails)
    }

    /** VULN-08：局域网远程控制默认关闭，仅当家长主动打开开关时才监听 8765 端口与 mDNS */
    var lanRemoteEnabled: Boolean
        get() = synchronized(lock) { prefs.getBoolean(KEY_LAN_REMOTE_ENABLED, false) }
        set(value) = synchronized(lock) {
            prefs.edit().putBoolean(KEY_LAN_REMOTE_ENABLED, value).apply()
            if (!value) {
                LanRemoteServer.clearAllActiveSessions()
            }
        }

    var lanRemotePort: Int
        get() = synchronized(lock) { prefs.getInt(KEY_LAN_REMOTE_PORT, DEFAULT_LAN_REMOTE_PORT).coerceIn(1024, 65535) }
        set(value) = synchronized(lock) {
            prefs.edit().putInt(KEY_LAN_REMOTE_PORT, value.coerceIn(1024, 65535)).apply()
        }

    fun getLanRemoteSecret(): String = synchronized(lock) {
        val cur = prefs.getString(KEY_LAN_REMOTE_SECRET, null)
        if (!cur.isNullOrBlank()) return cur
        val fresh = TotpExtensionVerifier.generateRandomSecret(16)
        prefs.edit().putString(KEY_LAN_REMOTE_SECRET, fresh).apply()
        fresh
    }

    fun regenerateLanRemoteSecret(): String = synchronized(lock) {
        val fresh = TotpExtensionVerifier.generateRandomSecret(16)
        prefs.edit()
            .putString(KEY_LAN_REMOTE_SECRET, fresh)
            .remove(KEY_PAIRED_REMOTE_GRANTS_JSON)
            .apply()
        clearHookLinkPairedGrantIdLocked()
        bumpCredentialEpochLocked()
        fresh
    }

    // ---- 反向扫码短期可撤销授权记录（最多 5 台，7 天自动过期） ----

    fun listPairedRemoteGrants(
        nowEpochSec: Long = System.currentTimeMillis() / 1000L
    ): List<PairedRemoteGrant> = synchronized(lock) {
        val raw = prefs.getString(KEY_PAIRED_REMOTE_GRANTS_JSON, null)
        if (raw.isNullOrBlank()) return emptyList()
        val parsed = runCatching {
            val arr = JSONArray(raw)
            buildList {
                for (i in 0 until arr.length()) {
                    arr.optJSONObject(i)?.let { PairedRemoteGrant.fromJson(it)?.let(::add) }
                }
            }
        }.getOrDefault(emptyList())
        val valid = parsed.filter { !it.isExpired(nowEpochSec) }
        if (valid.size != parsed.size) {
            persistPairedRemoteGrantsLocked(valid)
        }
        valid
    }

    fun findValidPairedRemoteGrant(
        grantId: String,
        nowEpochSec: Long = System.currentTimeMillis() / 1000L
    ): PairedRemoteGrant? = synchronized(lock) {
        val clean = grantId.trim().lowercase()
        if (clean.isEmpty()) return null
        listPairedRemoteGrants(nowEpochSec).firstOrNull { it.grantId == clean }
    }

    fun issuePairedRemoteGrant(
        deviceLabel: String = "电脑网页端",
        nowEpochSec: Long = System.currentTimeMillis() / 1000L,
        ttlSec: Long = PairedRemoteGrant.DEFAULT_TTL_SEC,
        allowedActions: Set<String> = emptySet()
    ): PairedRemoteGrant = synchronized(lock) {
        val existing = listPairedRemoteGrants(nowEpochSec).toMutableList()
        val grant = PairedRemoteGrant(
            grantId = LanRemoteCrypto.randomHex(8),
            grantKeyHex = LanRemoteCrypto.randomHex(32),
            deviceLabel = deviceLabel.trim().ifBlank { "电脑网页端" }.take(32),
            createdAtEpochSec = nowEpochSec,
            expiresAtEpochSec = nowEpochSec + ttlSec.coerceIn(60L, PairedRemoteGrant.DEFAULT_TTL_SEC),
            allowedActions = allowedActions
        )
        existing.add(0, grant)
        val trimmed = existing.take(PairedRemoteGrant.MAX_ACTIVE_GRANTS)
        persistPairedRemoteGrantsLocked(trimmed)
        grant
    }

    fun getOrCreateHookLinkDeviceId(): String = synchronized(lock) {
        val existing = prefs.getString(KEY_HOOKLINK_DEVICE_ID, null)?.trim().orEmpty()
        if (existing.length >= 16) return existing
        val fresh = "pad_" + LanRemoteCrypto.randomHex(16)
        prefs.edit().putString(KEY_HOOKLINK_DEVICE_ID, fresh).apply()
        fresh
    }

    private fun clearHookLinkPairedGrantIdLocked() {
        val raw = prefs.getString(KEY_HOOKLINK_CONFIG_JSON, null) ?: return
        runCatching {
            val obj = JSONObject(raw)
            if (obj.optString("pairedGrantId", "").isNotBlank()) {
                obj.put("pairedGrantId", "")
                prefs.edit().putString(KEY_HOOKLINK_CONFIG_JSON, obj.toString()).apply()
            }
        }
    }

    fun revokePairedRemoteGrant(
        grantId: String,
        nowEpochSec: Long = System.currentTimeMillis() / 1000L
    ): Boolean = synchronized(lock) {
        val clean = grantId.trim().lowercase()
        val current = listPairedRemoteGrants(nowEpochSec).toMutableList()
        val removed = current.removeAll { it.grantId == clean }
        if (removed) {
            persistPairedRemoteGrantsLocked(current)
        }
        removed
    }

    fun clearAllPairedRemoteGrants() = synchronized(lock) {
        prefs.edit().remove(KEY_PAIRED_REMOTE_GRANTS_JSON).apply()
    }

    private fun persistPairedRemoteGrantsLocked(grants: List<PairedRemoteGrant>) {
        val arr = JSONArray()
        grants.forEach { arr.put(it.toJson()) }
        prefs.edit().putString(KEY_PAIRED_REMOTE_GRANTS_JSON, arr.toString()).apply()
    }

    // ---- 持久化的 MQTT 跨重启防重放与幂等窗口 ----

    private fun ensureMqttReplayWindowLocked(): LanRemoteCrypto.MqttReplayWindow {
        mqttReplayWindowCache?.let { return it }
        val loaded = LanRemoteCrypto.MqttReplayWindow.fromJsonString(
            prefs.getString(KEY_MQTT_REPLAY_WINDOW_JSON, null)
        )
        mqttReplayWindowCache = loaded
        return loaded
    }

    fun canAcceptMqttRequest(reqId: String, seqTsMs: Long, nowMs: Long): Boolean = synchronized(lock) {
        ensureMqttReplayWindowLocked().canAccept(reqId, seqTsMs, nowMs)
    }

    fun recordAcceptedMqttRequest(reqId: String, seqTsMs: Long, nowMs: Long): Boolean = synchronized(lock) {
        val win = ensureMqttReplayWindowLocked()
        val ok = win.checkAndRecord(reqId, seqTsMs, nowMs)
        if (ok) {
            prefs.edit().putString(KEY_MQTT_REPLAY_WINDOW_JSON, win.toJsonString()).apply()
        }
        ok
    }

    fun getMqttRemoteConfig(): MqttRemoteConfig = synchronized(lock) {
        val raw = prefs.getString(KEY_MQTT_REMOTE_JSON, null)
        if (raw.isNullOrBlank()) {
            val def = MqttRemoteConfig.createDefault()
            prefs.edit().putString(KEY_MQTT_REMOTE_JSON, def.toJson().toString()).apply()
            return def
        }
        runCatching { MqttRemoteConfig.fromJson(JSONObject(raw)) }
            .getOrElse { MqttRemoteConfig.createDefault() }
    }

    fun saveMqttRemoteConfig(config: MqttRemoteConfig) = synchronized(lock) {
        val prev = runCatching {
            prefs.getString(KEY_MQTT_REMOTE_JSON, null)?.let { MqttRemoteConfig.fromJson(JSONObject(it)) }
        }.getOrNull()
        prefs.edit().putString(KEY_MQTT_REMOTE_JSON, config.toJson().toString()).apply()
        if (prev != null &&
            (prev.channelKey != config.channelKey ||
                (prev.e2eeKeyHex.isNotBlank() && prev.e2eeKeyHex != config.e2eeKeyHex))
        ) {
            clearAllPairedRemoteGrants()
            bumpCredentialEpochLocked()
        }
    }

    fun getWeChatPushConfig(): WeChatPushConfig = synchronized(lock) {
        val raw = prefs.getString(KEY_WECHAT_PUSH_CONFIG_JSON, null)
        if (raw.isNullOrBlank()) return WeChatPushConfig()
        runCatching { WeChatPushConfig.fromJson(JSONObject(raw)) }
            .getOrElse { WeChatPushConfig() }
    }

    fun saveWeChatPushConfig(config: WeChatPushConfig) = synchronized(lock) {
        prefs.edit().putString(KEY_WECHAT_PUSH_CONFIG_JSON, config.toJson().toString()).apply()
    }

    fun getHookLinkConfig(): com.tjz.padguard.remote.HookLinkConfig = synchronized(lock) {
        val raw = prefs.getString(KEY_HOOKLINK_CONFIG_JSON, null)
        if (raw.isNullOrBlank()) return com.tjz.padguard.remote.HookLinkConfig()
        runCatching { com.tjz.padguard.remote.HookLinkConfig.fromJson(JSONObject(raw)) }
            .getOrElse { com.tjz.padguard.remote.HookLinkConfig() }
    }

    fun saveHookLinkConfig(config: com.tjz.padguard.remote.HookLinkConfig) = synchronized(lock) {
        prefs.edit().putString(KEY_HOOKLINK_CONFIG_JSON, config.toJson().toString()).apply()
    }

    /** 安全加固版家长密码校验：连续输错 5 次锁定 60 秒，防止暴力穷举 */
    fun verifyPinWithLockout(
        inputPin: String,
        nowEpochSec: Long = System.currentTimeMillis() / 1000L
    ): PinVerifyOutcome = synchronized(lock) {
        val lockoutUntil = prefs.getLong(KEY_PIN_LOCKOUT_UNTIL, 0L)
        if (lockoutUntil > nowEpochSec) {
            return PinVerifyOutcome.LockedOut((lockoutUntil - nowEpochSec).toInt())
        }
        if (verifyPin(inputPin)) {
            prefs.edit()
                .putInt(KEY_PIN_FAIL_COUNT, 0)
                .putLong(KEY_PIN_LOCKOUT_UNTIL, 0L)
                .apply()
            return PinVerifyOutcome.Success
        }
        val fails = prefs.getInt(KEY_PIN_FAIL_COUNT, 0) + 1
        if (fails >= MAX_PIN_ATTEMPTS) {
            prefs.edit()
                .putInt(KEY_PIN_FAIL_COUNT, 0)
                .putLong(KEY_PIN_LOCKOUT_UNTIL, nowEpochSec + PIN_LOCKOUT_SECONDS)
                .apply()
            return PinVerifyOutcome.LockedOut(PIN_LOCKOUT_SECONDS.toInt())
        }
        prefs.edit().putInt(KEY_PIN_FAIL_COUNT, fails).apply()
        return PinVerifyOutcome.Invalid(MAX_PIN_ATTEMPTS - fails)
    }

    fun getTotpSecret(): String = synchronized(lock) {
        prefs.getString(KEY_TOTP_SECRET, "") ?: ""
    }

    fun regenerateTotpSecret(): String = synchronized(lock) {
        val fresh = TotpExtensionVerifier.generateRandomSecret(16)
        prefs.edit()
            .putString(KEY_TOTP_SECRET, fresh)
            .remove(KEY_CONSUMED_TOTP)
            .remove(KEY_CONSUMED_TOTP_V2_JSON)
            .putInt(KEY_TOTP_FAIL_COUNT, 0)
            .putLong(KEY_TOTP_LOCKOUT_UNTIL, 0L)
            .apply()
        bumpCredentialEpochLocked()
        fresh
    }

    /** 统一校验 6 位离线指令口令（按时间步精确清理过期项 + 有效窗令牌绝不误淘汰 + 连错 5 次锁定 60 秒） */
    fun verifyAndConsumeTotpAction(inputCode: String, nowEpochSec: Long): TotpVerifyOutcome = synchronized(lock) {
        if (!prefs.getBoolean(KEY_OFFLINE_TOTP_ENABLED, false)) {
            return TotpVerifyOutcome.Invalid
        }
        val lockoutUntil = prefs.getLong(KEY_TOTP_LOCKOUT_UNTIL, 0L)
        if (lockoutUntil > nowEpochSec) {
            return TotpVerifyOutcome.LockedOut((lockoutUntil - nowEpochSec).toInt())
        }

        val secret = getTotpSecret()
        val ledger = TotpExtensionVerifier.ReplayLedger.fromJsonOrLegacySet(
            rawJson = prefs.getString(KEY_CONSUMED_TOTP_V2_JSON, null),
            legacySet = prefs.getStringSet(KEY_CONSUMED_TOTP, null)
        )
        val matchedAction = ledger.verifyAndConsume(secret, inputCode, nowEpochSec)
        if (matchedAction == null) {
            val fails = prefs.getInt(KEY_TOTP_FAIL_COUNT, 0) + 1
            val editor = prefs.edit()
                .putString(KEY_CONSUMED_TOTP_V2_JSON, ledger.toJsonArrayString())
                .remove(KEY_CONSUMED_TOTP)
            if (fails >= 5) {
                editor.putInt(KEY_TOTP_FAIL_COUNT, 0)
                    .putLong(KEY_TOTP_LOCKOUT_UNTIL, nowEpochSec + 60L)
            } else {
                editor.putInt(KEY_TOTP_FAIL_COUNT, fails)
            }
            editor.apply()
            return if (fails >= 5) TotpVerifyOutcome.LockedOut(60) else TotpVerifyOutcome.Invalid
        }

        prefs.edit()
            .putString(KEY_CONSUMED_TOTP_V2_JSON, ledger.toJsonArrayString())
            .remove(KEY_CONSUMED_TOTP)
            .putInt(KEY_TOTP_FAIL_COUNT, 0)
            .putLong(KEY_TOTP_LOCKOUT_UNTIL, 0L)
            .apply()
        TotpVerifyOutcome.Success(matchedAction)
    }

    /** 执行全局类 6 位离线指令（切换今日情景、改今日娱乐总时长、临时跳过本次睡眠）并返回展示文案 */
    fun applyGlobalTotpAction(
        action: TotpAction,
        nowEpochSec: Long,
        today: LocalDate,
        nowTime: LocalTime
    ): String = synchronized(lock) {
        when (action) {
            is TotpAction.BypassSleepOnce -> {
                val endEpoch = getSleepSchedule().computeCurrentWindowEndEpochSec(today, nowTime)
                sleepBypassUntilEpochSec = maxOf(endEpoch, nowEpochSec + 3600L)
                "验证成功！已临时关闭本次睡眠限制（次日自动恢复）"
            }
            is TotpAction.ExitSingleAppFocus -> {
                clearSingleAppFocus()
                "验证成功！已结束单应用专注锁定，恢复正常受控桌面"
            }
            is TotpAction.ScenarioAuto -> {
                setTodayScenarioOverride(today, SpecialScenario.ACTIVE_AUTO)
                clearTodayRewardQuotaOverride()
                "验证成功！今日已恢复为「日常自动（工作日/周末）」"
            }
            is TotpAction.ScenarioHoliday -> {
                setTodayScenarioOverride(today, SpecialScenario.ID_HOLIDAY)
                clearTodayRewardQuotaOverride()
                "验证成功！今日已切换为「节假日居家」情景"
            }
            is TotpAction.ScenarioTravel -> {
                setTodayScenarioOverride(today, SpecialScenario.ID_TRAVEL)
                clearTodayRewardQuotaOverride()
                "验证成功！今日已切换为「出行旅游」情景（单次休息仍生效）"
            }
            is TotpAction.RewardDailyQuota -> {
                setTodayRewardQuotaOverride(today, if (action.minutes <= 0) 0 else action.minutes * 60)
                if (action.minutes <= 0) {
                    "验证成功！今日娱乐总时长已临时调整为不限（单次休息仍生效）"
                } else {
                    "验证成功！今日娱乐总时长已临时调整为 ${action.minutes} 分钟"
                }
            }
            is TotpAction.AppBonus -> "单次加时 ${action.minutes} 分钟"
        }
    }

    // ---- 轻量模式系统时钟跳变（调表）检测 ----

    /**
     * 检测系统挂钟相对单调开机时钟是否发生 > 5 分钟的人为跳变：
     * - 返回非空秒数（正数代表向后快进，负数代表向前回拨）表示刚刚检测到调表行为并已更新基准；
     * - 返回 null 表示正常无异常。
     */
    fun checkSystemClockTamper(
        wallNowMs: Long,
        elapsedNowMs: Long,
        thresholdMs: Long = CLOCK_TAMPER_THRESHOLD_MS
    ): Long? = synchronized(lock) {
        val currentOffset = wallNowMs - elapsedNowMs
        val maxWallSeen = prefs.getLong(KEY_MAX_OBSERVED_WALL_MS, 0L)

        // 新一轮开机或进程首次采样
        if (bootEpochOffsetBaselineMs == null || elapsedNowMs < lastObservedElapsedMs) {
            lastObservedElapsedMs = elapsedNowMs
            bootEpochOffsetBaselineMs = currentOffset
            if (maxWallSeen > 0L && wallNowMs < maxWallSeen - thresholdMs) {
                prefs.edit().putLong(KEY_MAX_OBSERVED_WALL_MS, wallNowMs).apply()
                return (wallNowMs - maxWallSeen) / 1000L
            }
            if (wallNowMs > maxWallSeen) {
                prefs.edit().putLong(KEY_MAX_OBSERVED_WALL_MS, wallNowMs).apply()
            }
            return null
        }

        lastObservedElapsedMs = elapsedNowMs
        val baseline = bootEpochOffsetBaselineMs ?: currentOffset
        val driftMs = currentOffset - baseline
        if (abs(driftMs) > thresholdMs) {
            bootEpochOffsetBaselineMs = currentOffset
            prefs.edit().putLong(KEY_MAX_OBSERVED_WALL_MS, wallNowMs).apply()
            return driftMs / 1000L
        }
        if (wallNowMs - maxWallSeen >= 60_000L) {
            prefs.edit().putLong(KEY_MAX_OBSERVED_WALL_MS, wallNowMs).apply()
        }
        null
    }

    var guardMode: GuardMode
        get() = synchronized(lock) {
            GuardMode.fromName(prefs.getString(KEY_GUARD_MODE, null)) ?: GuardMode.LOCKED
        }
        set(value) = synchronized(lock) {
            prefs.edit().putString(KEY_GUARD_MODE, value.name).apply()
        }

    val isGuardActive: Boolean
        get() = guardMode == GuardMode.LOCKED

    val isKioskLockedMode: Boolean
        get() = guardMode == GuardMode.LOCKED

    val isPermanentUnlocked: Boolean
        get() = guardMode == GuardMode.PERMANENT_UNLOCKED

    var preserveFullScreenGesture: Boolean
        get() = synchronized(lock) { prefs.getBoolean(KEY_PRESERVE_FSG, true) }
        set(value) = synchronized(lock) {
            prefs.edit().putBoolean(KEY_PRESERVE_FSG, value).apply()
        }

    var edgeGestureInLockedMode: Boolean
        get() = synchronized(lock) { prefs.getBoolean(KEY_EDGE_GESTURE_LOCKED, true) }
        set(value) = synchronized(lock) {
            prefs.edit().putBoolean(KEY_EDGE_GESTURE_LOCKED, value).apply()
        }

    /** 手机竖屏桌面每行应用列数（默认 3 列接近 iPhone 桌面，可选 2 列大卡片；不影响平板） */
    var phoneGridColumns: Int
        get() = synchronized(lock) { prefs.getInt(KEY_PHONE_GRID_COLUMNS, 3).coerceIn(2, 3) }
        set(value) = synchronized(lock) {
            prefs.edit().putInt(KEY_PHONE_GRID_COLUMNS, value.coerceIn(2, 3)).apply()
        }

    var warningLeadSec: Int
        get() = synchronized(lock) { prefs.getInt(KEY_WARNING_LEAD_SEC, 60) }
        set(value) = synchronized(lock) {
            prefs.edit().putInt(KEY_WARNING_LEAD_SEC, value.coerceIn(15, 300)).apply()
        }

    /** 临时解锁有效期缓冲（分钟）：默认 30（即 剩余时长 + 30 分钟 后过期清零）；0 表示当日有效（至次日 00:30） */
    var bonusExpiryBufferMinutes: Int
        get() = synchronized(lock) {
            prefs.getInt(
                KEY_BONUS_EXPIRY_BUFFER_MIN,
                com.tjz.padguard.engine.TemporaryBonusPolicy.DEFAULT_BONUS_EXPIRY_BUFFER_MIN
            ).coerceIn(0, com.tjz.padguard.engine.TemporaryBonusPolicy.MAX_BONUS_EXPIRY_BUFFER_MIN)
        }
        set(value) = synchronized(lock) {
            prefs.edit().putInt(
                KEY_BONUS_EXPIRY_BUFFER_MIN,
                value.coerceIn(0, com.tjz.padguard.engine.TemporaryBonusPolicy.MAX_BONUS_EXPIRY_BUFFER_MIN)
            ).apply()
        }

    var updateManifestUrl: String
        get() = synchronized(lock) {
            val saved = prefs.getString(KEY_UPDATE_MANIFEST_URL, null)?.trim().orEmpty()
            when {
                saved.isEmpty() -> DEFAULT_UPDATE_MANIFEST_URL
                saved == OFFICIAL_LITE_MANIFEST_URL || saved == OFFICIAL_FACE_MANIFEST_URL ->
                    DEFAULT_UPDATE_MANIFEST_URL
                saved.contains("altjz/apk-dist", ignoreCase = true) ->
                    DEFAULT_UPDATE_MANIFEST_URL
                else -> saved
            }
        }
        set(value) = synchronized(lock) {
            val clean = value.trim()
            if (clean.isEmpty() || com.tjz.padguard.updater.SilentApkUpdater.isValidUpdateUrl(clean)) {
                prefs.edit().putString(KEY_UPDATE_MANIFEST_URL, clean).apply()
            }
        }

    /**
     * 可选局域网镜像基址列表（逗号或换行分隔，如 http://192.168.x.x）；
     * 默认读取构建时注入的 BuildConfig.DEFAULT_LAN_OTA_MIRROR_BASES（公开源码默认为空）。
     * 与 updateManifestUrl 一样，导入外部配置备份时自动忽略以防篡改更新源。
     */
    var lanUpdateMirrorBases: String
        get() = synchronized(lock) {
            if (!prefs.contains(KEY_LAN_UPDATE_MIRROR_BASES)) {
                com.tjz.padguard.BuildConfig.DEFAULT_LAN_OTA_MIRROR_BASES.trim()
            } else {
                prefs.getString(KEY_LAN_UPDATE_MIRROR_BASES, null)?.trim().orEmpty()
            }
        }
        set(value) = synchronized(lock) {
            prefs.edit().putString(KEY_LAN_UPDATE_MIRROR_BASES, value.trim()).apply()
        }

    fun resolveUpdateManifestCandidates(
        primaryUrl: String = updateManifestUrl,
        editionManifestFile: String = if (com.tjz.padguard.BuildConfig.FACE_EDITION_ENABLED) "version-face.json" else "version.json"
    ): List<String> {
        val out = LinkedHashSet<String>()
        out.addAll(
            com.tjz.padguard.updater.SilentApkUpdater.expandLanMirrorUrls(
                rawBases = lanUpdateMirrorBases,
                manifestFileName = editionManifestFile
            )
        )
        val cleanPrimary = primaryUrl.trim()
        if (cleanPrimary.isNotEmpty()) {
            out.add(cleanPrimary)
        }
        return out.toList()
    }

    var parentFingerprintEnabled: Boolean
        get() = synchronized(lock) { prefs.getBoolean(KEY_PARENT_FINGERPRINT_ENABLED, true) }
        set(value) = synchronized(lock) {
            prefs.edit().putBoolean(KEY_PARENT_FINGERPRINT_ENABLED, value).apply()
        }

    var themeMode: AppThemeMode
        get() = synchronized(lock) {
            AppThemeMode.fromName(prefs.getString(KEY_THEME_MODE, AppThemeMode.SYSTEM.name))
        }
        set(value) = synchronized(lock) {
            prefs.edit().putString(KEY_THEME_MODE, value.name).apply()
        }

    var autoSilentUpdateEnabled: Boolean
        get() = synchronized(lock) { prefs.getBoolean(KEY_AUTO_SILENT_UPDATE, false) }
        set(value) = synchronized(lock) {
            prefs.edit().putBoolean(KEY_AUTO_SILENT_UPDATE, value).apply()
        }

    var lastUpdateCheckEpochSec: Long
        get() = synchronized(lock) { prefs.getLong(KEY_LAST_UPDATE_CHECK, 0L) }
        set(value) = synchronized(lock) {
            prefs.edit().putLong(KEY_LAST_UPDATE_CHECK, value).apply()
        }

    // ---- 全局情景管理 ----

    var activeScenarioId: String
        get() = synchronized(lock) {
            prefs.getString(KEY_ACTIVE_SCENARIO, SpecialScenario.ACTIVE_AUTO)
                ?.takeIf { it.isNotBlank() } ?: SpecialScenario.ACTIVE_AUTO
        }
        set(value) = synchronized(lock) {
            prefs.edit()
                .putString(KEY_ACTIVE_SCENARIO, value)
                .remove(KEY_TODAY_SCENARIO_DATE)
                .remove(KEY_TODAY_SCENARIO_ID)
                .apply()
        }

    fun setTodayScenarioOverride(today: LocalDate, scenarioId: String) = synchronized(lock) {
        prefs.edit()
            .putString(KEY_TODAY_SCENARIO_DATE, today.toString())
            .putString(KEY_TODAY_SCENARIO_ID, scenarioId)
            .apply()
    }

    fun resolveEffectiveScenarioId(today: LocalDate): String = synchronized(lock) {
        val ovDate = prefs.getString(KEY_TODAY_SCENARIO_DATE, null)
        val ovId = prefs.getString(KEY_TODAY_SCENARIO_ID, null)
        if (ovDate == today.toString() && !ovId.isNullOrBlank()) ovId else activeScenarioId
    }

    fun describeActiveScenario(today: LocalDate): String {
        val effId = resolveEffectiveScenarioId(today)
        if (effId == SpecialScenario.ACTIVE_AUTO) {
            val isWeekend = today.dayOfWeek == DayOfWeek.SATURDAY || today.dayOfWeek == DayOfWeek.SUNDAY
            return if (isWeekend) "日常自动（周末）" else "日常自动（工作日）"
        }
        val special = getSpecialScenarios().firstOrNull { it.id == effId }
        return special?.name ?: "特殊情景"
    }

    fun getSpecialScenarios(): List<SpecialScenario> = synchronized(lock) {
        val raw = prefs.getString(KEY_SPECIAL_SCENARIOS_JSON, null)
        if (raw.isNullOrBlank()) return SpecialScenario.defaults()
        val parsed = runCatching {
            val arr = JSONArray(raw)
            buildList {
                for (i in 0 until arr.length()) {
                    arr.optJSONObject(i)?.let { add(SpecialScenario.fromJson(it)) }
                }
            }
        }.getOrDefault(emptyList())
        parsed.ifEmpty { SpecialScenario.defaults() }
    }

    fun upsertSpecialScenario(scenario: SpecialScenario) = synchronized(lock) {
        val current = getSpecialScenarios().toMutableList()
        val idx = current.indexOfFirst { it.id == scenario.id }
        if (idx >= 0) current[idx] = scenario else current.add(scenario)
        persistSpecialScenariosLocked(current)
    }

    fun deleteSpecialScenario(id: String): Boolean = synchronized(lock) {
        if (id == SpecialScenario.ID_HOLIDAY || id == SpecialScenario.ID_TRAVEL) return false
        val current = getSpecialScenarios().toMutableList()
        val removed = current.removeAll { it.id == id }
        if (!removed) return false
        persistSpecialScenariosLocked(current)
        if (activeScenarioId == id) {
            activeScenarioId = SpecialScenario.ACTIVE_AUTO
        }
        true
    }

    private fun persistSpecialScenariosLocked(list: List<SpecialScenario>) {
        val arr = JSONArray()
        list.forEach { arr.put(it.toJson()) }
        prefs.edit().putString(KEY_SPECIAL_SCENARIOS_JSON, arr.toString()).apply()
    }

    fun setTodayRewardQuotaOverride(today: LocalDate, quotaSec: Int) = synchronized(lock) {
        prefs.edit()
            .putString(KEY_TODAY_REWARD_QUOTA_DATE, today.toString())
            .putInt(KEY_TODAY_REWARD_QUOTA_SEC, quotaSec.coerceAtLeast(0))
            .apply()
    }

    fun clearTodayRewardQuotaOverride() = synchronized(lock) {
        prefs.edit()
            .remove(KEY_TODAY_REWARD_QUOTA_DATE)
            .remove(KEY_TODAY_REWARD_QUOTA_SEC)
            .apply()
    }

    fun getTodayRewardQuotaOverrideSec(today: LocalDate): Int? = synchronized(lock) {
        val ovDate = prefs.getString(KEY_TODAY_REWARD_QUOTA_DATE, null)
        if (ovDate != today.toString() || !prefs.contains(KEY_TODAY_REWARD_QUOTA_SEC)) return null
        prefs.getInt(KEY_TODAY_REWARD_QUOTA_SEC, -1).takeIf { it >= 0 }
    }

    // ---- 睡眠时间配置 ----

    fun getSleepSchedule(): SleepScheduleConfig = synchronized(lock) {
        val raw = prefs.getString(KEY_SLEEP_SCHEDULE_JSON, null) ?: return SleepScheduleConfig()
        runCatching { SleepScheduleConfig.fromJson(JSONObject(raw)) }
            .getOrDefault(SleepScheduleConfig())
    }

    fun saveSleepSchedule(config: SleepScheduleConfig) = synchronized(lock) {
        prefs.edit().putString(KEY_SLEEP_SCHEDULE_JSON, config.toJson().toString()).apply()
    }

    var sleepBypassUntilEpochSec: Long
        get() = synchronized(lock) { prefs.getLong(KEY_SLEEP_BYPASS_UNTIL, 0L) }
        set(value) = synchronized(lock) {
            prefs.edit().putLong(KEY_SLEEP_BYPASS_UNTIL, value).apply()
        }

    var homeworkStudyOnlyEnabled: Boolean
        get() = synchronized(lock) { prefs.getBoolean(KEY_HOMEWORK_STUDY_ONLY, false) }
        set(value) = synchronized(lock) {
            prefs.edit().putBoolean(KEY_HOMEWORK_STUDY_ONLY, value).apply()
            if (value) {
                revokeAllTemporaryBonusesLocked()
            }
        }

    /** 整机停用锁：锁住全部应用（含学习），不随时间到期自动解除，仅保留紧急呼叫 */
    var deviceFrozenEnabled: Boolean
        get() = synchronized(lock) { prefs.getBoolean(KEY_DEVICE_FROZEN_ENABLED, false) }
        set(value) = synchronized(lock) {
            val ed = prefs.edit().putBoolean(KEY_DEVICE_FROZEN_ENABLED, value)
            if (value) {
                ed.putLong(KEY_DEVICE_FROZEN_AUTO_RELOCK_EPOCH, 0L)
            }
            ed.apply()
            if (value) {
                revokeAllTemporaryBonusesLocked()
            }
        }

    /** 可选「临时外出启用」自动重新整机停用时间戳（0 表示不自动重锁） */
    var deviceFrozenAutoRelockEpochSec: Long
        get() = synchronized(lock) { prefs.getLong(KEY_DEVICE_FROZEN_AUTO_RELOCK_EPOCH, 0L) }
        set(value) = synchronized(lock) {
            prefs.edit().putLong(KEY_DEVICE_FROZEN_AUTO_RELOCK_EPOCH, value.coerceAtLeast(0L)).apply()
        }

    /** 检查当前是否处于整机停用态（若临时外出启用倒计时已到点，自动重新进入整机停用） */
    fun isDeviceFrozenEffective(nowEpochSec: Long = System.currentTimeMillis() / 1000L): Boolean = synchronized(lock) {
        if (prefs.getBoolean(KEY_DEVICE_FROZEN_ENABLED, false)) return true
        val relockAt = prefs.getLong(KEY_DEVICE_FROZEN_AUTO_RELOCK_EPOCH, 0L)
        if (relockAt > 0L && nowEpochSec >= relockAt) {
            prefs.edit()
                .putBoolean(KEY_DEVICE_FROZEN_ENABLED, true)
                .putLong(KEY_DEVICE_FROZEN_AUTO_RELOCK_EPOCH, 0L)
                .apply()
            return true
        }
        false
    }

    /** 预设家长紧急联系人（最多 3 个，整机停用态下孩子可一键呼叫） */
    fun getEmergencyContacts(): List<EmergencyContact> = synchronized(lock) {
        val raw = prefs.getString(KEY_EMERGENCY_CONTACTS_JSON, null)
        if (raw.isNullOrBlank()) return emptyList()
        runCatching {
            val arr = JSONArray(raw)
            buildList {
                for (i in 0 until arr.length()) {
                    arr.optJSONObject(i)?.let { EmergencyContact.fromJson(it)?.let(::add) }
                }
            }
        }.getOrDefault(emptyList())
    }

    fun saveEmergencyContacts(contacts: List<EmergencyContact>) = synchronized(lock) {
        val arr = JSONArray()
        contacts.take(3).forEach { arr.put(it.toJson()) }
        prefs.edit().putString(KEY_EMERGENCY_CONTACTS_JSON, arr.toString()).apply()
    }

    // ---- 单应用专注锁定 ----

    fun getSingleAppFocus(): SingleAppFocusConfig = synchronized(lock) {
        val raw = prefs.getString(KEY_SINGLE_APP_FOCUS_JSON, null) ?: return SingleAppFocusConfig()
        runCatching { SingleAppFocusConfig.fromJson(JSONObject(raw)) }
            .getOrDefault(SingleAppFocusConfig())
    }

    fun enableSingleAppFocus(packageName: String, appLabel: String, unlimitedDuringFocus: Boolean) = synchronized(lock) {
        val cfg = SingleAppFocusConfig(
            active = true,
            packageName = packageName,
            appLabel = appLabel,
            unlimitedDuringFocus = unlimitedDuringFocus
        )
        prefs.edit().putString(KEY_SINGLE_APP_FOCUS_JSON, cfg.toJson().toString()).apply()
        revokeAllTemporaryBonusesLocked(keepPackages = setOf(packageName))
    }

    fun clearSingleAppFocus() = synchronized(lock) {
        prefs.edit().putString(KEY_SINGLE_APP_FOCUS_JSON, SingleAppFocusConfig().toJson().toString()).apply()
    }

    // ---- 可保存的常用单次/休息时间档位 ----

    fun getTimePresets(): List<TimePreset> = synchronized(lock) {
        val raw = prefs.getString(KEY_TIME_PRESETS_JSON, null)
        if (raw.isNullOrBlank()) return TimePreset.defaults()
        val parsed = runCatching {
            val arr = JSONArray(raw)
            buildList {
                for (i in 0 until arr.length()) {
                    arr.optJSONObject(i)?.let { add(TimePreset.fromJson(it)) }
                }
            }
        }.getOrDefault(emptyList())
        parsed.ifEmpty { TimePreset.defaults() }
    }

    fun upsertTimePreset(preset: TimePreset) = synchronized(lock) {
        val list = getTimePresets().toMutableList()
        val idx = list.indexOfFirst { it.id == preset.id }
        if (idx >= 0) list[idx] = preset else list.add(preset)
        persistTimePresetsLocked(list)
    }

    fun deleteTimePreset(id: String): Boolean = synchronized(lock) {
        val list = getTimePresets().toMutableList()
        if (list.size <= 1) return false
        val removed = list.removeAll { it.id == id }
        if (removed) persistTimePresetsLocked(list)
        removed
    }

    private fun persistTimePresetsLocked(presets: List<TimePreset>) {
        val arr = JSONArray()
        presets.forEach { arr.put(it.toJson()) }
        prefs.edit().putString(KEY_TIME_PRESETS_JSON, arr.toString()).apply()
    }

    // ---- 可选「跨分类总时长上限池」管理 ----

    fun getQuotaPools(): List<QuotaPoolConfig> = synchronized(lock) {
        val raw = prefs.getString(KEY_QUOTA_POOLS_JSON, null) ?: return emptyList()
        runCatching {
            val arr = JSONArray(raw)
            buildList {
                for (i in 0 until arr.length()) {
                    arr.optJSONObject(i)?.let { add(QuotaPoolConfig.fromJson(it)) }
                }
            }
        }.getOrDefault(emptyList())
    }

    fun upsertQuotaPool(pool: QuotaPoolConfig) = synchronized(lock) {
        val list = getQuotaPools().toMutableList()
        val idx = list.indexOfFirst { it.id == pool.id }
        if (idx >= 0) list[idx] = pool else list.add(pool)
        persistQuotaPoolsLocked(list)
    }

    fun deleteQuotaPool(poolId: String): Boolean = synchronized(lock) {
        val list = getQuotaPools().toMutableList()
        val removed = list.removeAll { it.id == poolId }
        if (removed) persistQuotaPoolsLocked(list)
        removed
    }

    private fun persistQuotaPoolsLocked(pools: List<QuotaPoolConfig>) {
        val arr = JSONArray()
        pools.forEach { arr.put(it.toJson()) }
        prefs.edit().putString(KEY_QUOTA_POOLS_JSON, arr.toString()).apply()
    }

    /** 计算指定总时长池内所有分类在今天的累计已用秒数（含共享分类下的 CUSTOM_STANDALONE 独立规则应用） */
    fun computeQuotaPoolUsedSec(
        pool: QuotaPoolConfig,
        states: Map<String, AppRuntimeState>,
        todayKey: String,
        overrideKey: String? = null,
        overrideState: AppRuntimeState? = null
    ): Int {
        val catMap = getCategoryMap()
        val rulesByCat = getAllRules().values.groupBy { it.categoryId }
        var total = 0
        for (catId in pool.categoryIds.distinct()) {
            val cat = catMap[catId] ?: continue
            if (cat.sharedTimingEnabled) {
                val k = AppRuntimeState.categoryStateKey(catId)
                val st = if (k == overrideKey && overrideState != null) overrideState else states[k]
                if (st != null && st.dateKey == todayKey) {
                    total += st.todayUsedSec
                }
            } else {
                val catRules = rulesByCat[catId].orEmpty()
                for (r in catRules) {
                    val st = if (r.packageName == overrideKey && overrideState != null) overrideState else states[r.packageName]
                    if (st != null && st.dateKey == todayKey) {
                        total += st.todayUsedSec
                    }
                }
            }
        }
        return total
    }

    // ---- 动态自定义分类管理 ----

    fun getCategories(): List<CategoryConfig> = synchronized(lock) {
        val raw = prefs.getString(KEY_CATEGORIES_JSON, null)
        if (raw.isNullOrBlank()) return CategoryConfig.defaults()
        val parsed = runCatching {
            val arr = JSONArray(raw)
            buildList {
                for (i in 0 until arr.length()) {
                    arr.optJSONObject(i)?.let { add(CategoryConfig.fromJson(it)) }
                }
            }
        }.getOrDefault(emptyList())
        if (parsed.isEmpty()) CategoryConfig.defaults() else parsed.sortedBy { it.sortOrder }
    }

    fun getCategoryMap(): Map<String, CategoryConfig> =
        getCategories().associateBy { it.id }

    fun upsertCategory(category: CategoryConfig) = synchronized(lock) {
        val current = getCategories().toMutableList()
        val idx = current.indexOfFirst { it.id == category.id }
        if (idx >= 0) {
            current[idx] = category
        } else {
            val nextOrder = (current.maxOfOrNull { it.sortOrder } ?: -1) + 1
            current.add(category.copy(sortOrder = nextOrder))
        }
        persistCategoriesLocked(current)
    }

    fun moveCategoryOrder(categoryId: String, direction: Int): Boolean = synchronized(lock) {
        val current = getCategories().toMutableList()
        val idx = current.indexOfFirst { it.id == categoryId }
        if (idx < 0) return false
        val targetIdx = idx + direction
        if (targetIdx !in current.indices) return false
        val item = current.removeAt(idx)
        current.add(targetIdx, item)
        val normalized = current.mapIndexed { order, cat -> cat.copy(sortOrder = order) }
        persistCategoriesLocked(normalized)
        true
    }

    fun deleteCategory(categoryId: String): Boolean = synchronized(lock) {
        val current = getCategories().toMutableList()
        if (current.size <= 1) return false
        val removed = current.removeAll { it.id == categoryId }
        if (!removed) return false
        val fallbackId = current.first().id
        persistCategoriesLocked(current)

        val rules = getAllRules().toMutableMap()
        var rulesChanged = false
        for ((pkg, rule) in rules) {
            if (rule.categoryId == categoryId) {
                rules[pkg] = rule.copy(categoryId = fallbackId)
                rulesChanged = true
            }
        }
        if (rulesChanged) {
            persistRulesLocked(rules.values)
        }
        true
    }

    private fun persistCategoriesLocked(categories: List<CategoryConfig>) {
        val arr = JSONArray()
        categories.forEach { arr.put(it.toJson()) }
        prefs.edit().putString(KEY_CATEGORIES_JSON, arr.toString()).apply()
    }

    /** 可选「极致防破解模式」：锁定态禁用 USB 调试、USB 传文件与外接存储，解锁后自动放开 */
    var strictAntiBypassEnabled: Boolean
        get() = synchronized(lock) { prefs.getBoolean(KEY_STRICT_ANTI_BYPASS, false) }
        set(value) = synchronized(lock) {
            prefs.edit().putBoolean(KEY_STRICT_ANTI_BYPASS, value).apply()
        }

    /** 是否启用离线 6 位 TOTP 动态口令（高级选项，默认关闭；关闭后申请临时解锁不显示离线口令入口，且拒绝校验离线口令） */
    var offlineTotpEnabled: Boolean
        get() = synchronized(lock) { prefs.getBoolean(KEY_OFFLINE_TOTP_ENABLED, false) }
        set(value) = synchronized(lock) {
            prefs.edit().putBoolean(KEY_OFFLINE_TOTP_ENABLED, value).apply()
        }

    /** 首页点击时钟区域是否联动打开时钟 App（默认开启，并自动纳入白名单） */
    var clockAppEnabled: Boolean
        get() = synchronized(lock) { prefs.getBoolean(KEY_CLOCK_APP_ENABLED, true) }
        set(value) = synchronized(lock) {
            prefs.edit().putBoolean(KEY_CLOCK_APP_ENABLED, value).apply()
        }

    /** 自定义时钟 App 包名（留空表示自动识别各品牌系统默认时钟） */
    var clockAppPackageName: String
        get() = synchronized(lock) { prefs.getString(KEY_CLOCK_APP_PACKAGE, "") ?: "" }
        set(value) = synchronized(lock) {
            prefs.edit().putString(KEY_CLOCK_APP_PACKAGE, value.trim()).apply()
        }

    fun resolveEffectiveClockPackage(context: Context): String? {
        if (!clockAppEnabled) return null
        val custom = clockAppPackageName
        if (custom.isNotBlank() && context.packageManager.getLaunchIntentForPackage(custom) != null) {
            return custom
        }
        return OemCompatibility.resolveDefaultClockPackage(context)
    }

    /**
     * VULN-13：升级前自动备份写入应用私有目录 filesDir/auto_backups/（最多保留最近 5 份），
     * 严禁将包含规则与列表的备份静默写入孩子可访问的公共 Download 目录。
     */
    fun autoBackupToPrivateDir(context: Context, versionTag: String = ""): String? {
        val json = exportConfigBackupJson()
        val ts = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss"))
        val verPart = versionTag.trim().removePrefix("v").takeIf { it.isNotBlank() }?.let { "v$it-" } ?: ""
        val fileName = "padguard-auto-backup-${verPart}${ts}.json"
        return runCatching {
            val dir = File(context.filesDir, "auto_backups").apply { mkdirs() }
            val target = File(dir, fileName)
            target.writeText(json, Charsets.UTF_8)
            val existing = dir.listFiles { f -> f.isFile && f.name.endsWith(".json") }
                ?.sortedByDescending { it.lastModified() }
                .orEmpty()
            if (existing.size > MAX_AUTO_BACKUPS) {
                existing.drop(MAX_AUTO_BACKUPS).forEach { runCatching { it.delete() } }
            }
            target.absolutePath
        }.getOrNull()
    }

    /** 生成覆盖默认、工作日、周末及全部特殊情景的统一规则映射 */
    fun buildUnifiedScenarioRules(rule: ScheduleRule): Map<String, ScheduleRule> {
        val map = linkedMapOf<String, ScheduleRule>(
            CategoryConfig.KEY_DEFAULT to rule,
            SpecialScenario.KEY_WEEKDAY to rule,
            SpecialScenario.KEY_WEEKEND to rule
        )
        getSpecialScenarios().forEach { sp ->
            map[sp.id] = rule
        }
        return map
    }

    fun buildUnlimitedScenarioRules(): Map<String, ScheduleRule> {
        return buildUnifiedScenarioRules(ScheduleRule.unlimited())
    }

    fun isCategoryAllScenariosUnlimited(cat: CategoryConfig): Boolean {
        val keys = mutableListOf(SpecialScenario.KEY_WEEKDAY, SpecialScenario.KEY_WEEKEND)
        getSpecialScenarios().forEach { keys.add(it.id) }
        return keys.all { key -> cat.ruleForScenario(key).isCompletelyUnlimited }
    }

    data class ConfigBackupSummary(
        val schemaVersion: Int,
        val exportedAt: String,
        val categoryCount: Int,
        val appRuleCount: Int,
        val allowedAppCount: Int,
        val presetCount: Int,
        val scenarioCount: Int
    )

    fun exportConfigBackupJson(): String = synchronized(lock) {
        val root = JSONObject().apply {
            put("format", BACKUP_FORMAT_TAG)
            put("schemaVersion", BACKUP_SCHEMA_VERSION)
            put("exportedAt", LocalDate.now().toString())

            val catsArr = JSONArray()
            getCategories().forEach { catsArr.put(it.toJson()) }
            put("categories", catsArr)

            val rulesArr = JSONArray()
            getAllRules().values.forEach { rulesArr.put(it.toJson()) }
            put("appRules", rulesArr)

            val presetsArr = JSONArray()
            getTimePresets().forEach { presetsArr.put(it.toJson()) }
            put("timePresets", presetsArr)

            val scenariosArr = JSONArray()
            getSpecialScenarios().forEach { scenariosArr.put(it.toJson()) }
            put("specialScenarios", scenariosArr)

            val poolsArr = JSONArray()
            getQuotaPools().forEach { poolsArr.put(it.toJson()) }
            put("quotaPools", poolsArr)

            put("sleepSchedule", getSleepSchedule().toJson())
            put("activeScenarioId", activeScenarioId)
            put("warningLeadSec", warningLeadSec)
            put("bonusExpiryBufferMinutes", bonusExpiryBufferMinutes)
            put("preserveFullScreenGesture", preserveFullScreenGesture)
            put("edgeGestureInLockedMode", edgeGestureInLockedMode)
            put("autoSilentUpdateEnabled", autoSilentUpdateEnabled)
            put("clockAppEnabled", clockAppEnabled)
            put("clockAppPackageName", clockAppPackageName)
            put("strictAntiBypassEnabled", strictAntiBypassEnabled)
            put("offlineTotpEnabled", offlineTotpEnabled)
            put("multiChildRenewalMinutes", multiChildRenewalMinutes)
            val childOvMap = getAllChildPolicyOverrides()
            if (childOvMap.isNotEmpty()) {
                put("childPolicyOverridesRaw", MultiChildSessionPolicy.encodeOverridesMap(childOvMap))
            }
        }
        root.toString(2)
    }

    /** 校验并预览备份 JSON 的概要信息（含体积与条目上限边界检查） */
    fun previewConfigBackup(rawJson: String): Result<ConfigBackupSummary> {
        return runCatching {
            if (rawJson.length > MAX_BACKUP_JSON_CHARS) {
                throw IllegalArgumentException("备份文件体积超过 512KB 安全上限")
            }
            val trimmed = rawJson.trim()
            if (trimmed.isEmpty()) throw IllegalArgumentException("备份内容为空")
            val root = JSONObject(trimmed)
            val format = root.optString("format", "")
            if (format.isNotBlank() && format != BACKUP_FORMAT_TAG) {
                throw IllegalArgumentException("不是青芽守护的配置文件（format=$format）")
            }
            val catsArr = root.optJSONArray("categories")
                ?: throw IllegalArgumentException("配置文件缺少分类数据（categories）")
            if (catsArr.length() > MAX_BACKUP_CATEGORIES) {
                throw IllegalArgumentException("分类数量超过上限（最多 $MAX_BACKUP_CATEGORIES 个）")
            }
            val rulesArr = root.optJSONArray("appRules") ?: JSONArray()
            if (rulesArr.length() > MAX_BACKUP_RULES) {
                throw IllegalArgumentException("应用规则数量超过上限（最多 $MAX_BACKUP_RULES 条）")
            }
            val presetsArr = root.optJSONArray("timePresets") ?: JSONArray()
            val scenariosArr = root.optJSONArray("specialScenarios") ?: JSONArray()

            var allowedCount = 0
            for (i in 0 until rulesArr.length()) {
                val obj = rulesArr.optJSONObject(i) ?: continue
                if (obj.optBoolean("allowedInLauncher", false)) allowedCount++
            }
            ConfigBackupSummary(
                schemaVersion = root.optInt("schemaVersion", 1),
                exportedAt = root.optString("exportedAt", "未知日期"),
                categoryCount = catsArr.length(),
                appRuleCount = rulesArr.length(),
                allowedAppCount = allowedCount,
                presetCount = presetsArr.length(),
                scenarioCount = scenariosArr.length()
            )
        }
    }

    /**
     * 导入并覆盖恢复策略配置（VULN-12 安全加固）：
     * - 限制大小 <= 512KB，分类 <= 32，规则 <= 500；
     * - 默认忽略备份中的 updateManifestUrl（防第三方备份篡改 OTA 源）；
     * - 严格校验 clockAppPackageName 必须为已知系统时钟或本机系统应用，否则自动清空回退为系统默认时钟；
     * - 修复 autoSilentUpdateEnabled 默认回退值为 false。
     */
    fun importConfigBackupJson(rawJson: String): Result<ConfigBackupSummary> = synchronized(lock) {
        val preview = previewConfigBackup(rawJson)
        if (preview.isFailure) return preview

        runCatching {
            val root = JSONObject(rawJson.trim())

            val catsArr = root.optJSONArray("categories") ?: JSONArray()
            val parsedCats = buildList {
                for (i in 0 until catsArr.length()) {
                    catsArr.optJSONObject(i)?.let { add(CategoryConfig.fromJson(it)) }
                }
            }.sortedBy { it.sortOrder }.mapIndexed { idx, cat -> cat.copy(sortOrder = idx) }
            if (parsedCats.isEmpty()) {
                throw IllegalArgumentException("备份中的分类列表为空，已中止导入")
            }
            persistCategoriesLocked(parsedCats)

            val validCatIds = parsedCats.map { it.id }.toSet()
            val fallbackCatId = parsedCats.first().id
            val rulesArr = root.optJSONArray("appRules") ?: JSONArray()
            val parsedRules = buildList {
                for (i in 0 until rulesArr.length()) {
                    rulesArr.optJSONObject(i)?.let { obj ->
                        val r = AppRule.fromJson(obj)
                        val fixedCat = if (r.categoryId in validCatIds) r.categoryId else fallbackCatId
                        add(r.copy(categoryId = fixedCat))
                    }
                }
            }
            persistRulesLocked(parsedRules)

            root.optJSONArray("timePresets")?.let { arr ->
                val list = buildList {
                    for (i in 0 until minOf(arr.length(), 32)) {
                        arr.optJSONObject(i)?.let { add(TimePreset.fromJson(it)) }
                    }
                }
                if (list.isNotEmpty()) persistTimePresetsLocked(list)
            }

            root.optJSONArray("specialScenarios")?.let { arr ->
                val list = buildList {
                    for (i in 0 until minOf(arr.length(), 32)) {
                        arr.optJSONObject(i)?.let { add(SpecialScenario.fromJson(it)) }
                    }
                }
                if (list.isNotEmpty()) persistSpecialScenariosLocked(list)
            }

            root.optJSONArray("quotaPools")?.let { arr ->
                val list = buildList {
                    for (i in 0 until minOf(arr.length(), 32)) {
                        arr.optJSONObject(i)?.let { add(QuotaPoolConfig.fromJson(it)) }
                    }
                }
                persistQuotaPoolsLocked(list)
            }

            root.optJSONObject("sleepSchedule")?.let {
                saveSleepSchedule(SleepScheduleConfig.fromJson(it))
            }
            if (root.has("activeScenarioId")) {
                activeScenarioId = root.optString("activeScenarioId", SpecialScenario.ACTIVE_AUTO)
            }
            if (root.has("warningLeadSec")) {
                warningLeadSec = root.optInt("warningLeadSec", 60)
            }
            if (root.has("bonusExpiryBufferMinutes")) {
                bonusExpiryBufferMinutes = root.optInt(
                    "bonusExpiryBufferMinutes",
                    com.tjz.padguard.engine.TemporaryBonusPolicy.DEFAULT_BONUS_EXPIRY_BUFFER_MIN
                )
            }
            if (root.has("preserveFullScreenGesture")) {
                preserveFullScreenGesture = root.optBoolean("preserveFullScreenGesture", true)
            }
            if (root.has("edgeGestureInLockedMode")) {
                edgeGestureInLockedMode = root.optBoolean("edgeGestureInLockedMode", true)
            }
            // 安全策略：忽略备份中的 updateManifestUrl，防止恶意配置劫持静默更新源
            if (root.has("autoSilentUpdateEnabled")) {
                autoSilentUpdateEnabled = root.optBoolean("autoSilentUpdateEnabled", false)
            }
            if (root.has("clockAppEnabled")) {
                clockAppEnabled = root.optBoolean("clockAppEnabled", true)
            }
            if (root.has("clockAppPackageName")) {
                val candidateClock = root.optString("clockAppPackageName", "").trim()
                val isSysClock = isInstalledSystemPackage(candidateClock)
                clockAppPackageName = if (EssentialPackagePolicy.isSafeImportedClockPackage(candidateClock, isSysClock)) {
                    candidateClock
                } else {
                    ""
                }
            }
            if (root.has("strictAntiBypassEnabled")) {
                strictAntiBypassEnabled = root.optBoolean("strictAntiBypassEnabled", false)
            }
            if (root.has("offlineTotpEnabled")) {
                offlineTotpEnabled = root.optBoolean("offlineTotpEnabled", false)
            }
            if (root.has("multiChildRenewalMinutes")) {
                multiChildRenewalMinutes = root.optInt(
                    "multiChildRenewalMinutes",
                    MultiChildSessionPolicy.DEFAULT_CONTINUOUS_RENEWAL_MINUTES
                ).coerceIn(0, 120)
            }
            if (root.has("childPolicyOverridesRaw")) {
                val parsedOv = MultiChildSessionPolicy.decodeOverridesMap(
                    root.optString("childPolicyOverridesRaw", "")
                )
                prefs.edit()
                    .putString(KEY_CHILD_POLICY_OVERRIDES_JSON, MultiChildSessionPolicy.encodeOverridesMap(parsedOv))
                    .apply()
                stateResetGeneration += 1L
            }

            preview.getOrThrow()
        }
    }

    private fun isInstalledSystemPackage(pkg: String): Boolean {
        if (pkg.isBlank()) return false
        return runCatching {
            val ai = storageContext.packageManager.getApplicationInfo(pkg, 0)
            (ai.flags and (ApplicationInfo.FLAG_SYSTEM or ApplicationInfo.FLAG_UPDATED_SYSTEM_APP)) != 0
        }.getOrDefault(false)
    }

    // ---- 应用规则与运行状态 ----

    fun getAllRules(): Map<String, AppRule> = synchronized(lock) {
        val raw = prefs.getString(KEY_RULES_JSON, null) ?: return emptyMap()
        val result = linkedMapOf<String, AppRule>()
        runCatching {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val rule = AppRule.fromJson(obj)
                result[rule.packageName] = rule
            }
        }
        result
    }

    fun saveRule(rule: AppRule) = synchronized(lock) {
        val current = getAllRules().toMutableMap()
        current[rule.packageName] = rule
        persistRulesLocked(current.values)
    }

    /** 将指定包添加为某主应用的隐形伴生依赖（不在桌面显示图标，仅随主应用放行与计时） */
    fun addCompanionDependency(
        companionPkg: String,
        companionLabel: String,
        parentPkg: String
    ): Boolean = synchronized(lock) {
        val cleanComp = companionPkg.trim()
        val cleanParent = parentPkg.trim()
        if (cleanComp.isEmpty() || cleanParent.isEmpty() || cleanComp == cleanParent) {
            return@synchronized false
        }
        val current = getAllRules().toMutableMap()
        val parentRule = current[cleanParent]
        if (parentRule == null || !parentRule.allowedInLauncher) {
            return@synchronized false
        }
        val existing = current[cleanComp]
        val nextParents = ((existing?.companionParentPackages ?: emptyList()) + cleanParent).distinct()
        current[cleanComp] = if (existing != null) {
            existing.copy(
                appLabel = existing.appLabel.ifBlank { companionLabel.ifBlank { cleanComp } },
                companionParentPackages = nextParents
            )
        } else {
            AppRule(
                packageName = cleanComp,
                appLabel = companionLabel.ifBlank { cleanComp },
                allowedInLauncher = false,
                hiddenFromLauncher = true,
                categoryId = parentRule.categoryId,
                companionParentPackages = nextParents
            )
        }
        persistRulesLocked(current.values)
        true
    }

    /** 移除某个伴生依赖与指定主应用（或全部主应用）的绑定 */
    fun removeCompanionDependency(
        companionPkg: String,
        parentPkg: String? = null
    ) = synchronized(lock) {
        val cleanComp = companionPkg.trim()
        if (cleanComp.isEmpty()) return@synchronized
        val current = getAllRules().toMutableMap()
        val existing = current[cleanComp] ?: return@synchronized
        val remaining = if (parentPkg.isNullOrBlank()) {
            emptyList()
        } else {
            existing.companionParentPackages.filter { it != parentPkg.trim() }
        }
        if (remaining.isEmpty() && !existing.allowedInLauncher) {
            current.remove(cleanComp)
        } else {
            current[cleanComp] = existing.copy(companionParentPackages = remaining)
        }
        persistRulesLocked(current.values)
    }

    /** 查询某个主应用当前绑定的所有伴生依赖 */
    fun getCompanionsForParent(parentPkg: String): List<AppRule> = synchronized(lock) {
        val cleanParent = parentPkg.trim()
        if (cleanParent.isEmpty()) return@synchronized emptyList()
        getAllRules().values
            .filter { it.isCompanionDependency && cleanParent in it.companionParentPackages }
            .sortedBy { it.appLabel }
    }

    fun moveAppOrderInCategory(
        categoryId: String,
        packageName: String,
        orderedPackages: List<String>,
        direction: Int
    ): Boolean = synchronized(lock) {
        val list = orderedPackages.toMutableList()
        val idx = list.indexOf(packageName)
        if (idx < 0) return false
        val targetIdx = idx + direction
        if (targetIdx !in list.indices) return false
        val moved = list.removeAt(idx)
        list.add(targetIdx, moved)

        val current = getAllRules().toMutableMap()
        list.forEachIndexed { order, pkg ->
            val existing = current[pkg]
            if (existing != null && existing.categoryId == categoryId) {
                current[pkg] = existing.copy(sortOrder = order)
            }
        }
        persistRulesLocked(current.values)
        true
    }

    private fun persistRulesLocked(rules: Collection<AppRule>) {
        val arr = JSONArray()
        rules.forEach { arr.put(it.toJson()) }
        prefs.edit().putString(KEY_RULES_JSON, arr.toString()).apply()
    }

    fun getAllStates(): Map<String, AppRuntimeState> = synchronized(lock) {
        getAllStatesLocked()
    }

    /** 读取指定孩子的独立运行时账本（供远程控制台与统计面板在息屏无活跃人时准确预览各孩子剩余时长） */
    fun getStatesForChild(childId: String): Map<String, AppRuntimeState> = synchronized(lock) {
        val clean = childId.trim()
        if (clean.isEmpty()) return emptyMap()
        getStatesByStorageKeyLocked(MultiChildSessionPolicy.childStateStorageKey(clean))
    }

    /** 只读评估指定孩子在当前时刻对某款应用的有效规则与剩余时长（不依赖当前亮屏认领状态） */
    fun evaluateAppForChildPreview(
        childProfile: ChildFaceProfile,
        rule: AppRule,
        category: CategoryConfig?,
        childStates: Map<String, AppRuntimeState>,
        nowEpochSec: Long,
        today: LocalDate,
        minuteOfDay: Int
    ): Pair<ScheduleRule, AppEvaluation> {
        val activeScenario = resolveEffectiveScenarioId(today)
        val rewardOv = getTodayRewardQuotaOverrideSec(today)
        val childOverride = getChildPolicyOverride(childProfile.id)
        val baseSchedule = rule.resolveEffectiveRule(category, activeScenario, today, rewardOv)
        val effectiveSchedule = MultiChildSessionPolicy.resolveEffectiveScheduleForChild(
            baseSchedule = baseSchedule,
            categoryId = rule.categoryId,
            packageName = rule.packageName,
            override = childOverride,
            hasGlobalTodayRewardOverride = rewardOv != null
        )
        val effectiveSleep = MultiChildSessionPolicy.resolveEffectiveSleepForChild(
            globalSleep = getSleepSchedule(),
            override = childOverride
        )
        val singleFocus = getSingleAppFocus()
        val stateKey = stateKeyFor(rule, category)
        val targetState = childStates[stateKey] ?: AppRuntimeState(stateKey, today.toString())
        val todayStartEpochSec = today.atStartOfDay(java.time.ZoneId.systemDefault()).toEpochSecond()
        val separateAppBonusState = if (stateKey != rule.packageName) childStates[rule.packageName] else null
        val frozenNow = isDeviceFrozenEffective(nowEpochSec)
        val blockedForChild = MultiChildSessionPolicy.isPackageBlockedForChild(childOverride, rule.packageName)

        var eval = SessionStateMachine.evaluateWithOverrides(
            packageName = rule.packageName,
            allowedInLauncher = rule.allowedInLauncher,
            effectiveSchedule = effectiveSchedule,
            rawState = targetState,
            appBonusGraceUntilEpochSec = 0L,
            appBonusExcludeSharedUntilEpochSec = 0L,
            sleepSchedule = effectiveSleep,
            sleepBypassUntilEpochSec = sleepBypassUntilEpochSec,
            deviceFrozen = frozenNow,
            childIdentityMissing = false,
            childRenewalRequired = false,
            activeChildName = childProfile.name,
            childRenewalMinutes = multiChildRenewalMinutes,
            blockedForActiveChild = blockedForChild,
            singleFocusActive = singleFocus.active,
            singleFocusPackage = singleFocus.packageName,
            singleFocusLabel = singleFocus.appLabel,
            singleFocusUnlimited = singleFocus.unlimitedDuringFocus,
            homeworkStudyOnlyEnabled = homeworkStudyOnlyEnabled,
            isStudyCategory = rule.categoryId == CategoryConfig.ID_STUDY,
            nowEpochSec = nowEpochSec,
            today = today,
            minuteOfDay = minuteOfDay,
            isForegroundTick = false,
            deltaSec = 0,
            warningLeadSec = warningLeadSec,
            rawAppBonusState = separateAppBonusState,
            todayStartEpochSec = todayStartEpochSec
        )
        if (!eval.isAllowedNow || (singleFocus.active && singleFocus.packageName.isNotBlank())) {
            return effectiveSchedule to eval
        }
        val hasActiveBonus = eval.updatedState.hasActiveBonus(nowEpochSec) ||
            (eval.updatedAppBonusState?.hasActiveBonus(nowEpochSec) == true)
        if (!hasActiveBonus) {
            val matchingPools = buildList {
                addAll(getQuotaPools().filter { it.enabled && rule.categoryId in it.categoryIds && it.dailyLimitSec > 0 })
                if (childOverride != null) {
                    MultiChildSessionPolicy.buildChildEntertainmentPool(
                        childId = childProfile.id,
                        childName = childProfile.name,
                        override = childOverride,
                        allCategoryIds = getCategories().map { it.id }
                    )?.takeIf { rule.categoryId in it.categoryIds }?.let(::add)
                }
            }
            val todayKey = today.toString()
            for (pool in matchingPools) {
                val poolUsed = computeQuotaPoolUsedSec(
                    pool = pool,
                    states = childStates,
                    todayKey = todayKey,
                    overrideKey = stateKey,
                    overrideState = eval.updatedState
                )
                eval = SessionStateMachine.applySharedPoolCap(
                    eval = eval,
                    poolName = pool.name,
                    poolDailyLimitSec = pool.dailyLimitSec,
                    poolUsedSec = poolUsed,
                    hasActiveBonusGrace = false,
                    isForegroundTick = false,
                    warningLeadSec = warningLeadSec
                )
                if (!eval.isAllowedNow) break
            }
        }
        return effectiveSchedule to eval
    }

    var multiChildModeEnabled: Boolean
        get() = synchronized(lock) { prefs.getBoolean(KEY_MULTI_CHILD_MODE_ENABLED, false) }
        set(value) = synchronized(lock) {
            prefs.edit().putBoolean(KEY_MULTI_CHILD_MODE_ENABLED, value).apply()
            childLeaseTracker.setActiveChild(null)
            stateResetGeneration += 1L
        }

    /** 多孩子连续使用自动眨眼复核间隔（分钟，默认 20 分钟；0 表示仅息屏满 15 秒重刷） */
    var multiChildRenewalMinutes: Int
        get() = synchronized(lock) {
            prefs.getInt(
                KEY_MULTI_CHILD_RENEWAL_MINUTES,
                MultiChildSessionPolicy.DEFAULT_CONTINUOUS_RENEWAL_MINUTES
            ).coerceIn(0, 120)
        }
        set(value) = synchronized(lock) {
            val safe = value.coerceIn(0, 120)
            prefs.edit().putInt(KEY_MULTI_CHILD_RENEWAL_MINUTES, safe).apply()
            val changed = childLeaseTracker.onRenewalSettingChanged(
                android.os.SystemClock.elapsedRealtime(),
                safe * 60_000L
            )
            if (changed) {
                stateResetGeneration += 1L
            }
        }

    fun getAllChildPolicyOverrides(): Map<String, MultiChildSessionPolicy.ChildPolicyOverride> = synchronized(lock) {
        MultiChildSessionPolicy.decodeOverridesMap(prefs.getString(KEY_CHILD_POLICY_OVERRIDES_JSON, null))
    }

    fun getChildPolicyOverride(childId: String?): MultiChildSessionPolicy.ChildPolicyOverride? = synchronized(lock) {
        val clean = childId?.trim().orEmpty()
        if (clean.isEmpty()) return null
        getAllChildPolicyOverrides()[clean]
    }

    fun saveChildPolicyOverride(override: MultiChildSessionPolicy.ChildPolicyOverride) = synchronized(lock) {
        val clean = override.childId.trim()
        if (clean.isEmpty()) return@synchronized
        val current = getAllChildPolicyOverrides().toMutableMap()
        if (override.hasAnyOverride()) {
            current[clean] = override.copy(childId = clean)
        } else {
            current.remove(clean)
        }
        prefs.edit()
            .putString(KEY_CHILD_POLICY_OVERRIDES_JSON, MultiChildSessionPolicy.encodeOverridesMap(current))
            .apply()
        stateResetGeneration += 1L
    }

    fun clearChildPolicyOverride(childId: String) = synchronized(lock) {
        val clean = childId.trim()
        if (clean.isEmpty()) return@synchronized
        val current = getAllChildPolicyOverrides().toMutableMap()
        if (current.remove(clean) != null) {
            prefs.edit()
                .putString(KEY_CHILD_POLICY_OVERRIDES_JSON, MultiChildSessionPolicy.encodeOverridesMap(current))
                .apply()
            stateResetGeneration += 1L
        }
    }

    fun deleteChildAllData(childId: String) = synchronized(lock) {
        val clean = childId.trim()
        if (clean.isEmpty()) return@synchronized
        val current = getAllChildPolicyOverrides().toMutableMap()
        current.remove(clean)
        stateResetGeneration += 1L
        prefs.edit()
            .remove(MultiChildSessionPolicy.childStateStorageKey(clean))
            .putString(KEY_CHILD_POLICY_OVERRIDES_JSON, MultiChildSessionPolicy.encodeOverridesMap(current))
            .apply()
    }

    fun isPackageBlockedForChild(childId: String?, packageName: String): Boolean = synchronized(lock) {
        val ov = getChildPolicyOverride(childId)
        MultiChildSessionPolicy.isPackageBlockedForChild(ov, packageName)
    }

    fun isPackageBlockedForActiveChild(packageName: String): Boolean = synchronized(lock) {
        if (!isMultiChildEffective() || isChildFaceCheckInRequired()) return false
        val active = getActiveChildProfile() ?: return false
        isPackageBlockedForChild(active.id, packageName)
    }

    fun resolveEffectiveSleepScheduleForActiveChild(): SleepScheduleConfig = synchronized(lock) {
        val base = getSleepSchedule()
        val active = getActiveChildProfile() ?: return base
        MultiChildSessionPolicy.resolveEffectiveSleepForChild(base, getChildPolicyOverride(active.id))
    }

    fun resolveEffectiveAppRuleForActiveChild(
        rule: AppRule,
        category: CategoryConfig?,
        activeScenarioId: String,
        today: LocalDate,
        todayRewardQuotaOverrideSec: Int? = null
    ): ScheduleRule = synchronized(lock) {
        val base = rule.resolveEffectiveRule(category, activeScenarioId, today, todayRewardQuotaOverrideSec)
        val active = getActiveChildProfile() ?: return base
        val ov = getChildPolicyOverride(active.id) ?: return base
        MultiChildSessionPolicy.resolveEffectiveScheduleForChild(
            baseSchedule = base,
            categoryId = rule.categoryId,
            packageName = rule.packageName,
            override = ov,
            hasGlobalTodayRewardOverride = todayRewardQuotaOverrideSec != null
        )
    }

    fun isMultiChildEffective(): Boolean = synchronized(lock) {
        prefs.getBoolean(KEY_MULTI_CHILD_MODE_ENABLED, false) &&
            ChildFaceStore.get(storageContext).hasEnrolledChild()
    }

    fun getActiveChildProfile(): ChildFaceProfile? = synchronized(lock) {
        if (!prefs.getBoolean(KEY_MULTI_CHILD_MODE_ENABLED, false)) return null
        val faceStore = ChildFaceStore.get(storageContext)
        val profiles = faceStore.getProfiles()
        if (profiles.isEmpty()) return null
        val ids = profiles.mapTo(linkedSetOf()) { it.id }
        val effectiveId = MultiChildSessionPolicy.resolveEffectiveActiveChildId(
            multiChildEnabled = true,
            enrolledChildIds = ids,
            rawActiveChildId = childLeaseTracker.currentRawActiveChildId()
        ) ?: return null
        profiles.firstOrNull { it.id == effectiveId }
    }

    fun isChildFaceCheckInRequired(): Boolean = synchronized(lock) {
        val enabled = prefs.getBoolean(KEY_MULTI_CHILD_MODE_ENABLED, false)
        if (!enabled) return false
        val ids = ChildFaceStore.get(storageContext).enrolledChildIds()
        MultiChildSessionPolicy.isChildFaceCheckInRequired(
            multiChildEnabled = true,
            enrolledChildIds = ids,
            rawActiveChildId = childLeaseTracker.currentRawActiveChildId()
        )
    }

    fun isChildFaceRenewalRequired(): Boolean = synchronized(lock) {
        if (!isMultiChildEffective()) return false
        if (isChildFaceCheckInRequired()) return false
        childLeaseTracker.isRenewalRequired()
    }

    fun isAnyChildFaceActionRequired(): Boolean = synchronized(lock) {
        isChildFaceCheckInRequired() || isChildFaceRenewalRequired()
    }

    fun getRemainingChildRenewalSec(
        nowElapsedMs: Long = android.os.SystemClock.elapsedRealtime()
    ): Int? = synchronized(lock) {
        if (!isMultiChildEffective()) return null
        childLeaseTracker.remainingRenewalSec(nowElapsedMs, multiChildRenewalMinutes * 60_000L)
    }

    fun consumePreRenewalWarningSec(nowElapsedMs: Long, isInteractive: Boolean): Int? = synchronized(lock) {
        if (!isMultiChildEffective()) return null
        childLeaseTracker.consumePreRenewalWarningSec(
            nowElapsedMs = nowElapsedMs,
            isInteractive = isInteractive,
            continuousRenewalMs = multiChildRenewalMinutes * 60_000L
        )
    }

    fun setActiveChild(
        childId: String?,
        nowElapsedMs: Long = android.os.SystemClock.elapsedRealtime()
    ): Boolean = synchronized(lock) {
        val validId = childId?.trim()?.takeIf {
            it.isNotEmpty() && it in ChildFaceStore.get(storageContext).enrolledChildIds()
        }
        val changed = childLeaseTracker.setActiveChild(validId, nowElapsedMs)
        if (changed) {
            stateResetGeneration += 1L
        }
        changed
    }

    fun onMultiChildScreenOff(nowElapsedMs: Long) = synchronized(lock) {
        childLeaseTracker.onScreenOff(nowElapsedMs)
    }

    fun checkMultiChildLeaseTick(nowElapsedMs: Long, isInteractive: Boolean): Boolean = synchronized(lock) {
        val enabled = prefs.getBoolean(KEY_MULTI_CHILD_MODE_ENABLED, false)
        val ids = if (enabled) ChildFaceStore.get(storageContext).enrolledChildIds() else emptySet()
        val effective = enabled && ids.isNotEmpty()
        val expiredOrCleared = childLeaseTracker.checkTick(
            nowElapsedMs = nowElapsedMs,
            isInteractive = isInteractive,
            multiChildEffective = effective,
            enrolledChildIds = ids,
            continuousRenewalMs = multiChildRenewalMinutes * 60_000L
        )
        if (expiredOrCleared) {
            stateResetGeneration += 1L
        }
        expiredOrCleared
    }

    private fun resolveActiveStateStorageKeyLocked(): String? {
        val enabled = prefs.getBoolean(KEY_MULTI_CHILD_MODE_ENABLED, false)
        if (!enabled) return KEY_STATES_JSON
        val ids = ChildFaceStore.get(storageContext).enrolledChildIds()
        return MultiChildSessionPolicy.resolveStateStorageKey(
            multiChildEnabled = true,
            enrolledChildIds = ids,
            rawActiveChildId = childLeaseTracker.currentRawActiveChildId(),
            renewalRequired = childLeaseTracker.isRenewalRequired()
        )
    }

    private fun getStatesByStorageKeyLocked(storageKey: String?): Map<String, AppRuntimeState> {
        if (storageKey == null) return emptyMap()
        val raw = prefs.getString(storageKey, null) ?: return emptyMap()
        val result = linkedMapOf<String, AppRuntimeState>()
        runCatching {
            val obj = JSONObject(raw)
            val keys = obj.keys()
            while (keys.hasNext()) {
                val pkg = keys.next()
                obj.optJSONObject(pkg)?.let {
                    result[pkg] = AppRuntimeState.fromJson(it)
                }
            }
        }
        return result
    }

    private fun persistStatesByStorageKeyLocked(storageKey: String?, states: Map<String, AppRuntimeState>) {
        if (storageKey == null) return
        val root = JSONObject()
        states.forEach { (pkg, st) ->
            root.put(pkg, st.toJson())
        }
        prefs.edit().putString(storageKey, root.toString()).apply()
    }

    private fun getAllStatesLocked(): Map<String, AppRuntimeState> {
        return getStatesByStorageKeyLocked(resolveActiveStateStorageKeyLocked())
    }

    fun saveStates(states: Map<String, AppRuntimeState>) = synchronized(lock) {
        persistStatesLocked(states)
    }

    private fun persistStatesLocked(states: Map<String, AppRuntimeState>) {
        persistStatesByStorageKeyLocked(resolveActiveStateStorageKeyLocked(), states)
    }

    /** 供 UsageMonitorService 获取带存储桶与重置代际的快照，用于后续原子增量提交 */
    fun snapshotStatesForTick(): TickStatesSnapshot = synchronized(lock) {
        val key = resolveActiveStateStorageKeyLocked()
        TickStatesSnapshot(
            storageKey = key,
            resetGeneration = stateResetGeneration,
            states = getStatesByStorageKeyLocked(key)
        )
    }

    /**
     * 原子提交本轮计时增量：
     * - 若评估期间发生过重置/还原/模拟或活跃孩子切换（storageKey / resetGeneration 变化），丢弃过期写入返回 false；
     * - 仅局部合并 changedEntries，并保留并发授予的临时加时，绝不覆盖未触及 key。
     */
    fun commitTickStates(
        baseResetGeneration: Long,
        changedEntries: Map<String, AppRuntimeState>,
        previousSnapshots: Map<String, AppRuntimeState?>,
        expectedStorageKey: String? = null
    ): Boolean = synchronized(lock) {
        val activeKey = resolveActiveStateStorageKeyLocked() ?: return@synchronized false
        if (expectedStorageKey != null && expectedStorageKey != activeKey) {
            return@synchronized false
        }
        val latest = getStatesByStorageKeyLocked(activeKey)
        val res = RuntimeStateMerger.mergeTickChanges(
            latestPersisted = latest,
            baseResetGeneration = baseResetGeneration,
            currentResetGeneration = stateResetGeneration,
            changedEntries = changedEntries,
            previousSnapshots = previousSnapshots
        )
        if (res.persistedAny) {
            persistStatesByStorageKeyLocked(activeKey, res.mergedStates)
        }
        res.persistedAny
    }

    fun stateKeyFor(rule: AppRule, category: CategoryConfig?): String {
        return if (category?.sharedTimingEnabled == true && rule.policyMode != AppPolicyInheritance.CUSTOM_STANDALONE) {
            AppRuntimeState.categoryStateKey(category.id)
        } else {
            rule.packageName
        }
    }

    /**
     * 统一只读/步进评估入口（VULN-01 修复：整机停用锁 DeviceFrozen 先于单应用专注 singleFocus 一票否决）
     */
    fun evaluateApp(
        rule: AppRule,
        category: CategoryConfig?,
        states: Map<String, AppRuntimeState>,
        nowEpochSec: Long,
        today: LocalDate,
        minuteOfDay: Int,
        isForegroundTick: Boolean,
        deltaSec: Int
    ): Pair<String, AppEvaluation> {
        val activeScenario = resolveEffectiveScenarioId(today)
        val rewardOv = getTodayRewardQuotaOverrideSec(today)
        val singleFocus = getSingleAppFocus()
        val stateKey = stateKeyFor(rule, category)
        val targetState = states[stateKey] ?: AppRuntimeState(stateKey, today.toString())
        val todayStartEpochSec = today.atStartOfDay(java.time.ZoneId.systemDefault()).toEpochSecond()
        val separateAppBonusState = if (stateKey != rule.packageName) states[rule.packageName] else null
        val activeChild = getActiveChildProfile()
        val childOverride = activeChild?.let { getChildPolicyOverride(it.id) }
        val effectiveSchedule = resolveEffectiveAppRuleForActiveChild(rule, category, activeScenario, today, rewardOv)
        val effectiveSleep = resolveEffectiveSleepScheduleForActiveChild()
        val frozenNow = isDeviceFrozenEffective(nowEpochSec)
        val childMissing = isChildFaceCheckInRequired()
        val childRenewalDue = isChildFaceRenewalRequired()
        val blockedForChild = !childMissing && !childRenewalDue &&
            MultiChildSessionPolicy.isPackageBlockedForChild(childOverride, rule.packageName)

        var eval = SessionStateMachine.evaluateWithOverrides(
            packageName = rule.packageName,
            allowedInLauncher = rule.allowedInLauncher,
            effectiveSchedule = effectiveSchedule,
            rawState = targetState,
            appBonusGraceUntilEpochSec = 0L,
            appBonusExcludeSharedUntilEpochSec = 0L,
            sleepSchedule = effectiveSleep,
            sleepBypassUntilEpochSec = sleepBypassUntilEpochSec,
            deviceFrozen = frozenNow,
            childIdentityMissing = childMissing,
            childRenewalRequired = childRenewalDue,
            activeChildName = activeChild?.name.orEmpty(),
            childRenewalMinutes = multiChildRenewalMinutes,
            blockedForActiveChild = blockedForChild,
            singleFocusActive = singleFocus.active,
            singleFocusPackage = singleFocus.packageName,
            singleFocusLabel = singleFocus.appLabel,
            singleFocusUnlimited = singleFocus.unlimitedDuringFocus,
            homeworkStudyOnlyEnabled = homeworkStudyOnlyEnabled,
            isStudyCategory = rule.categoryId == CategoryConfig.ID_STUDY,
            nowEpochSec = nowEpochSec,
            today = today,
            minuteOfDay = minuteOfDay,
            isForegroundTick = isForegroundTick,
            deltaSec = deltaSec,
            warningLeadSec = warningLeadSec,
            rawAppBonusState = separateAppBonusState,
            todayStartEpochSec = todayStartEpochSec
        )

        if (!eval.isAllowedNow || (singleFocus.active && singleFocus.packageName.isNotBlank())) {
            return stateKey to eval
        }

        // 叠加可选的「跨分类总时长上限池」与「当前孩子专属每日娱乐总上限池」约束（口令临时加时剩余额度 > 0 期间豁免）
        val hasActiveBonus = eval.updatedState.hasActiveBonus(nowEpochSec) ||
            (eval.updatedAppBonusState?.hasActiveBonus(nowEpochSec) == true)
        if (!hasActiveBonus) {
            val matchingPools = buildList {
                addAll(getQuotaPools().filter { it.enabled && rule.categoryId in it.categoryIds && it.dailyLimitSec > 0 })
                if (activeChild != null && childOverride != null) {
                    MultiChildSessionPolicy.buildChildEntertainmentPool(
                        childId = activeChild.id,
                        childName = activeChild.name,
                        override = childOverride,
                        allCategoryIds = getCategories().map { it.id }
                    )?.takeIf { rule.categoryId in it.categoryIds }?.let(::add)
                }
            }
            val todayKey = today.toString()
            for (pool in matchingPools) {
                val poolUsed = computeQuotaPoolUsedSec(
                    pool = pool,
                    states = states,
                    todayKey = todayKey,
                    overrideKey = stateKey,
                    overrideState = eval.updatedState
                )
                eval = SessionStateMachine.applySharedPoolCap(
                    eval = eval,
                    poolName = pool.name,
                    poolDailyLimitSec = pool.dailyLimitSec,
                    poolUsedSec = poolUsed,
                    hasActiveBonusGrace = false,
                    isForegroundTick = isForegroundTick,
                    warningLeadSec = warningLeadSec
                )
                if (!eval.isAllowedNow) break
            }
        }
        return stateKey to eval
    }

    fun grantTemporaryBonus(
        packageName: String,
        minutes: Int,
        nowEpochSec: Long,
        today: LocalDate,
        excludeFromShared: Boolean = false,
        targetChildId: String? = null
    ) = synchronized(lock) {
        if (isDeviceFrozenEffective(nowEpochSec)) return@synchronized
        val storageKey: String = if (isMultiChildEffective()) {
            val ids = ChildFaceStore.get(storageContext).enrolledChildIds()
            val chosenChildId = targetChildId?.trim()?.takeIf { it.isNotEmpty() && it in ids }
                ?: MultiChildSessionPolicy.resolveEffectiveActiveChildId(
                    multiChildEnabled = true,
                    enrolledChildIds = ids,
                    rawActiveChildId = childLeaseTracker.currentRawActiveChildId()
                ) ?: return@synchronized
            if (isPackageBlockedForChild(chosenChildId, packageName)) return@synchronized
            MultiChildSessionPolicy.childStateStorageKey(chosenChildId)
        } else {
            KEY_STATES_JSON
        }
        val rule = getAllRules()[packageName]
        val category = rule?.let { getCategoryMap()[it.categoryId] }
        val stateKey = if (rule != null) stateKeyFor(rule, category) else packageName
        val nextMidnightEpochSec = today.plusDays(1)
            .atStartOfDay(java.time.ZoneId.systemDefault())
            .toEpochSecond()
        val updated = com.tjz.padguard.engine.TemporaryBonusPolicy.applyBoundedBonusGrant(
            states = getStatesByStorageKeyLocked(storageKey),
            packageName = packageName,
            stateKey = stateKey,
            minutes = minutes,
            nowEpochSec = nowEpochSec,
            today = today,
            nextMidnightEpochSec = nextMidnightEpochSec,
            excludeFromShared = excludeFromShared,
            deviceFrozen = false,
            expiryBufferMinutes = bonusExpiryBufferMinutes
        )
        persistStatesByStorageKeyLocked(storageKey, updated)
    }

    /**
     * 一键将指定应用的临时剩余时长精确覆写为目标分钟数（0 表示立即清零收回），
     * 并递增 stateResetGeneration 防止并发 1 秒 tick 复活旧快照。
     */
    fun setExactTemporaryBonusMinutes(
        packageName: String,
        minutes: Int,
        nowEpochSec: Long,
        today: LocalDate,
        excludeFromShared: Boolean = false,
        targetChildId: String? = null
    ) = synchronized(lock) {
        if (minutes > 0 && isDeviceFrozenEffective(nowEpochSec)) return@synchronized
        val storageKey: String = if (isMultiChildEffective()) {
            val ids = ChildFaceStore.get(storageContext).enrolledChildIds()
            val chosenChildId = targetChildId?.trim()?.takeIf { it.isNotEmpty() && it in ids }
                ?: MultiChildSessionPolicy.resolveEffectiveActiveChildId(
                    multiChildEnabled = true,
                    enrolledChildIds = ids,
                    rawActiveChildId = childLeaseTracker.currentRawActiveChildId()
                ) ?: return@synchronized
            if (minutes > 0 && isPackageBlockedForChild(chosenChildId, packageName)) return@synchronized
            MultiChildSessionPolicy.childStateStorageKey(chosenChildId)
        } else {
            KEY_STATES_JSON
        }
        val rule = getAllRules()[packageName]
        val category = rule?.let { getCategoryMap()[it.categoryId] }
        val stateKey = if (rule != null) stateKeyFor(rule, category) else packageName
        val nextMidnightEpochSec = today.plusDays(1)
            .atStartOfDay(java.time.ZoneId.systemDefault())
            .toEpochSecond()
        val updated = com.tjz.padguard.engine.TemporaryBonusPolicy.applyExactBonusRemaining(
            states = getStatesByStorageKeyLocked(storageKey),
            packageName = packageName,
            stateKey = stateKey,
            minutes = minutes,
            nowEpochSec = nowEpochSec,
            today = today,
            nextMidnightEpochSec = nextMidnightEpochSec,
            excludeFromShared = excludeFromShared,
            deviceFrozen = isDeviceFrozenEffective(nowEpochSec),
            expiryBufferMinutes = bonusExpiryBufferMinutes
        )
        persistStatesByStorageKeyLocked(storageKey, updated)
        stateResetGeneration += 1L
    }

    /**
     * 清零所有存储桶（含多孩子独立账本）中残留的临时加时额度，并递增 stateResetGeneration 防止并发 tick 复活旧快照。
     */
    fun revokeAllTemporaryBonuses(keepPackages: Set<String> = emptySet()): Int = synchronized(lock) {
        revokeAllTemporaryBonusesLocked(keepPackages)
    }

    private fun revokeAllTemporaryBonusesLocked(keepPackages: Set<String> = emptySet()): Int {
        val storageKeys = linkedSetOf(KEY_STATES_JSON)
        val childIds = ChildFaceStore.get(storageContext).enrolledChildIds()
        for (childId in childIds) {
            storageKeys.add(MultiChildSessionPolicy.childStateStorageKey(childId))
        }
        var totalRevoked = 0
        for (storageKey in storageKeys) {
            val current = getStatesByStorageKeyLocked(storageKey)
            val (updated, revoked) = com.tjz.padguard.engine.TemporaryBonusPolicy.revokeAllActiveBonuses(
                states = current,
                keepPackages = keepPackages
            )
            if (revoked > 0) {
                persistStatesByStorageKeyLocked(storageKey, updated)
                totalRevoked += revoked
            }
        }
        if (totalRevoked > 0) {
            stateResetGeneration += 1L
        }
        return totalRevoked
    }

    fun resetChildTodayStates(childId: String) = synchronized(lock) {
        val clean = childId.trim()
        if (clean.isEmpty()) return@synchronized
        stateResetGeneration += 1L
        prefs.edit().putString(MultiChildSessionPolicy.childStateStorageKey(clean), "{}").apply()
    }

    // ---- 孩子端微信加时待审批单队列（一次性单号 + 15 分钟过期） ----

    fun getPendingBonusRequests(
        nowEpochSec: Long = System.currentTimeMillis() / 1000L
    ): List<com.tjz.padguard.remote.PendingBonusRequest> = synchronized(lock) {
        val raw = prefs.getString(KEY_PENDING_BONUS_REQUESTS_JSON, null)
        com.tjz.padguard.remote.PendingBonusRequestLedger.fromJsonArrayString(raw, nowEpochSec)
    }

    fun createPendingBonusRequest(
        packageName: String,
        appLabel: String,
        requestedMinutes: Int,
        todayUsedMinutes: Int,
        nowEpochSec: Long = System.currentTimeMillis() / 1000L,
        childId: String = "",
        childName: String = ""
    ): com.tjz.padguard.remote.PendingBonusRequest = synchronized(lock) {
        val existing = getPendingBonusRequests(nowEpochSec)
        val (updated, created) = com.tjz.padguard.remote.PendingBonusRequestLedger.upsertRequest(
            existing = existing,
            packageName = packageName,
            appLabel = appLabel,
            requestedMinutes = requestedMinutes,
            todayUsedMinutes = todayUsedMinutes,
            nowEpochSec = nowEpochSec,
            childId = childId,
            childName = childName
        )
        prefs.edit()
            .putString(
                KEY_PENDING_BONUS_REQUESTS_JSON,
                com.tjz.padguard.remote.PendingBonusRequestLedger.toJsonArrayString(updated)
            )
            .apply()
        created
    }

    fun consumePendingBonusRequest(
        requestIdOrEmpty: String,
        nowEpochSec: Long = System.currentTimeMillis() / 1000L
    ): com.tjz.padguard.remote.PendingBonusRequest? = synchronized(lock) {
        val existing = getPendingBonusRequests(nowEpochSec)
        val (remaining, matched) = com.tjz.padguard.remote.PendingBonusRequestLedger.consume(
            existing = existing,
            requestIdOrEmpty = requestIdOrEmpty,
            nowEpochSec = nowEpochSec
        )
        if (matched != null || remaining.size != existing.size) {
            prefs.edit()
                .putString(
                    KEY_PENDING_BONUS_REQUESTS_JSON,
                    com.tjz.padguard.remote.PendingBonusRequestLedger.toJsonArrayString(remaining)
                )
                .apply()
        }
        matched
    }

    fun resetAppTodayState(packageName: String, today: LocalDate) = synchronized(lock) {
        val all = getAllStatesLocked().toMutableMap()
        val rule = getAllRules()[packageName]
        all[packageName] = AppRuntimeState(packageName, today.toString())
        if (rule != null) {
            val catKey = AppRuntimeState.categoryStateKey(rule.categoryId)
            if (all.containsKey(catKey)) {
                all[catKey] = AppRuntimeState(catKey, today.toString())
            }
        }
        stateResetGeneration += 1L
        persistStatesLocked(all)
    }

    fun simulateNearTimeout(
        packageName: String,
        reserveSec: Int,
        nowEpochSec: Long,
        today: LocalDate
    ): String = synchronized(lock) {
        val rule = getAllRules()[packageName] ?: return "未找到该应用的受控规则"
        val category = getCategoryMap()[rule.categoryId]
        val activeScenario = resolveEffectiveScenarioId(today)
        val rewardOv = getTodayRewardQuotaOverrideSec(today)
        val eff = resolveEffectiveAppRuleForActiveChild(rule, category, activeScenario, today, rewardOv)

        val todayKey = today.toString()
        val stateKey = stateKeyFor(rule, category)
        val all = getAllStatesLocked().toMutableMap()
        val cur = all[stateKey]

        // 统计所属跨分类共享总池中「除当前目标外」其他分类的已用时长，避免总池边界冲突
        val matchingPools = getQuotaPools().filter {
            it.enabled && rule.categoryId in it.categoryIds && it.dailyLimitSec > 0
        }
        var tightestPoolLimit = 0
        var otherUsedInTightestPool = 0
        for (pool in matchingPools) {
            val otherUsed = computeQuotaPoolUsedSec(
                pool = pool,
                states = all,
                todayKey = todayKey,
                overrideKey = stateKey,
                overrideState = AppRuntimeState(stateKey, todayKey, todayUsedSec = 0)
            )
            val remainingWithoutSelf = pool.dailyLimitSec - otherUsed
            if (tightestPoolLimit == 0 || remainingWithoutSelf < (tightestPoolLimit - otherUsedInTightestPool)) {
                tightestPoolLimit = pool.dailyLimitSec
                otherUsedInTightestPool = otherUsed
            }
        }

        val outcome = NearTimeoutSimulator.computeNearTimeoutState(
            appLabel = rule.appLabel,
            stateKey = stateKey,
            packageName = packageName,
            effectiveRule = eff,
            currentState = cur,
            reserveSec = reserveSec,
            nowEpochSec = nowEpochSec,
            today = today,
            otherCategoriesPoolUsedSec = otherUsedInTightestPool,
            tightestPoolLimitSec = tightestPoolLimit
        )
        when (outcome) {
            is NearTimeoutSimulator.SimulationOutcome.Rejected -> return outcome.message
            is NearTimeoutSimulator.SimulationOutcome.Ready -> {
                if (!hasSimulationBackupLocked(todayKey)) {
                    val rawSnapshot = prefs.getString(KEY_STATES_JSON, "{}") ?: "{}"
                    prefs.edit()
                        .putString(KEY_SIMULATION_BACKUP_JSON, rawSnapshot)
                        .putString(KEY_SIMULATION_BACKUP_DATE, todayKey)
                        .apply()
                }
                all[stateKey] = outcome.updatedState
                if (outcome.clearAppOwnOverrides && all.containsKey(packageName)) {
                    all[packageName] = all[packageName]!!.copy(
                        cooldownUntilEpochSec = 0L,
                        bonusRemainingSec = 0,
                        bonusGrantedTotalSec = 0,
                        bonusExcludeSharedRemainingSec = 0,
                        bonusGraceUntilEpochSec = 0L,
                        bonusExcludeSharedUntilEpochSec = 0L
                    )
                }
                stateResetGeneration += 1L
                persistStatesLocked(all)
                val baseMsg = "已将「${rule.appLabel}」模拟为仅剩 ${outcome.effectiveReserveSec} 秒到期，打开即可实测提醒与遮罩"
                return if (outcome.warningNote.isNullOrBlank()) baseMsg else "$baseMsg（${outcome.warningNote}）"
            }
        }
    }

    private fun hasSimulationBackupLocked(todayKey: String): Boolean {
        return prefs.getString(KEY_SIMULATION_BACKUP_DATE, null) == todayKey &&
            prefs.contains(KEY_SIMULATION_BACKUP_JSON)
    }

    fun hasSimulationBackup(today: LocalDate): Boolean = synchronized(lock) {
        hasSimulationBackupLocked(today.toString())
    }

    fun restoreSimulationBackup(today: LocalDate): Boolean = synchronized(lock) {
        val todayKey = today.toString()
        if (!hasSimulationBackupLocked(todayKey)) return false
        val snapshot = prefs.getString(KEY_SIMULATION_BACKUP_JSON, "{}") ?: "{}"
        stateResetGeneration += 1L
        prefs.edit()
            .putString(KEY_STATES_JSON, snapshot)
            .remove(KEY_SIMULATION_BACKUP_JSON)
            .remove(KEY_SIMULATION_BACKUP_DATE)
            .apply()
        true
    }

    fun clearAllTodayStates() = synchronized(lock) {
        stateResetGeneration += 1L
        val editor = prefs.edit()
            .putString(KEY_STATES_JSON, "{}")
            .remove(KEY_SIMULATION_BACKUP_JSON)
            .remove(KEY_SIMULATION_BACKUP_DATE)
        ChildFaceStore.get(storageContext).getProfiles().forEach { child ->
            editor.putString(MultiChildSessionPolicy.childStateStorageKey(child.id), "{}")
        }
        editor.apply()
    }

    companion object {
        private const val PREF_NAME = "pad_time_guard_store"
        private const val KEY_CREDENTIAL_EPOCH = "credential_epoch"
        private const val KEY_PIN_SALT = "pin_salt"
        private const val KEY_PIN_HASH = "pin_hash"
        private const val KEY_PIN_MODE = "pin_input_mode"
        private const val KEY_PIN_LENGTH = "pin_length"
        private const val KEY_PIN_FAIL_COUNT = "pin_fail_count"
        private const val KEY_PIN_LOCKOUT_UNTIL = "pin_lockout_until"
        private const val KEY_LAN_LOGIN_FAIL_COUNT = "lan_login_fail_count"
        private const val KEY_LAN_LOGIN_LOCKOUT_UNTIL = "lan_login_lockout_until"
        private const val KEY_SECURITY_QUESTIONS_JSON = "security_questions_json"
        private const val KEY_SEC_Q_FAIL_COUNT = "sec_q_fail_count"
        private const val KEY_SEC_Q_LOCKOUT_UNTIL = "sec_q_lockout_until"
        private const val KEY_SEC_Q_ESCALATION_TIER = "sec_q_escalation_tier"
        private const val MAX_PIN_ATTEMPTS = 5
        private const val PIN_LOCKOUT_SECONDS = 60L
        private const val KEY_QUOTA_POOLS_JSON = "quota_pools_json"
        private const val KEY_OFFLINE_TOTP_ENABLED = "offline_totp_enabled"
        private const val KEY_TOTP_SECRET = "totp_secret"
        private const val KEY_CONSUMED_TOTP = "consumed_totp_tokens"
        private const val KEY_CONSUMED_TOTP_V2_JSON = "consumed_totp_tokens_v2_json"
        private const val KEY_TOTP_FAIL_COUNT = "totp_fail_count"
        private const val KEY_TOTP_LOCKOUT_UNTIL = "totp_lockout_until"
        private const val KEY_GUARD_MODE = "guard_mode"
        private const val KEY_PRESERVE_FSG = "preserve_full_screen_gesture"
        private const val KEY_EDGE_GESTURE_LOCKED = "edge_gesture_in_locked_mode"
        private const val KEY_WARNING_LEAD_SEC = "warning_lead_sec"
        private const val KEY_BONUS_EXPIRY_BUFFER_MIN = "bonus_expiry_buffer_min"
        private const val KEY_UPDATE_MANIFEST_URL = "update_manifest_url"
        private const val KEY_LAN_UPDATE_MIRROR_BASES = "lan_update_mirror_bases"
        private const val KEY_AUTO_SILENT_UPDATE = "auto_silent_update_enabled"
        private const val KEY_LAST_UPDATE_CHECK = "last_update_check_epoch_sec"
        private const val KEY_PARENT_FINGERPRINT_ENABLED = "parent_fingerprint_enabled"
        private const val KEY_THEME_MODE = "app_theme_mode"
        const val OFFICIAL_LITE_MANIFEST_URL =
            "https://altjz.gitlab.io/sprout-guard/ota/version.json"
        const val OFFICIAL_FACE_MANIFEST_URL =
            "https://altjz.gitlab.io/sprout-guard/ota/version-face.json"
        val DEFAULT_UPDATE_MANIFEST_URL: String
            get() = com.tjz.padguard.BuildConfig.DEFAULT_OTA_MANIFEST_URL
        private const val KEY_ACTIVE_SCENARIO = "active_scenario_id"
        private const val KEY_TODAY_SCENARIO_DATE = "today_scenario_override_date"
        private const val KEY_TODAY_SCENARIO_ID = "today_scenario_override_id"
        private const val KEY_TODAY_REWARD_QUOTA_DATE = "today_reward_quota_date"
        private const val KEY_TODAY_REWARD_QUOTA_SEC = "today_reward_quota_sec"
        private const val KEY_SPECIAL_SCENARIOS_JSON = "special_scenarios_json"
        private const val KEY_SLEEP_SCHEDULE_JSON = "sleep_schedule_json"
        private const val KEY_SLEEP_BYPASS_UNTIL = "sleep_bypass_until_epoch_sec"
        private const val KEY_SINGLE_APP_FOCUS_JSON = "single_app_focus_json"
        private const val KEY_HOMEWORK_STUDY_ONLY = "homework_study_only_enabled"
        private const val KEY_DEVICE_FROZEN_ENABLED = "device_frozen_enabled"
        private const val KEY_DEVICE_FROZEN_AUTO_RELOCK_EPOCH = "device_frozen_auto_relock_epoch"
        private const val KEY_EMERGENCY_CONTACTS_JSON = "emergency_contacts_json"
        private const val KEY_TIME_PRESETS_JSON = "time_presets_json"
        private const val KEY_CATEGORIES_JSON = "categories_json"
        private const val KEY_RULES_JSON = "app_rules_json"
        private const val KEY_STATES_JSON = "app_states_json"
        private const val KEY_MULTI_CHILD_MODE_ENABLED = "multi_child_mode_enabled"
        private const val KEY_MULTI_CHILD_RENEWAL_MINUTES = "multi_child_renewal_minutes"
        private const val KEY_CHILD_POLICY_OVERRIDES_JSON = "child_policy_overrides_v1_json"
        private const val KEY_SIMULATION_BACKUP_JSON = "debug_simulation_backup_states_json"
        private const val KEY_SIMULATION_BACKUP_DATE = "debug_simulation_backup_date"
        private const val KEY_CLOCK_APP_ENABLED = "clock_app_launch_enabled"
        private const val KEY_CLOCK_APP_PACKAGE = "clock_app_package_name"
        private const val KEY_STRICT_ANTI_BYPASS = "strict_anti_bypass_enabled"
        private const val KEY_PHONE_GRID_COLUMNS = "phone_grid_columns"
        private const val KEY_LAN_REMOTE_ENABLED = "lan_remote_enabled"
        private const val KEY_LAN_REMOTE_PORT = "lan_remote_port"
        private const val KEY_LAN_REMOTE_SECRET = "lan_remote_secret"
        private const val KEY_PAIRED_REMOTE_GRANTS_JSON = "paired_remote_grants_json"
        private const val KEY_MQTT_REPLAY_WINDOW_JSON = "mqtt_replay_window_v2_json"
        private const val KEY_MQTT_REMOTE_JSON = "mqtt_remote_config_json"
        private const val KEY_WECHAT_PUSH_CONFIG_JSON = "wechat_official_push_config_json"
        private const val KEY_HOOKLINK_CONFIG_JSON = "hooklink_gateway_config_json"
        private const val KEY_HOOKLINK_DEVICE_ID = "hooklink_device_id_v1"
        private const val KEY_PENDING_BONUS_REQUESTS_JSON = "pending_bonus_requests_v1_json"
        private const val KEY_MAX_OBSERVED_WALL_MS = "max_observed_wall_ms"
        const val DEFAULT_LAN_REMOTE_PORT = 8765
        private const val BACKUP_FORMAT_TAG = "pad_time_guard_backup"
        private const val BACKUP_SCHEMA_VERSION = 1
        private const val MAX_BACKUP_JSON_CHARS = 512 * 1024
        private const val MAX_BACKUP_CATEGORIES = 32
        private const val MAX_BACKUP_RULES = 500
        private const val MAX_AUTO_BACKUPS = 5
        const val CLOCK_TAMPER_THRESHOLD_MS = 5 * 60 * 1000L

        @Volatile
        private var instance: PolicyStore? = null

        fun get(context: Context): PolicyStore {
            return instance ?: synchronized(this) {
                instance ?: PolicyStore(context.applicationContext).also { instance = it }
            }
        }
    }
}
