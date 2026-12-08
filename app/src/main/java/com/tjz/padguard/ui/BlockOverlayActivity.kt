package com.tjz.padguard.ui

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.view.View
import android.widget.Button
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import com.tjz.padguard.R
import com.tjz.padguard.audit.AuditEventType
import com.tjz.padguard.audit.AuditLogStore
import com.tjz.padguard.engine.BlockReason
import com.tjz.padguard.kiosk.KioskController
import com.tjz.padguard.kiosk.OemCompatibility
import com.tjz.padguard.policy.PinVerifyOutcome
import com.tjz.padguard.policy.PolicyStore
import com.tjz.padguard.policy.TotpVerifyOutcome
import com.tjz.padguard.remote.WeChatOfficialPushClient
import com.tjz.padguard.security.ParentAuthSessionManager
import com.tjz.padguard.security.ParentFaceStore
import com.tjz.padguard.security.TotpAction
import com.tjz.padguard.service.UsageMonitorService
import java.time.LocalDate
import java.time.LocalTime

class BlockOverlayActivity : AppCompatActivity() {

    private var targetPkg: String = ""
    private var targetLabel: String = "当前应用"
    private var pendingAfterAuthAction: (() -> Unit)? = null

    private val faceVerifyLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val action = pendingAfterAuthAction ?: { openParentTempUnlockSheet() }
        pendingAfterAuthAction = null
        when (result.resultCode) {
            RESULT_OK -> action()
            FaceAuthActivity.RESULT_FALLBACK_PIN -> showParentPinForAction("临时放行「$targetLabel」", action)
        }
    }

    private val childIdentifyLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        when (result.resultCode) {
            RESULT_OK -> {
                val childId = result.data?.getStringExtra(FaceAuthActivity.EXTRA_MATCHED_CHILD_ID)?.trim().orEmpty()
                val childName = result.data?.getStringExtra(FaceAuthActivity.EXTRA_MATCHED_NAME)?.trim().orEmpty()
                if (childId.isNotEmpty()) {
                    val store = PolicyStore.get(this)
                    val prevId = store.getActiveChildProfile()?.id
                    store.setActiveChild(childId)
                    KioskController.syncEnforcementPolicies(this)
                    Toast.makeText(
                        this,
                        if (prevId == childId) "「$childName」复核通过，继续使用" else "已切换为「$childName」独立计时",
                        Toast.LENGTH_SHORT
                    ).show()
                    if (!checkAndAutoRelaunchIfAllowed()) {
                        refreshBlockedUiFromStore()
                    }
                }
            }
            FaceAuthActivity.RESULT_FALLBACK_PARENT_ASSIST -> {
                startParentAuthForAction("协助指定或续期当前使用的孩子") {
                    val profiles = com.tjz.padguard.security.ChildFaceStore.get(this).getProfiles()
                    if (profiles.isNotEmpty()) {
                        androidx.appcompat.app.AlertDialog.Builder(this)
                            .setTitle("家长指定当前使用人")
                            .setItems(profiles.map { "🧒 ${it.name}" }.toTypedArray()) { _, idx ->
                                val chosen = profiles.getOrNull(idx) ?: return@setItems
                                PolicyStore.get(this).setActiveChild(chosen.id)
                                KioskController.syncEnforcementPolicies(this)
                                if (!checkAndAutoRelaunchIfAllowed()) {
                                    refreshBlockedUiFromStore()
                                }
                            }
                            .setNegativeButton("取消", null)
                            .show()
                    }
                }
            }
        }
    }

    private val runtimeTickReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (!checkAndAutoRelaunchIfAllowed()) {
                updatePrimaryActionButton()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_block_overlay)

        findViewById<View?>(R.id.llBlockOverlayRoot)?.let { root ->
            OemCompatibility.applyPageWindowPolicy(this, root, applyBottomInset = true)
        }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                navigateBackToKidsLauncher()
            }
        })

        bindFromIntent(intent)

        findViewById<Button>(R.id.btnReturnKidsHome).setOnClickListener {
            navigateBackToKidsLauncher()
        }

        findViewById<Button?>(R.id.btnRequestBonusWechat)?.visibility = View.GONE

        findViewById<Button>(R.id.btnEnterTotpCode).setOnClickListener {
            val store = PolicyStore.get(this)
            when {
                store.isChildFaceRenewalRequired() -> {
                    val activeName = store.getActiveChildProfile()?.name.orEmpty()
                    childIdentifyLauncher.launch(
                        Intent(this, FaceAuthActivity::class.java).apply {
                            putExtra(FaceAuthActivity.EXTRA_MODE, FaceAuthActivity.MODE_CHILD_IDENTIFY)
                            putExtra(FaceAuthActivity.EXTRA_IS_RENEWAL, true)
                            putExtra(FaceAuthActivity.EXTRA_EXPECTED_CHILD_NAME, activeName)
                        }
                    )
                }
                store.isChildFaceCheckInRequired() ||
                    (targetPkg.isNotBlank() && store.isPackageBlockedForActiveChild(targetPkg)) -> {
                    childIdentifyLauncher.launch(
                        Intent(this, FaceAuthActivity::class.java).apply {
                            putExtra(FaceAuthActivity.EXTRA_MODE, FaceAuthActivity.MODE_CHILD_IDENTIFY)
                        }
                    )
                }
                else -> openUnifiedTempUnlockChoice()
            }
        }
        updatePrimaryActionButton()
    }

    override fun onResume() {
        super.onResume()
        UsageMonitorService.notifyOwnLauncherResumed(this)
        val filter = IntentFilter(UsageMonitorService.ACTION_RUNTIME_STATE_TICK)
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(runtimeTickReceiver, filter, RECEIVER_NOT_EXPORTED)
            } else {
                registerReceiver(runtimeTickReceiver, filter)
            }
        }
        if (!checkAndAutoRelaunchIfAllowed()) {
            updatePrimaryActionButton()
        }
    }

    override fun onPause() {
        runCatching { unregisterReceiver(runtimeTickReceiver) }
        super.onPause()
    }

    private fun updatePrimaryActionButton() {
        val btn = findViewById<Button?>(R.id.btnEnterTotpCode) ?: return
        val store = PolicyStore.get(this)
        btn.text = when {
            store.isChildFaceRenewalRequired() -> "眨眼复核继续使用"
            store.isChildFaceCheckInRequired() -> "立即刷脸识别使用人"
            targetPkg.isNotBlank() && store.isPackageBlockedForActiveChild(targetPkg) -> "刷脸切换使用人"
            else -> "申请临时解锁"
        }
    }

    private fun refreshBlockedUiFromStore() {
        updatePrimaryActionButton()
        if (targetPkg.isBlank() || targetPkg == "com.android.settings") return
        val store = PolicyStore.get(this)
        val rule = store.getAllRules()[targetPkg] ?: return
        val cat = store.getCategoryMap()[rule.categoryId]
        val now = System.currentTimeMillis() / 1000L
        val nowTime = LocalTime.now()
        val (_, eval) = store.evaluateApp(
            rule = rule,
            category = cat,
            states = store.getAllStates(),
            nowEpochSec = now,
            today = LocalDate.now(),
            minuteOfDay = nowTime.hour * 60 + nowTime.minute,
            isForegroundTick = false,
            deltaSec = 0
        )
        val detail = when (val r = eval.blockReason) {
            is BlockReason.ChildFaceRenewalRequired ->
                "「${r.childName}」已连续使用满 ${r.renewalMinutes} 分钟，请眨眼确认当前使用者"
            is BlockReason.ChildFaceRequired ->
                "已开启多孩子独立计时，请先刷脸识别当前是哪位小朋友"
            is BlockReason.ChildAppRestricted ->
                "家长已将「$targetLabel」对「${r.childName}」设为隐藏禁用；如换其他孩子使用请刷脸切换"
            is BlockReason.DailyQuotaExhausted ->
                "当前使用人今日可用时长（${r.quotaSec / 60} 分钟）已用完"
            is BlockReason.SharedPoolExhausted ->
                "「${r.poolName}」（${r.limitSec / 60} 分钟）已用满"
            is BlockReason.InCooldown ->
                "当前使用人需休息 ${(r.remainingCooldownSec + 59) / 60} 分钟后再使用"
            is BlockReason.SleepTime ->
                "当前处于睡眠休息时间（${r.windowDesc}）"
            is BlockReason.ScheduleBlocked ->
                "当前时段对当前使用人禁止开放此分类"
            else -> null
        }
        if (detail != null) {
            findViewById<TextView>(R.id.tvBlockedDetail).text = detail
        }
    }

    private fun checkAndAutoRelaunchIfAllowed(): Boolean {
        if (targetPkg.isBlank() || targetPkg == "com.android.settings") return false
        val store = PolicyStore.get(this)
        val rule = store.getAllRules()[targetPkg] ?: return false
        val cat = store.getCategoryMap()[rule.categoryId]
        val now = System.currentTimeMillis() / 1000L
        val nowTime = LocalTime.now()
        val (_, eval) = store.evaluateApp(
            rule = rule,
            category = cat,
            states = store.getAllStates(),
            nowEpochSec = now,
            today = LocalDate.now(),
            minuteOfDay = nowTime.hour * 60 + nowTime.minute,
            isForegroundTick = false,
            deltaSec = 0
        )
        if (eval.isAllowedNow) {
            relaunchTargetOrHome()
            return true
        }
        return false
    }

    private fun openUnifiedTempUnlockChoice() {
        if (targetPkg.isBlank()) {
            if (PolicyStore.get(this).offlineTotpEnabled) {
                promptTotpBonusDialog()
            } else {
                navigateBackToKidsLauncher()
            }
            return
        }
        TempUnlockChoiceDialog.show(
            activity = this,
            packageName = targetPkg,
            appLabel = targetLabel,
            onParentFaceOrPinUnlock = {
                startParentAuthForAction("临时放行「$targetLabel」") {
                    openParentTempUnlockSheet()
                }
            },
            onTotpCodeUnlock = {
                promptTotpBonusDialog()
            },
            onConfigureWeChat = {
                startParentAuthForAction("配置微信申请通知") {
                    ParentAuthSessionManager.global.grantSession(SystemClock.elapsedRealtime())
                    startActivity(Intent(this, ParentDashboardActivity::class.java))
                    finish()
                }
            },
            onRemoteApproved = {
                relaunchTargetOrHome()
            }
        )
    }

    private fun startParentAuthForAction(purpose: String, onVerified: () -> Unit) {
        val store = PolicyStore.get(this)
        if (!store.isPinConfigured()) {
            onVerified()
            return
        }
        if (store.parentFingerprintEnabled &&
            com.tjz.padguard.security.ParentBiometricHelper.canUseStrongHardwareBiometric(this)
        ) {
            com.tjz.padguard.security.ParentBiometricHelper.authenticateStrongBiometric(
                activity = this,
                title = "验证家长指纹",
                subtitle = "操作：$purpose",
                onSuccess = {
                    AuditLogStore.get(this).logEvent(
                        AuditEventType.PIN_SUCCESS,
                        "拦截页家长硬件指纹验证通过",
                        "用途：$purpose（Class 3 纯硬件指纹）",
                        targetPkg
                    )
                    onVerified()
                },
                onFallbackPin = { reason ->
                    if (!reason.isNullOrBlank()) {
                        Toast.makeText(this, reason, Toast.LENGTH_SHORT).show()
                    }
                    showParentPinForAction(purpose, onVerified)
                }
            )
            return
        }
        if (ParentFaceStore.get(this).isReadyForFaceUnlock()) {
            pendingAfterAuthAction = onVerified
            faceVerifyLauncher.launch(
                Intent(this, FaceAuthActivity::class.java).apply {
                    putExtra(FaceAuthActivity.EXTRA_MODE, FaceAuthActivity.MODE_VERIFY)
                    putExtra(FaceAuthActivity.EXTRA_PURPOSE, purpose)
                }
            )
            return
        }
        showParentPinForAction(purpose, onVerified)
    }

    private fun showParentPinForAction(purpose: String, onVerified: () -> Unit) {
        val store = PolicyStore.get(this)
        ApplePinDialog.showParentPinVerify(
            context = this,
            store = store,
            title = "验证家长身份",
            subtitle = "操作：$purpose",
            onForgotPin = {
                SecurityQuestionDialog.showRecoveryDialog(this, store) {
                    onVerified()
                }
            }
        ) { pin, dismiss, showError ->
            when (val outcome = store.verifyPinWithLockout(pin)) {
                is PinVerifyOutcome.Success -> {
                    AuditLogStore.get(this).logEvent(
                        AuditEventType.PIN_SUCCESS,
                        "拦截页家长密码验证通过",
                        "用途：$purpose",
                        targetPkg
                    )
                    dismiss()
                    onVerified()
                }
                is PinVerifyOutcome.LockedOut -> {
                    WeChatOfficialPushClient.sendSecurityAlertAsync(
                        this,
                        alertKey = "block_pin_lockout",
                        title = "拦截页家长密码连错触发锁定",
                        detail = "目标应用：「$targetLabel」，已自动锁定 ${outcome.remainingSec} 秒"
                    )
                    showError("连续输错过多，请 ${outcome.remainingSec} 秒后再试")
                }
                is PinVerifyOutcome.Invalid -> {
                    AuditLogStore.get(this).logEvent(
                        AuditEventType.PIN_FAIL,
                        "拦截页家长密码验证失败",
                        "目标应用：「$targetLabel」",
                        targetPkg
                    )
                    showError("密码错误（还可重试 ${outcome.remainingAttempts} 次）")
                }
            }
        }
    }

    private fun openParentTempUnlockSheet() {
        if (targetPkg.isBlank()) {
            navigateBackToKidsLauncher()
            return
        }
        ParentTempUnlockDialog.show(this, targetPkg, targetLabel) { _, _ ->
            relaunchTargetOrHome()
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        bindFromIntent(intent)
    }

    private fun bindFromIntent(intent: Intent?) {
        targetPkg = intent?.getStringExtra(EXTRA_PACKAGE_NAME).orEmpty()
        targetLabel = intent?.getStringExtra(EXTRA_APP_LABEL) ?: "当前应用"
        val reason = intent?.getStringExtra(EXTRA_REASON_TEXT) ?: "单次可用时长已结束，请让眼睛休息一下。"

        findViewById<TextView>(R.id.tvBlockedTitle).text = "「$targetLabel」已进入休息时间"
        findViewById<TextView>(R.id.tvBlockedDetail).text = reason

        val btnTotp = findViewById<Button>(R.id.btnEnterTotpCode)
        val allowActions = targetPkg.isNotBlank() && targetPkg != "com.android.settings"
        btnTotp.visibility = if (allowActions) View.VISIBLE else View.GONE
        findViewById<Button?>(R.id.btnRequestBonusWechat)?.visibility = View.GONE
        updatePrimaryActionButton()
    }

    private fun promptTotpBonusDialog() {
        val store = PolicyStore.get(this)
        if (!store.offlineTotpEnabled) {
            Toast.makeText(this, "离线口令未开启，可在家长设置「高级安全与急救」中开启", Toast.LENGTH_SHORT).show()
            return
        }
        ApplePinDialog.show(
            context = this,
            title = "「$targetLabel」离线口令",
            subtitle = "输入家长 6 位临时口令（支持加时、跳过睡眠或切换情景）",
            fixedLength = 6,
            maskDigits = false
        ) { code, dismiss, showError ->
            val now = System.currentTimeMillis() / 1000L
            val today = LocalDate.now()
            val nowTime = LocalTime.now()
            when (val outcome = store.verifyAndConsumeTotpAction(code, now)) {
                is TotpVerifyOutcome.LockedOut -> {
                    AuditLogStore.get(this).logEvent(
                        AuditEventType.TOTP_FAIL,
                        "拦截页口令连错已锁定",
                        "应用：「$targetLabel」（剩余冷却 ${outcome.remainingSec} 秒）",
                        targetPkg
                    )
                    WeChatOfficialPushClient.sendSecurityAlertAsync(
                        this,
                        alertKey = "block_totp_lockout",
                        title = "拦截页离线口令连错锁定",
                        detail = "目标应用：「$targetLabel」，已自动锁定 ${outcome.remainingSec} 秒"
                    )
                    showError("连续输错过多，请 ${outcome.remainingSec} 秒后再试")
                }
                is TotpVerifyOutcome.Invalid -> {
                    AuditLogStore.get(this).logEvent(
                        AuditEventType.TOTP_FAIL,
                        "拦截页口令验证失败",
                        "应用：「$targetLabel」（无效或已使用）",
                        targetPkg
                    )
                    showError("口令无效或已使用过")
                }
                is TotpVerifyOutcome.Success -> {
                    dismiss()
                    val action = outcome.action
                    if (action is TotpAction.AppBonus && targetPkg.isNotBlank()) {
                        store.grantTemporaryBonus(targetPkg, action.minutes, now, today)
                        AuditLogStore.get(this).logEvent(
                            AuditEventType.TOTP_SUCCESS,
                            "拦截页口令放行「$targetLabel」+${action.minutes}分",
                            "单口令临时放行并自动返回应用",
                            targetPkg
                        )
                        KioskController.syncEnforcementPolicies(this)
                        Toast.makeText(this, "已为「$targetLabel」临时放行 ${action.minutes} 分钟", Toast.LENGTH_LONG).show()
                        relaunchTargetOrHome()
                    } else {
                        val msg = store.applyGlobalTotpAction(action, now, today, nowTime)
                        AuditLogStore.get(this).logEvent(
                            AuditEventType.TOTP_SUCCESS,
                            "拦截页离线指令生效：${action.displayLabel}",
                            msg,
                            targetPkg
                        )
                        KioskController.syncEnforcementPolicies(this)
                        Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
                        if (!checkAndAutoRelaunchIfAllowed()) {
                            navigateBackToKidsLauncher()
                        }
                    }
                }
            }
        }
    }

    private fun relaunchTargetOrHome() {
        val relaunch = packageManager.getLaunchIntentForPackage(targetPkg)
        if (relaunch != null) {
            KioskController.syncEnforcementPolicies(this)
            UsageMonitorService.notifyLauncherAppLaunched(this, targetPkg)
            relaunch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
            startActivity(relaunch)
            finish()
        } else {
            navigateBackToKidsLauncher()
        }
    }

    private fun navigateBackToKidsLauncher() {
        val home = Intent(this, KidsLauncherActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }
        startActivity(home)
        finish()
    }

    companion object {
        const val EXTRA_PACKAGE_NAME = "extra_package_name"
        const val EXTRA_APP_LABEL = "extra_app_label"
        const val EXTRA_REASON_TEXT = "extra_reason_text"
    }
}
