package com.tjz.padguard.engine

import com.tjz.padguard.policy.AppRule

/**
 * 纯 JVM 伴生依赖解析与安全强杀守卫策略：
 * 1. 伴生依赖（Companion Dependency）不出现在受控桌面，不单独放宽远控权限；
 * 2. 仅当至少一个所属主应用当前处于允许状态时才纳入 LockTask 白名单并解除挂起，
 *    且运行期前台计时归属到主应用，主应用到期/冷却/整机停用时伴生依赖同步挂起拦截；
 * 3. 强杀卡死应用时硬编码阻断自身包名与所有核心系统组件，严防误杀青芽守护或系统桌面组件。
 */
object CompanionDependencyPolicy {

    /**
     * 解析某个伴生依赖当前应归属计时的主应用规则：
     * - 优先匹配最近刚离开的前台主应用（preferredParentPkg），实现多主应用共用同一伴生依赖时精准归账；
     * - 否则回退到第一个仍在受控桌面白名单中的主应用。
     */
    fun resolveEffectiveCompanionParent(
        companionPkg: String,
        preferredParentPkg: String?,
        rules: Map<String, AppRule>
    ): AppRule? {
        val companionRule = rules[companionPkg] ?: return null
        if (!companionRule.isCompanionDependency) return null
        val parents = companionRule.companionParentPackages
        if (parents.isEmpty()) return null

        if (!preferredParentPkg.isNullOrBlank() && preferredParentPkg in parents) {
            val preferred = rules[preferredParentPkg]
            if (preferred != null && preferred.allowedInLauncher) {
                return preferred
            }
        }
        for (parentPkg in parents) {
            val parentRule = rules[parentPkg]
            if (parentRule != null && parentRule.allowedInLauncher) {
                return parentRule
            }
        }
        return null
    }

    /**
     * 计算当前时刻应当放行与应当挂起的伴生依赖包集合：
     * - 只要任一主应用在 allowedParentPackages 中，即放行；
     * - 否则挂起，杜绝主应用到期后通过伴生依赖继续停留绕过。
     */
    fun partitionCompanionPackages(
        rules: Map<String, AppRule>,
        allowedParentPackages: Set<String>
    ): Pair<Set<String>, Set<String>> {
        val toAllow = linkedSetOf<String>()
        val toSuspend = linkedSetOf<String>()
        for ((pkg, rule) in rules) {
            if (!rule.isCompanionDependency) continue
            val hasAllowedParent = rule.companionParentPackages.any { it in allowedParentPackages }
            if (hasAllowedParent) {
                toAllow.add(pkg)
            } else {
                toSuspend.add(pkg)
            }
        }
        return toAllow to toSuspend
    }

    /**
     * 强杀应用前的安全红线校验：严禁杀掉青芽守护自身、android 或任何系统核心/输入法/通话组件。
     */
    fun isSafeToForceStop(
        targetPkg: String,
        ownPackage: String,
        protectedBasePackages: Set<String>
    ): Boolean {
        val clean = targetPkg.trim()
        if (clean.isEmpty()) return false
        if (clean == ownPackage || clean == "android") return false
        if (clean in protectedBasePackages) return false
        return true
    }
}
