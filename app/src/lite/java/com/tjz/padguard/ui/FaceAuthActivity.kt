package com.tjz.padguard.ui

import android.os.Bundle
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity

/**
 * 普通轻量版（lite）零相机占位页：
 * - lite 版彻底移除 CameraX / ML Kit / TFLite 与 CAMERA 权限以最大化瘦身；
 * - 若任何旧入口尝试唤起刷脸页，立即无感回退至青芽家长密码或家长协助，不崩溃。
 */
class FaceAuthActivity : AppCompatActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val mode = intent.getStringExtra(EXTRA_MODE) ?: MODE_VERIFY
        when (mode) {
            MODE_VERIFY -> setResult(RESULT_FALLBACK_PIN)
            MODE_CHILD_IDENTIFY -> setResult(RESULT_FALLBACK_PARENT_ASSIST)
            else -> {
                Toast.makeText(this, "当前为普通轻量版，不含人脸识别模块；如需刷脸请安装卷积人脸版", Toast.LENGTH_LONG).show()
                setResult(RESULT_CANCELED)
            }
        }
        finish()
    }

    companion object {
        const val EXTRA_MODE = "extra_mode"
        const val EXTRA_PURPOSE = "extra_purpose"
        const val EXTRA_PROFILE_ID = "extra_profile_id"
        const val EXTRA_PROFILE_NAME = "extra_profile_name"
        const val EXTRA_IS_RENEWAL = "extra_is_renewal"
        const val EXTRA_EXPECTED_CHILD_NAME = "extra_expected_child_name"
        const val EXTRA_MATCH_SCORE = "extra_match_score"
        const val EXTRA_MATCHED_NAME = "extra_matched_name"
        const val EXTRA_MATCHED_CHILD_ID = "extra_matched_child_id"

        const val MODE_ENROLL = "enroll"
        const val MODE_VERIFY = "verify"
        const val MODE_CHILD_ENROLL = "child_enroll"
        const val MODE_CHILD_IDENTIFY = "child_identify"
        const val RESULT_FALLBACK_PIN = RESULT_FIRST_USER + 1
        const val RESULT_FALLBACK_PARENT_ASSIST = RESULT_FIRST_USER + 2
    }
}
