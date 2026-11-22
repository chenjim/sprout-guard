package com.tjz.padguard.remote

import com.tjz.padguard.policy.AppRule
import com.tjz.padguard.policy.GuardMode
import com.tjz.padguard.util.MiniJson

/**
 * 远程控制最小权限策略与权威待审批加时单账本（纯 JVM，零 Android 依赖以便全量单测）：
 * 1. RemoteAccessPolicy：
 *    - 严禁远程通道切换至 GuardMode.PERMANENT_UNLOCKED（永久解控仅限平板本机高危密码二验）；
 *    - 强校验远程加时 / 单应用专注 / 微信申请目标包名必须在受控白名单开放（allowedInLauncher == true），
 *      并显式阻断本应用自身与系统设置/安装器/权限控制器包名；
 *    - 整机停用锁（DeviceFrozen）生效期间严禁发起或审批加时。
 * 2. PendingBonusRequestLedger：
 *    - 孩子在设备端发起微信加时申请时生成 128-bit 一次性 requestId（15 分钟有效，同应用新单覆盖旧单防刷屏堆积）；
 *    - 微信通知 URL 保持 100% 纯净无参数，仅在 E2EE 鉴权通过后由 get_status 下发权威待批单；
 *    - 家长点击同意/拒绝或 iLink 回复「同意」时原子消费 requestId，杜绝伪造链接与重复点击叠加时长。
 */
object RemoteAccessPolicy {

    private val FORBIDDEN_SYSTEM_PACKAGES = setOf(
        "android",
        "com.android.settings",
        "com.android.systemui",
        "com.android.packageinstaller",
        "com.google.android.packageinstaller",
        "com.miui.packageinstaller",
        "com.android.permissioncontroller",
        "com.google.android.permissioncontroller",
        "com.xiaomi.permissioncontroller",
        "com.lbe.security.miui",
        "com.miui.securitycenter"
    )

    sealed class TargetValidation {
        data class Allowed(val rule: AppRule) : TargetValidation()
        data class Rejected(val reason: String) : TargetValidation()
    }

    /** 远程通道严禁开启 PERMANENT_UNLOCKED，防止远控会话被滥用永久关闭整机管控 */
    fun isAllowedRemoteGuardMode(mode: GuardMode): Boolean {
        return when (mode) {
            GuardMode.LOCKED,
            GuardMode.TEMP_DESKTOP_UNLOCKED,
            GuardMode.TEMP_DESKTOP_KEEP_GUARD -> true
            GuardMode.PERMANENT_UNLOCKED -> false
        }
    }

    /** 微信单次快速审批票据（rid）严格最小权限：仅允许读取或消费该单自身，严禁查询整机状态或执行任何其他远控指令 */
    fun isAllowedWxTicketAction(action: String): Boolean {
        return when (action.trim()) {
            "get_wx_bonus_request",
            "approve_bonus_request",
            "reject_bonus_request" -> true
            else -> false
        }
    }

    fun validateRemoteTargetApp(
        selfPackageName: String,
        targetPackageName: String,
        rulesByPackage: Map<String, AppRule>,
        deviceFrozen: Boolean = false,
        requireNotFrozen: Boolean = true
    ): TargetValidation {
        val cleanPkg = targetPackageName.trim()
        if (cleanPkg.isEmpty()) {
            return TargetValidation.Rejected("缺少目标应用包名")
        }
        if (requireNotFrozen && deviceFrozen) {
            return TargetValidation.Rejected("当前设备处于整机停用锁状态，请先解除整机停用后再放行应用")
        }
        if (cleanPkg == selfPackageName || cleanPkg in FORBIDDEN_SYSTEM_PACKAGES) {
            return TargetValidation.Rejected("禁止通过远程通道操作受保护的系统或守护组件")
        }
        val rule = rulesByPackage[cleanPkg]
        if (rule == null || !rule.allowedInLauncher) {
            return TargetValidation.Rejected("该应用未在受控桌面开放，禁止远程加时或设为专注目标")
        }
        return TargetValidation.Allowed(rule)
    }
}

data class PendingBonusRequest(
    val requestId: String,
    val packageName: String,
    val appLabel: String,
    val requestedMinutes: Int = 15,
    val todayUsedMinutes: Int,
    val createdAtEpochSec: Long,
    val expiresAtEpochSec: Long,
    val approvalKeyHex: String = "",
    val childId: String = "",
    val childName: String = ""
)

/**
 * 微信模板卡片专属单次免口令审批票据（`?wxreq=`）：
 * - 绝不包含设备主控密钥（e2eeKeyHex / remotePassphrase / grantKey / channelKey / pinSalt）；
 * - 绝不包含本机应用包名、应用名或设备名；
 * - 仅携带公开 WSS 节点代号、单向 topicHash、requestId 与绑定本单 15 分钟生命周期的一次性 256-bit approvalKeyHex。
 */
data class WxQuickApprovalTicket(
    val wssUrl: String,
    val cmdTopic: String,
    val respTopic: String,
    val requestId: String,
    val approvalKeyHex: String,
    val username: String = "",
    val password: String = ""
) {
    companion object {
        private val TOPIC_HASH_REGEX = Regex("^[0-9a-f]{24}$")
        private val REQ_ID_REGEX = Regex("^req_[0-9a-f]{16,32}$")
        private val KEY_HEX_REGEX = Regex("^[0-9a-f]{64}$")

        fun encodeToken(cfg: MqttRemoteConfig, req: PendingBonusRequest): String {
            if (req.approvalKeyHex.length != 64) return ""
            val cleanWss = cfg.wssUrl.trim()
            val wCode = when (cleanWss) {
                MqttRemoteConfig.PRESET_EMQX_WSS -> "0"
                MqttRemoteConfig.PRESET_HIVEMQ_WSS -> "1"
                else -> cleanWss
            }
            val json = buildString {
                append('{')
                append("\"v\":1,")
                append("\"w\":").append(MiniJson.quote(wCode)).append(',')
                append("\"t\":").append(MiniJson.quote(cfg.topicHash().lowercase())).append(',')
                append("\"r\":").append(MiniJson.quote(req.requestId.lowercase())).append(',')
                append("\"k\":").append(MiniJson.quote(req.approvalKeyHex.lowercase()))
                if (cfg.username.isNotBlank()) {
                    append(",\"u\":").append(MiniJson.quote(cfg.username))
                }
                if (cfg.password.isNotBlank()) {
                    append(",\"p\":").append(MiniJson.quote(cfg.password))
                }
                append('}')
            }
            return java.util.Base64.getUrlEncoder().withoutPadding()
                .encodeToString(json.toByteArray(java.nio.charset.StandardCharsets.UTF_8))
        }

        fun decodeToken(rawToken: String): WxQuickApprovalTicket? {
            var token = rawToken.trim()
            if (token.isEmpty()) return null
            val qIdx = token.indexOf("wxreq=")
            if (qIdx >= 0) {
                token = token.substring(qIdx + 6).substringBefore('&').substringBefore('#').trim()
            }
            if (token.isEmpty() || token.length > 360) return null
            val decoded = runCatching {
                String(java.util.Base64.getUrlDecoder().decode(token), java.nio.charset.StandardCharsets.UTF_8)
            }.getOrNull() ?: return null
            val obj = MiniJson.parseObject(decoded) ?: return null
            if (MiniJson.optInt(obj, "v", 0) != 1) return null
            val wRaw = MiniJson.optString(obj, "w").trim()
            val wssUrl = when (wRaw) {
                "0" -> MqttRemoteConfig.PRESET_EMQX_WSS
                "1" -> MqttRemoteConfig.PRESET_HIVEMQ_WSS
                else -> if (wRaw.startsWith("wss://", ignoreCase = true) && !wRaw.contains(' ')) wRaw else return null
            }
            val t = MiniJson.optString(obj, "t").trim().lowercase()
            val r = MiniJson.optString(obj, "r").trim().lowercase()
            val k = MiniJson.optString(obj, "k").trim().lowercase()
            if (!TOPIC_HASH_REGEX.matches(t)) return null
            if (!REQ_ID_REGEX.matches(r)) return null
            if (!KEY_HEX_REGEX.matches(k)) return null
            return WxQuickApprovalTicket(
                wssUrl = wssUrl,
                cmdTopic = "st/v1/$t/cmd",
                respTopic = "st/v1/$t/resp",
                requestId = r,
                approvalKeyHex = k,
                username = MiniJson.optString(obj, "u", ""),
                password = MiniJson.optString(obj, "p", "")
            )
        }
    }
}

object PendingBonusRequestLedger {

    const val DEFAULT_TTL_SEC = 15 * 60L
    const val MAX_PENDING_ITEMS = 12
    const val MIN_REQUEST_MINUTES = 5
    const val MAX_REQUEST_MINUTES = 60

    fun upsertRequest(
        existing: List<PendingBonusRequest>,
        packageName: String,
        appLabel: String,
        requestedMinutes: Int = 15,
        todayUsedMinutes: Int,
        nowEpochSec: Long,
        ttlSec: Long = DEFAULT_TTL_SEC,
        childId: String = "",
        childName: String = ""
    ): Pair<List<PendingBonusRequest>, PendingBonusRequest> {
        val cleanPkg = packageName.trim()
        val cleanChildId = childId.trim()
        val safeMin = requestedMinutes.coerceIn(MIN_REQUEST_MINUTES, MAX_REQUEST_MINUTES)
        val safeUsed = todayUsedMinutes.coerceAtLeast(0)
        val active = pruneExpired(existing, nowEpochSec)
            .filterNot { it.packageName == cleanPkg && it.childId == cleanChildId }

        val created = PendingBonusRequest(
            requestId = "req_${LanRemoteCrypto.randomHex(12)}",
            packageName = cleanPkg,
            appLabel = appLabel.trim().ifBlank { cleanPkg },
            requestedMinutes = safeMin,
            todayUsedMinutes = safeUsed,
            createdAtEpochSec = nowEpochSec,
            expiresAtEpochSec = nowEpochSec + ttlSec.coerceIn(60L, 3600L),
            approvalKeyHex = LanRemoteCrypto.randomHex(32),
            childId = cleanChildId,
            childName = childName.trim()
        )
        val merged = (listOf(created) + active).take(MAX_PENDING_ITEMS)
        return merged to created
    }

    fun findActiveById(
        existing: List<PendingBonusRequest>,
        requestId: String,
        nowEpochSec: Long
    ): PendingBonusRequest? {
        val cleanId = requestId.trim()
        if (cleanId.isEmpty()) return null
        return pruneExpired(existing, nowEpochSec)
            .firstOrNull { LanRemoteCrypto.constantTimeEquals(it.requestId, cleanId) }
    }

    fun pruneExpired(
        existing: List<PendingBonusRequest>,
        nowEpochSec: Long
    ): List<PendingBonusRequest> {
        return existing
            .filter { it.requestId.isNotBlank() && it.packageName.isNotBlank() && it.expiresAtEpochSec > nowEpochSec }
            .sortedByDescending { it.createdAtEpochSec }
            .take(MAX_PENDING_ITEMS)
    }

    /**
     * 原子消费一条待批单：
     * - requestId 非空时精确常量时间匹配；
     * - requestId 为空时（如家长在微信 iLink 直接回复「同意」）消费最新一条有效申请。
     */
    fun consume(
        existing: List<PendingBonusRequest>,
        requestIdOrEmpty: String,
        nowEpochSec: Long
    ): Pair<List<PendingBonusRequest>, PendingBonusRequest?> {
        val active = pruneExpired(existing, nowEpochSec)
        if (active.isEmpty()) return emptyList<PendingBonusRequest>() to null

        val targetId = requestIdOrEmpty.trim()
        val matched = if (targetId.isEmpty()) {
            active.first()
        } else {
            active.firstOrNull { LanRemoteCrypto.constantTimeEquals(it.requestId, targetId) }
        } ?: return active to null

        val remaining = active.filterNot { it.requestId == matched.requestId }
        return remaining to matched
    }

    fun toJsonArrayString(items: List<PendingBonusRequest>): String = buildString {
        append('[')
        items.forEachIndexed { idx, r ->
            if (idx > 0) append(',')
            append('{')
            append("\"requestId\":").append(MiniJson.quote(r.requestId)).append(',')
            append("\"packageName\":").append(MiniJson.quote(r.packageName)).append(',')
            append("\"appLabel\":").append(MiniJson.quote(r.appLabel)).append(',')
            append("\"requestedMinutes\":").append(r.requestedMinutes).append(',')
            append("\"todayUsedMinutes\":").append(r.todayUsedMinutes).append(',')
            append("\"createdAtEpochSec\":").append(r.createdAtEpochSec).append(',')
            append("\"expiresAtEpochSec\":").append(r.expiresAtEpochSec).append(',')
            append("\"approvalKeyHex\":").append(MiniJson.quote(r.approvalKeyHex)).append(',')
            append("\"childId\":").append(MiniJson.quote(r.childId)).append(',')
            append("\"childName\":").append(MiniJson.quote(r.childName))
            append('}')
        }
        append(']')
    }

    fun fromJsonArrayString(rawJson: String?, nowEpochSec: Long): List<PendingBonusRequest> {
        if (rawJson.isNullOrBlank()) return emptyList()
        val arr = MiniJson.parseArray(rawJson) ?: return emptyList()
        val parsed = mutableListOf<PendingBonusRequest>()
        for (entry in arr) {
            @Suppress("UNCHECKED_CAST")
            val obj = entry as? Map<String, Any?> ?: continue
            val reqId = MiniJson.optString(obj, "requestId").trim()
            val pkg = MiniJson.optString(obj, "packageName").trim()
            val label = MiniJson.optString(obj, "appLabel").trim().ifBlank { pkg }
            val mins = MiniJson.optInt(obj, "requestedMinutes", 15).coerceIn(MIN_REQUEST_MINUTES, MAX_REQUEST_MINUTES)
            val used = MiniJson.optInt(obj, "todayUsedMinutes", 0).coerceAtLeast(0)
            val created = MiniJson.optLong(obj, "createdAtEpochSec", 0L)
            val expires = MiniJson.optLong(obj, "expiresAtEpochSec", 0L)
            val rawKey = MiniJson.optString(obj, "approvalKeyHex").trim().lowercase()
            val safeKey = if (rawKey.length == 64 && LanRemoteCrypto.hexToBytes(rawKey) != null) rawKey else ""
            val cId = MiniJson.optString(obj, "childId").trim()
            val cName = MiniJson.optString(obj, "childName").trim()
            if (reqId.isNotEmpty() && pkg.isNotEmpty() && expires > nowEpochSec) {
                parsed.add(
                    PendingBonusRequest(
                        requestId = reqId,
                        packageName = pkg,
                        appLabel = label,
                        requestedMinutes = mins,
                        todayUsedMinutes = used,
                        createdAtEpochSec = created,
                        expiresAtEpochSec = expires,
                        approvalKeyHex = safeKey,
                        childId = cId,
                        childName = cName
                    )
                )
            }
        }
        return pruneExpired(parsed, nowEpochSec)
    }
}
