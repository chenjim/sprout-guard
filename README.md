<div align="center">
  <img src="docs/public/logo.svg" width="84" height="84" alt="青芽守护 SproutGuard" />
  <h1>青芽守护 · SproutGuard</h1>
  <p><strong>把闲置 Android 手机与平板，变成体验媲美 iPadOS 的孩子专属专注成长设备</strong></p>
  <p>免 Root · Device Owner 硬件防退出 · 四维精准控时与冷却 · 双通道 E2EE 远程控制</p>

  <p>
    <a href="https://altjz.gitlab.io/sprout-guard/"><strong>📦 官网与最新版下载</strong></a> ·
    <a href="https://altjz.gitlab.io/sprout-guard/guide/install-with-ai/"><strong>🤖 AI 一键装机</strong></a> ·
    <a href="https://altjz.gitlab.io/sprout-guard/remote/"><strong>📡 在线远程控制台</strong></a> ·
    <a href="https://altjz.gitlab.io/sprout-guard/reference/changelog/"><strong>📝 更新日志</strong></a>
  </p>

  <p>
    <img src="https://img.shields.io/badge/Android-9%20~%2016-34C759?style=flat-square" alt="Android 9-16" />
    <img src="https://img.shields.io/badge/Arch-arm64--v8a-007AFF?style=flat-square" alt="arm64-v8a" />
    <img src="https://img.shields.io/badge/Kotlin-1.9.24-5856D6?style=flat-square" alt="Kotlin 1.9.24" />
  </p>
</div>

---

## 为什么做青芽守护？

系统自带的“未成年人模式”通常只有粗糙的每日总时长，很难解决**“看 15 分钟必须休息 25 分钟”**、**“退回桌面重开清零计时”**、**“听歌不断线但不准在前台刷评论”**以及**“平板用完偷换旧手机”**这些真实家庭场景。

**青芽守护 (SproutGuard)** 基于 Android 官方企业级 **Device Owner + LockTaskMode**（免 Root、不改系统），同时提供轻量辅助模式供先体验后锁定。

## 核心亮点

* **四维精准控时**：极简 4 选 1 分类时长（支持工作日禁止）、单次上限 + 强制冷却、防切桌面刷零合并窗口、跨分类共享池、一键「写作业模式」与「整机停用锁」。
* **贴近家庭细节**：QQ 音乐等后台播歌软拦截 + 桌面迷你播控；打印类工具分享白名单桌面隐藏；多家长离线人脸解锁与 6 位 TOTP 离线口令。
* **极简统一远程控制（E2EE）**：1 个开关 + 1 次扫码即可家里 Wi-Fi / 出门 4G·5G 一键互切，支持电脑浏览器反向扫码登录、多设备互斥停用防串机，零自建服务器。
* **安全与永不卡死逃生**：任意界面同时长按「音量上 + 音量下」5 秒直达独立急救页；App 内随时一键解除管控并卸载。

## 3 步快速开始

1. **下载安装包**：前往 [官方下载门户](https://altjz.gitlab.io/sprout-guard/) 获取最新正式签名 APK（支持扫码直装）。
2. **完成权限激活**：
   * 不会命令行？查看 [AI 助手（WorkBuddy 等）1 分钟全自动装机指南](https://altjz.gitlab.io/sprout-guard/guide/install-with-ai/)；
   * 熟悉开发者工具？查看 [手动 ADB 与一键脚本指南](https://altjz.gitlab.io/sprout-guard/guide/install-manual/)。
3. **日常配置与远程看护**：查看 [首次配置必做清单](https://altjz.gitlab.io/sprout-guard/guide/first-setup/) 与 [远程控制与安全指南](https://altjz.gitlab.io/sprout-guard/features/remote-control/)。

## 真机实测状态

| 设备与系统 | 实测状态 | 说明 |
| :--- | :--- | :--- |
| **小米平板 5（HyperOS 1）** | ✅ 已实测通过 | 主力验证机型，支持内置无障碍边缘手势 |
| **小米 MIX 2S（MIUI 12+）** | ✅ 已实测通过 | 手机竖屏自适应（需 Android 9+）；MIUI 12+ 需先登录小米账号开安全调试再退账号 |
| **小米平板 7 Pro（HyperOS 4）** | ⏳ 待实测 | 已有设备，计划验证 |
| **其他 Android 9+ 品牌** | 🧪 理论兼容（未实测） | 底层已做跨品牌解耦但尚未真机测试，欢迎反馈 |

> 完整兼容细节、MIUI 12+ 开关顺序及高频排障，请查阅文档中心：[设备兼容](https://altjz.gitlab.io/sprout-guard/reference/devices/) · [常见问题 FAQ](https://altjz.gitlab.io/sprout-guard/reference/faq/)。

## 参与开发

环境要求：JDK 17、Android SDK 34、Gradle 8.7+（`Kotlin 1.9.24` + `AGP 8.5.2`）。完整本地编译、签名校验与架构说明见 [开发者构建指南](https://altjz.gitlab.io/sprout-guard/dev/build/)。
