plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// 注意：多 Agent 协作修改本文件时，务必保留以下外部签名读取逻辑，且严禁将 keystore/凭证提交到 Git
val resolvedKeystoreFile: File? = listOfNotNull(
    System.getenv("PADGUARD_KEYSTORE_FILE")?.takeIf { it.isNotBlank() }?.let(::File),
    File("/srv/sites/padguard-signing/pc-debug.keystore"),
    File(System.getProperty("user.home"), ".padguard-key/pc-debug.keystore")
).firstOrNull { it.isFile && it.canRead() }

val requireFixedSigning = System.getenv("PADGUARD_REQUIRE_SIGNING")?.equals("true", ignoreCase = true) == true
if (requireFixedSigning && resolvedKeystoreFile == null) {
    throw GradleException(
        "Missing PadTimeGuard signing keystore. Provide PADGUARD_KEYSTORE_FILE (or PADGUARD_KEYSTORE_B64 in CI) " +
            "or install /srv/sites/padguard-signing/pc-debug.keystore."
    )
}

val wxPusherBuiltInAppToken: String = (System.getenv("WXPUSHER_APP_TOKEN") ?: "")
    .trim()
    .replace("\\", "\\\\")
    .replace("\"", "\\\"")

android {
    namespace = "com.tjz.padguard"
    compileSdk = 34

    buildFeatures {
        buildConfig = true
    }

    defaultConfig {
        applicationId = "com.tjz.padguard"
        minSdk = 28
        targetSdk = 34
        versionCode = 245
        versionName = "3.25.0"

        // 可选：通过 GitLab CI 受保护变量 WXPUSHER_APP_TOKEN 安全注入（绝不提交明文到 Git），
        // 注入后家长在平板端即可直接展示微信扫码绑定二维码；未注入时支持 App 内手动填 AT_ 或免注册 SPT
        buildConfigField("String", "WXPUSHER_DEFAULT_APP_TOKEN", "\"$wxPusherBuiltInAppToken\"")

        // 目标设备（小米平板 5 / 小米平板 7 Pro）均为 64 位 ARM，仅打包 arm64-v8a 以大幅减小 ML Kit 体积
        ndk {
            abiFilters += listOf("arm64-v8a")
        }
    }

    packaging {
        jniLibs {
            // 压缩 .so（如 ML Kit 8.1MB libface_detector_v2_jni.so），APK 可再瘦身 ~5MB，安装时系统自动解压
            useLegacyPackaging = true
        }
    }

    signingConfigs {
        if (resolvedKeystoreFile != null) {
            create("padguardFixed") {
                storeFile = resolvedKeystoreFile
                storePassword = System.getenv("PADGUARD_STORE_PASSWORD")?.takeIf { it.isNotBlank() } ?: "android"
                keyAlias = System.getenv("PADGUARD_KEY_ALIAS")?.takeIf { it.isNotBlank() } ?: "androiddebugkey"
                keyPassword = System.getenv("PADGUARD_KEY_PASSWORD")?.takeIf { it.isNotBlank() } ?: "android"
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            if (resolvedKeystoreFile != null) {
                signingConfig = signingConfigs.getByName("padguardFixed")
            }
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
        debug {
            isDebuggable = true
            if (resolvedKeystoreFile != null) {
                signingConfig = signingConfigs.getByName("padguardFixed")
            }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.recyclerview:recyclerview:1.3.2")

    // 离线端侧家长刷脸验证（CameraX + Google ML Kit 离线人脸检测与眨眼活体）
    implementation("androidx.camera:camera-core:1.3.4")
    implementation("androidx.camera:camera-camera2:1.3.4")
    implementation("androidx.camera:camera-lifecycle:1.3.4")
    implementation("androidx.camera:camera-view:1.3.4")
    implementation("com.google.mlkit:face-detection:16.1.6")
    implementation("com.google.zxing:core:3.5.3")

    testImplementation("junit:junit:4.13.2")
}
