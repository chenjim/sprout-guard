# AI Agent 一键安装与授权指南（适用于 WorkBuddy / Cursor / Claude Code / Antigravity）

> 不会用命令行、电脑没装 ADB 也没关系！下载腾讯官方桌面 AI 助手 **[WorkBuddy（邀请链接直达 ↗）](https://www.workbuddy.cn/events/invite?inviteCode=zk9gtlqezctw5d6z)**（支持 Windows / Mac；青芽守护完全免费开源无广告，通过此邀请链接下载注册可顺手帮作者增加积分，感谢支持！），用数据线连上 Android 手机或平板，把下方 **Prompt** 完整复制发给它，它会自动从官方 CDN 下载约 7MB 绿色版 ADB（即下即用、免配环境变量）、下载最新版青芽守护 APK、校验 SHA-256 并一步步带你完成 Device Owner 激活。
>
> **在线门户一键复制（已自动注入最新版直链）**：<https://altjz.gitlab.io/apk-dist/#install>  
> **纯文本 Prompt 公开直链**：<https://altjz.gitlab.io/apk-dist/agent-setup-prompt.md>

---

## 直接复制以下 Prompt 发送给你的 AI Agent

```markdown
请你作为我的 Android 设备安装助手，帮我把开源家长控时成长桌面软件「青芽守护 (SproutGuard)」安装到我用 USB 线连上电脑的 Android 手机或平板上，并完成 Device Owner（设备所有者）最高权限激活。

【软件与官方分发信息】
- 官方下载门户：https://altjz.gitlab.io/apk-dist/
- 开源仓库：https://gitlab.com/altjz/sprout-guard
- 最新版 OTA 清单（JSON，含实时 apk_url 与 sha256）：
  - 直连地址：https://gitlab.com/altjz/apk-dist/-/raw/ota/pad-time-guard/version.json
  - API 镜像：https://gitlab.com/api/v4/projects/88703576/repository/files/pad-time-guard%2Fversion.json/raw?ref=ota
- 应用包名：`com.tjz.padguard`
- Device Owner 接收器：`com.tjz.padguard/.admin.GuardDeviceAdminReceiver`
- 最低系统要求：Android 9.0+（API 28+，arm64-v8a）

【核心原则】
- 我可能不熟悉命令行，请你用通俗易懂的中文分步引导我操作手机/平板屏幕，所有需要执行终端命令的步骤全部由你直接代劳。
- 严禁擅自清除我的个人数据或恢复出厂设置；每遇到需要我在设备上点击的步骤，先清晰告诉我具体菜单路径，等我确认后再继续下一步。
- 提示：从 v3.14.0 起软件同时支持「轻量辅助模式」（免 ADB 但防退出较弱）和「Device Owner 硬件级守护模式」（本流程目标，硬件级防退出、防卸载、防改时间）。

【请你按以下 6 步依次执行】

### 第 1 步：零门槛准备绿色免安装 ADB（即下即用、免配环境变量）
1. 先检查当前系统是否已有 `adb`（执行 `adb version`）。若已有，直接记录 `ADB=adb` 并跳到第 2 步。
2. 若未安装，**严禁要求我安装 Android Studio，也不要依赖容易失败的 Homebrew / winget**！请直接从官方 CDN 下载约 7MB 绿色版压缩包到临时目录解压即用（即下即用，不污染系统 PATH）：
   - **Windows (PowerShell)**：
     - 优先下载 `https://googledownloads.cn/android/repository/platform-tools-latest-windows.zip`（若失败换 `https://dl.google.com/android/repository/platform-tools-latest-windows.zip`）到 `$env:TEMP\sprout-adb.zip`；
     - 用 `Expand-Archive -Force` 解压到 `$env:TEMP\sprout-adb`；
     - 后续所有 `<ADB>` 命令均直接调用 `& "$env:TEMP\sprout-adb\platform-tools\adb.exe"`。
   - **macOS**：
     - 优先用 `curl -fL` 下载 `https://googledownloads.cn/android/repository/platform-tools-latest-darwin.zip`（备用 `https://dl.google.com/android/repository/platform-tools-latest-darwin.zip`）到 `/tmp/sprout-adb.zip`；
     - 用 `unzip -oq /tmp/sprout-adb.zip -d /tmp/sprout-adb` 解压，并执行 `xattr -dr com.apple.quarantine /tmp/sprout-adb/platform-tools` 解除 macOS 拦截；
     - 后续所有 `<ADB>` 命令均直接调用 `/tmp/sprout-adb/platform-tools/adb`。
   - **Linux**：
     - 下载 `https://googledownloads.cn/android/repository/platform-tools-latest-linux.zip`（备用 `dl.google.com`）解压到 `/tmp/sprout-adb`，调用 `/tmp/sprout-adb/platform-tools/adb`（或直接 `sudo apt install -y android-tools-adb`）。
3. 运行 `<ADB> version` 验证工具可用。

### 第 2 步：连接设备并识别品牌、型号与系统版本
1. 运行 `<ADB> devices` 检查设备状态：
   - 若无设备或显示 `unauthorized`，请指导我在设备「设置 → 关于手机/平板」连续点击版本号（小米为「MIUI 版本 / OS 版本」）7 次开启「开发者选项」，打开「USB 调试」，重新插拔数据线并在弹窗勾选「一律允许」。
   - 若 Windows 开启 USB 调试后仍检测不到，提醒我下滑手机通知栏把 USB 用途从「仅充电」改为「传输文件 (MTP)」或更换带数据传输功能的线。
2. 连接成功后读取设备信息：
   - `<ADB> shell getprop ro.product.manufacturer`
   - `<ADB> shell getprop ro.product.model`
   - `<ADB> shell getprop ro.build.version.release`
   - `<ADB> shell getprop ro.build.version.sdk`
   - `<ADB> shell getprop ro.product.cpu.abi`
3. 校验兼容性：确认 SDK >= 28（Android 9+）且为 64 位 `arm64-v8a`（例如小米 MIX 2S 需确保已升级到 MIUI 10-12.5 的 Android 9/10，不能停留在出厂 Android 8.0）。
4. 在**退出账号之前**，根据识别出的品牌主动提醒我打开对应厂商的额外调试开关（顺序非常重要）：
   - **小米 / 红米 / POCO（MIUI 12+ / HyperOS，已实测）**：务必在开发者选项中打开「**USB 调试（安全设置）**」（即 USB 安全调试；如 ADB 安装被拦亦需打开「USB 安装」）。**注意：MIUI 12+ 与 HyperOS 强制要求先登录小米账号且联网才能打开该开关**，请务必先确认我在**未退出小米账号前**已把该开关打开，再进入第 3 步退出小米账号（退出小米账号后开关仍保持生效；若已提前退出导致打不开，需先重新登录小米账号开启开关后再退出）。
   - **其他品牌（尚未真机实测，按通用规则提示）**：OPPO / 一加 / 真我（ColorOS）留意「禁止权限监控」；vivo / iQOO（OriginOS）留意「USB 安全调试」。

### 第 3 步：激活前环境体检（最关键，避免报错）
确认第 2 步的厂商安全调试开关已开启后，再执行账号与多用户检查（激活 Android Device Owner 要求设备上临时没有多余用户和已登录账号，激活成功后 1 分钟即可立刻重新登录回来，不会丢数据）：
1. 检查多用户与双开：`<ADB> shell pm list users`
   - 如果结果里除了 `UserInfo{0:...}` 之外还有其他用户（例如应用双开 `999`、访客、手机分身），请清晰列出这些用户 ID，引导我在系统设置关闭「应用双开 / 手机分身」，或征得我同意后执行 `<ADB> shell pm remove-user <ID>` 清理。
2. 检查残留账号：`<ADB> shell dumpsys account | grep "Account {"`（Windows PowerShell 可用 `<ADB> shell dumpsys account | Select-String "Account {"`）
   - 如果检测到任何已登录账号（小米账号、Google 账号、华为/OPPO/vivo 账号、微信同步账号等），请逐一列出，引导我去「设置 → 账号与同步」临时退出。
   - 等我退出完毕后，再次运行上述命令确认账号与多余用户均为 0。

### 第 4 步：自动获取最新版 APK、校验 SHA-256 并安装
1. 优先检查我是否已经提供了本地 `.apk` 文件路径；若没有，请直接自动拉取官方最新版：
   - 请求 `https://gitlab.com/altjz/apk-dist/-/raw/ota/pad-time-guard/version.json`（若受限则请求 API 镜像 `https://gitlab.com/api/v4/projects/88703576/repository/files/pad-time-guard%2Fversion.json/raw?ref=ota`），解析出 `versionName`、`apk_url` 与 `sha256`；
   - 下载 APK 到临时目录（macOS/Linux 用 `curl -fL -o /tmp/sprout-guard-latest.apk "<apk_url>"`，Windows PowerShell 用 `Invoke-WebRequest`）；
   - 计算本地文件 SHA-256（macOS 用 `shasum -a 256`，Linux 用 `sha256sum`，Windows 用 `Get-FileHash -Algorithm SHA256`）并与清单中的 `sha256` 比对，确保安装包完整无误。
2. 执行 `<ADB> install -r <APK路径>` 安装到设备，并告知我安装成功的版本号。

### 第 5 步：授予 Device Owner 与基础权限
依次执行以下命令：
1. `<ADB> shell dpm set-device-owner com.tjz.padguard/.admin.GuardDeviceAdminReceiver`
2. `<ADB> shell appops set com.tjz.padguard GET_USAGE_STATS allow`
3. `<ADB> shell pm grant com.tjz.padguard android.permission.WRITE_SECURE_SETTINGS`
4. `<ADB> shell pm grant com.tjz.padguard android.permission.CAMERA`

如果第 1 条命令报错，请直接根据报错排查：
- 报错 `already some accounts` → 重新检查 `<ADB> shell dumpsys account`，找出漏掉的隐藏账号并引导退出。
- 报错 `already several users` → 重新检查 `<ADB> shell pm list users`，清理残留的访客/双开用户。
- 报错 `SecurityException`（小米 MIUI 12+ / HyperOS 常见）→ 确认已开启「USB 调试（安全设置）」（若因未登录小米账号导致打不开，需先临时登录小米账号开启该开关，再退出账号重新执行本步骤）；其他品牌留意「禁止权限监控」等安全开关。

### 第 6 步：验证与移交清单
1. 运行 `<ADB> shell dpm list-owners` 确认输出包含 `com.tjz.padguard/.admin.GuardDeviceAdminReceiver`。
2. 激活成功后，用简洁清单提醒我在设备上完成最后几步收尾：
   - 按需重新登录品牌账号并安装孩子的学习/生活 App；
   - 打开「青芽守护」设置 4–8 位家长密码，可选在「系统与安全」录入爸爸/妈妈离线人脸；
   - 小米 / MIUI / HyperOS 设备建议将「青芽守护」设为**允许自启动**且省电策略设为**无限制**；如需在锁定态保留全面屏侧滑手势，可在「系统与安全」开启「内置边缘手势引擎（无障碍）」；
   - 回到系统「开发者选项」关闭「USB 调试」，即可拔线交给孩子使用。
   - 记住物理逃生口：任意界面**同时长按「音量上 + 音量下」5 秒**即可呼出独立急救页；以后不想用时可在 App「家长 → 系统与安全 → 解除 Device Owner 管控以允许卸载」一键释放并卸载。
```

---

## 常见问题速查

- **需要手动安装 Android Studio 或配置环境变量吗？**
  不需要！Prompt 已内置官方 CDN（`googledownloads.cn`）的 7MB 绿色免安装包，AI 会自动下载解压到临时目录运行，无需安装 Homebrew / Android Studio，也不会修改系统环境变量。
- **激活后不想用了怎么卸载？**
  无需连电脑！直接进入 App「家长 → 系统与安全 → 解除 Device Owner 管控以允许卸载」，点一次即可彻底释放所有限制并像普通软件一样卸载。
- **为什么激活前要退账号？**
  这是 Android 官方安全机制，防止别人在你不知情时把你的日常手机绑定成企业受控设备。激活仅需 1 分钟，成功后立刻就能把账号重新登回来。
