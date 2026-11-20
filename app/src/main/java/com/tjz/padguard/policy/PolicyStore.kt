package com.tjz.padguard.policy

import android.content.Context
import android.content.SharedPreferences
import com.tjz.padguard.security.TotpExtensionVerifier
import org.json.JSONArray
import org.json.JSONObject
import java.time.LocalDate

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
            }
        }
    }

    fun isPinConfigured(): Boolean = synchronized(lock) {
        !prefs.getString(KEY_PIN_HASH, null).isNullOrBlank()
    }

    fun setupOrUpdatePin(newPin: String) = synchronized(lock) {
        val salt = TotpExtensionVerifier.generateSaltHex()
        val hash = TotpExtensionVerifier.hashPin(newPin, salt)
        prefs.edit()
            .putString(KEY_PIN_SALT, salt)
            .putString(KEY_PIN_HASH, hash)
            .apply()
    }

    fun verifyPin(inputPin: String): Boolean = synchronized(lock) {
        val salt = prefs.getString(KEY_PIN_SALT, null) ?: return false
        val expectedHash = prefs.getString(KEY_PIN_HASH, null) ?: return false
        TotpExtensionVerifier.hashPin(inputPin, salt) == expectedHash
    }

    fun getTotpSecret(): String = synchronized(lock) {
        prefs.getString(KEY_TOTP_SECRET, "") ?: ""
    }

    fun regenerateTotpSecret(): String = synchronized(lock) {
        val fresh = TotpExtensionVerifier.generateRandomSecret(16)
        prefs.edit()
            .putString(KEY_TOTP_SECRET, fresh)
            .remove(KEY_CONSUMED_TOTP)
            .apply()
        fresh
    }

    fun verifyAndConsumeTotp(inputCode: String, nowEpochSec: Long): Int? = synchronized(lock) {
        val secret = getTotpSecret()
        val consumed = prefs.getStringSet(KEY_CONSUMED_TOTP, emptySet())?.toMutableSet() ?: mutableSetOf()
        val matched = TotpExtensionVerifier.verifyCode(secret, inputCode, nowEpochSec, consumed)
            ?: return null
        val (minutes, token) = matched
        if (consumed.size >= 64) {
            consumed.remove(consumed.first())
        }
        consumed.add(token)
        prefs.edit().putStringSet(KEY_CONSUMED_TOTP, consumed).apply()
        minutes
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

    /** 是否处于管控生效状态（LOCKED 与“临时回桌面不取消管控”均为 true） */
    val isGuardActive: Boolean
        get() = guardMode == GuardMode.LOCKED || guardMode == GuardMode.TEMP_DESKTOP_KEEP_GUARD

    /** 是否处于桌面硬件级锁定状态（仅 LOCKED 为 true） */
    val isKioskLockedMode: Boolean
        get() = guardMode == GuardMode.LOCKED

    /** 是否处于永久解开状态 */
    val isPermanentUnlocked: Boolean
        get() = guardMode == GuardMode.PERMANENT_UNLOCKED

    /** 澎湃 OS 切换默认桌面时自动保留/恢复全面屏手势 */
    var preserveFullScreenGesture: Boolean
        get() = synchronized(lock) { prefs.getBoolean(KEY_PRESERVE_FSG, true) }
        set(value) = synchronized(lock) {
            prefs.edit().putBoolean(KEY_PRESERVE_FSG, value).apply()
        }

    var warningLeadSec: Int
        get() = synchronized(lock) { prefs.getInt(KEY_WARNING_LEAD_SEC, 60) }
        set(value) = synchronized(lock) {
            prefs.edit().putInt(KEY_WARNING_LEAD_SEC, value.coerceIn(15, 300)).apply()
        }

    /** 自动更新清单地址（支持与 tce-app-shell 相同格式的 version.json 公网链接） */
    var updateManifestUrl: String
        get() = synchronized(lock) { prefs.getString(KEY_UPDATE_MANIFEST_URL, "") ?: "" }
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

    fun deleteCategory(categoryId: String): Boolean = synchronized(lock) {
        val current = getCategories().toMutableList()
        if (current.size <= 1) return false
        val removed = current.removeAll { it.id == categoryId }
        if (!removed) return false
        val fallbackId = current.first().id
        persistCategoriesLocked(current)

        // 把原属于已删除分类的应用平滑迁移至剩余第一个分类
        val rules = getAllRules().toMutableMap()
        var touched = false
        for ((pkg, rule) in rules) {
            if (rule.categoryId == categoryId) {
                rules[pkg] = rule.copy(categoryId = fallbackId)
                touched = true
            }
        }
        if (touched) {
            persistRulesLocked(rules.values)
        }
        true
    }

    private fun persistCategoriesLocked(categories: List<CategoryConfig>) {
        val arr = JSONArray()
        categories.forEachIndexed { index, cat ->
            arr.put(cat.copy(sortOrder = index).toJson())
        }
        prefs.edit().putString(KEY_CATEGORIES_JSON, arr.toString()).apply()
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

    fun grantTemporaryBonus(packageName: String, minutes: Int, nowEpochSec: Long, today: LocalDate) =
        synchronized(lock) {
            val all = getAllStates().toMutableMap()
            val existing = all[packageName] ?: AppRuntimeState(packageName, today.toString())
            val baseEpoch = maxOf(nowEpochSec, existing.bonusGraceUntilEpochSec)
            all[packageName] = existing.copy(
                cooldownUntilEpochSec = 0L,
                currentSessionUsedSec = 0,
                bonusGraceUntilEpochSec = baseEpoch + minutes * 60L,
                warnedInCurrentSession = false
            )
            saveStates(all)
        }

    fun resetAppTodayState(packageName: String, today: LocalDate) = synchronized(lock) {
        val all = getAllStates().toMutableMap()
        all[packageName] = AppRuntimeState(
            packageName = packageName,
            dateKey = today.toString()
        )
        saveStates(all)
    }

    companion object {
        private const val PREF_NAME = "pad_time_guard_store"
        private const val KEY_PIN_SALT = "pin_salt"
        private const val KEY_PIN_HASH = "pin_hash"
        private const val KEY_TOTP_SECRET = "totp_secret"
        private const val KEY_CONSUMED_TOTP = "consumed_totp_tokens"
        private const val KEY_GUARD_MODE = "guard_mode"
        private const val KEY_GUARD_ACTIVE = "guard_active"
        private const val KEY_PERMANENT_FREE_DESKTOP = "permanent_free_desktop"
        private const val KEY_PRESERVE_FSG = "preserve_full_screen_gesture"
        private const val KEY_WARNING_LEAD_SEC = "warning_lead_sec"
        private const val KEY_UPDATE_MANIFEST_URL = "update_manifest_url"
        private const val KEY_AUTO_SILENT_UPDATE = "auto_silent_update_enabled"
        private const val KEY_LAST_UPDATE_CHECK = "last_update_check_epoch_sec"
        private const val KEY_CATEGORIES_JSON = "categories_json"
        private const val KEY_RULES_JSON = "app_rules_json"
        private const val KEY_STATES_JSON = "app_states_json"

        @Volatile
        private var instance: PolicyStore? = null

        fun get(context: Context): PolicyStore {
            return instance ?: synchronized(this) {
                instance ?: PolicyStore(context.applicationContext).also { instance = it }
            }
        }
    }
}
