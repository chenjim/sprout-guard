package com.tjz.padguard.policy

import android.content.ContentValues
import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import com.tjz.padguard.engine.AppEvaluation
import com.tjz.padguard.engine.SessionStateMachine
import com.tjz.padguard.kiosk.OemCompatibility
import com.tjz.padguard.remote.MqttRemoteConfig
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

enum class GuardMode {
    /** 正常受控锁定：KidsLauncher 为默认桌面 + LockTaskMode + 全部控时规则生效 */
    LOCKED,
    /** 1. 临时回桌面（不会取消管控）：允许停留在小米原桌面，但所有控时/挂起/白名单规则继续生效 */
    TEMP_DESKTOP_KEEP_GUARD,
    /** 2. 临时回桌面（会解锁，下次进入 App 自动重新打开管控） */
    TEMP_DESKTOP_UNLOCKED,
    /** 3. 永久解开（带可反复切换开关，息屏或再次进入 App 均保持解开） */
    PERMANENT_UNLOCKED;

    companion object {
        fun fromName(raw: String?): GuardMode? = entries.firstOrNull { it.name == raw }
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

    init {
        synchronized(lock) {
            if (prefs.getString(KEY_TOTP_SECRET, null).isNullOrBlank()) {
                prefs.edit()
                    .putString(KEY_TOTP_SECRET, TotpExtensionVerifier.generateRandomSecret(16))
                    .apply()
            }
            if (prefs.getString(KEY_CATEGORIES_JSON, null).isNullOrBlank()) {
                persistCategoriesLocked(CategoryConfig.defaults())
                prefs.edit()
                    .putBoolean(KEY_MIGRATED_AUDIO_CATEGORY, true)
                    .putBoolean(KEY_MIGRATED_TOOLS_CATEGORY, true)
                    .apply()
            } else {
                val existing = getCategories().toMutableList()
                var changed = false
                if (!prefs.getBoolean(KEY_MIGRATED_AUDIO_CATEGORY, false)) {
                    if (existing.none { it.id == CategoryConfig.ID_AUDIO }) {
                        val nextOrder = (existing.maxOfOrNull { it.sortOrder } ?: 0) + 1
                        existing.add(CategoryConfig.defaultAudioCategory(sortOrder = nextOrder))
                        changed = true
                    }
                    prefs.edit().putBoolean(KEY_MIGRATED_AUDIO_CATEGORY, true).apply()
                }
                if (!prefs.getBoolean(KEY_MIGRATED_TOOLS_CATEGORY, false)) {
                    if (existing.none { it.id == CategoryConfig.ID_TOOLS }) {
                        val nextOrder = (existing.maxOfOrNull { it.sortOrder } ?: 0) + 1
                        existing.add(CategoryConfig.defaultToolsCategory(sortOrder = nextOrder))
                        changed = true
                    }
                    prefs.edit().putBoolean(KEY_MIGRATED_TOOLS_CATEGORY, true).apply()
                }
                if (changed) persistCategoriesLocked(existing)
            }
            if (prefs.getString(KEY_TIME_PRESETS_JSON, null).isNullOrBlank()) {
                persistTimePresetsLocked(TimePreset.defaults())
            }
            if (prefs.getString(KEY_SPECIAL_SCENARIOS_JSON, null).isNullOrBlank()) {
                persistSpecialScenariosLocked(SpecialScenario.defaults())
            }
        }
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
            .apply()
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
            .apply()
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
                .apply()
            return PinVerifyOutcome.Success
        }
        val fails = prefs.getInt(KEY_SEC_Q_FAIL_COUNT, 0) + 1
        if (fails >= MAX_PIN_ATTEMPTS) {
            prefs.edit()
                .putInt(KEY_SEC_Q_FAIL_COUNT, 0)
                .putLong(KEY_SEC_Q_LOCKOUT_UNTIL, nowEpochSec + PIN_LOCKOUT_SECONDS)
                .apply()
            return PinVerifyOutcome.LockedOut(PIN_LOCKOUT_SECONDS.toInt())
        }
        prefs.edit().putInt(KEY_SEC_Q_FAIL_COUNT, fails).apply()
        return PinVerifyOutcome.Invalid(MAX_PIN_ATTEMPTS - fails)
    }

    fun verifyPin(inputPin: String): Boolean = synchronized(lock) {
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

    var lanRemoteEnabled: Boolean
        get() = synchronized(lock) { prefs.getBoolean(KEY_LAN_REMOTE_ENABLED, true) }
        set(value) = synchronized(lock) {
            prefs.edit().putBoolean(KEY_LAN_REMOTE_ENABLED, value).apply()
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
        prefs.edit().putString(KEY_LAN_REMOTE_SECRET, fresh).apply()
        fresh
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
        prefs.edit().putString(KEY_MQTT_REMOTE_JSON, config.toJson().toString()).apply()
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
            val editor = prefs.edit()
                .putInt(KEY_PIN_FAIL_COUNT, 0)
                .putLong(KEY_PIN_LOCKOUT_UNTIL, 0L)
            if (prefs.getInt(KEY_PIN_LENGTH, 0) <= 0) {
                val clean = inputPin.trim()
                editor.putInt(KEY_PIN_LENGTH, clean.length)
                if (!prefs.contains(KEY_PIN_MODE)) {
                    editor.putString(KEY_PIN_MODE, inferPinMode(clean).name)
                }
            }
            editor.apply()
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
            .putInt(KEY_TOTP_FAIL_COUNT, 0)
            .putLong(KEY_TOTP_LOCKOUT_UNTIL, 0L)
            .apply()
        fresh
    }

    /** 统一校验 6 位离线指令口令（含防重放 + 连错 5 次锁定 60 秒防爆破） */
    fun verifyAndConsumeTotpAction(inputCode: String, nowEpochSec: Long): TotpVerifyOutcome = synchronized(lock) {
        val lockoutUntil = prefs.getLong(KEY_TOTP_LOCKOUT_UNTIL, 0L)
        if (lockoutUntil > nowEpochSec) {
            return TotpVerifyOutcome.LockedOut((lockoutUntil - nowEpochSec).toInt())
        }

        val secret = getTotpSecret()
        val consumed = prefs.getStringSet(KEY_CONSUMED_TOTP, emptySet())?.toMutableSet() ?: mutableSetOf()
        val matched = TotpExtensionVerifier.verifyActionCode(secret, inputCode, nowEpochSec, consumed)
        if (matched == null) {
            val fails = prefs.getInt(KEY_TOTP_FAIL_COUNT, 0) + 1
            val editor = prefs.edit()
            if (fails >= 5) {
                editor.putInt(KEY_TOTP_FAIL_COUNT, 0)
                    .putLong(KEY_TOTP_LOCKOUT_UNTIL, nowEpochSec + 60L)
            } else {
                editor.putInt(KEY_TOTP_FAIL_COUNT, fails)
            }
            editor.apply()
            return if (fails >= 5) TotpVerifyOutcome.LockedOut(60) else TotpVerifyOutcome.Invalid
        }

        val (action, token) = matched
        if (consumed.size >= 64) {
            consumed.remove(consumed.first())
        }
        consumed.add(token)
        prefs.edit()
            .putStringSet(KEY_CONSUMED_TOTP, consumed)
            .putInt(KEY_TOTP_FAIL_COUNT, 0)
            .putLong(KEY_TOTP_LOCKOUT_UNTIL, 0L)
            .apply()
        TotpVerifyOutcome.Success(action)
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

    var guardMode: GuardMode
        get() = synchronized(lock) {
            val saved = GuardMode.fromName(prefs.getString(KEY_GUARD_MODE, null))
            if (saved != null) return saved
            when {
                prefs.getBoolean(KEY_PERMANENT_FREE_DESKTOP, false) -> GuardMode.PERMANENT_UNLOCKED
                !prefs.getBoolean(KEY_GUARD_ACTIVE, true) -> GuardMode.TEMP_DESKTOP_UNLOCKED
                else -> GuardMode.LOCKED
            }
        }
        set(value) = synchronized(lock) {
            prefs.edit()
                .putString(KEY_GUARD_MODE, value.name)
                .putBoolean(KEY_GUARD_ACTIVE, value == GuardMode.LOCKED || value == GuardMode.TEMP_DESKTOP_KEEP_GUARD)
                .putBoolean(KEY_PERMANENT_FREE_DESKTOP, value == GuardMode.PERMANENT_UNLOCKED)
                .apply()
        }

    val isGuardActive: Boolean
        get() = guardMode == GuardMode.LOCKED || guardMode == GuardMode.TEMP_DESKTOP_KEEP_GUARD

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

    var updateManifestUrl: String
        get() = synchronized(lock) {
            prefs.getString(KEY_UPDATE_MANIFEST_URL, null)
                ?.takeIf { it.isNotBlank() }
                ?: DEFAULT_UPDATE_MANIFEST_URL
        }
        set(value) = synchronized(lock) {
            prefs.edit().putString(KEY_UPDATE_MANIFEST_URL, value.trim()).apply()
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

    // ---- 全局情景管理（日常自动 + 多档位特殊情景，已移除“无限制”） ----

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

    // ---- 单应用专注锁定（只允许使用这 1 个软件，其它全部禁止） ----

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

    /** 计算指定总时长池内所有分类在今天的累计已用秒数 */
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

    /** 调整分类排序（direction = -1 上移，+1 下移），自动规范化 sortOrder */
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
     * 升级前自动备份全部配置到系统下载目录（Download/PadTimeGuard/），
     * Android 10+ 通过 MediaStore.Downloads 免权限写入，不阻塞升级流程。
     */
    fun autoBackupToDownloads(context: Context, versionTag: String = ""): String? {
        val json = exportConfigBackupJson()
        val ts = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmm"))
        val verPart = versionTag.trim().removePrefix("v").takeIf { it.isNotBlank() }?.let { "v$it-" } ?: ""
        val fileName = "padguard-auto-backup-${verPart}${ts}.json"
        return runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val values = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, fileName)
                    put(MediaStore.Downloads.MIME_TYPE, "application/json")
                    put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/PadTimeGuard")
                    put(MediaStore.Downloads.IS_PENDING, 1)
                }
                val resolver = context.contentResolver
                val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: return null
                resolver.openOutputStream(uri)?.use { out ->
                    out.write(json.toByteArray(Charsets.UTF_8))
                    out.flush()
                }
                values.clear()
                values.put(MediaStore.Downloads.IS_PENDING, 0)
                resolver.update(uri, values, null, null)
                "Download/PadTimeGuard/$fileName"
            } else {
                val dir = File(
                    context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: context.filesDir,
                    "PadTimeGuard"
                ).apply { mkdirs() }
                val target = File(dir, fileName)
                target.writeText(json, Charsets.UTF_8)
                target.absolutePath
            }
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

    /** 生成覆盖工作日、周末及全部特殊情景的「不限时」规则映射 */
    fun buildUnlimitedScenarioRules(): Map<String, ScheduleRule> {
        return buildUnifiedScenarioRules(ScheduleRule.unlimited())
    }

    /** 判断某分类在工作日、周末及所有特殊情景下是否均为「不限时」 */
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

    /**
     * 导出全部策略配置为可迁移 JSON（含分类/排序/隐藏/多情景规则、应用白名单、档位预设、情景、睡眠、手势与更新设置；
     * 不含家长密码、人脸特征与临时计时，安全可放心备份或跨平板迁移）。
     */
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
            put("preserveFullScreenGesture", preserveFullScreenGesture)
            put("edgeGestureInLockedMode", edgeGestureInLockedMode)
            put("updateManifestUrl", updateManifestUrl)
            put("autoSilentUpdateEnabled", autoSilentUpdateEnabled)
            put("clockAppEnabled", clockAppEnabled)
            put("clockAppPackageName", clockAppPackageName)
            put("strictAntiBypassEnabled", strictAntiBypassEnabled)
        }
        root.toString(2)
    }

    /** 校验并预览备份 JSON 的概要信息（不写入本地存储） */
    fun previewConfigBackup(rawJson: String): Result<ConfigBackupSummary> {
        return runCatching {
            val trimmed = rawJson.trim()
            if (trimmed.isEmpty()) throw IllegalArgumentException("备份内容为空")
            val root = JSONObject(trimmed)
            val format = root.optString("format", "")
            if (format.isNotBlank() && format != BACKUP_FORMAT_TAG) {
                throw IllegalArgumentException("不是青芽守护的配置文件（format=$format）")
            }
            val catsArr = root.optJSONArray("categories")
                ?: throw IllegalArgumentException("配置文件缺少分类数据（categories）")
            val rulesArr = root.optJSONArray("appRules") ?: JSONArray()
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

    /** 导入并覆盖恢复全部策略配置（保留本机家长密码、人脸特征与设备授权状态） */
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
                    for (i in 0 until arr.length()) {
                        arr.optJSONObject(i)?.let { add(TimePreset.fromJson(it)) }
                    }
                }
                if (list.isNotEmpty()) persistTimePresetsLocked(list)
            }

            root.optJSONArray("specialScenarios")?.let { arr ->
                val list = buildList {
                    for (i in 0 until arr.length()) {
                        arr.optJSONObject(i)?.let { add(SpecialScenario.fromJson(it)) }
                    }
                }
                if (list.isNotEmpty()) persistSpecialScenariosLocked(list)
            }

            root.optJSONArray("quotaPools")?.let { arr ->
                val list = buildList {
                    for (i in 0 until arr.length()) {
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
            if (root.has("preserveFullScreenGesture")) {
                preserveFullScreenGesture = root.optBoolean("preserveFullScreenGesture", true)
            }
            if (root.has("edgeGestureInLockedMode")) {
                edgeGestureInLockedMode = root.optBoolean("edgeGestureInLockedMode", true)
            }
            if (root.has("updateManifestUrl")) {
                val url = root.optString("updateManifestUrl", "").trim()
                if (url.isNotBlank()) updateManifestUrl = url
            }
            if (root.has("autoSilentUpdateEnabled")) {
                autoSilentUpdateEnabled = root.optBoolean("autoSilentUpdateEnabled", true)
            }
            if (root.has("clockAppEnabled")) {
                clockAppEnabled = root.optBoolean("clockAppEnabled", true)
            }
            if (root.has("clockAppPackageName")) {
                clockAppPackageName = root.optString("clockAppPackageName", "")
            }
            if (root.has("strictAntiBypassEnabled")) {
                strictAntiBypassEnabled = root.optBoolean("strictAntiBypassEnabled", false)
            }
            prefs.edit().putBoolean(KEY_MIGRATED_AUDIO_CATEGORY, true).apply()

            preview.getOrThrow()
        }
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

    /** 调整同一分类下已开放应用的展示顺序（direction = -1 上移，+1 下移） */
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
        val raw = prefs.getString(KEY_STATES_JSON, null) ?: return emptyMap()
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
        result
    }

    fun saveStates(states: Map<String, AppRuntimeState>) = synchronized(lock) {
        val root = JSONObject()
        states.forEach { (pkg, st) ->
            root.put(pkg, st.toJson())
        }
        prefs.edit().putString(KEY_STATES_JSON, root.toString()).apply()
    }

    /** 决定某个应用运行时读写哪个状态键（共享分类计时键 vs 独立应用键） */
    fun stateKeyFor(rule: AppRule, category: CategoryConfig?): String {
        return if (category?.sharedTimingEnabled == true && rule.policyMode != AppPolicyInheritance.CUSTOM_STANDALONE) {
            AppRuntimeState.categoryStateKey(category.id)
        } else {
            rule.packageName
        }
    }

    /** 统一只读/步进评估入口（供桌面、监控服务、KioskController 共享唯一真相源） */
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
        val appOwnBonus = states[rule.packageName]?.bonusGraceUntilEpochSec ?: 0L
        val appOwnExcludeShared = states[rule.packageName]?.bonusExcludeSharedUntilEpochSec ?: 0L

        if (singleFocus.active && singleFocus.packageName.isNotBlank()) {
            if (rule.packageName != singleFocus.packageName) {
                return stateKey to AppEvaluation(
                    updatedState = targetState,
                    isAllowedNow = false,
                    blockReason = com.tjz.padguard.engine.BlockReason.SingleAppFocusOnly(singleFocus.appLabel)
                )
            }
            val focusSchedule = if (singleFocus.unlimitedDuringFocus) {
                ScheduleRule.unlimited()
            } else {
                rule.resolveEffectiveRule(category, activeScenario, today, rewardOv)
            }
            val eval = SessionStateMachine.evaluateSchedule(
                allowedInLauncher = true,
                schedule = focusSchedule,
                rawState = targetState,
                appBonusGraceUntilEpochSec = appOwnBonus,
                appBonusExcludeSharedUntilEpochSec = appOwnExcludeShared,
                sleepSchedule = getSleepSchedule(),
                sleepBypassUntilEpochSec = sleepBypassUntilEpochSec,
                nowEpochSec = nowEpochSec,
                today = today,
                minuteOfDay = minuteOfDay,
                isForegroundTick = isForegroundTick,
                deltaSec = deltaSec,
                warningLeadSec = warningLeadSec
            )
            return stateKey to eval
        }

        val effectiveSchedule = rule.resolveEffectiveRule(category, activeScenario, today, rewardOv)

        var eval = SessionStateMachine.evaluateSchedule(
            allowedInLauncher = rule.allowedInLauncher,
            schedule = effectiveSchedule,
            rawState = targetState,
            appBonusGraceUntilEpochSec = appOwnBonus,
            appBonusExcludeSharedUntilEpochSec = appOwnExcludeShared,
            sleepSchedule = getSleepSchedule(),
            sleepBypassUntilEpochSec = sleepBypassUntilEpochSec,
            nowEpochSec = nowEpochSec,
            today = today,
            minuteOfDay = minuteOfDay,
            isForegroundTick = isForegroundTick,
            deltaSec = deltaSec,
            warningLeadSec = warningLeadSec
        )

        // 最高优先级：「整机停用锁（含学习全部锁定，仅留紧急呼叫）」
        if (isDeviceFrozenEffective(nowEpochSec)) {
            eval = SessionStateMachine.applyDeviceFreezeCap(
                eval = eval,
                deviceFrozen = true,
                isForegroundTick = isForegroundTick
            )
            return stateKey to eval
        }

        // 叠加「写作业模式（一键仅留学习）」约束（家长临时加时期间豁免）
        val hasActiveBonus = maxOf(eval.updatedState.bonusGraceUntilEpochSec, appOwnBonus) > nowEpochSec
        if (eval.isAllowedNow && homeworkStudyOnlyEnabled) {
            eval = SessionStateMachine.applyHomeworkStudyOnlyCap(
                eval = eval,
                homeworkStudyOnlyEnabled = true,
                isStudyCategory = rule.categoryId == CategoryConfig.ID_STUDY,
                hasActiveBonusGrace = hasActiveBonus,
                isForegroundTick = isForegroundTick
            )
        }

        // 叠加可选的「跨分类总时长上限池」约束（口令临时加时期间豁免）
        if (eval.isAllowedNow && !hasActiveBonus) {
            val matchingPools = getQuotaPools().filter { it.enabled && rule.categoryId in it.categoryIds && it.dailyLimitSec > 0 }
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
        excludeFromShared: Boolean = false
    ) = synchronized(lock) {
        val all = getAllStates().toMutableMap()
        val existing = all[packageName] ?: AppRuntimeState(packageName, today.toString())
        val baseEpoch = maxOf(nowEpochSec, existing.bonusGraceUntilEpochSec)
        val newUntil = baseEpoch + minutes * 60L
        all[packageName] = existing.copy(
            cooldownUntilEpochSec = 0L,
            currentSessionUsedSec = 0,
            bonusGraceUntilEpochSec = newUntil,
            bonusExcludeSharedUntilEpochSec = if (excludeFromShared) {
                maxOf(existing.bonusExcludeSharedUntilEpochSec, newUntil)
            } else {
                existing.bonusExcludeSharedUntilEpochSec
            },
            warnedInCurrentSession = false
        )
        saveStates(all)
    }

    fun resetAppTodayState(packageName: String, today: LocalDate) = synchronized(lock) {
        val all = getAllStates().toMutableMap()
        val rule = getAllRules()[packageName]
        all[packageName] = AppRuntimeState(packageName, today.toString())
        if (rule != null) {
            val catKey = AppRuntimeState.categoryStateKey(rule.categoryId)
            if (all.containsKey(catKey)) {
                all[catKey] = AppRuntimeState(catKey, today.toString())
            }
        }
        saveStates(all)
    }

    /**
     * 调试测试专用：将指定应用（或其共享分类）已用时长拨至距离超时仅剩 reserveSec 秒（如 30 秒或 60 秒），
     * 便于家长快速实测到期提醒、自动踢回桌面遮罩与强制冷却倒计时。
     * 首次模拟时会自动备份当日真实计时状态，便于测试完成后一键还原。
     */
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
        val eff = rule.resolveEffectiveRule(category, activeScenario, today, rewardOv)
        if (eff.singleSessionLimitSec <= 0 && eff.dailyQuotaSec <= 0) {
            return "「${rule.appLabel}」当前为不限时规则，无需模拟超时"
        }

        val todayKey = today.toString()
        if (!hasSimulationBackupLocked(todayKey)) {
            val rawSnapshot = prefs.getString(KEY_STATES_JSON, "{}") ?: "{}"
            prefs.edit()
                .putString(KEY_SIMULATION_BACKUP_JSON, rawSnapshot)
                .putString(KEY_SIMULATION_BACKUP_DATE, todayKey)
                .apply()
        }

        val stateKey = stateKeyFor(rule, category)
        val all = getAllStates().toMutableMap()
        val cur = all[stateKey]?.takeIf { it.dateKey == todayKey }
            ?: AppRuntimeState(stateKey, todayKey)
        val safeReserve = reserveSec.coerceIn(10, 300)

        val nextSessionUsed = if (eff.singleSessionLimitSec > 0) {
            (eff.singleSessionLimitSec - safeReserve).coerceAtLeast(1)
        } else {
            cur.currentSessionUsedSec
        }
        val nextTodayUsed = if (eff.dailyQuotaSec > 0 && eff.singleSessionLimitSec <= 0) {
            (eff.dailyQuotaSec - safeReserve).coerceAtLeast(1)
        } else {
            maxOf(cur.todayUsedSec, nextSessionUsed)
        }

        all[stateKey] = cur.copy(
            dateKey = todayKey,
            todayUsedSec = nextTodayUsed,
            currentSessionUsedSec = nextSessionUsed,
            lastForegroundEpochSec = nowEpochSec,
            cooldownUntilEpochSec = 0L,
            bonusGraceUntilEpochSec = 0L,
            warnedInCurrentSession = false
        )
        if (stateKey != packageName && all.containsKey(packageName)) {
            all[packageName] = all[packageName]!!.copy(bonusGraceUntilEpochSec = 0L)
        }
        saveStates(all)
        return "已将「${rule.appLabel}」模拟为仅剩 ${safeReserve} 秒到期，打开即可实测提醒与遮罩"
    }

    private fun hasSimulationBackupLocked(todayKey: String): Boolean {
        return prefs.getString(KEY_SIMULATION_BACKUP_DATE, null) == todayKey &&
            prefs.contains(KEY_SIMULATION_BACKUP_JSON)
    }

    fun hasSimulationBackup(today: LocalDate): Boolean = synchronized(lock) {
        hasSimulationBackupLocked(today.toString())
    }

    /** 还原到模拟测试前的真实计时与冷却快照 */
    fun restoreSimulationBackup(today: LocalDate): Boolean = synchronized(lock) {
        val todayKey = today.toString()
        if (!hasSimulationBackupLocked(todayKey)) return false
        val snapshot = prefs.getString(KEY_SIMULATION_BACKUP_JSON, "{}") ?: "{}"
        prefs.edit()
            .putString(KEY_STATES_JSON, snapshot)
            .remove(KEY_SIMULATION_BACKUP_JSON)
            .remove(KEY_SIMULATION_BACKUP_DATE)
            .apply()
        true
    }

    /** 清空今日全部应用/分类的计时、冷却与临时放行状态（用于测试后彻底归零） */
    fun clearAllTodayStates() = synchronized(lock) {
        prefs.edit()
            .putString(KEY_STATES_JSON, "{}")
            .remove(KEY_SIMULATION_BACKUP_JSON)
            .remove(KEY_SIMULATION_BACKUP_DATE)
            .apply()
    }

    companion object {
        private const val PREF_NAME = "pad_time_guard_store"
        private const val KEY_PIN_SALT = "pin_salt"
        private const val KEY_PIN_HASH = "pin_hash"
        private const val KEY_PIN_MODE = "pin_input_mode"
        private const val KEY_PIN_LENGTH = "pin_length"
        private const val KEY_PIN_FAIL_COUNT = "pin_fail_count"
        private const val KEY_PIN_LOCKOUT_UNTIL = "pin_lockout_until"
        private const val KEY_SECURITY_QUESTIONS_JSON = "security_questions_json"
        private const val KEY_SEC_Q_FAIL_COUNT = "sec_q_fail_count"
        private const val KEY_SEC_Q_LOCKOUT_UNTIL = "sec_q_lockout_until"
        private const val MAX_PIN_ATTEMPTS = 5
        private const val PIN_LOCKOUT_SECONDS = 60L
        private const val KEY_QUOTA_POOLS_JSON = "quota_pools_json"
        private const val KEY_TOTP_SECRET = "totp_secret"
        private const val KEY_CONSUMED_TOTP = "consumed_totp_tokens"
        private const val KEY_TOTP_FAIL_COUNT = "totp_fail_count"
        private const val KEY_TOTP_LOCKOUT_UNTIL = "totp_lockout_until"
        private const val KEY_GUARD_MODE = "guard_mode"
        private const val KEY_GUARD_ACTIVE = "guard_active"
        private const val KEY_PERMANENT_FREE_DESKTOP = "permanent_free_desktop"
        private const val KEY_PRESERVE_FSG = "preserve_full_screen_gesture"
        private const val KEY_EDGE_GESTURE_LOCKED = "edge_gesture_in_locked_mode"
        private const val KEY_WARNING_LEAD_SEC = "warning_lead_sec"
        private const val KEY_UPDATE_MANIFEST_URL = "update_manifest_url"
        private const val KEY_AUTO_SILENT_UPDATE = "auto_silent_update_enabled"
        private const val KEY_LAST_UPDATE_CHECK = "last_update_check_epoch_sec"
        const val DEFAULT_UPDATE_MANIFEST_URL =
            "https://gitlab.com/altjz/apk-dist/-/raw/ota/pad-time-guard/version.json"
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
        private const val KEY_MIGRATED_AUDIO_CATEGORY = "migrated_audio_category_v1"
        private const val KEY_MIGRATED_TOOLS_CATEGORY = "migrated_tools_category_v1"
        private const val KEY_RULES_JSON = "app_rules_json"
        private const val KEY_STATES_JSON = "app_states_json"
        private const val KEY_SIMULATION_BACKUP_JSON = "debug_simulation_backup_states_json"
        private const val KEY_SIMULATION_BACKUP_DATE = "debug_simulation_backup_date"
        private const val KEY_CLOCK_APP_ENABLED = "clock_app_launch_enabled"
        private const val KEY_CLOCK_APP_PACKAGE = "clock_app_package_name"
        private const val KEY_STRICT_ANTI_BYPASS = "strict_anti_bypass_enabled"
        private const val KEY_PHONE_GRID_COLUMNS = "phone_grid_columns"
        private const val KEY_LAN_REMOTE_ENABLED = "lan_remote_enabled"
        private const val KEY_LAN_REMOTE_PORT = "lan_remote_port"
        private const val KEY_LAN_REMOTE_SECRET = "lan_remote_secret"
        private const val KEY_MQTT_REMOTE_JSON = "mqtt_remote_config_json"
        const val DEFAULT_LAN_REMOTE_PORT = 8765
        private const val BACKUP_FORMAT_TAG = "pad_time_guard_backup"
        private const val BACKUP_SCHEMA_VERSION = 1

        @Volatile
        private var instance: PolicyStore? = null

        fun get(context: Context): PolicyStore {
            return instance ?: synchronized(this) {
                instance ?: PolicyStore(context.applicationContext).also { instance = it }
            }
        }
    }
}
