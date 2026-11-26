plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// 注意：多 Agent 协作修改本文件时，务必保留以下外部签名读取逻辑，且严禁将 keystore/凭证提交到 Git
val requireFixedSigning = System.getenv("PADGUARD_REQUIRE_SIGNING")?.equals("true", ignoreCase = true) == true
val enableLocalSigning = System.getenv("PADGUARD_ENABLE_LOCAL_SIGNING")?.equals("true", ignoreCase = true) == true
val enableFixedSigning = requireFixedSigning || enableLocalSigning

val resolvedKeystoreFile: File? = if (enableFixedSigning) {
    listOfNotNull(
        System.getenv("PADGUARD_KEYSTORE_FILE")?.takeIf { it.isNotBlank() }?.let(::File),
        File("/srv/sites/padguard-signing/pc-debug.keystore"),
        File(System.getProperty("user.home"), ".padguard-key/pc-debug.keystore")
    ).firstOrNull { it.isFile && it.canRead() }
} else {
    null
}

val resolvedStorePassword: String? = System.getenv("PADGUARD_STORE_PASSWORD")?.takeIf { it.isNotBlank() }
val resolvedKeyPassword: String? = System.getenv("PADGUARD_KEY_PASSWORD")?.takeIf { it.isNotBlank() }

if (enableFixedSigning) {
    if (resolvedKeystoreFile == null) {
        throw GradleException(
            "Missing PadTimeGuard signing keystore. Provide PADGUARD_KEYSTORE_FILE (or PADGUARD_KEYSTORE_B64 in CI) " +
                "or install /srv/sites/padguard-signing/pc-debug.keystore."
        )
    }
    if (resolvedStorePassword == null || resolvedKeyPassword == null) {
        throw GradleException(
            "Missing PADGUARD_STORE_PASSWORD or PADGUARD_KEY_PASSWORD environment variables when fixed signing is enabled."
        )
    }
}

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
        versionCode = 270
        versionName = "3.32.2"

        // 可选：通过 CI 环境变量 LAN_UPDATE_MIRROR_BASE 注入默认局域网镜像源（源码不硬编码任何私网 IP）
        val lanMirrorBases = (System.getenv("LAN_UPDATE_MIRROR_BASE") ?: "")
            .trim()
            .replace("\\", "\\\\")
            .replace("\"", "\\\"")
        buildConfigField("String", "DEFAULT_LAN_OTA_MIRROR_BASES", "\"$lanMirrorBases\"")

        // 目标设备（小米平板 5 / 小米 MIX 2S / 小米平板 7 Pro）均为 64 位 ARM，仅打包 arm64-v8a
        ndk {
            abiFilters += listOf("arm64-v8a")
        }
    }

    flavorDimensions += "edition"
    productFlavors {
        create("lite") {
            dimension = "edition"
            buildConfigField("boolean", "FACE_EDITION_ENABLED", "false")
            buildConfigField("String", "EDITION_NAME", "\"lite\"")
            buildConfigField(
                "String",
                "DEFAULT_OTA_MANIFEST_URL",
                "\"https://gitlab.com/altjz/apk-dist/-/raw/ota/pad-time-guard/version.json\""
            )
        }
        create("face") {
            dimension = "edition"
            buildConfigField("boolean", "FACE_EDITION_ENABLED", "true")
            buildConfigField("String", "EDITION_NAME", "\"face\"")
            buildConfigField(
                "String",
                "DEFAULT_OTA_MANIFEST_URL",
                "\"https://gitlab.com/altjz/apk-dist/-/raw/ota/pad-time-guard/version-face.json\""
            )
        }
    }

    androidResources {
        // 确保 face 版内置的 MobileFaceNet .tflite 模型不压缩，支持零拷贝 mmap 极速加载
        noCompress += listOf("tflite")
    }

    packaging {
        jniLibs {
            // 压缩 .so（如 ML Kit / TFLite），APK 可显著瘦身，安装时系统自动解压
            useLegacyPackaging = true
        }
    }

    signingConfigs {
        if (enableFixedSigning && resolvedKeystoreFile != null) {
            create("padguardFixed") {
                storeFile = resolvedKeystoreFile
                storePassword = resolvedStorePassword
                keyAlias = System.getenv("PADGUARD_KEY_ALIAS")?.takeIf { it.isNotBlank() } ?: "androiddebugkey"
                keyPassword = resolvedKeyPassword
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            if (enableFixedSigning && resolvedKeystoreFile != null) {
                signingConfig = signingConfigs.getByName("padguardFixed")
            }
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
        debug {
            isDebuggable = true
            if (enableFixedSigning && resolvedKeystoreFile != null) {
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
    // 硬件强生物识别（Class 3 纯硬件指纹 BiometricPrompt，不支持系统锁屏密码回退）
    implementation("androidx.biometric:biometric:1.1.0")
    implementation("com.google.zxing:core:3.5.3")

    // 仅 face 卷积人脸版打包 CameraX + ML Kit 活体检测 + TensorFlow Lite MobileFaceNet；lite 版彻底零引入
    "faceImplementation"("androidx.camera:camera-core:1.3.4")
    "faceImplementation"("androidx.camera:camera-camera2:1.3.4")
    "faceImplementation"("androidx.camera:camera-lifecycle:1.3.4")
    "faceImplementation"("androidx.camera:camera-view:1.3.4")
    "faceImplementation"("com.google.mlkit:face-detection:16.1.6")
    "faceImplementation"("org.tensorflow:tensorflow-lite:2.16.1")

    testImplementation("junit:junit:4.13.2")
}
