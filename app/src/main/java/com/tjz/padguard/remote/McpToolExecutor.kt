package com.tjz.padguard.remote

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import com.tjz.padguard.audit.AuditEventType
import com.tjz.padguard.audit.AuditLogStore
import com.tjz.padguard.engine.MultiChildSessionPolicy
import com.tjz.padguard.kiosk.KioskController
import com.tjz.padguard.policy.AppPolicyInheritance
import com.tjz.padguard.policy.AppRule
import com.tjz.padguard.policy.CategoryConfig
import com.tjz.padguard.policy.CategoryPalette
import com.tjz.padguard.policy.EmergencyContact
import com.tjz.padguard.policy.PolicyStore
import com.tjz.padguard.policy.QuotaPoolConfig
import com.tjz.padguard.policy.ScheduleRule
import com.tjz.padguard.policy.SleepScheduleConfig
import com.tjz.padguard.policy.SmartAppClassifier
import com.tjz.padguard.policy.SpecialScenario
import com.tjz.padguard.policy.TimeWindow
import com.tjz.padguard.security.ChildFaceStore
import com.tjz.padguard.service.UsageMonitorService
import com.tjz.padguard.updater.SilentApkUpdater
import org.json.JSONArray
import org.json.JSONObject
import java.time.LocalDate
import java.time.LocalTime

/**
 * 青芽守护 AI 助手全量设置与控时执行器（供 Loopback MCP /mcp 与 Skill REST /api/tool 共用）：
 * - 覆盖家长在「家长设置」中 95%+ 的规则与控时能力，支持一键快照回滚；
 * - 严格遵守安全红线：永不暴露永久解控、改密码、清人脸、解 Device Owner 或系统关键包放行。
 */
object McpToolExecutor {

    fun listToolDefinitions(): JSONArray {
        val arr = JSONArray()

        fun addTool(name: String, desc: String, props: JSONObject, required: List<String> = emptyList()) {
            val schema = JSONObject().apply {
                put("type", "object")
                put("properties", props)
                if (required.isNotEmpty()) {
                    put("required", JSONArray(required))
                }
            }
            arr.put(JSONObject().apply {
                put("name", name)
                put("description", desc)
                put("inputSchema", schema)
            })
        }

        fun prop(type: String, desc: String): JSONObject = JSONObject().apply {
            put("type", type)
            put("description", desc)
        }

        addTool(
            "authorize_session",
            "使用平板屏幕显示的 6 位一次性家长配对码解锁本次 AI 托管会话（免修改 mcp.json，仅本次有效期生效）",
            JSONObject().apply {
                put("code", prop("string", "平板授权页显示的 6 位数字配对码"))
            },
            listOf("code")
        )

        addTool(
            "get_device_overview",
            "读取设备完整状态与当前全部策略配置（守护等级、分类与四维控时规则、跨分类共享总池、睡眠时段、特殊情景、写作业/专注/整机停用态、多孩子档案与专属覆盖、亲情号及今日使用统计）",
            JSONObject()
        )

        addTool(
            "list_apps",
            "扫描设备上所有可启动的已安装应用，返回包名、中文名、是否已开放至受控桌面、所属分类、规则模式、智能推荐分类及今日已用/剩余时长",
            JSONObject().apply {
                put("onlyAllowed", prop("boolean", "可选：true 仅返回已开放至受控桌面的应用，默认 false 返回全部可启动应用"))
                put("keyword", prop("string", "可选：按应用名或包名关键字筛选"))
            }
        )

        addTool(
            "set_launcher_whitelist",
            "批量设置应用是否开放到受控桌面（allowedInLauncher）、所属分类（categoryId）、是否隐藏或允许后台听歌/需家长审批。适合“以后桌面只留这几个软件”或“把学习软件都放到学习分类”。操作前自动保存回滚快照。",
            JSONObject().apply {
                put("items", JSONObject().apply {
                    put("type", "array")
                    put("description", "应用配置数组，每项含 packageName（必填）、allowedInLauncher、categoryId、hiddenFromLauncher、allowBackgroundAudio、requireParentApproval")
                    put("items", JSONObject().apply {
                        put("type", "object")
                        put("properties", JSONObject().apply {
                            put("packageName", prop("string", "应用包名"))
                            put("appLabel", prop("string", "可选应用名称，省略时自动读取系统名称"))
                            put("allowedInLauncher", prop("boolean", "是否允许在受控桌面打开"))
                            put("categoryId", prop("string", "所属分类 ID，如 STUDY / AUDIO / REWARD / GAMES / TOOLS 或自定义分类 ID"))
                            put("hiddenFromLauncher", prop("boolean", "是否在桌面隐藏图标但仍允许被调用"))
                            put("allowBackgroundAudio", prop("boolean", "是否允许后台播放音频（听书/音乐）"))
                            put("requireParentApproval", prop("boolean", "是否每次打开都必须经家长审批"))
                        })
                    })
                })
                put("hideOthers", prop("boolean", "可选：true 表示除 items 中开放的应用外，其余已开放应用全部关闭（适合“只允许孩子用这几款软件”）"))
            },
            listOf("items")
        )

        addTool(
            "set_app_rule_override",
            "为单个应用定制独立规则（跟随分类 FOLLOW_CATEGORY / 仅覆盖单次与冷却 OVERRIDE_SESSION_ONLY / 完全独立 CUSTOM_STANDALONE），支持设单次时长、冷却、工作日/周末日限、开放时段与禁玩。操作前自动保存回滚快照。",
            JSONObject().apply {
                put("packageName", prop("string", "目标应用包名"))
                put("allowedInLauncher", prop("boolean", "可选：是否开放到受控桌面"))
                put("categoryId", prop("string", "可选：所属分类 ID"))
                put("policyMode", prop("string", "FOLLOW_CATEGORY | OVERRIDE_SESSION_ONLY | CUSTOM_STANDALONE"))
                put("singleSessionMin", prop("integer", "单次可用分钟数（0 表示不限单次）"))
                put("cooldownMin", prop("integer", "到点后强制休息分钟数（0 表示无冷却）"))
                put("weekdayDailyMin", prop("integer", "工作日每日总上限分钟数（0 表示不限）"))
                put("weekendDailyMin", prop("integer", "周末每日总上限分钟数（0 表示不限）"))
                put("allowedWindows", prop("string", "可选开放时段，如 \"08:00-20:30\" 或多个逗号分隔，留空表示全天开放"))
                put("weekdayBlocked", prop("boolean", "工作日是否完全禁玩"))
                put("weekendBlocked", prop("boolean", "周末是否完全禁玩"))
                put("requireParentApproval", prop("boolean", "是否仅限家长临时审批后可用"))
            },
            listOf("packageName")
        )

        addTool(
            "upsert_category",
            "新增或修改应用分类及其在工作日/周末/节假日/出行等情景下的四维控时规则（单次、冷却、日限、开放时段、禁玩、分类内共享计时）。操作前自动保存回滚快照。",
            JSONObject().apply {
                put("id", prop("string", "分类 ID，内置有 STUDY / AUDIO / REWARD / GAMES / TOOLS，新建可传自定义英文 ID"))
                put("name", prop("string", "分类显示名，如 学习、视频、游戏"))
                put("colorKey", prop("string", "颜色键：green | amber | blue | purple | teal | rose"))
                put("sharedTimingEnabled", prop("boolean", "同分类应用是否共享计时与联动冷却"))
                put("hiddenFromLauncher", prop("boolean", "是否在受控桌面隐藏该分类"))
                put("unifiedRuleEnabled", prop("boolean", "是否所有情景统一使用同一套规则"))
                put("scenarioRules", JSONObject().apply {
                    put("type", "object")
                    put("description", "按情景键（WEEKDAY / WEEKEND / SPECIAL_HOLIDAY / SPECIAL_TRAVEL / DEFAULT）配置规则对象：{singleSessionMin, cooldownMin, dailyQuotaMin, allowedWindows, blocked}")
                })
            },
            listOf("id")
        )

        addTool(
            "delete_category",
            "删除指定分类（该分类下的应用会自动迁移到剩余第一个分类，至少保留 1 个分类）。操作前自动保存回滚快照。",
            JSONObject().apply {
                put("categoryId", prop("string", "要删除的分类 ID"))
            },
            listOf("categoryId")
        )

        addTool(
            "update_sleep_schedule",
            "配置全平板夜间睡眠保护时段（如 21:30 到次日 07:00，支持决定是否同时锁住不限时学习类应用）。操作前自动保存回滚快照。",
            JSONObject().apply {
                put("enabled", prop("boolean", "是否开启睡眠时段保护"))
                put("startTime", prop("string", "开始时间 HH:mm，例如 21:30"))
                put("endTime", prop("string", "结束时间 HH:mm，例如 07:00"))
                put("applyToUnlimitedApps", prop("boolean", "是否对不限时应用（如学习类）同样生效，默认 true"))
            },
            listOf("enabled")
        )

        addTool(
            "upsert_quota_pool",
            "新增或修改跨分类共享总时长池（例如将视频和游戏纳入“娱乐总池”，合计每天上限 40 分钟）。操作前自动保存回滚快照。",
            JSONObject().apply {
                put("id", prop("string", "总时长池 ID，如 pool_entertainment"))
                put("name", prop("string", "名称，如 娱乐总时长池"))
                put("categoryIds", JSONObject().apply {
                    put("type", "array")
                    put("items", prop("string", "分类 ID"))
                    put("description", "纳入该池的分类 ID 列表")
                })
                put("dailyLimitMin", prop("integer", "每日合计上限分钟数"))
                put("enabled", prop("boolean", "是否启用该总时长池"))
            },
            listOf("id", "name", "categoryIds", "dailyLimitMin")
        )

        addTool(
            "delete_quota_pool",
            "删除指定的跨分类共享总时长池。操作前自动保存回滚快照。",
            JSONObject().apply {
                put("poolId", prop("string", "总时长池 ID"))
            },
            listOf("poolId")
        )

        addTool(
            "manage_scenarios",
            "管理特殊情景（新建/删除自定义情景，或切换今日生效情景如 AUTO / SPECIAL_HOLIDAY / SPECIAL_TRAVEL）。",
            JSONObject().apply {
                put("operation", prop("string", "switch_today | upsert | delete"))
                put("scenarioId", prop("string", "情景 ID"))
                put("name", prop("string", "operation=upsert 时的情景中文名"))
            },
            listOf("operation", "scenarioId")
        )

        addTool(
            "update_child_policy",
            "在多孩子模式下，为指定孩子设置或清空专属配额覆盖（每日娱乐上限、专属睡眠时段、分类日限/禁玩、专属隐藏禁用应用）。操作前自动保存回滚快照。",
            JSONObject().apply {
                put("childId", prop("string", "孩子档案 ID（可从 get_device_overview 获取）"))
                put("clear", prop("boolean", "可选：true 表示清空该孩子所有专属覆盖，恢复完全跟随全局策略"))
                put("dailyEntertainmentQuotaMin", prop("integer", "可选：该孩子每日娱乐合计上限分钟数（0 表示不覆盖）"))
                put("blockedPackages", JSONObject().apply {
                    put("type", "array")
                    put("items", prop("string", "包名"))
                    put("description", "可选：对该孩子专属禁用的应用包名列表")
                })
                put("categoryDailyQuotaMinOverrides", JSONObject().apply {
                    put("type", "object")
                    put("description", "可选：分类 ID -> 分钟数（-1 表示禁玩，0 表示不限日总长）")
                })
            },
            listOf("childId")
        )

        addTool(
            "update_emergency_contacts",
            "设置整机停用锁状态下孩子可一键拨打的家长亲情号（最多 3 个）。操作前自动保存回滚快照。",
            JSONObject().apply {
                put("contacts", JSONObject().apply {
                    put("type", "array")
                    put("description", "联系人列表，每项含 name 与 phone")
                    put("items", JSONObject().apply {
                        put("type", "object")
                        put("properties", JSONObject().apply {
                            put("name", prop("string", "称呼，如 妈妈"))
                            put("phone", prop("string", "电话号码"))
                        })
                    })
                })
            },
            listOf("contacts")
        )

        addTool(
            "set_single_focus",
            "开启或结束「单应用专注」：开启后孩子当前只能使用指定的 1 款白名单应用，其他所有软件一律锁定（适合“现在只能用某个网课软件”）。",
            JSONObject().apply {
                put("active", prop("boolean", "true 开启单应用专注，false 结束专注恢复正常桌面"))
                put("packageName", prop("string", "active=true 时必填：目标应用包名"))
                put("unlimited", prop("boolean", "专注期间是否临时不限时，默认 true"))
            },
            listOf("active")
        )

        addTool(
            "set_homework_mode",
            "一键开启或关闭「写作业模式」：开启后仅保留学习分类，其余娱乐/游戏/视频全部锁住。",
            JSONObject().apply {
                put("enabled", prop("boolean", "true 开启写作业模式，false 关闭"))
            },
            listOf("enabled")
        )

        addTool(
            "grant_bonus",
            "为指定白名单应用发放临时加时（5~180 分钟，严格仅在前台使用时扣减，退出即暂停）。",
            JSONObject().apply {
                put("packageName", prop("string", "目标应用包名"))
                put("minutes", prop("integer", "加时分钟数（5~180）"))
                put("excludeShared", prop("boolean", "是否不计入分类/共享总时长池，默认 false"))
                put("targetChildId", prop("string", "多孩子模式可选：指定加时的孩子 ID"))
            },
            listOf("packageName", "minutes")
        )

        addTool(
            "set_device_freeze",
            "开启或解除「整机停用锁」（最高优先级，含学习类在内全部锁死，仅保留亲情号与紧急呼叫）。",
            JSONObject().apply {
                put("enabled", prop("boolean", "true 整机停用，false 解除"))
                put("tempUnlockMinutes", prop("integer", "解除时可选：临时启用多少分钟后自动重新停用（0 表示持续解除）"))
            },
            listOf("enabled")
        )

        addTool(
            "lock_now",
            "立即锁定设备并返回青芽守护受控桌面（GuardMode.LOCKED）。",
            JSONObject()
        )

        addTool(
            "rollback_last_config",
            "将所有策略设置一键回滚到本次 AI 会话最近一次修改前的自动快照，防止误操作。",
            JSONObject()
        )

        return arr
    }

    fun executeTool(
        context: Context,
        name: String,
        args: JSONObject,
        sessionManager: McpSessionManager = McpSessionManager.global
    ): JSONObject {
        return runCatching {
            when (name) {
                "get_device_overview" -> handleGetOverview(context)
                "list_apps" -> handleListApps(context, args)
                "set_launcher_whitelist" -> handleSetLauncherWhitelist(context, args, sessionManager)
                "set_app_rule_override" -> handleSetAppRuleOverride(context, args, sessionManager)
                "upsert_category" -> handleUpsertCategory(context, args, sessionManager)
                "delete_category" -> handleDeleteCategory(context, args, sessionManager)
                "update_sleep_schedule" -> handleUpdateSleepSchedule(context, args, sessionManager)
                "upsert_quota_pool" -> handleUpsertQuotaPool(context, args, sessionManager)
                "delete_quota_pool" -> handleDeleteQuotaPool(context, args, sessionManager)
                "manage_scenarios" -> handleManageScenarios(context, args, sessionManager)
                "update_child_policy" -> handleUpdateChildPolicy(context, args, sessionManager)
                "update_emergency_contacts" -> handleUpdateEmergencyContacts(context, args, sessionManager)
                "set_single_focus" -> handleSetSingleFocus(context, args)
                "set_homework_mode" -> handleSetHomeworkMode(context, args)
                "grant_bonus" -> handleGrantBonus(context, args)
                "set_device_freeze" -> handleSetDeviceFreeze(context, args)
                "lock_now" -> handleLockNow(context)
                "rollback_last_config" -> handleRollbackLastConfig(context, sessionManager)
                else -> errorJson("未知工具：$name")
            }
        }.getOrElse { e ->
            errorJson("工具执行失败（$name）：${e.message}")
        }
    }

    private fun handleGetOverview(context: Context): JSONObject {
        val store = PolicyStore.get(context)
        val audit = AuditLogStore.get(context)
        val today = LocalDate.now()
        val nowEpoch = System.currentTimeMillis() / 1000L
        val report = audit.getDailyReport(today.toString())
        val (verCode, verName) = SilentApkUpdater(context).localVersionInfo()
        val tier = KioskController.resolveProtectionTier(context)
        val focus = store.getSingleAppFocus()

        val catsArr = JSONArray()
        store.getCategories().forEach { cat ->
            catsArr.put(cat.toJson())
        }

        val poolsArr = JSONArray()
        store.getQuotaPools().forEach { pool ->
            poolsArr.put(pool.toJson())
        }

        val scenariosArr = JSONArray()
        store.getSpecialScenarios().forEach { sc ->
            scenariosArr.put(sc.toJson())
        }

        val contactsArr = JSONArray()
        store.getEmergencyContacts().forEach { c ->
            contactsArr.put(c.toJson())
        }

        val childrenArr = JSONArray()
        val childProfiles = ChildFaceStore.get(context).getProfiles()
        val catMap = store.getCategoryMap()
        childProfiles.forEach { p ->
            val ov = store.getChildPolicyOverride(p.id)
            childrenArr.put(JSONObject().apply {
                put("id", p.id)
                put("name", p.name)
                put("hasOverride", ov != null && ov.hasAnyOverride())
                put("overrideSummary", ov?.describeShort { cid -> catMap[cid]?.name }.orEmpty())
            })
        }

        val rules = store.getAllRules().values
        val allowedCount = rules.count { it.allowedInLauncher && it.packageName != context.packageName }

        return JSONObject().apply {
            put("ok", true)
            put("deviceModel", "${Build.BRAND} ${Build.MODEL}".trim())
            put("appVersion", "v$verName")
            put("appVersionCode", verCode)
            put("protectionTier", tier.name)
            put("guardMode", store.guardMode.name)
            put("activeScenarioId", store.resolveEffectiveScenarioId(today))
            put("activeScenarioDesc", store.describeActiveScenario(today))
            put("homeworkStudyOnly", store.homeworkStudyOnlyEnabled)
            put("deviceFrozen", store.isDeviceFrozenEffective(nowEpoch))
            put("singleFocus", focus.toJson())
            put("sleepSchedule", store.getSleepSchedule().toJson())
            put("allowedAppCount", allowedCount)
            put("totalManagedRules", rules.size)
            put("todayUsageText", audit.formatDurationDetail(report.totalUsageSec))
            put("todayLaunches", report.totalLaunches)
            put("todayBlocks", report.totalBlocks)
            put("categories", catsArr)
            put("quotaPools", poolsArr)
            put("specialScenarios", scenariosArr)
            put("emergencyContacts", contactsArr)
            put("multiChildEnabled", store.multiChildModeEnabled)
            put("children", childrenArr)
            put("availableRollbackSnapshots", McpSessionManager.global.snapshotCount())
        }
    }

    private fun handleListApps(context: Context, args: JSONObject): JSONObject {
        val onlyAllowed = args.optBoolean("onlyAllowed", false)
        val keyword = args.optString("keyword", "").trim().lowercase()
        val store = PolicyStore.get(context)
        val pm = context.packageManager
        val existingRules = store.getAllRules()
        val catMap = store.getCategoryMap()
        val states = store.getAllStates()
        val today = LocalDate.now()
        val nowEpoch = System.currentTimeMillis() / 1000L
        val nowTime = LocalTime.now()
        val minuteOfDay = nowTime.hour * 60 + nowTime.minute

        val launcherIntent = Intent(Intent.ACTION_MAIN, null).apply {
            addCategory(Intent.CATEGORY_LAUNCHER)
        }
        val resolved = pm.queryIntentActivities(launcherIntent, PackageManager.MATCH_ALL)
        val installedByPkg = LinkedHashMap<String, Pair<String, String>>()
        for (ri in resolved) {
            val pkg = ri.activityInfo?.packageName?.trim().orEmpty()
            if (pkg.isEmpty() || McpSessionManager.isForbiddenPackage(context.packageName, pkg)) {
                continue
            }
            if (installedByPkg.containsKey(pkg)) continue
            val label = runCatching { ri.loadLabel(pm)?.toString().orEmpty() }.getOrDefault("").ifBlank { pkg }
            val suggestedCat = runCatching {
                val ai = pm.getApplicationInfo(pkg, 0)
                SmartAppClassifier.classifyAppInfo(ai, label) ?: CategoryConfig.ID_TOOLS
            }.getOrDefault(CategoryConfig.ID_TOOLS)
            installedByPkg[pkg] = label to suggestedCat
        }

        val appsArr = JSONArray()
        for ((pkg, info) in installedByPkg) {
            val (label, suggestedCat) = info
            val rule = existingRules[pkg]
            val allowed = rule?.allowedInLauncher == true
            if (onlyAllowed && !allowed) continue
            if (keyword.isNotEmpty() && !label.lowercase().contains(keyword) && !pkg.lowercase().contains(keyword)) {
                continue
            }
            val item = JSONObject().apply {
                put("packageName", pkg)
                put("label", rule?.appLabel?.ifBlank { label } ?: label)
                put("allowedInLauncher", allowed)
                put("categoryId", rule?.categoryId ?: "")
                put("categoryName", rule?.categoryId?.let { catMap[it]?.name } ?: "")
                put("suggestedCategoryId", suggestedCat)
                if (rule != null) {
                    put("policyMode", rule.policyMode.name)
                    put("hiddenFromLauncher", rule.hiddenFromLauncher)
                    put("allowBackgroundAudio", rule.allowBackgroundAudio)
                    put("requireParentApproval", rule.requireParentApproval)
                    val cat = catMap[rule.categoryId]
                    val (_, eval) = store.evaluateApp(
                        rule = rule,
                        category = cat,
                        states = states,
                        nowEpochSec = nowEpoch,
                        today = today,
                        minuteOfDay = minuteOfDay,
                        isForegroundTick = false,
                        deltaSec = 0
                    )
                    put("allowedNow", eval.isAllowedNow)
                    put("todayUsedMin", eval.updatedState.todayUsedSec / 60)
                    put("remainMin", eval.effectiveRemainingSec?.let { (it + 59) / 60 } ?: -1)
                }
            }
            appsArr.put(item)
        }

        return JSONObject().apply {
            put("ok", true)
            put("count", appsArr.length())
            put("apps", appsArr)
        }
    }

    private fun handleSetLauncherWhitelist(
        context: Context,
        args: JSONObject,
        sessionManager: McpSessionManager
    ): JSONObject {
        val items = args.optJSONArray("items")
            ?: return errorJson("缺少 items 数组")
        if (items.length() == 0) {
            return errorJson("items 不能为空")
        }
        val hideOthers = args.optBoolean("hideOthers", false)
        val store = PolicyStore.get(context)
        val validCatIds = store.getCategories().map { it.id }.toSet()
        val pm = context.packageManager

        val updatedPkgs = LinkedHashSet<String>()
        val rejectedPkgs = mutableListOf<String>()
        val stagedRules = mutableListOf<AppRule>()
        val existing = store.getAllRules()

        for (i in 0 until items.length()) {
            val obj = items.optJSONObject(i) ?: continue
            val pkg = obj.optString("packageName", "").trim()
            if (McpSessionManager.isForbiddenPackage(context.packageName, pkg)) {
                rejectedPkgs.add(pkg.ifBlank { "(空包名)" })
                continue
            }
            val prev = existing[pkg]
            val resolvedLabel = obj.optString("appLabel", "").trim().ifBlank {
                prev?.appLabel?.ifBlank { "" } ?: resolveAppLabel(pm, pkg)
            }
            val targetCat = obj.optString("categoryId", "").trim().ifBlank {
                prev?.categoryId ?: CategoryConfig.ID_TOOLS
            }
            if (targetCat !in validCatIds) {
                return errorJson("分类 ID 不存在：$targetCat")
            }
            val nextRule = (prev ?: AppRule(packageName = pkg, appLabel = resolvedLabel)).copy(
                appLabel = resolvedLabel,
                allowedInLauncher = if (obj.has("allowedInLauncher")) obj.optBoolean("allowedInLauncher", true) else (prev?.allowedInLauncher ?: true),
                categoryId = targetCat,
                hiddenFromLauncher = if (obj.has("hiddenFromLauncher")) obj.optBoolean("hiddenFromLauncher", false) else (prev?.hiddenFromLauncher ?: false),
                allowBackgroundAudio = if (obj.has("allowBackgroundAudio")) obj.optBoolean("allowBackgroundAudio", false) else (prev?.allowBackgroundAudio ?: false),
                requireParentApproval = if (obj.has("requireParentApproval")) obj.optBoolean("requireParentApproval", false) else (prev?.requireParentApproval ?: false)
            )
            stagedRules.add(nextRule)
            updatedPkgs.add(pkg)
        }

        if (stagedRules.isEmpty()) {
            return errorJson("没有可应用的有效应用配置（被安全策略拦截：${rejectedPkgs.joinToString(", ")}）")
        }

        sessionManager.saveConfigSnapshot(store.exportConfigBackupJson(), "批量调整桌面白名单与分类（${stagedRules.size} 款）")
        stagedRules.forEach { store.saveRule(it) }

        var hiddenOtherCount = 0
        if (hideOthers) {
            for ((pkg, rule) in existing) {
                if (pkg !in updatedPkgs && rule.allowedInLauncher) {
                    store.saveRule(rule.copy(allowedInLauncher = false))
                    hiddenOtherCount += 1
                }
            }
        }

        AuditLogStore.get(context).logEvent(
            AuditEventType.POLICY_CHANGE,
            "AI 助手批量更新应用白名单（${stagedRules.size} 款）",
            if (hideOthers) "已关闭其余 $hiddenOtherCount 款已开放应用" else "按家长指令更新桌面开放与分类"
        )
        syncAndNotify(context)

        return JSONObject().apply {
            put("ok", true)
            put("updatedCount", stagedRules.size)
            put("hiddenOtherCount", hiddenOtherCount)
            if (rejectedPkgs.isNotEmpty()) {
                put("rejectedSystemPackages", JSONArray(rejectedPkgs))
            }
            put("message", "已更新 ${stagedRules.size} 款应用配置" + if (hideOthers) "，并关闭了其余 $hiddenOtherCount 款应用" else "")
        }
    }

    private fun handleSetAppRuleOverride(
        context: Context,
        args: JSONObject,
        sessionManager: McpSessionManager
    ): JSONObject {
        val pkg = args.optString("packageName", "").trim()
        if (McpSessionManager.isForbiddenPackage(context.packageName, pkg)) {
            return errorJson("安全限制：禁止修改本应用或受保护系统组件（$pkg）")
        }
        val store = PolicyStore.get(context)
        val existing = store.getAllRules()[pkg]
        val label = existing?.appLabel?.ifBlank { "" } ?: resolveAppLabel(context.packageManager, pkg)
        val validCatIds = store.getCategories().map { it.id }.toSet()
        val catId = args.optString("categoryId", "").trim().ifBlank { existing?.categoryId ?: CategoryConfig.ID_REWARD }
        if (catId !in validCatIds) {
            return errorJson("分类 ID 不存在：$catId")
        }

        val mode = if (args.has("policyMode")) {
            AppPolicyInheritance.fromName(args.optString("policyMode"))
        } else {
            existing?.policyMode ?: AppPolicyInheritance.CUSTOM_STANDALONE
        }
        val windows = if (args.has("allowedWindows")) {
            TimeWindow.parseList(args.optString("allowedWindows", ""))
        } else {
            existing?.allowedWindows ?: emptyList()
        }

        val base = existing ?: AppRule(packageName = pkg, appLabel = label, allowedInLauncher = true)
        val next = base.copy(
            appLabel = label,
            allowedInLauncher = if (args.has("allowedInLauncher")) args.optBoolean("allowedInLauncher", true) else base.allowedInLauncher,
            categoryId = catId,
            policyMode = mode,
            singleSessionLimitSec = if (args.has("singleSessionMin")) args.optInt("singleSessionMin", 15).coerceIn(0, 720) * 60 else base.singleSessionLimitSec,
            cooldownSec = if (args.has("cooldownMin")) args.optInt("cooldownMin", 25).coerceIn(0, 720) * 60 else base.cooldownSec,
            weekdayDailyQuotaSec = if (args.has("weekdayDailyMin")) args.optInt("weekdayDailyMin", 30).coerceIn(0, 1440) * 60 else base.weekdayDailyQuotaSec,
            weekendDailyQuotaSec = if (args.has("weekendDailyMin")) args.optInt("weekendDailyMin", 60).coerceIn(0, 1440) * 60 else base.weekendDailyQuotaSec,
            allowedWindows = windows,
            weekdayBlocked = if (args.has("weekdayBlocked")) args.optBoolean("weekdayBlocked", false) else base.weekdayBlocked,
            weekendBlocked = if (args.has("weekendBlocked")) args.optBoolean("weekendBlocked", false) else base.weekendBlocked,
            requireParentApproval = if (args.has("requireParentApproval")) args.optBoolean("requireParentApproval", false) else base.requireParentApproval
        )

        sessionManager.saveConfigSnapshot(store.exportConfigBackupJson(), "修改「$label」独立控时规则")
        store.saveRule(next)
        AuditLogStore.get(context).logEvent(
            AuditEventType.POLICY_CHANGE,
            "AI 助手修改「$label」控时规则",
            "模式=${next.policyMode.name}，分类=${next.categoryId}",
            pkg
        )
        syncAndNotify(context)

        return JSONObject().apply {
            put("ok", true)
            put("rule", next.toJson())
            put("message", "已更新「$label」的控时规则")
        }
    }

    private fun handleUpsertCategory(
        context: Context,
        args: JSONObject,
        sessionManager: McpSessionManager
    ): JSONObject {
        val id = args.optString("id", "").trim()
        if (id.isEmpty() || id.length > 40) {
            return errorJson("分类 ID 不能为空且不超过 40 字符")
        }
        val store = PolicyStore.get(context)
        val prev = store.getCategoryMap()[id]
        val name = args.optString("name", "").trim().ifBlank { prev?.name ?: "自定义分类" }
        val colorKey = if (args.has("colorKey")) {
            CategoryPalette.fromKey(args.optString("colorKey")).key
        } else {
            prev?.colorKey ?: CategoryPalette.BLUE.key
        }
        val shared = if (args.has("sharedTimingEnabled")) {
            args.optBoolean("sharedTimingEnabled", false)
        } else {
            prev?.sharedTimingEnabled ?: false
        }
        val hidden = if (args.has("hiddenFromLauncher")) {
            args.optBoolean("hiddenFromLauncher", false)
        } else {
            prev?.hiddenFromLauncher ?: false
        }
        val unified = if (args.has("unifiedRuleEnabled")) {
            args.optBoolean("unifiedRuleEnabled", false)
        } else {
            prev?.unifiedRuleEnabled ?: false
        }

        val mergedRules = LinkedHashMap<String, ScheduleRule>(
            prev?.scenarioRules ?: CategoryConfig.defaultScenarioRulesFor(id)
        )
        val rulesObj = args.optJSONObject("scenarioRules")
        if (rulesObj != null) {
            val keys = rulesObj.keys()
            while (keys.hasNext()) {
                val k = keys.next().trim()
                val rObj = rulesObj.optJSONObject(k) ?: continue
                val baseRule = mergedRules[k] ?: CategoryConfig.defaultRuleFor(id, k)
                val nextRule = ScheduleRule(
                    singleSessionLimitSec = if (rObj.has("singleSessionMin")) rObj.optInt("singleSessionMin", 15).coerceIn(0, 720) * 60 else baseRule.singleSessionLimitSec,
                    cooldownSec = if (rObj.has("cooldownMin")) rObj.optInt("cooldownMin", 25).coerceIn(0, 720) * 60 else baseRule.cooldownSec,
                    mergeWindowSec = if (rObj.has("mergeWindowMin")) rObj.optInt("mergeWindowMin", 5).coerceIn(1, 60) * 60 else baseRule.mergeWindowSec,
                    dailyQuotaSec = if (rObj.has("dailyQuotaMin")) rObj.optInt("dailyQuotaMin", 30).coerceIn(0, 1440) * 60 else baseRule.dailyQuotaSec,
                    allowedWindows = if (rObj.has("allowedWindows")) TimeWindow.parseList(rObj.optString("allowedWindows", "")) else baseRule.allowedWindows,
                    blocked = if (rObj.has("blocked")) rObj.optBoolean("blocked", false) else baseRule.blocked
                )
                mergedRules[k] = nextRule
            }
        }

        val nextCat = CategoryConfig(
            id = id,
            name = name,
            colorKey = colorKey,
            sortOrder = prev?.sortOrder ?: store.getCategories().size,
            sharedTimingEnabled = shared,
            hiddenFromLauncher = hidden,
            unifiedRuleEnabled = unified,
            scenarioRules = mergedRules
        )

        sessionManager.saveConfigSnapshot(store.exportConfigBackupJson(), "更新分类「$name」规则")
        store.upsertCategory(nextCat)
        AuditLogStore.get(context).logEvent(
            AuditEventType.POLICY_CHANGE,
            "AI 助手更新分类「$name」",
            "id=$id，共享计时=$shared"
        )
        syncAndNotify(context)

        return JSONObject().apply {
            put("ok", true)
            put("category", nextCat.toJson())
            put("message", "已保存分类「$name」的控时规则")
        }
    }

    private fun handleDeleteCategory(
        context: Context,
        args: JSONObject,
        sessionManager: McpSessionManager
    ): JSONObject {
        val catId = args.optString("categoryId", "").trim()
        val store = PolicyStore.get(context)
        val target = store.getCategoryMap()[catId] ?: return errorJson("未找到分类：$catId")
        sessionManager.saveConfigSnapshot(store.exportConfigBackupJson(), "删除分类「${target.name}」")
        if (!store.deleteCategory(catId)) {
            return errorJson("无法删除该分类（至少需保留 1 个分类）")
        }
        AuditLogStore.get(context).logEvent(
            AuditEventType.POLICY_CHANGE,
            "AI 助手删除分类「${target.name}」",
            "id=$catId"
        )
        syncAndNotify(context)
        return JSONObject().apply {
            put("ok", true)
            put("message", "已删除分类「${target.name}」")
        }
    }

    private fun handleUpdateSleepSchedule(
        context: Context,
        args: JSONObject,
        sessionManager: McpSessionManager
    ): JSONObject {
        val store = PolicyStore.get(context)
        val prev = store.getSleepSchedule()
        val enabled = args.optBoolean("enabled", prev.enabled)
        val startMin = if (args.has("startTime")) {
            parseHmToMinutes(args.optString("startTime", "")) ?: return errorJson("startTime 格式错误，请使用 HH:mm（如 21:30）")
        } else {
            prev.startMinuteOfDay
        }
        val endMin = if (args.has("endTime")) {
            parseHmToMinutes(args.optString("endTime", "")) ?: return errorJson("endTime 格式错误，请使用 HH:mm（如 07:00）")
        } else {
            prev.endMinuteOfDay
        }
        val applyUnlimited = if (args.has("applyToUnlimitedApps")) {
            args.optBoolean("applyToUnlimitedApps", true)
        } else {
            prev.applyToUnlimitedApps
        }
        val next = SleepScheduleConfig(
            enabled = enabled,
            startMinuteOfDay = startMin,
            endMinuteOfDay = endMin,
            applyToUnlimitedApps = applyUnlimited
        )
        sessionManager.saveConfigSnapshot(store.exportConfigBackupJson(), "调整睡眠保护时段")
        store.saveSleepSchedule(next)
        AuditLogStore.get(context).logEvent(
            AuditEventType.POLICY_CHANGE,
            if (enabled) "AI 助手开启睡眠保护（${next.formatDisplay()}）" else "AI 助手关闭睡眠保护",
            "适用不限时应用=$applyUnlimited"
        )
        syncAndNotify(context)
        return JSONObject().apply {
            put("ok", true)
            put("sleepSchedule", next.toJson())
            put("message", if (enabled) "已开启睡眠保护：${next.formatDisplay()}" else "已关闭睡眠时段保护")
        }
    }

    private fun handleUpsertQuotaPool(
        context: Context,
        args: JSONObject,
        sessionManager: McpSessionManager
    ): JSONObject {
        val id = args.optString("id", "").trim()
        val name = args.optString("name", "").trim()
        val catsArr = args.optJSONArray("categoryIds")
        val limitMin = args.optInt("dailyLimitMin", 40).coerceIn(1, 1440)
        val enabled = args.optBoolean("enabled", true)
        if (id.isEmpty() || name.isEmpty() || catsArr == null || catsArr.length() == 0) {
            return errorJson("请提供有效的 id、name 与至少 1 个 categoryIds")
        }
        val store = PolicyStore.get(context)
        val validCatIds = store.getCategories().map { it.id }.toSet()
        val catIds = mutableListOf<String>()
        for (i in 0 until catsArr.length()) {
            val cid = catsArr.optString(i, "").trim()
            if (cid !in validCatIds) {
                return errorJson("分类 ID 不存在：$cid")
            }
            catIds.add(cid)
        }
        val pool = QuotaPoolConfig(
            id = id,
            name = name,
            categoryIds = catIds.distinct(),
            dailyLimitSec = limitMin * 60,
            enabled = enabled
        )
        sessionManager.saveConfigSnapshot(store.exportConfigBackupJson(), "保存共享总时长池「$name」")
        store.upsertQuotaPool(pool)
        AuditLogStore.get(context).logEvent(
            AuditEventType.POLICY_CHANGE,
            "AI 助手更新共享总时长池「$name」",
            "日限 ${limitMin}分，包含分类=${catIds.joinToString(",")}"
        )
        syncAndNotify(context)
        return JSONObject().apply {
            put("ok", true)
            put("quotaPool", pool.toJson())
            put("message", "已保存共享总时长池「$name」（每日上限 $limitMin 分钟）")
        }
    }

    private fun handleDeleteQuotaPool(
        context: Context,
        args: JSONObject,
        sessionManager: McpSessionManager
    ): JSONObject {
        val poolId = args.optString("poolId", "").trim()
        val store = PolicyStore.get(context)
        sessionManager.saveConfigSnapshot(store.exportConfigBackupJson(), "删除共享总时长池 $poolId")
        if (!store.deleteQuotaPool(poolId)) {
            return errorJson("未找到总时长池：$poolId")
        }
        AuditLogStore.get(context).logEvent(AuditEventType.POLICY_CHANGE, "AI 助手删除共享总时长池", "poolId=$poolId")
        syncAndNotify(context)
        return JSONObject().apply {
            put("ok", true)
            put("message", "已删除共享总时长池：$poolId")
        }
    }

    private fun handleManageScenarios(
        context: Context,
        args: JSONObject,
        sessionManager: McpSessionManager
    ): JSONObject {
        val op = args.optString("operation", "").trim()
        val scenarioId = args.optString("scenarioId", "").trim()
        val store = PolicyStore.get(context)
        return when (op) {
            "switch_today" -> {
                val req = JSONObject().apply {
                    put("action", "switch_scenario")
                    put("scenarioId", scenarioId.ifBlank { SpecialScenario.ACTIVE_AUTO })
                }
                JSONObject(RemoteRpcEngine.execute(context, req.toString()))
            }
            "upsert" -> {
                val name = args.optString("name", "").trim()
                if (scenarioId.isEmpty() || name.isEmpty()) {
                    return errorJson("新建或修改情景需要提供 scenarioId 与 name")
                }
                sessionManager.saveConfigSnapshot(store.exportConfigBackupJson(), "保存特殊情景「$name」")
                store.upsertSpecialScenario(SpecialScenario(scenarioId, name))
                AuditLogStore.get(context).logEvent(AuditEventType.POLICY_CHANGE, "AI 助手保存特殊情景「$name」", "id=$scenarioId")
                JSONObject().apply {
                    put("ok", true)
                    put("message", "已保存特殊情景「$name」")
                }
            }
            "delete" -> {
                sessionManager.saveConfigSnapshot(store.exportConfigBackupJson(), "删除特殊情景 $scenarioId")
                if (!store.deleteSpecialScenario(scenarioId)) {
                    return errorJson("无法删除该情景（内置节假日/出行情景不可删除或 ID 不存在）")
                }
                AuditLogStore.get(context).logEvent(AuditEventType.POLICY_CHANGE, "AI 助手删除特殊情景", "id=$scenarioId")
                JSONObject().apply {
                    put("ok", true)
                    put("message", "已删除特殊情景：$scenarioId")
                }
            }
            else -> errorJson("不支持的情景操作：$op（支持 switch_today / upsert / delete）")
        }
    }

    private fun handleUpdateChildPolicy(
        context: Context,
        args: JSONObject,
        sessionManager: McpSessionManager
    ): JSONObject {
        val childId = args.optString("childId", "").trim()
        if (childId.isEmpty()) return errorJson("缺少 childId")
        val profile = ChildFaceStore.get(context).getProfiles().firstOrNull { it.id == childId }
            ?: return errorJson("未找到孩子档案：$childId")
        val store = PolicyStore.get(context)
        sessionManager.saveConfigSnapshot(store.exportConfigBackupJson(), "修改「${profile.name}」专属配额")

        if (args.optBoolean("clear", false)) {
            store.clearChildPolicyOverride(childId)
            AuditLogStore.get(context).logEvent(AuditEventType.POLICY_CHANGE, "AI 助手清空「${profile.name}」专属配额", "恢复跟随全局策略")
            syncAndNotify(context)
            return JSONObject().apply {
                put("ok", true)
                put("message", "已清空「${profile.name}」的专属配额覆盖")
            }
        }

        val prev = store.getChildPolicyOverride(childId) ?: MultiChildSessionPolicy.ChildPolicyOverride(childId)
        val entMin = if (args.has("dailyEntertainmentQuotaMin")) {
            val v = args.optInt("dailyEntertainmentQuotaMin", 0)
            if (v > 0) v.coerceIn(1, 1440) else null
        } else {
            prev.dailyEntertainmentQuotaMin
        }
        val blockedPkgs = if (args.has("blockedPackages")) {
            val arr = args.optJSONArray("blockedPackages") ?: JSONArray()
            val set = LinkedHashSet<String>()
            for (i in 0 until arr.length()) {
                val p = arr.optString(i, "").trim()
                if (p.isNotEmpty()) set.add(p)
            }
            set
        } else {
            prev.blockedPackages
        }
        val catOv = if (args.has("categoryDailyQuotaMinOverrides")) {
            val obj = args.optJSONObject("categoryDailyQuotaMinOverrides") ?: JSONObject()
            val map = LinkedHashMap<String, Int>()
            val keys = obj.keys()
            while (keys.hasNext()) {
                val k = keys.next().trim()
                val v = obj.optInt(k, 0)
                map[k] = if (v < 0) MultiChildSessionPolicy.CHILD_CATEGORY_BLOCKED else v.coerceIn(0, 1440)
            }
            map
        } else {
            prev.categoryDailyQuotaMinOverrides
        }

        val next = prev.copy(
            dailyEntertainmentQuotaMin = entMin,
            blockedPackages = blockedPkgs,
            categoryDailyQuotaMinOverrides = catOv
        )
        store.saveChildPolicyOverride(next)
        AuditLogStore.get(context).logEvent(
            AuditEventType.POLICY_CHANGE,
            "AI 助手更新「${profile.name}」专属配额",
            next.describeShort { cid -> store.getCategoryMap()[cid]?.name }
        )
        syncAndNotify(context)
        return JSONObject().apply {
            put("ok", true)
            put("message", "已更新「${profile.name}」的专属配额")
        }
    }

    private fun handleUpdateEmergencyContacts(
        context: Context,
        args: JSONObject,
        sessionManager: McpSessionManager
    ): JSONObject {
        val arr = args.optJSONArray("contacts") ?: return errorJson("缺少 contacts 数组")
        val list = mutableListOf<EmergencyContact>()
        for (i in 0 until minOf(arr.length(), 3)) {
            val obj = arr.optJSONObject(i) ?: continue
            EmergencyContact.fromJson(obj)?.let { list.add(it) }
        }
        val store = PolicyStore.get(context)
        sessionManager.saveConfigSnapshot(store.exportConfigBackupJson(), "更新家长亲情号")
        store.saveEmergencyContacts(list)
        AuditLogStore.get(context).logEvent(
            AuditEventType.POLICY_CHANGE,
            "AI 助手更新亲情号（${list.size} 个）",
            list.joinToString("、") { it.name }
        )
        return JSONObject().apply {
            put("ok", true)
            put("count", list.size)
            put("message", "已保存 ${list.size} 个紧急亲情号")
        }
    }

    private fun handleSetSingleFocus(context: Context, args: JSONObject): JSONObject {
        val active = args.optBoolean("active", true)
        val req = if (active) {
            JSONObject().apply {
                put("action", "set_single_focus")
                put("packageName", args.optString("packageName", "").trim())
                put("unlimited", args.optBoolean("unlimited", true))
            }
        } else {
            JSONObject().apply {
                put("action", "clear_single_focus")
            }
        }
        return JSONObject(RemoteRpcEngine.execute(context, req.toString()))
    }

    private fun handleSetHomeworkMode(context: Context, args: JSONObject): JSONObject {
        val req = JSONObject().apply {
            put("action", "set_homework_mode")
            put("enabled", args.optBoolean("enabled", true))
        }
        return JSONObject(RemoteRpcEngine.execute(context, req.toString()))
    }

    private fun handleGrantBonus(context: Context, args: JSONObject): JSONObject {
        val req = JSONObject().apply {
            put("action", "grant_bonus")
            put("packageName", args.optString("packageName", "").trim())
            put("minutes", args.optInt("minutes", 15))
            put("excludeShared", args.optBoolean("excludeShared", false))
            put("targetChildId", args.optString("targetChildId", "").trim())
        }
        return JSONObject(RemoteRpcEngine.execute(context, req.toString()))
    }

    private fun handleSetDeviceFreeze(context: Context, args: JSONObject): JSONObject {
        val req = JSONObject().apply {
            put("action", "set_device_freeze")
            put("enabled", args.optBoolean("enabled", true))
            put("tempUnlockMinutes", args.optInt("tempUnlockMinutes", 0))
        }
        return JSONObject(RemoteRpcEngine.execute(context, req.toString()))
    }

    private fun handleLockNow(context: Context): JSONObject {
        val req = JSONObject().apply { put("action", "lock_now") }
        return JSONObject(RemoteRpcEngine.execute(context, req.toString()))
    }

    private fun handleRollbackLastConfig(
        context: Context,
        sessionManager: McpSessionManager
    ): JSONObject {
        val snap = sessionManager.popLastConfigSnapshot()
            ?: return errorJson("当前会话没有可回滚的配置快照")
        val store = PolicyStore.get(context)
        val res = store.importConfigBackupJson(snap.first)
        if (res.isFailure) {
            return errorJson("回滚失败：${res.exceptionOrNull()?.message}")
        }
        AuditLogStore.get(context).logEvent(
            AuditEventType.POLICY_CHANGE,
            "AI 助手一键回滚配置",
            "已撤销：${snap.second}"
        )
        syncAndNotify(context)
        return JSONObject().apply {
            put("ok", true)
            put("restoredFrom", snap.second)
            put("remainingSnapshots", sessionManager.snapshotCount())
            put("message", "已一键恢复至「${snap.second}」之前的全部配置")
        }
    }

    private fun resolveAppLabel(pm: PackageManager, pkg: String): String {
        return runCatching {
            val ai = pm.getApplicationInfo(pkg, 0)
            pm.getApplicationLabel(ai)?.toString().orEmpty()
        }.getOrDefault("").ifBlank { pkg }
    }

    private fun parseHmToMinutes(raw: String): Int? {
        val parts = raw.trim().split(":", "：")
        if (parts.size != 2) return null
        val h = parts[0].toIntOrNull() ?: return null
        val m = parts[1].toIntOrNull() ?: return null
        if (h !in 0..23 || m !in 0..59) return null
        return h * 60 + m
    }

    private fun syncAndNotify(context: Context) {
        KioskController.syncEnforcementPolicies(context)
        runCatching {
            val intent = Intent(UsageMonitorService.ACTION_RUNTIME_STATE_TICK)
                .setPackage(context.packageName)
            context.sendBroadcast(intent)
        }
    }

    private fun errorJson(msg: String): JSONObject = JSONObject().apply {
        put("ok", false)
        put("error", msg)
    }
}
