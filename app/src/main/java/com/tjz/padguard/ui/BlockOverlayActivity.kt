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
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import com.tjz.padguard.R
import com.tjz.padguard.kiosk.KioskController
import com.tjz.padguard.policy.PolicyStore
import java.time.LocalDate

class BlockOverlayActivity : AppCompatActivity() {

    private var targetPkg: String = ""
    private var targetLabel: String = "当前应用"

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_block_overlay)

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                navigateBackToKidsLauncher()
            }
        })

        bindFromIntent(intent)

        findViewById<Button>(R.id.btnReturnKidsHome).setOnClickListener {
            navigateBackToKidsLauncher()
        }

        findViewById<Button>(R.id.btnEnterTotpCode).setOnClickListener {
            promptTotpBonusDialog()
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
        btnTotp.visibility = if (targetPkg.isNotBlank() && targetPkg != "com.android.settings") {
            View.VISIBLE
        } else {
            View.GONE
        }
    }

    private fun promptTotpBonusDialog() {
        val store = PolicyStore.get(this)
        val input = EditText(this).apply {
            hint = "输入 6 位临时加时数字口令"
            inputType = InputType.TYPE_CLASS_NUMBER
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(56, 28, 56, 12)
            addView(input)
        }

        AlertDialog.Builder(this)
            .setTitle("输入家长临时加时口令")
            .setView(box)
            .setPositiveButton("验证并继续使用") { _, _ ->
                val code = input.text?.toString()?.trim().orEmpty()
                val now = System.currentTimeMillis() / 1000L
                val minutes = store.verifyAndConsumeTotp(code, now)
                if (minutes != null && targetPkg.isNotBlank()) {
                    store.grantTemporaryBonus(targetPkg, minutes, now, LocalDate.now())
                    KioskController.syncEnforcementPolicies(this)
                    Toast.makeText(this, "验证成功，已临时增加 $minutes 分钟", Toast.LENGTH_LONG).show()
                    val relaunch = packageManager.getLaunchIntentForPackage(targetPkg)
                    if (relaunch != null) {
                        relaunch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        startActivity(relaunch)
                        finish()
                        return@setPositiveButton
                    }
                    navigateBackToKidsLauncher()
                } else {
                    Toast.makeText(this, "加时口令无效或已使用过", Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton("返回", null)
            .show()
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
