# 本地构建与架构说明

本文档面向希望自行编译、审计源码或参与贡献的开发者。

## 1. 环境要求

* **JDK**：17
* **Android SDK**：`compileSdk = 34`，`targetSdk = 34`，`minSdk = 28`
* **构建链**：Gradle 8.7+，锁定 **`Kotlin 1.9.24`** + **`AGP 8.5.2`**
* **ABI**：`arm64-v8a`（压缩 ML Kit `.so`，开启 R8 混淆与资源压缩）

> **Kotlin 1.9.24 语法红线**：请勿使用 Kotlin 2.x 才引入的新语法（例如在 `inline` lambda 内使用 non-local `continue` / `break` 等），确保 CI 稳定通过。

## 2. 本地测试与编译

```bash
# 运行全部 JVM 单元测试与 Debug 编译
gradle --no-daemon testDebugUnitTest assembleDebug
```

如需构建自签名 Release 包，通过环境变量注入本地 keystore（**严禁将 `.keystore` / Token 提交到 Git**）：

```bash
export PADGUARD_KEYSTORE_FILE=/path/to/your.keystore
export PADGUARD_STORE_PASSWORD=your_store_pass
export PADGUARD_KEY_ALIAS=your_alias
export PADGUARD_KEY_PASSWORD=your_key_pass
gradle --no-daemon assembleRelease
```

## 3. 核心模块架构

| 目录 | 核心职责 |
| :--- | :--- |
| `kiosk/` | `KioskController`（Device Owner / LockTaskMode 管控）与 `OemCompatibility`（全品牌动态适配层） |
| `engine/` | `SessionStateMachine`（四维纯函数控时状态机：单次上限、强制冷却、合并窗口、共享池、写作业模式、整机停用锁） |
| `policy/` | `PolicyStore`（设备加密存储配置仓库）、`AppRule`、`SmartAppClassifier` |
| `remote/` | 双通道 E2EE 远程控制（局域网 HTTP `:8765` + mDNS 发现 + 公网 MQTT v2 PBKDF2 15 万轮 + 电脑反向扫码协议） |
| `security/` | 离线人脸特征（ML Kit + CameraX）、离线 6 位 TOTP、安全问题、防爆破锁定、双音量键 5 秒逃生与崩溃熔断 |
| `service/` | `UsageMonitorService`（前台守护监控）、`GuardAccessibilityService`（轻量拦截与内置边缘手势）、`MediaControlNotificationListener` |
| `updater/` | `SilentApkUpdater`（Device Owner 静默 OTA 升级与 SHA-256 校验） |
| `web/remote/` | 零外部 CDN 依赖的在线多设备远程控制台单文件源码 |
| `docs/` & `scripts/build_pages.py` | 官网门户与文档中心单一数据源，CI 自动构建发布到 GitLab Pages |

## 4. 文档中心本地预览

文档站构建器仅依赖 **Python 3 标准库**（零 npm 依赖，1 秒构建完成）：

```bash
python3 scripts/build_pages.py
python3 -m http.server 8080 -d public
```

打开 `http://localhost:8080/` 即可本地预览官网首页、文档中心与 `/remote/` 控制台。
