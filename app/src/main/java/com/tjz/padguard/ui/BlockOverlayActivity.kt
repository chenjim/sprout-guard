package com.tjz.padguard.ui

import android.content.Intent
import android.os.Bundle
import android.text.InputType
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import com.tjz.padguard.R
import com.tjz.padguard.audit.AuditEventType
import com.tjz.padguard.audit.AuditLogStore
import com.tjz.padguard.kiosk.KioskController
import com.tjz.padguard.kiosk.OemCompatibility
import com.tjz.padguard.policy.PinVerifyOutcome
import com.tjz.padguard.policy.PolicyStore
import com.tjz.padguard.policy.TotpVerifyOutcome
import com.tjz.padguard.remote.WeChatOfficialPushClient
import com.tjz.padguard.security.ParentFaceStore
import com.tjz.padguard.security.TotpAction
import java.time.LocalDate
import java.time.LocalTime

class BlockOverlayActivity : AppCompatActivity() {

    private var targetPkg: String = ""
    private var targetLabel: String = "当前应用"

    private val faceVerifyLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        when (result.resultCode) {
            RESULT_OK -> openParentTempUnlockSheet()
            FaceAuthActivity.RESULT_FALLBACK_PIN -> showParentPinForTempUnlock()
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

        findViewById<Button?>(R.id.btnRequestBonusWechat)?.setOnClickListener {
            promptChildWechatBonusRequest()
        }

        findViewById<Button>(R.id.btnEnterTotpCode).apply {
            text = "家长临时解锁 / 口令"
            setOnClickListener {
                AlertDialog.Builder(this@BlockOverlayActivity)
                    .setTitle("临时解锁「$targetLabel」")
                    .setItems(
                        arrayOf(
                            "家长当面验证（刷脸 / 密码，可调时长与不计共享）",
                            "输入 6 位远程离线口令"
                        )
                    ) { _, which ->
                        if (which == 0) {
                            startParentAuthForTempUnlock()
                        } else {
                            promptTotpBonusDialog()
                        }
                    }
                    .setNegativeButton("取消", null)
                    .show()
            }
        }
    }

    private fun startParentAuthForTempUnlock() {
        val store = PolicyStore.get(this)
        if (!store.isPinConfigured()) {
            openParentTempUnlockSheet()
            return
        }
        val faceStore = ParentFaceStore.get(this)
        if (faceStore.faceUnlockEnabled && faceStore.getProfiles().isNotEmpty()) {
            val intent = Intent(this, FaceAuthActivity::class.java).apply {
                putExtra(FaceAuthActivity.EXTRA_MODE, FaceAuthActivity.MODE_VERIFY)
                putExtra(FaceAuthActivity.EXTRA_PURPOSE, "临时放行「$targetLabel」")
            }
            faceVerifyLauncher.launch(intent)
        } else {
            showParentPinForTempUnlock()
        }
    }

    private fun showParentPinForTempUnlock() {
        val store = PolicyStore.get(this)
        ApplePinDialog.showParentPinVerify(
            context = this,
            store = store,
            title = "验证家长身份",
            subtitle = "操作：临时放行「$targetLabel」",
            onForgotPin = {
                SecurityQuestionDialog.showRecoveryDialog(this, store) {
                    openParentTempUnlockSheet()
                }
            }
        ) { pin, dismiss, showError ->
            when (val outcome = store.verifyPinWithLockout(pin)) {
                is PinVerifyOutcome.Success -> {
                    AuditLogStore.get(this).logEvent(
                        AuditEventType.PIN_SUCCESS,
                        "拦截页家长密码验证通过",
                        "用于临时放行「$targetLabel」",
                        targetPkg
                    )
                    dismiss()
                    openParentTempUnlockSheet()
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

        val btnWechatBonus = findViewById<Button?>(R.id.btnRequestBonusWechat)
        btnWechatBonus?.visibility = if (allowActions && WeChatOfficialPushClient.canChildRequestBonus(this)) {
            View.VISIBLE
        } else {
            View.GONE
        }
    }

    private fun promptChildWechatBonusRequest() {
        if (targetPkg.isBlank()) return
        val options = arrayOf("申请加时 10 分钟", "申请加时 15 分钟", "申请加时 30 分钟")
        val minutesList = intArrayOf(10, 15, 30)
        AlertDialog.Builder(this)
            .setTitle("微信向家长申请「$targetLabel」加时")
            .setItems(options) { _, which ->
                val minutes = minutesList[which]
                val todayUsedSec = AuditLogStore.get(this)
                    .getDailyReport(LocalDate.now().toString())
                    .apps[targetPkg]?.totalSec ?: 0
                val btnWechat = findViewById<Button?>(R.id.btnRequestBonusWechat)
                btnWechat?.isEnabled = false
                WeChatOfficialPushClient.requestBonusFromChildAsync(
                    context = this,
                    appLabel = targetLabel,
                    packageName = targetPkg,
                    requestedMinutes = minutes,
                    todayUsedMinutes = todayUsedSec / 60
                ) { res ->
                    btnWechat?.isEnabled = true
                    if (res.isSuccess) {
                        Toast.makeText(
                            this,
                            "已微信通知家长申请 +${minutes} 分钟，请等待家长在远程控制台放行",
                            Toast.LENGTH_LONG
                        ).show()
                    } else {
                        Toast.makeText(
                            this,
                            res.exceptionOrNull()?.message ?: "发送申请失败，请检查网络连接",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun promptTotpBonusDialog() {
        val store = PolicyStore.get(this)
        val input = EditText(this).apply {
            hint = "输入家长 6 位离线口令（单次加时/改情景/关睡眠均可）"
            inputType = InputType.TYPE_CLASS_NUMBER
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(56, 28, 56, 12)
            addView(input)
        }

        AlertDialog.Builder(this)
            .setTitle("输入家长 6 位离线口令")
            .setMessage("单个口令即可完成解锁：支持单次加时（同时跳过睡眠与冷却）、临时关闭本次睡眠或调整今日娱乐时长。")
            .setView(box)
            .setPositiveButton("验证执行") { _, _ ->
                val code = input.text?.toString()?.trim().orEmpty()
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
                        Toast.makeText(this, "连续输错次数过多，请 ${outcome.remainingSec} 秒后再试", Toast.LENGTH_LONG).show()
                    }
                    is TotpVerifyOutcome.Invalid -> {
                        AuditLogStore.get(this).logEvent(
                            AuditEventType.TOTP_FAIL,
                            "拦截页口令验证失败",
                            "应用：「$targetLabel」（无效或已重放）",
                            targetPkg
                        )
                        Toast.makeText(this, "口令无效或已使用过", Toast.LENGTH_SHORT).show()
                    }
                    is TotpVerifyOutcome.Success -> {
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
                            Toast.makeText(this, "验证成功！已为「$targetLabel」临时放行 ${action.minutes} 分钟", Toast.LENGTH_LONG).show()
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
                            // 若当前目标应用已因策略调整而允许使用，直接拉回目标应用
                            val rule = store.getAllRules()[targetPkg]
                            val cat = rule?.let { store.getCategoryMap()[it.categoryId] }
                            if (rule != null) {
                                val (_, eval) = store.evaluateApp(
                                    rule = rule,
                                    category = cat,
                                    states = store.getAllStates(),
                                    nowEpochSec = now,
                                    today = today,
                                    minuteOfDay = nowTime.hour * 60 + nowTime.minute,
                                    isForegroundTick = false,
                                    deltaSec = 0
                                )
                                if (eval.isAllowedNow) {
                                    relaunchTargetOrHome()
                                    return@setPositiveButton
                                }
                            }
                            navigateBackToKidsLauncher()
                        }
                    }
                }
            }
            .setNegativeButton("返回", null)
            .show()
    }

    private fun relaunchTargetOrHome() {
        val relaunch = packageManager.getLaunchIntentForPackage(targetPkg)
        if (relaunch != null) {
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
