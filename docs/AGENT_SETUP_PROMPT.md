# AI Agent 一键安装与授权指南（适用于 WorkBuddy / Cursor / Claude Code / Antigravity）

> 不会用命令行也没关系！只要你电脑上装了 **WorkBuddy**（或 Cursor / Claude Code / Antigravity 等支持执行终端命令的 AI Agent），用数据线连上 Android 手机或平板，把下方 **Prompt** 完整复制发给它，它就会一步一步带你自动完成安装和激活。

---

## 直接复制以下 Prompt 发送给你的 AI Agent

```markdown
请你作为我的 Android 设备安装助手，帮我把开源家长控时桌面软件「专注守护 (PadTimeGuard)」安装到我用 USB 线连上电脑的 Android 手机/平板上，并完成 Device Owner（设备所有者）最高权限激活。

【核心原则】
- 我可能不熟悉命令行，请你用通俗易懂的中文分步引导我操作手机/平板屏幕，需要跑命令的步骤全部由你直接在终端执行。
- 严禁擅自清除我的个人数据或恢复出厂设置；每遇到需要我在设备上点击的步骤，先清晰告诉我具体路径，等我确认后再继续下一步。

【请你按以下 6 步依次执行】

### 第 1 步：检查并准备 ADB 工具
1. 检查当前系统（macOS / Windows / Linux）是否已安装 `adb`。
2. 如果未安装，请自动帮我安装 Android Platform Tools（例如 macOS 用 `brew install android-platform-tools`，Windows 用 `winget install Google.PlatformTools`，Linux 用 `sudo apt install -y android-tools-adb`）并验证 `adb version` 可用。

### 第 2 步：连接设备并识别品牌型号
1. 运行 `adb devices` 检查设备状态：
   - 如果没有设备或显示 `unauthorized`，请指导我：在设备「设置 → 关于手机/平板」连续点击版本号 7 次开启「开发者选项」，打开「USB 调试」，重新插拔数据线并在设备弹窗勾选「一律允许」。
2. 连接成功后，读取设备品牌、型号与系统版本：
   - `adb shell getprop ro.product.manufacturer`
   - `adb shell getprop ro.product.model`
   - `adb shell getprop ro.build.version.release`
3. 根据识别出的品牌，主动提醒我打开对应厂商的额外调试开关：
   - **小米 / 红米 / POCO（HyperOS / MIUI）**：务必在开发者选项中打开「USB 调试（安全设置）」。
   - **OPPO / 一加 / 真我（ColorOS）**：务必在开发者选项中打开「禁止权限监控」。
   - **vivo / iQOO（OriginOS）**：务必在开发者选项中打开「USB 安全调试」。

### 第 3 步：激活前环境体检（最关键，防止报错）
激活 Android Device Owner 要求设备上临时没有其他系统用户和已登录账号（激活成功后可立刻重新登录回来）。请你自动执行以下检查：
1. 检查多用户与双开：`adb shell pm list users`
   - 如果结果里除了 `UserInfo{0:...}` 之外还有其他用户（例如应用双开 `999`、访客、分身），请清晰列出这些用户 ID，并指导我在系统设置关闭「应用双开/手机分身」，或者征得我同意后运行 `adb shell pm remove-user <ID>` 清理。
2. 检查残留账号：`adb shell dumpsys account | grep "Account {"`
   - 如果检测到有已登录账号（如小米账号、Google 账号、华为/OPPO/vivo 账号、微信同步账号等），请逐一列出账号名称，引导我去「设置 → 账号与同步」临时退出（明确告诉我：激活完成后马上就能重新登录回来，不会丢数据）。
   - 等我退出完毕后，再次运行上述命令确认账号与多余用户均为 0。

### 第 4 步：准备并安装 APK
1. 检查我本地是否已经提供了 `pad-time-guard` 的 `.apk` 文件；
   - 如果我提供了本地 APK 路径，直接执行 `adb install -r <APK路径>`。
   - 如果当前在项目源码目录里，帮我执行编译生成 APK 后安装。
   - 如果都没有，请提示我提供 APK 文件路径或下载链接。

### 第 5 步：授予 Device Owner 与基础权限
依次执行以下命令（包名 `com.tjz.padguard`，接收器 `com.tjz.padguard/.admin.GuardDeviceAdminReceiver`）：
1. `adb shell dpm set-device-owner com.tjz.padguard/.admin.GuardDeviceAdminReceiver`
2. `adb shell appops set com.tjz.padguard GET_USAGE_STATS allow`
3. `adb shell pm grant com.tjz.padguard android.permission.WRITE_SECURE_SETTINGS`
4. `adb shell pm grant com.tjz.padguard android.permission.CAMERA`

如果第 1 条命令报错，请直接根据报错信息排查：
- 报错 `already some accounts` → 重新检查 `adb shell dumpsys account`，找出漏掉的隐藏账号并引导退出。
- 报错 `already several users` → 重新检查 `adb shell pm list users`，清理残留的访客/双开用户。
- 报错 `SecurityException`（小米/OPPO/vivo 常见）→ 确认已开启「USB 调试（安全设置）」或「禁止权限监控」。

### 第 6 步：验证与移交清单
1. 运行 `adb shell dpm list-owners` 确认已显示 `com.tjz.padguard/.admin.GuardDeviceAdminReceiver`。
2. 激活成功后，用简洁清单提醒我接下来在设备屏幕上完成最后 4 件小事：
   - 重新登录品牌账号（如有需要）并下载学习/生活软件；
   - 打开「专注守护」设置 4–8 位家长密码，可选在「系统与安全」录入爸爸/妈妈离线人脸；
   - 如为小米/红米平板且希望保留全面屏手势，在「系统与安全」开启「内置边缘手势引擎（无障碍）」；
   - 回到系统「开发者选项」关闭「USB 调试」，即可拔线交给孩子使用。
```

---

## 常见问题速查

- **激活后不想用了怎么卸载？**
  无需连电脑！直接进入 App「家长 → 系统与安全 → 解除 Device Owner 管控以允许卸载」，点一次即可彻底释放所有限制并像普通软件一样卸载。
- **为什么激活前要退账号？**
  这是 Android 官方安全机制，防止别人在你不知情时把你的日常手机绑定成企业受控设备。激活仅需 1 分钟，成功后立刻就能把账号重新登回来。
