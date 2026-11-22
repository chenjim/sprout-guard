package com.tjz.padguard.ui

import android.os.Bundle
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity

/**
 * 普通轻量版（lite）零相机占位页：lite 版已移除相机权限与 CameraX。
 */
class ScanWebLoginQrActivity : AppCompatActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Toast.makeText(
            this,
            "普通轻量版不含相机扫码模块，请使用「扫码绑定手机」展示二维码或安装人脸版",
            Toast.LENGTH_LONG
        ).show()
        finish()
    }
}
