package com.tjz.padguard.security

import android.content.Context
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity

/**
 * 家长硬件强生物识别助手（Class 3 BIOMETRIC_STRONG，如小米 MIX 2S 背部物理指纹）：
 * - 严格仅允许 BIOMETRIC_STRONG 硬件级传感器，绝不启用 DEVICE_CREDENTIAL，彻底杜绝系统锁屏密码绕过；
 * - 无物理指纹的平板（如小米平板 5 标准版）上 MIUI 2D 锁屏人脸属于 Class 1，canAuthenticate 返回不可用，
 *   将自动走 face 版 MobileFaceNet 活体人脸或青芽独立家长密码；
 * - 识别失败/点击底部按钮/传感器锁定时，回退到青芽守护独立家长密码（非系统锁屏密码）。
 */
object ParentBiometricHelper {

    fun canUseStrongHardwareBiometric(context: Context): Boolean {
        val status = runCatching {
            BiometricManager.from(context.applicationContext)
                .canAuthenticate(BiometricManager.Authenticators.BIOMETRIC_STRONG)
        }.getOrDefault(BiometricManager.BIOMETRIC_ERROR_NO_HARDWARE)
        return status == BiometricManager.BIOMETRIC_SUCCESS
    }

    fun describeAvailability(context: Context): String {
        val status = runCatching {
            BiometricManager.from(context.applicationContext)
                .canAuthenticate(BiometricManager.Authenticators.BIOMETRIC_STRONG)
        }.getOrDefault(BiometricManager.BIOMETRIC_ERROR_NO_HARDWARE)
        return when (status) {
            BiometricManager.BIOMETRIC_SUCCESS -> "硬件指纹已就绪（仅认强生物识别，不走系统锁屏密码）"
            BiometricManager.BIOMETRIC_ERROR_NONE_ENROLLED -> "设备支持硬件指纹，但尚未在系统设置中录入指纹"
            BiometricManager.BIOMETRIC_ERROR_NO_HARDWARE -> "当前设备无强生物识别硬件（如标准版平板无物理指纹键）"
            BiometricManager.BIOMETRIC_ERROR_HW_UNAVAILABLE -> "指纹传感器当前不可用"
            else -> "当前设备暂不支持强生物识别"
        }
    }

    fun authenticateStrongBiometric(
        activity: FragmentActivity,
        title: String = "家长指纹验证",
        subtitle: String,
        onSuccess: () -> Unit,
        onFallbackPin: (reason: String?) -> Unit,
        onCancelled: () -> Unit = {}
    ) {
        if (!canUseStrongHardwareBiometric(activity)) {
            onFallbackPin(null)
            return
        }
        val executor = ContextCompat.getMainExecutor(activity)
        val callback = object : BiometricPrompt.AuthenticationCallback() {
            override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                super.onAuthenticationSucceeded(result)
                onSuccess()
            }

            override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                super.onAuthenticationError(errorCode, errString)
                when (errorCode) {
                    BiometricPrompt.ERROR_USER_CANCELED,
                    BiometricPrompt.ERROR_CANCELED -> onCancelled()
                    BiometricPrompt.ERROR_NEGATIVE_BUTTON -> onFallbackPin(null)
                    BiometricPrompt.ERROR_LOCKOUT,
                    BiometricPrompt.ERROR_LOCKOUT_PERMANENT ->
                        onFallbackPin("指纹连续验证失败已临时锁定，请使用青芽家长密码")
                    else -> onFallbackPin("指纹验证不可用，已切换青芽家长密码")
                }
            }
        }

        val prompt = BiometricPrompt(activity, executor, callback)
        val info = BiometricPrompt.PromptInfo.Builder()
            .setTitle(title)
            .setSubtitle(subtitle)
            .setAllowedAuthenticators(BiometricManager.Authenticators.BIOMETRIC_STRONG)
            .setNegativeButtonText("改用青芽家长密码")
            .setConfirmationRequired(false)
            .build()

        runCatching { prompt.authenticate(info) }.onFailure {
            onFallbackPin("无法唤起指纹验证，已切换青芽家长密码")
        }
    }
}
