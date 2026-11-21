# 青芽守护 (SproutGuard) — 开源 Android 手机 & 平板专注成长桌面

> **免 Root · Device Owner 硬件级防退出 · Apple iPadOS/iOS 极简美学 · 手机/平板双端自适应 · 小米真机实测验证**
>
> **官方下载门户（自动同步最新构建 + 扫码安装）**：[https://altjz.gitlab.io/apk-dist/](https://altjz.gitlab.io/apk-dist/)（本地备份源码见 [`docs/portal/index.html`](docs/portal/index.html)）  
> **在线远程家长控制台（公开免登录 · 扫码多设备 E2EE 远程控制）**：[https://altjz.gitlab.io/apk-dist/remote/](https://altjz.gitlab.io/apk-dist/remote/)（详细配置与国内直连方案见 [`docs/REMOTE_CONTROL.md`](docs/REMOTE_CONTROL.md)）  
> **固定 OTA 更新清单 (`version.json`)**：`https://gitlab.com/altjz/apk-dist/-/raw/ota/pad-time-guard/version.json`  
> **历史版本 Package Registry**：[查看所有构建包](https://gitlab.com/altjz/apk-dist/-/packages)

[![Android](https://img.shields.io/badge/Android-9%20~%2016-34C759)](#设备兼容性与实测状态)
[![Kotlin](https://img.shields.io/badge/Kotlin-1.9.24-007AFF)](#本地构建)

## 快速下载与远程入口

* **在线下载门户（推荐，自动同步最新 CI 产物 + 扫码直装 + 历史版本）**：
  👉 **<https://altjz.gitlab.io/apk-dist/>**
* **在线远程家长控制台（公开免登录，支持多设备扫码控制）**：
  👉 **<https://altjz.gitlab.io/apk-dist/remote/>**（详细使用与自托管/国内直连说明见 [`docs/REMOTE_CONTROL.md`](docs/REMOTE_CONTROL.md)）
* **OTA 自动更新清单（固定地址，永远指向最新一版）**：
  `https://gitlab.com/altjz/apk-dist/-/raw/ota/pad-time-guard/version.json`
* **GitLab 包仓库直达**：
  <https://gitlab.com/altjz/apk-dist/-/packages>

## 为什么做这个项目？

原生手机/平板的“未成年人模式”通常只有粗糙的“每日总时长”，无法做到**“看 15 分钟必须休息 25 分钟”**、**“防止切回桌面立刻清零重新刷”**、**“听歌后台不断线但前台不准狂刷评论”**。

**青芽守护 (SproutGuard)** 通过 Android 官方企业级 **Device Owner + LockTaskMode**（无需 Root、不改系统），把任意一台闲置或专用的 Android 手机 / 平板变成体验媲美 Apple iPadOS 的孩子专属专注设备。

---

## 核心特性

1. **手机 & 平板双端自适应（Apple 极简美学）**
   - **平板大屏（`sw600dp+`）**：iPadOS 风格单行顶栏（左侧自然集成时钟、日期星期、情景、Wi-Fi 与电池电量，隐藏原生状态栏）、居中分段分类胶囊、4 列分组白卡、右侧分栏家长设置台。
   - **手机竖屏（`< sw600dp`）**：iOS 风格紧凑双行顶栏、2 列自适应分组白卡、顶部横向胶囊导航家长设置页，横竖屏旋转自动适配。
2. **四维精准控时引擎**
   - **单次上限 + 强制冷却绑定**：如娱乐单次 15 分钟后强制冷却 25 分钟；支持按分类共享计时（防换个娱乐 App 继续刷）或单应用独立计时。
   - **防“切桌面刷零”合并窗口**：默认 5 分钟内重新点开继续累扣同一会话剩余时间。
   - **多情景切换 + 全设备睡眠保护 + 单应用专注**：工作日/周末自动切换，一键临时切「节假日居家 / 出行旅游」不破坏原计划；支持网课期间锁定仅允许使用 1 个软件。
3. **贴近真实家庭场景的细节能力**
   - **音乐听书软拦截 + 桌面实时歌名播控**：新增「音乐听书」独立分类，勾选「允许后台播放」后，QQ 音乐等前台刷满 10 分钟会踢回桌面但**绝不掐断后台播歌**；儿童桌面自动浮现迷你播控胶囊，实时显示歌名与歌手，免进前台即可上一曲/暂停/下一曲。
   - **后台/分享白名单（桌面隐藏）**：针对佳能打印等工具类软件，支持允许其他学习 App 分享调用，但不在儿童桌面显示图标。
   - **多家长离线人脸解锁 + 离线 6 位 TOTP 口令**：支持录入爸爸、妈妈等多位家长离线特征向量（带眨眼活体防照片，不传云端）；人在外地可用 `tools/parent_totp_keygen.html` 生成 6 位离线口令临时放行或切换情景。
   - **LockTask 内置边缘手势（小米/HyperOS 专项救星）**：针对澎湃 OS 第三方桌面禁用全面屏手势的痛点，内置无障碍边缘手势引擎（左右侧滑返回 + 底部上滑回儿童桌面），无障碍掉线自动回退底部安全两键防卡死。
   - **三重加固 + 永不卡死逃生舱（面向高阶防破解）**：
     - 可选开启 **「极致防破解模式」**（锁定态禁用 USB 调试、USB 传文件与 U 盘挂载，临时解锁/永久解开时自动放开）；
     - 家长密码连错 5 次自动锁定 60 秒防爆破；
     - **物理逃生口**：任意界面**同时长按「音量上 + 音量下」5 秒**，直接呼出零依赖独立急救页，输入家长密码即可紧急恢复系统桌面并临时开放 ADB；
     - **崩溃自动熔断与日志收集**：30 秒内连续致命崩溃 3 次自动熔断切入独立急救页（绝不死循环变砖），并持久化记录最近 30 条崩溃堆栈供家长一键复制排查。
   - **双通道端到端加密远程控制 + 扫码多设备防串机**（详见 [`docs/REMOTE_CONTROL.md`](docs/REMOTE_CONTROL.md)）：
     - **公网公开在线控制台**：[https://altjz.gitlab.io/apk-dist/remote/](https://altjz.gitlab.io/apk-dist/remote/)（免登录直达；主仓库 Pages `https://altjz.gitlab.io/sprout-guard/` 将 Pages 权限改为 Everyone 后同样免登录），支持手机相机扫二维码添加多台设备（平板 + 手机），自动识别平板版本号，支持 **「一键写作业模式（仅留学习）」**、**「一键整机停用锁（含学习全锁 · 仅留家长亲情号与 SOS）」** 及 **「仅启用当前设备（其余设备一键整机停用）」**。
     - **局域网 / Tailscale 直连 + mDNS 自动发现**：内置 `:8765` E2EE HTTP 控制台，支持扫码直连及 `_sproutguard._tcp.` 同 Wi-Fi 自动发现附近其他青芽设备。
   - **6 位 PIN 自动解锁 + 自定义字符密码 + 安全问题找回**：支持 6 位纯数字 PIN（输满自动解锁）或自定义字符密码，首次/修改强制二次确认；内置 6 道成人私密安全问题用于忘记密码找回，开启「极致防破解（无后门模式）」前强制要求先设安全问题。
   - **一键静默 OTA 升级（带实时下载进度条、升级前自动备份配置到下载目录）** & **随时一键解除管控允许卸载**。

---

## 设备兼容性与实测状态

底层已通过 `OemCompatibility` 适配层做跨品牌通用解耦（动态识别系统桌面、权限弹窗与输入法，无小米硬编码依赖），但**目前仅在小米设备上完成了真机实测**，其余品牌尚待社区验证：

| 品牌 / 机型与系统 | 实测状态 | 激活与使用说明 |
| :--- | :--- | :--- |
| **小米平板 5（HyperOS 1）** | ✅ 已实测通过 | 主力平板验证机型；须**先登录小米账号且联网**开启开发者选项中的「USB 调试（安全设置）」，再临时退出小米账号并关闭应用双开后激活；锁定态可开启内置无障碍边缘手势恢复侧滑返回 |
| **小米 MIX 2S（MIUI 12+）** | ✅ 已实测通过 | 手机端竖屏自适应验证机型（需 Android 9+）；MIUI 12+ 同样须**先登录小米账号**才能打开「USB 调试（安全设置）」（即 USB 安全调试），开启后再临时退出小米账号完成激活 |
| **小米平板 7 Pro（HyperOS 4）** | ⏳ 待实测 | 已有设备，尚未进行真机实测验证 |
| **其他品牌（联想 ZUI / 三星 One UI / OPPO ColorOS / vivo OriginOS / 原生 Android）** | 🧪 理论兼容（未实测） | 理论上支持 Android 9+（`arm64-v8a`）标准 Device Owner 激活，但**目前均未进行真机测试**，欢迎测试后提 Issue 反馈 |

---

## 快速安装与授权（2 种方式）

### 方式一：AI Agent 低门槛一键代办（最推荐，适合非技术家长）

如果电脑还没有桌面 AI 助手，可先免费安装腾讯官方 **[WorkBuddy（邀请链接直达 ↗）](https://www.workbuddy.cn/events/invite?inviteCode=zk9gtlqezctw5d6z)**（支持 Windows / Mac；本项目完全免费开源无广告，通过此邀请链接注册可顺手帮作者增加一点积分，感谢支持！），或使用 Cursor / Claude Code / Antigravity：
1. 用数据线把手机/平板连上电脑；
2. 打开在线门户 [一键复制 Prompt](https://altjz.gitlab.io/apk-dist/#install)（或 [`docs/AGENT_SETUP_PROMPT.md`](docs/AGENT_SETUP_PROMPT.md)）发给 Agent；
3. Agent 会自动从官方 CDN 下载约 7MB 绿色版 `adb`（无需安装 Homebrew / Android Studio）、自动识别设备品牌、手把手引导你打开对应开关并完成安装与 Device Owner 授权。

### 方式二：命令行一键脚本

```bash
chmod +x scripts/activate_device_owner.sh
./scripts/activate_device_owner.sh path/to/pad-time-guard.apk
```

终端提示 `✅ 激活成功！` 后，打开设备上的「青芽守护」设好家长密码、按需录入家长人脸，关闭「USB 调试」即可移交使用。

---

## 本地构建

环境要求：JDK 17、Android SDK 34、Gradle 8.7+（项目锁定 `Kotlin 1.9.24` + `AGP 8.5.2`）。

```bash
gradle --no-daemon testDebugUnitTest assembleDebug
```

如需构建自签名 Release 包，通过环境变量注入本地 keystore（切勿将 keystore 提交到 Git）：
```bash
export PADGUARD_KEYSTORE_FILE=/path/to/your.keystore
export PADGUARD_STORE_PASSWORD=your_store_pass
export PADGUARD_KEY_ALIAS=your_alias
export PADGUARD_KEY_PASSWORD=your_key_pass
gradle --no-daemon assembleRelease
```

详细演进计划与开发规范见 [`docs/ROADMAP.md`](docs/ROADMAP.md) 与 [`AGENTS.md`](AGENTS.md)。
