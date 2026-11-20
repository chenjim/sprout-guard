# AGENTS.md — PadTimeGuard (平板专注守护)

## 1. 项目概览
- **工作目录**：`/home/tjz/projects/pad-time-guard`
- **远程仓库**：`https://gitlab.com/tjz-cqw-group/pad-time-guard.git`
- **包名与环境**：`com.tjz.padguard`，`minSdk = 28`，`targetSdk = 34`，`compileSdk = 34`，**Kotlin `1.9.24` + AGP `8.5.2` + JVM 17**
  - **Kotlin 1.9.24 语法红线**：严禁使用 Kotlin 2.x 才引入的新语法（例如在 `inline` lambda 如 `ifBlank { ... }` / `let { ... }` 中写 non-local `continue` / `break`、guard conditions、multi-dollar interpolation 等）；循环跳过必须用常规 `if (...) continue`。
- **目标设备**：小米平板 5（澎湃 OS 1 / Android 13，`2560×1600` 横屏）为主，兼容 Android 9–16
- **核心架构**：
  - `Device Owner` + `LockTaskMode`（`KioskController.kt`、`GuardDeviceAdminReceiver.kt`）
  - 四维控时引擎（`SessionStateMachine.kt`、`UsageMonitorService.kt`、`PolicyStore.kt`）
  - 家长管理台与受控桌面（`ParentDashboardActivity.kt`、`KidsLauncherActivity.kt`）
  - 离线 6 位 TOTP 远程加时（`TotpExtensionVerifier.kt` + `tools/parent_totp_keygen.html`）
  - 静默自更新引擎（`SilentApkUpdater.kt`、`SilentInstallResultReceiver.kt`、`BootAndScreenReceiver.kt`）

## 2. 本地与 CI 构建工具链
- **本机（`jarvis`）工具链**：
  - `JAVA_HOME=/home/tjz/android/jdk17`
  - `ANDROID_HOME=/home/tjz/android/sdk`（或 `/home/tjz/Android/Sdk`）
  - Gradle：`/home/tjz/android/gradle/bin/gradle`
- **GitLab CI Runner**：`home-runner-jarvis-group`（tag: `home`），只读工具链位于 `/srv/sites/android-toolchain/{jdk17,sdk,gradle}`。
  - **`main` / Tag 流水线（`test-build-publish`）**：单 Job 极速完成单测 + R8 Release 签名打包 + 指纹校验 + 自动发布 OTA，切勿拆分或拖慢。
  - **非 `main` 分支 / MR 流水线（`branch-verify`）**：仅跑 `testDebugUnitTest compileDebugKotlin`（不跑 R8、不签名、不发 OTA），无本地 Gradle 的云端 Agent 改代码时建议先推特性分支验证全绿，再合并进 `main` 发布。
- **常用命令**：
  ```bash
  export JAVA_HOME=/home/tjz/android/jdk17 ANDROID_HOME=/home/tjz/android/sdk
  /home/tjz/android/gradle/bin/gradle --no-daemon testDebugUnitTest assembleDebug
  ```

## 3. 静默自动更新（OTA）与签名注意事项
- **触发入口**：平板端「家长管理 → 系统与安全 → 检查更新与自动静默升级设置」，可配置 `version.json` URL 并开启每 12 小时后台静默检测。
- **清单格式（兼容 `tce-app-shell`）**：
  ```json
  {
    "versionCode": 201,
    "versionName": "2.0.1",
    "apk_url": "https://.../pad-time-guard-v2.0.1.apk",
    "sha256": "<64-hex>",
    "size": 1234567,
    "notes": "更新说明"
  }
  ```
- **关键约束**：
  1. **凭证绝不入 Git（红线）**：永远禁止把 `.keystore` / `.jks` / Token / 密码提交到 Git（无论私有或公开仓库）。签名密钥按优先级从外部注入：`PADGUARD_KEYSTORE_B64` / `PADGUARD_KEYSTORE_FILE`（GitLab CI 变量）→ `/srv/sites/padguard-signing/pc-debug.keystore`（Runner 只读目录）→ `~/.padguard-key/pc-debug.keystore`（`jarvis` 本地开发）。
  2. **签名必须一致**：Android 静默覆盖安装要求新旧 APK 签名证书完全相同（当前平板已装版本对应的 PC `debug.keystore` 证书 SHA-256 为 `8813d6cac38b80ef359b1a69c3300256410cbf45bced2d922d67b28016eef171`，源主机 `alexj@192.168.100.146`），且 `versionCode` 必须严格递增。CI 会在发布前用 `apksigner` 强校验指纹一致。
  3. **HTTPS 与零冲突发布**：`AndroidManifest.xml` 默认不允许明文 HTTP；OTA 固定走公开 HTTPS 清单 `https://gitlab.com/altjz/apk-dist/-/raw/ota/pad-time-guard/version.json`（APK 上传到 `altjz/apk-dist` Generic Package Registry，不限 10MB；清单写到非保护分支 `ota`，不碰 `main` 和 Release，避免影响学习小站 `studyshell`）。使用组级 CI 变量 `APKDIST_TOKEN`。修改 `app/build.gradle.kts` 时务必保留外部签名块 `padguardFixed`、`abiFilters("arm64-v8a")` 与 R8 配置，切勿整文件覆盖回旧版本。
  4. **Device Owner 风险**：解除 Device Owner（`clearDeviceOwnerApp`）会导致卸载管控，重新激活需要无多用户/双开且走 ADB `scripts/activate_pad5.sh`，切勿在测试中误触发。
