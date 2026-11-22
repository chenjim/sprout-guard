package com.tjz.padguard.engine

/**
 * 多孩子人脸独立计时第一期（MVP）纯 JVM 会话租约与存储分桶策略：
 * 1. 默认关闭（multiChildEnabled = false）时读写传统单人状态键 `app_states_json`，零额外感知；
 * 2. 开启且已录入至少 1 名孩子人脸时：
 *    - 当前无已识别孩子（activeChildId == null）时返回 null 存储桶（禁止无主状态下扣减或串写任何账本，且触发 ChildFaceRequired 全锁）；
 *    - 息屏满 15 秒（基于单调时钟 elapsedRealtime，防调表绕过）自动清空 activeChildId，亮屏后必须重新刷脸认人；
 *    - 短按电源键误触息屏（小于 15 秒）亮屏后保留当前活跃孩子，避免误触频繁重刷；
 *    - 若当前活跃孩子档案在家长后台被删除，立即自动失效清空。
 */
object MultiChildSessionPolicy {

    const val LEGACY_SINGLE_STATE_KEY = "app_states_json"
    const val CHILD_STATE_KEY_PREFIX = "app_states_json__child_"
    const val SCREEN_OFF_EXPIRE_MS = 15_000L

    fun childStateStorageKey(childId: String): String {
        val clean = childId.trim()
        require(clean.isNotEmpty()) { "childId must not be blank" }
        return "$CHILD_STATE_KEY_PREFIX$clean"
    }

    fun resolveEffectiveActiveChildId(
        multiChildEnabled: Boolean,
        enrolledChildIds: Set<String>,
        rawActiveChildId: String?
    ): String? {
        if (!multiChildEnabled || enrolledChildIds.isEmpty()) return null
        val clean = rawActiveChildId?.trim().orEmpty()
        return if (clean.isNotEmpty() && clean in enrolledChildIds) clean else null
    }

    fun isChildFaceCheckInRequired(
        multiChildEnabled: Boolean,
        enrolledChildIds: Set<String>,
        rawActiveChildId: String?
    ): Boolean {
        if (!multiChildEnabled || enrolledChildIds.isEmpty()) return false
        return resolveEffectiveActiveChildId(multiChildEnabled, enrolledChildIds, rawActiveChildId) == null
    }

    /**
     * 返回当前生效的运行时状态持久化键：
     * - 单人模式（或尚未录入任何孩子人脸）：返回 LEGACY_SINGLE_STATE_KEY；
     * - 多人模式已识别孩子：返回 `app_states_json__child_<id>`；
     * - 多人模式未识别孩子：返回 null（只读空表、禁止落盘）。
     */
    fun resolveStateStorageKey(
        multiChildEnabled: Boolean,
        enrolledChildIds: Set<String>,
        rawActiveChildId: String?
    ): String? {
        if (!multiChildEnabled || enrolledChildIds.isEmpty()) {
            return LEGACY_SINGLE_STATE_KEY
        }
        val activeId = resolveEffectiveActiveChildId(true, enrolledChildIds, rawActiveChildId)
            ?: return null
        return childStateStorageKey(activeId)
    }

    class ChildSessionLeaseTracker(
        private val screenOffExpireMs: Long = SCREEN_OFF_EXPIRE_MS
    ) {
        private var activeChildId: String? = null
        private var screenOffSinceElapsedMs: Long? = null

        @Synchronized
        fun currentRawActiveChildId(): String? = activeChildId

        @Synchronized
        fun setActiveChild(childId: String?): Boolean {
            val normalized = childId?.trim()?.takeIf { it.isNotEmpty() }
            val changed = activeChildId != normalized
            activeChildId = normalized
            if (normalized != null) {
                screenOffSinceElapsedMs = null
            }
            return changed
        }

        @Synchronized
        fun onScreenOff(nowElapsedMs: Long) {
            if (activeChildId != null && screenOffSinceElapsedMs == null) {
                screenOffSinceElapsedMs = nowElapsedMs
            }
        }

        @Synchronized
        fun onScreenOn(nowElapsedMs: Long): Boolean {
            val offSince = screenOffSinceElapsedMs ?: return false
            screenOffSinceElapsedMs = null
            if (activeChildId != null && (nowElapsedMs - offSince) >= screenOffExpireMs) {
                activeChildId = null
                return true
            }
            return false
        }

        @Synchronized
        fun checkTick(
            nowElapsedMs: Long,
            isInteractive: Boolean,
            multiChildEffective: Boolean,
            enrolledChildIds: Set<String>
        ): Boolean {
            if (!multiChildEffective) {
                val hadAny = activeChildId != null || screenOffSinceElapsedMs != null
                activeChildId = null
                screenOffSinceElapsedMs = null
                return hadAny
            }
            val cur = activeChildId
            if (cur != null && cur !in enrolledChildIds) {
                activeChildId = null
                screenOffSinceElapsedMs = null
                return true
            }
            if (!isInteractive) {
                if (cur != null) {
                    val offSince = screenOffSinceElapsedMs
                    if (offSince == null) {
                        screenOffSinceElapsedMs = nowElapsedMs
                    } else if ((nowElapsedMs - offSince) >= screenOffExpireMs) {
                        activeChildId = null
                        screenOffSinceElapsedMs = null
                        return true
                    }
                }
                return false
            } else {
                return onScreenOn(nowElapsedMs)
            }
        }
    }
}
