# AGENTS.md — 青芽守护 SproutGuard (PadTimeGuard)

## 1. 项目概览
- **仓库地址**：`https://gitlab.com/altjz/sprout-guard.git`
- **包名与环境**：`com.tjz.padguard`，`minSdk = 28`，`targetSdk = 34`，`compileSdk = 34`，**Kotlin `1.9.24` + AGP `8.5.2` + JVM 17**
  - **Kotlin 1.9.24 语法红线**：严禁使用 Kotlin 2.x 才引入的新语法（例如在 `inline` lambda 如 `ifBlank { ... }` / `let { ... }` 中写 non-local `continue` / `break`、guard conditions、multi-dollar interpolation 等）；循环跳过必须用常规 `if (...) continue`。
  - **版本号红线**：严禁未经用户明确指令擅自升级大版本号（始终保持 `3.x` 并单调递增 `versionCode`）。
- **目标设备**：Android 手机（`< sw600dp`）& 平板（`sw600dp`）双端自适应（兼容 Android 9–16，支持小米 HyperOS/MIUI、联想 ZUI、三星 One UI 及原生 Android；手机端 UI 改动严禁破坏平板布局）。
- **核心架构**：
  - `Device Owner` + `LockTaskMode` + 锁屏通知管控（`KioskController.kt`、`KioskEnforcementPolicy`、`EssentialPackagePolicy.kt`、`GuardDeviceAdminReceiver.kt`）
  - 四维控时与防绕过引擎（`SessionStateMachine.kt`、`ForegroundPackageTracker.kt`、`RuntimeStateHardening.kt`、`UsageMonitorService.kt`、`PolicyStore.kt`）
  - 家长授权会话与高危 Step-Up 二次验证（`ParentAuthSessionManager.kt`、`ParentSessionGuard.kt`、`FaceLivenessVerifier.kt`）
  - 家长管理台与受控桌面（`ParentDashboardActivity.kt`、`KidsLauncherActivity.kt`、`QuickPolicyDialogs.kt`）
  - 离线 6 位 TOTP 远程口令（`TotpExtensionVerifier.kt`、`TotpWebExporter.kt`）
  - 双通道 E2EE Protocol v2 远程控制台（`LanRemoteCrypto.kt`、`LanRemoteServer.kt`、`MqttRemoteClient.kt`、`MqttRemoteWebExporter.kt`、`VerifiedTlsSocketFactory.kt`、`web/remote/index.html`）
  - 腾讯官方双通道微信通知与遥控（`WeChatOfficialPushClient.kt`、`WeChatIlinkBotClient.kt`）
  - 静默自更新引擎（`SilentApkUpdater.kt`、`SilentInstallResultReceiver.kt`）

## 2. 本地与 CI 构建及强制验证门禁
- **本地与 Runner 工具链**：JDK 17 + Android SDK (API 34) + Gradle 8.7+ + Python 3 + Node.js（用于跨语言加密互通校验）。
- **GitLab CI Runner**：项目级自托管 Runner `home-runner-sprout-time`（tag: `home`），只读工具链位于 `/srv/sites/android-toolchain/{jdk17,sdk,gradle}`。
  - **非 `main` 分支 / MR 流水线（`branch-verify`）**：跑 `--rerun` 单元测试 + Kotlin 编译 + 文档站构建 + `verify_security_gates.py --require-node`。所有代码变更必须先走特性分支通过 `branch-verify`，再合并入 `main`。
  - **`main` / Tag 流水线（`test-build-publish` + `pages`）**：单 Job 完成单测 + 安全门禁 + R8 Release 签名打包 + 证书指纹强校验 + 自动发布 OTA，切勿拆分或破坏。
- **提交前必跑命令**：
  ```bash
  gradle --no-daemon testDebugUnitTest --rerun compileDebugKotlin
  python3 scripts/build_pages.py --out /tmp/sprout-pages-verify
  python3 scripts/verify_security_gates.py --require-node /tmp/sprout-pages-verify
  ```

## 3. 静默自动更新（OTA）与签名红线
1. **凭证绝不入 Git（红线）**：严禁将 `.keystore` / `.jks` / 私钥 / Token / 明文密码提交到 Git。签名密钥按优先级从外部注入：`PADGUARD_KEYSTORE_B64` / `PADGUARD_KEYSTORE_FILE` → `/srv/sites/padguard-signing/pc-debug.keystore` → `~/.padguard-key/pc-debug.keystore`；编译期内置第三方/微信凭据必须经 XOR + 位置盐混淆，消除 APK 字符串池明文。
2. **签名与版本强校验**：官方发布证书 SHA-256 固定为 `8813d6cac38b80ef359b1a69c3300256410cbf45bced2d922d67b28016eef171`。修改 `app/build.gradle.kts` 必须保留 `padguardFixed` 签名块、`abiFilters("arm64-v8a")` 与 R8 规则。
3. **OTA 纵深防御**：全重定向链路强制 HTTPS、校验清单与 APK 下载源同源或受信任域名白名单、5 分钟下载总墙钟硬超时、64 位 SHA-256 强校验、以及下载包解析出的 `versionCode` / 签名证书与清单和本机严格一致。
4. **Device Owner 保护**：严禁在自动化测试或任意远程通道触发 `clearDeviceOwnerApp`。

## 4. 强制审计规范一：远程控制与外部通信安全审计清单（Remote Security Audit Gate）
**硬性规定：凡涉及远程控制（局域网 HTTP、公网 MQTT、反向扫码、离线口令、微信官方测试号推送、微信 iLink Bot、在线控制台 `web/remote/index.html`）的设计或代码修改，在编写代码前与提交前必须逐条完成安全审查，杜绝任何密钥泄露、越权与注入漏洞：**

1. **Split-Secret 与零长期密钥落盘**：
   - 公开配对链接（`#cfg=`）、二维码静态 URL 及任何外发通知链接中，**严禁写入** `sessionKey`、`e2eeKeyHex`、`remotePassphrase`、`grantKey` 或家长 PIN/哈希。
   - 在线控制台派生密钥与反向扫码签发的短期授权（`PairedRemoteGrant`，最长 7 天且支持单点撤销）**仅允许驻留当前标签页 `sessionStorage`**；写入 `localStorage` 前必须经 `sanitizeCfgForPersistentStorage` 剥离全部敏感字段。
2. **外部通知与 URL 参数零信任原则**：
   - 经过微信公众平台（`api.weixin.qq.com`）、iLink 或浏览器地址栏的 URL 一律视为不可信公开信道：`WeChatOfficialPushClient.sanitizeConsoleUrl` 必须剥离未受信 `#fragment` 与 `?query`，并将站点根路径（`/` 或 `/sprout-guard`）自动归一至 `/remote/` 防止误跳官网且杜绝主控密钥或本机包名外泄。
   - 严禁前端仅凭未认证的 URL Query/Hash 参数直接渲染“孩子申请某应用，一键放行”等诱导性审批界面（防止参数伪造把游戏伪装成学习应用诱骗家长点击）。微信加时申请必须在设备端生成绑定 15 分钟有效期的权威 `requestId` 与单单独立 256-bit 一次性 `approvalKeyHex`（`WxQuickApprovalTicket`，URL 绝不含应用包名/名称与长期密钥，服务端 `MqttRemoteClient` 强制限制该票据仅能查询或原子消费对应 `requestId`），前端仅在通过 Protocol v2 `s2c` 验签拿到设备端真实应用信息后才渲染家长控时审批卡，并在点击同意/拒绝后立即作废防重放叠加。
3. **Protocol v2 端到端加密与防重放/防反射**：
   - 远程指令与回执必须统一采用 Protocol v2：基于 `HMAC-SHA256` 分离 `c2s` / `s2c` 方向加密子密钥与认证子密钥，完整绑定上下文 `AAD = v2|dir|ctxId|reqId|seq|iv|ct`，使用常量时间比较 `constEq` 验签，并配合 `PolicyStore` 持久化滑动窗口拦截重放包与跨重启重放。
   - 公网 MQTT TLS 连接必须使用 `VerifiedTlsSocketFactory` 强制开启 SNI 与 HTTPS 主机名证书校验；局域网跳转 `lanUrl` 必须通过 `isSafeHttpLanUrl` 严格限制为 RFC1918 私网 / Tailscale `100.64.0.0/10` / `.local` 且端口 `>= 1024`。
4. **远程最小权限隔离（严禁越权）**：
   - 远程通道（`RemoteRpcEngine`、`WeChatIlinkBotClient`）**严禁开放高危操作**：禁止远程切换为 `GuardMode.PERMANENT_UNLOCKED`（永久解控）、禁止解除 Device Owner、禁止修改家长密码/安全问题、禁止清除人脸或关闭无后门防破解模式。
   - 凡接收 `packageName` 的远程指令（如 `grant_bonus`、`set_single_focus`、远程审批加时），**必须服务端强校验**：目标包名不为空、非本应用自身（`context.packageName`）、非系统设置/安装器/权限控制器，且已在 `PolicyStore` 受控白名单中开放（`allowedInLauncher == true`）；整机停用锁（`DeviceFrozen`）生效期间严禁通过低阶加时指令绕过。
5. **抗洪泛 DoS 与通道代际隔离**：
   - 公网 MQTT 采用非阻塞令牌桶限流（每秒上限 + O(1) 环形桶统计异常告警），严禁因未认证恶意报文或伪造 `gid` 断开合法 MQTT 长连接或冻结合法远控授权。
   - 微信 iLink 长轮询与入站消息必须强校验 `configGeneration` 代际、`botToken` 与非空 `boundUserId`，解绑或换绑后立即丢弃在途旧响应；公众平台测试号绑定必须校验关注基线与 `qr_scene_str` 并经家长显式确认。
6. **远控前端静态安全门禁（`verify_security_gates.py` 强检）**：
   - 所有远控 HTML 模板必须包含严格的内联 `Content-Security-Policy`；全面使用 `crypto.getRandomValues`（严禁 `Math.random(`）；全面使用 `createElement` + `textContent` + `addEventListener`（严禁动态 `.innerHTML` 与内联 `onclick=`）。

## 5. 强制审计规范二：四维控时引擎与防绕过计时审计清单（Timing & Enforcement Audit Gate）
**硬性规定：凡涉及控时规则、临时解锁/加时、守护模式切换、前台应用检测或后台服务的修改，必须逐条审查以下计时不变量，严防漏计、多扣、并发覆盖或跨日穿透漏洞，并补充纯 JVM 单元测试：**

1. **全局管控优先级铁律（不可颠倒）**：
   - `SessionStateMachine.evaluateWithOverrides` 必须严格维持以下先后顺序：
     1. **`DeviceFrozen`（整机停用锁）**：绝对最高优先级一票否决（必须在 `ChildFaceRequired`、`SingleAppFocus` 与任何 `bonusGrace` 之前拦截，不随到点或跨日自动解开，仅留亲情号与 SOS 110/120/119）。
     2. **`ChildFaceRequired` / `ChildFaceRenewalRequired` / `ChildAppRestricted`（多孩子身份认领、连续使用到期复核与专属应用禁用）**：开启多孩子模式且已录入孩子人脸时，若无有效 `activeChildId`（如息屏满 15 秒过期）或连续使用满设定时长（默认 20 分钟，严禁被 `<15s` 短息屏重置）触发待复核，或目标应用被当前孩子的 `ChildPolicyOverride` 设为专属禁用，除紧急呼叫与时钟外一律优先拦截（高于 `SingleAppFocus`、不限时与临时加时）；孩子人脸库 `ChildFaceStore` 必须与家长授权库 `ParentFaceStore` 100% 物理隔离，严禁孩子刷脸授予任何家长权限。
     3. **`SingleAppFocus`（单应用专注）**：非专注目标应用一律拦截。
     3. **临时加时豁免（`bonusGrace`）**：仅豁免目标白名单应用的常规时段禁止、睡眠、冷却、日限额、写作业限制与共享总时长池。
     4. **`ScheduleBlocked`（工作日/周末禁止使用）** → **`SleepSchedule`（睡眠时段保护）** → **`Unlimited`（网课零遮拦快速通道）** → **`Cooldown`（强制休息冷却）** → **`DailyQuota`（当日总上限）** → **`AllowedWindows`（独立开放时段）**。
     5. **`HomeworkStudyOnly`（写作业仅留学习）** → **`QuotaPool`（跨分类共享总时长池收口）**。
2. **计时循环永不停摆与单调时钟防抖**：
   - 严禁依赖系统挂钟差值累加使用时长；必须基于单调时钟（`elapsedRealtime`）经 `TickSchedulerState` 防抖（`<850ms` 重复唤醒不重复扣时、抖动结余补偿、Doze 休眠长断层单步封顶 `1s`）。
   - 息屏期间保留 5 秒低频自愈心跳，亮屏、`KidsLauncherActivity.onResume()` 及点击应用卡片时同步唤醒 1 秒高频节拍；轻量辅助模式下持续运行 `checkSystemClockTamper` 检测人为调表（跳变 `>5 分钟` 记审计日志并发微信安全告警）。
3. **多源前台感知与防误计/防刷零**：
   - `ForegroundPackageTracker` 推进 `UsageEvents` 游标仅能到实际观测事件时间戳（保留重叠窗口并在空状态做深度回溯，防御系统事件延迟写库与时钟回拨）。
   - 无障碍窗口变化辅助感知必须严格过滤 Toast、SystemUI、输入法软键盘（IME）、权限弹窗与本应用自身边缘手势悬浮条，既防止把系统浮层误算作退出应用刷零单次计时，也防止误记时长。
   - 非前台切换必须满 `mergeWindowSec` 空闲窗口才允许清零 `currentSessionUsedSec`，杜绝频繁切回桌面刷零单次限时。
4. **并发状态原子合并与先落盘后熔断**：
   - 后台 1 秒 tick 严禁调用整表 `saveStates` 盲写覆盖！必须使用 `snapshotStatesForTick()` + `commitTickStates()`（`RuntimeStateMerger` 结合 `stateResetGeneration` 仅合并变更键，并保护并发写入的临时加时、清零与模拟备份）。
   - 触发单次/日限/总池到点熔断时，必须**先原子落盘最新冷却/耗尽状态，再执行应用挂起与后台拉起拦截页**（使用 `PendingIntent` + `MODE_BACKGROUND_ACTIVITY_START_ALLOWED` 穿透 Android 12–16 BAL 限制）。
5. **临时加时前台净额扣减、耗尽强制冷却与家长门禁密码红线**：
   - 临时加时（当面密码、远控、TOTP、微信审批）必须将放行额度写入 `bonusRemainingSec`，**仅在应用真实处于前台（`isForegroundTick == true && deltaSec > 0`）时扣减**，退回主桌面或息屏必须 100% 冻结不掉秒；单次与叠加总净额硬封顶为 `180 分钟`，跨自然日有效期硬封顶为次日 `00:30`（防止昨日残留豁免击穿凌晨睡眠保护）。
   - 当分类开启 `sharedTimingEnabled`（状态键为 `__cat__:<id>`）时，单应用获批临时加时不得清空同分类冷却时间戳（防止同分类未获批应用搭便车免冷却），且 `UsageMonitorService` 必须同步落盘 `updatedAppBonusState`；一旦临时加时前台净额耗尽（`nextBonusRem == 0`），状态机必须**立即触发强制休息冷却（`InCooldown` + `justTriggeredFuse = true`）或对应日限/睡眠拦截**，严禁无缝掉入下一轮常规单次时长。
   - **双版本生物识别与防偷袭规范（v3.30.3）**：工程拆分为 `lite`（零相机权限/零 CameraX/MLKit/TFLite，`version.json`）与 `face`（内置 MobileFaceNet 192D TFLite 模型，`version-face.json`）两个 Product Flavors。两版均支持 `BiometricPrompt(BIOMETRIC_STRONG)` 纯硬件指纹（严禁加入 `DEVICE_CREDENTIAL`）；`face` 版家长验证强制要求「随机 2 步动作活体（随机左/右转头 + 眨眼）+ MobileFaceNet 192 维深度比对 + 息屏/退后台立即销毁 + 12 秒超时 + 连错 2 次冻结 30 分钟」，且旧版 v2 272 维手写 HOG 特征永久废弃不参与比对。

## 6. UI/UX 与菜单交互基线（80/20 渐进式披露）
- **家长快捷菜单铁律**：受控桌面家长菜单中，**「家长设置」永远固定排在第一位**，严禁下移或在外层机械堆砌零散模式开关。
- **同族交互统一**：守护模式切换与临时解锁等入口统一采用圆角图标卡片（彩色圆底图标 + 简短主标题 + `11.5sp` `ink_muted` 灰色小字说明），桌面端切换模式遵循**「先选目标模式，再验证家长身份」**。
- **渐进式披露瘦身**：全后台保持 20% 高频核心项直观前置，将 80% 低频高阶项统一收纳进 `▸ 高级...` 折叠区，避免冗长括号标题。
