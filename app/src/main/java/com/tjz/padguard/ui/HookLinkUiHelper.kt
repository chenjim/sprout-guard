package com.tjz.padguard.ui

import android.app.Activity
import android.content.ClipboardManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import com.tjz.padguard.R
import com.tjz.padguard.audit.AuditEventType
import com.tjz.padguard.audit.AuditLogStore
import com.tjz.padguard.policy.PolicyStore
import com.tjz.padguard.remote.DiscoveredHookGateway
import com.tjz.padguard.remote.HookLinkClient
import com.tjz.padguard.remote.HookLinkConfig
import com.tjz.padguard.remote.HookLinkEvent
import com.tjz.padguard.remote.HookLinkPairStartResult
import com.tjz.padguard.remote.HookLinkPairedCreds
import com.tjz.padguard.remote.LanRemoteServer
import com.tjz.padguard.remote.PairedRemoteGrant
import com.tjz.padguard.service.UsageMonitorService
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 通用开源网关 / Webhook 免密配对弹窗（HookLink v1）：
 * - 零密钥输入：支持局域网 mDNS 自动发现 + ECDH 6 位核对码配对，或粘贴一次性 hooklink:// 配对码；
 * - 自动签发无 PIN 可撤销局域网控制授权，支持远程审批加时、锁屏、写作业、整机停用；
 * - 内置防双推开关（Webhook 成功时跳过直连微信，失败自动兜底本地微信）；
 * - 保留手动 Webhook URL 表单供 Home Assistant / ntfy / Bark / 飞书等第三方接收端使用。
 */
object HookLinkUiHelper {

    private val ioExecutor = Executors.newCachedThreadPool { r ->
        Thread(r, "HookLink-IO").apply { isDaemon = true }
    }
    private val mainHandler = Handler(Looper.getMainLooper())

    fun showManageDialog(
        activity: Activity,
        store: PolicyStore,
        onChanged: () -> Unit
    ) {
        val density = activity.resources.displayMetrics.density
        fun dp(v: Int) = (v * density + 0.5f).toInt()

        val colorCard = ContextCompat.getColor(activity, R.color.bg_card)
        val colorCanvas = ContextCompat.getColor(activity, R.color.bg_canvas)
        val colorInkPrimary = ContextCompat.getColor(activity, R.color.ink_primary)
        val colorInkSecondary = ContextCompat.getColor(activity, R.color.ink_secondary)
        val colorInkMuted = ContextCompat.getColor(activity, R.color.ink_muted)
        val colorBrand = ContextCompat.getColor(activity, R.color.brand_primary)
        val colorDivider = ContextCompat.getColor(activity, R.color.divider_line)
        val colorGreen = ContextCompat.getColor(activity, R.color.apple_green)
        val colorRed = ContextCompat.getColor(activity, R.color.apple_red)

        var cfg = store.getHookLinkConfig()

        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(14), dp(18), dp(10))
        }

        val tvStatus = TextView(activity).apply {
            textSize = 13.5f
            setLineSpacing(dp(3).toFloat(), 1f)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = GradientDrawable().apply {
                cornerRadius = dp(10).toFloat()
                setColor(colorCanvas)
                setStroke(dp(1), colorDivider)
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(12) }
        }
        root.addView(tvStatus)

        fun makeBtn(label: String, bg: Int, fg: Int, stroke: Int = Color.TRANSPARENT): TextView = TextView(activity).apply {
            text = label
            textSize = 13.5f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setTextColor(fg)
            setPadding(dp(12), dp(11), dp(12), dp(11))
            background = GradientDrawable().apply {
                cornerRadius = dp(11).toFloat()
                setColor(bg)
                if (stroke != Color.TRANSPARENT) setStroke(dp(1), stroke)
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(8) }
        }

        val btnDiscover = makeBtn("局域网发现网关（免密一键配对）", colorBrand, Color.WHITE)
        val btnClaimUri = makeBtn("粘贴一次性配对码（hooklink://）", colorCard, colorBrand, colorDivider)
        val btnTest = makeBtn("发送测试事件", colorCard, colorGreen, colorDivider)
        val btnUnpair = makeBtn("断开网关并吊销反向授权", colorCard, colorRed, colorDivider)

        root.addView(btnDiscover)
        root.addView(btnClaimUri)
        root.addView(btnTest)
        root.addView(btnUnpair)

        val swEnabled = Switch(activity).apply {
            text = "启用通用网关 / Webhook 推送"
            isChecked = cfg.enabled
            setTextColor(colorInkPrimary)
            setPadding(0, dp(6), 0, dp(6))
        }
        val swSuppress = Switch(activity).apply {
            text = "网关送达后跳过直连微信（防重复，失败自动兜底）"
            isChecked = cfg.suppressDirectWeChatOnSuccess
            setTextColor(colorInkPrimary)
            setPadding(0, dp(4), 0, dp(6))
        }
        val cbBonus = CheckBox(activity).apply { text = "转发加时 / 临时解锁申请（支持双向审批）"; isChecked = cfg.notifyBonusRequest }
        val cbAlert = CheckBox(activity).apply { text = "转发安全异常告警"; isChecked = cfg.notifySecurityAlert }
        val cbDaily = CheckBox(activity).apply { text = "转发每日用机日报"; isChecked = cfg.notifyDailyReport }
        root.addView(swEnabled)
        root.addView(swSuppress)
        root.addView(cbBonus)
        root.addView(cbAlert)
        root.addView(cbDaily)

        // Collapsible manual Webhook fallback for Home Assistant / Bark / Feishu / custom endpoints
        var manualExpanded = false
        val tvManualToggle = TextView(activity).apply {
            text = "▸ 手动填写第三方 Webhook URL（Home Assistant / 自定义）"
            textSize = 12.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(colorInkMuted)
            setPadding(0, dp(10), 0, dp(6))
        }
        val manualBox = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
        }
        val etUrl = EditText(activity).apply {
            hint = "Webhook URL (https://... 或 http://...)"
            setText(cfg.webhookUrl)
            textSize = 13f
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
        }
        val etSecret = EditText(activity).apply {
            hint = "可选 HMAC-SHA256 Secret（免密配对时自动协商，无需手填）"
            setText(cfg.hmacSecret)
            textSize = 13f
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        manualBox.addView(etUrl)
        manualBox.addView(etSecret)
        root.addView(tvManualToggle)
        root.addView(manualBox)

        fun refreshStatus() {
            cfg = store.getHookLinkConfig()
            swEnabled.isChecked = cfg.enabled
            swSuppress.isChecked = cfg.suppressDirectWeChatOnSuccess
            cbBonus.isChecked = cfg.notifyBonusRequest
            cbAlert.isChecked = cfg.notifySecurityAlert
            cbDaily.isChecked = cfg.notifyDailyReport
            etUrl.setText(cfg.webhookUrl)
            etSecret.setText(cfg.hmacSecret)

            if (cfg.isActive()) {
                val grantLive = cfg.pairedGrantId.isNotBlank() &&
                    store.findValidPairedRemoteGrant(cfg.pairedGrantId) != null
                val ctrlHint = when {
                    grantLive -> " · 双向免密控制已授权（最小权限）"
                    cfg.pairedGrantId.isNotBlank() -> " · 反向授权已失效或被吊销"
                    else -> ""
                }
                tvStatus.text = "状态：已启用（${cfg.gatewayName.ifBlank { "Webhook" }}）$ctrlHint\n地址：${cfg.webhookUrl}"
                tvStatus.setTextColor(colorGreen)
                btnTest.visibility = View.VISIBLE
                btnUnpair.visibility = View.VISIBLE
            } else {
                tvStatus.text = "当前未配对通用网关。\n点上方「局域网发现网关」即可通过 ECDH 加密握手一键接入，全程无需手输密钥。"
                tvStatus.setTextColor(colorInkSecondary)
                btnTest.visibility = View.GONE
                btnUnpair.visibility = View.GONE
            }
        }

        tvManualToggle.setOnClickListener {
            manualExpanded = !manualExpanded
            manualBox.visibility = if (manualExpanded) View.VISIBLE else View.GONE
            tvManualToggle.text = (if (manualExpanded) "▾ " else "▸ ") +
                "手动填写第三方 Webhook URL（Home Assistant / 自定义）"
        }

        val dialog = AlertDialog.Builder(activity)
            .setTitle("通用网关 / Webhook（免密配对）")
            .setView(ScrollView(activity).apply { addView(root) })
            .setPositiveButton("保存") { _, _ ->
                val rawUrl = etUrl.text?.toString()?.trim().orEmpty()
                if (swEnabled.isChecked || rawUrl.isNotEmpty()) {
                    val urlCheck = runCatching { HookLinkClient.validateEndpointUrl(rawUrl, resolveDns = false) }
                    if (urlCheck.isFailure) {
                        Toast.makeText(
                            activity,
                            "Webhook 地址不安全：${urlCheck.exceptionOrNull()?.message}",
                            Toast.LENGTH_LONG
                        ).show()
                        return@setPositiveButton
                    }
                }
                val updated = cfg.copy(
                    enabled = swEnabled.isChecked,
                    webhookUrl = rawUrl,
                    hmacSecret = etSecret.text?.toString()?.trim().orEmpty(),
                    suppressDirectWeChatOnSuccess = swSuppress.isChecked,
                    notifyBonusRequest = cbBonus.isChecked,
                    notifySecurityAlert = cbAlert.isChecked,
                    notifyDailyReport = cbDaily.isChecked
                )
                store.saveHookLinkConfig(updated)
                onChanged()
                Toast.makeText(activity, "网关配置已保存", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("关闭", null)
            .create()

        btnDiscover.setOnClickListener {
            btnDiscover.isEnabled = false
            btnDiscover.text = "正在扫描局域网网关（_hooklink._tcp）..."
            ioExecutor.execute {
                val gateways = HookLinkClient.discoverGateways(activity, timeoutMs = 2600L)
                mainHandler.post {
                    btnDiscover.isEnabled = true
                    btnDiscover.text = "局域网发现网关（免密一键配对）"
                    if (gateways.isEmpty()) {
                        Toast.makeText(activity, "未发现局域网网关，请确认同一 Wi-Fi 或改用一次性配对码", Toast.LENGTH_LONG).show()
                    } else if (gateways.size == 1) {
                        startEcdhPairingFlow(activity, store, gateways[0].baseUrl(), "") {
                            refreshStatus()
                            onChanged()
                        }
                    } else {
                        val labels = gateways.map { "${it.name} (${it.host}:${it.port})" }.toTypedArray()
                        AlertDialog.Builder(activity)
                            .setTitle("选择局域网网关")
                            .setItems(labels) { _, which ->
                                startEcdhPairingFlow(activity, store, gateways[which].baseUrl(), "") {
                                    refreshStatus()
                                    onChanged()
                                }
                            }
                            .setNegativeButton("取消", null)
                            .show()
                    }
                }
            }
        }

        btnClaimUri.setOnClickListener {
            val clip = runCatching {
                activity.getSystemService(ClipboardManager::class.java)
                    ?.primaryClip?.getItemAt(0)?.coerceToText(activity)?.toString()?.trim().orEmpty()
            }.getOrDefault("")
            val etUri = EditText(activity).apply {
                hint = "粘贴 hooklink://pair?url=...&token=..."
                if (clip.startsWith("hooklink://", ignoreCase = true)) setText(clip)
                minLines = 2
            }
            AlertDialog.Builder(activity)
                .setTitle("一次性配对码接入")
                .setMessage("配对码仅含 2 分钟一次性票据（不含长期密钥），确认后自动完成 ECDH 加密协商。")
                .setView(etUri)
                .setPositiveButton("一键配对") { _, _ ->
                    val parsed = HookLinkClient.parsePairingUri(etUri.text?.toString().orEmpty())
                    parsed.onSuccess { p ->
                        startEcdhPairingFlow(activity, store, p.gatewayBaseUrl, p.claimToken) {
                            refreshStatus()
                            onChanged()
                        }
                    }.onFailure { err ->
                        Toast.makeText(activity, err.message ?: "配对码无效", Toast.LENGTH_LONG).show()
                    }
                }
                .setNegativeButton("取消", null)
                .show()
        }

        btnTest.setOnClickListener {
            btnTest.isEnabled = false
            btnTest.text = "发送中..."
            val currentCfg = store.getHookLinkConfig()
            ioExecutor.execute {
                val ev = HookLinkEvent(
                    eventType = "test",
                    severity = "info",
                    deviceLabel = "${Build.BRAND} ${Build.MODEL}".trim(),
                    title = "通用网关测试事件",
                    detail = "来自青芽守护的 HookLink v1 签名测试事件，双向加密链路正常。"
                )
                val res = HookLinkClient.sendEventSync(currentCfg, ev)
                mainHandler.post {
                    btnTest.isEnabled = true
                    btnTest.text = "发送测试事件"
                    Toast.makeText(
                        activity,
                        res.getOrElse { "测试失败：${it.message}" },
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        }

        btnUnpair.setOnClickListener {
            val oldGrant = store.getHookLinkConfig().pairedGrantId
            if (oldGrant.isNotBlank()) {
                store.revokePairedRemoteGrant(oldGrant)
            }
            store.saveHookLinkConfig(HookLinkConfig())
            AuditLogStore.get(activity).logEvent(AuditEventType.POLICY_CHANGE, "断开通用网关并吊销反向授权", oldGrant)
            refreshStatus()
            onChanged()
            Toast.makeText(activity, "已断开网关并吊销本地授权", Toast.LENGTH_SHORT).show()
        }

        refreshStatus()
        dialog.show()
    }

    private fun startEcdhPairingFlow(
        activity: Activity,
        store: PolicyStore,
        gatewayBaseUrl: String,
        claimToken: String,
        onPaired: () -> Unit
    ) {
        val density = activity.resources.displayMetrics.density
        fun dp(v: Int) = (v * density + 0.5f).toInt()
        val cancelled = AtomicBoolean(false)

        val box = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(20), dp(16), dp(20), dp(12))
        }
        val tvTitle = TextView(activity).apply {
            text = "正在建立 ECDH 加密配对..."
            textSize = 14f
            gravity = Gravity.CENTER
        }
        val tvSas = TextView(activity).apply {
            text = ""
            textSize = 32f
            typeface = Typeface.MONOSPACE
            gravity = Gravity.CENTER
            setTextColor(ContextCompat.getColor(activity, R.color.brand_primary))
            setPadding(0, dp(12), 0, dp(12))
            visibility = View.GONE
        }
        val progress = ProgressBar(activity)
        val tvHint = TextView(activity).apply {
            text = "全程零密钥明文传输"
            textSize = 12.5f
            gravity = Gravity.CENTER
            setTextColor(ContextCompat.getColor(activity, R.color.ink_muted))
        }
        box.addView(tvTitle)
        box.addView(tvSas)
        box.addView(progress)
        box.addView(tvHint)

        val dlg = AlertDialog.Builder(activity)
            .setTitle("免密安全配对")
            .setView(box)
            .setNegativeButton("取消") { _, _ -> cancelled.set(true) }
            .setOnCancelListener { cancelled.set(true) }
            .show()

        val deviceLabel = "${Build.BRAND} ${Build.MODEL}".trim().ifBlank { "SproutGuard" }
        val deviceId = store.getOrCreateHookLinkDeviceId()

        ioExecutor.execute {
            val startRes = HookLinkClient.startPairing(
                gatewayBaseUrl = gatewayBaseUrl,
                appId = "pad-time-guard",
                appName = "青芽守护",
                deviceId = deviceId,
                deviceLabel = deviceLabel,
                claimToken = claimToken
            )
            if (startRes.isFailure) {
                mainHandler.post {
                    dlg.dismiss()
                    Toast.makeText(activity, "发起配对失败：${startRes.exceptionOrNull()?.message}", Toast.LENGTH_LONG).show()
                }
                return@execute
            }

            val st: HookLinkPairStartResult = startRes.getOrThrow()
            if (st.immediateCreds != null) {
                completePairingWithControl(activity, store, gatewayBaseUrl, st, st.immediateCreds) { msg ->
                    mainHandler.post {
                        dlg.dismiss()
                        Toast.makeText(activity, msg, Toast.LENGTH_LONG).show()
                        onPaired()
                    }
                }
                return@execute
            }

            // Flow A: display 6-digit SAS code and poll until user approves on gateway/phone/watch
            mainHandler.post {
                tvTitle.text = "请在网关控制端核对以下 6 位确认码并点击「批准」"
                tvSas.text = st.sasCode
                tvSas.visibility = View.VISIBLE
                tvHint.text = "网关：${st.gatewayName} · 2 分钟内有效"
            }

            val deadline = System.currentTimeMillis() + 120_000L
            while (!cancelled.get() && System.currentTimeMillis() < deadline) {
                Thread.sleep(1500)
                if (cancelled.get()) return@execute
                val poll = HookLinkClient.pollPairingStatus(gatewayBaseUrl, st.pairId, st.pairKey, st.gatewayName)
                if (poll.isSuccess) {
                    val (status, creds) = poll.getOrThrow()
                    when {
                        creds != null -> {
                            completePairingWithControl(activity, store, gatewayBaseUrl, st, creds) { msg ->
                                mainHandler.post {
                                    dlg.dismiss()
                                    Toast.makeText(activity, msg, Toast.LENGTH_LONG).show()
                                    onPaired()
                                }
                            }
                            return@execute
                        }
                        status == "rejected" -> {
                            mainHandler.post {
                                dlg.dismiss()
                                Toast.makeText(activity, "网关端已拒绝本次配对", Toast.LENGTH_LONG).show()
                            }
                            return@execute
                        }
                        status == "expired" -> {
                            mainHandler.post {
                                dlg.dismiss()
                                Toast.makeText(activity, "配对已过期，请重试", Toast.LENGTH_LONG).show()
                            }
                            return@execute
                        }
                    }
                }
            }
            if (!cancelled.get()) {
                mainHandler.post {
                    dlg.dismiss()
                    Toast.makeText(activity, "等待确认超时，请重试", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun completePairingWithControl(
        activity: Activity,
        store: PolicyStore,
        gatewayBaseUrl: String,
        st: HookLinkPairStartResult,
        creds: HookLinkPairedCreds,
        onDone: (String) -> Unit
    ) {
        // Revoke previous gateway grant if re-pairing
        val prevGrant = store.getHookLinkConfig().pairedGrantId
        if (prevGrant.isNotBlank()) {
            store.revokePairedRemoteGrant(prevGrant)
        }

        // Issue a fresh least-privilege revocable PairedRemoteGrant and upload encrypted over ECDH
        val grant = store.issuePairedRemoteGrant(
            deviceLabel = "网关:${creds.gatewayName}",
            allowedActions = PairedRemoteGrant.HOOKLINK_ALLOWED_ACTIONS
        )
        store.lanRemoteEnabled = true
        UsageMonitorService.syncLanRemoteServer(activity.applicationContext)

        val localIps = LanRemoteServer.listLocalAccessIps()
        // Prefer LAN Wi-Fi IPv4 when pairing over LAN, falling back to first available IPv4
        val lanIp = localIps.firstOrNull { !it.second.startsWith("100.") }?.second
            ?: localIps.firstOrNull()?.second.orEmpty()
        val lanPort = store.lanRemotePort
        var ctrlUploaded = false
        if (lanIp.isNotBlank()) {
            val actions = buildDeclaredActions()
            val up = HookLinkClient.uploadReverseControl(
                gatewayBaseUrl = gatewayBaseUrl,
                pairId = st.pairId,
                pairKey = st.pairKey,
                lanEndpointUrl = "http://$lanIp:$lanPort",
                grantId = grant.grantId,
                grantKeyHex = grant.grantKeyHex,
                actions = actions
            )
            ctrlUploaded = up.isSuccess
        }
        if (!ctrlUploaded) {
            // Roll back immediately so no orphan grant remains persisted locally
            store.revokePairedRemoteGrant(grant.grantId)
        }

        val prev = store.getHookLinkConfig()
        store.saveHookLinkConfig(
            prev.copy(
                enabled = true,
                gatewayName = creds.gatewayName,
                webhookUrl = creds.webhookUrl,
                clientId = creds.clientId,
                hmacSecret = creds.hmacSecret,
                pairedGrantId = if (ctrlUploaded) grant.grantId else ""
            )
        )
        AuditLogStore.get(activity).logEvent(
            AuditEventType.POLICY_CHANGE,
            "免密配对通用网关：${creds.gatewayName}",
            if (ctrlUploaded) "已开启双向免密审批与远程控制" else "已开启事件推送"
        )
        val suffix = if (ctrlUploaded) "（含双向免密审批与远程控制）" else "（单向事件推送）"
        onDone("已成功配对 ${creds.gatewayName}$suffix")
    }

    private fun buildDeclaredActions(): JSONArray = JSONArray().apply {
        put(JSONObject().apply {
            put("id", "lock_now")
            put("title", "立即锁回守护桌面")
            put("group", "即时管控")
            put("risk", "L0")
            put("rpcAction", "lock_now")
        })
        put(JSONObject().apply {
            put("id", "homework_on")
            put("title", "开启写作业模式")
            put("group", "即时管控")
            put("risk", "L1")
            put("rpcAction", "set_homework_mode")
            put("fixedArgs", JSONObject().put("enabled", true))
        })
        put(JSONObject().apply {
            put("id", "homework_off")
            put("title", "关闭写作业模式")
            put("group", "即时管控")
            put("risk", "L1")
            put("rpcAction", "set_homework_mode")
            put("fixedArgs", JSONObject().put("enabled", false))
        })
        put(JSONObject().apply {
            put("id", "freeze_on")
            put("title", "整机停用锁")
            put("group", "即时管控")
            put("risk", "L1")
            put("rpcAction", "set_device_freeze")
            put("fixedArgs", JSONObject().put("enabled", true))
        })
        put(JSONObject().apply {
            put("id", "freeze_off")
            put("title", "解除整机停用")
            put("group", "即时管控")
            put("risk", "L1")
            put("rpcAction", "set_device_freeze")
            put("fixedArgs", JSONObject().put("enabled", false))
        })
        put(JSONObject().apply {
            put("id", "grant_bonus")
            put("title", "指定应用临时加时")
            put("group", "审批放行")
            put("risk", "L1")
            put("rpcAction", "grant_bonus")
            put("params", JSONArray().apply {
                put(JSONObject().apply {
                    put("key", "packageName")
                    put("label", "应用包名")
                    put("type", "string")
                    put("required", true)
                })
                put(JSONObject().apply {
                    put("key", "minutes")
                    put("label", "加时分钟数")
                    put("type", "number")
                    put("required", true)
                    put("default", 15)
                })
            })
        })
    }
}
