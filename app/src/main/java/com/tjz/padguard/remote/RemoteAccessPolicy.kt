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
    val requestedMinutes: Int,
    val todayUsedMinutes: Int,
    val createdAtEpochSec: Long,
    val expiresAtEpochSec: Long
)

object PendingBonusRequestLedger {

    const val DEFAULT_TTL_SEC = 15 * 60L
    const val MAX_PENDING_ITEMS = 12
    const val MIN_REQUEST_MINUTES = 5
    const val MAX_REQUEST_MINUTES = 60

    fun upsertRequest(
        existing: List<PendingBonusRequest>,
        packageName: String,
        appLabel: String,
        requestedMinutes: Int,
        todayUsedMinutes: Int,
        nowEpochSec: Long,
        ttlSec: Long = DEFAULT_TTL_SEC
    ): Pair<List<PendingBonusRequest>, PendingBonusRequest> {
        val cleanPkg = packageName.trim()
        val safeMin = requestedMinutes.coerceIn(MIN_REQUEST_MINUTES, MAX_REQUEST_MINUTES)
        val safeUsed = todayUsedMinutes.coerceAtLeast(0)
        val active = pruneExpired(existing, nowEpochSec)
            .filterNot { it.packageName == cleanPkg }

        val created = PendingBonusRequest(
            requestId = "req_${LanRemoteCrypto.randomHex(16)}",
            packageName = cleanPkg,
            appLabel = appLabel.trim().ifBlank { cleanPkg },
            requestedMinutes = safeMin,
            todayUsedMinutes = safeUsed,
            createdAtEpochSec = nowEpochSec,
            expiresAtEpochSec = nowEpochSec + ttlSec.coerceIn(60L, 3600L)
        )
        val merged = (listOf(created) + active).take(MAX_PENDING_ITEMS)
        return merged to created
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
            append("\"expiresAtEpochSec\":").append(r.expiresAtEpochSec)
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
            if (reqId.isNotEmpty() && pkg.isNotEmpty() && expires > nowEpochSec) {
                parsed.add(
                    PendingBonusRequest(
                        requestId = reqId,
                        packageName = pkg,
                        appLabel = label,
                        requestedMinutes = mins,
                        todayUsedMinutes = used,
                        createdAtEpochSec = created,
                        expiresAtEpochSec = expires
                    )
                )
            }
        }
        return pruneExpired(parsed, nowEpochSec)
    }
}
