# 手动 ADB 与一键脚本激活

如果你电脑上已经有 `adb` 或习惯用命令行操作，按以下 4 步即可在 1 分钟内完成安装与 Device Owner 激活。

## 准备条件

* 设备要求：**Android 9.0+（API 28+）**、**64 位 `arm64-v8a`**（例如小米 MIX 2S 需确保已升级至 MIUI 12+，不能停留在出厂 Android 8.0）。
* 数据线：确认支持数据传输（非纯充电线）。

## 第 1 步：开启开发者选项与厂商调试开关（务必在退账号前操作）

1. 在设备进入 **设置 → 关于手机 / 平板**，连续点击版本号（小米为 **MIUI 版本 / OS 版本**）7 次，开启「开发者选项」。
2. 进入 **设置 → 更多设置 → 开发者选项**，打开 **「USB 调试」**。
3. **小米 / 红米（MIUI 12+ / HyperOS，已实测）**：必须在**登录小米账号且联网**状态下，额外打开 **「USB 调试（安全设置）」**（即 USB 安全调试；如 ADB 安装被拦截亦同时打开「USB 安装」）。
4. 其他品牌（未实测，通用参考）：OPPO / 一加留意「禁止权限监控」，vivo / iQOO 留意「USB 安全调试」。

## 第 2 步：临时退出账号并关闭应用双开

激活 Android Device Owner 要求设备处于**单用户且无已登录账号**状态（激活后可立刻重新登录回来，不会丢数据）：

1. 关闭所有 **应用双开 / 手机分身 / 访客空间**（可运行 `adb shell pm list users` 确认仅剩 `UserInfo{0:...}`）。
2. 进入 **设置 → 账号与同步**，临时退出小米账号、Google 账号等全部同步账号（可运行 `adb shell dumpsys account | grep "Account {"` 确认输出为空）。

> 放心：退出小米账号后，第 1 步已开启的「USB 调试（安全设置）」会保持生效，无需担心失效。

## 第 3 步：安装 APK 并授予 Device Owner 权限

前往 [首页下载最新正式签名 APK](../../) 后，直接运行仓库自带的一键脚本：

```bash
chmod +x scripts/activate_device_owner.sh
./scripts/activate_device_owner.sh path/to/pad-time-guard-latest.apk
```

或者手动依次执行以下 5 条命令：

```bash
adb install -r path/to/pad-time-guard-latest.apk
adb shell dpm set-device-owner com.tjz.padguard/.admin.GuardDeviceAdminReceiver
adb shell appops set com.tjz.padguard GET_USAGE_STATS allow
adb shell pm grant com.tjz.padguard android.permission.WRITE_SECURE_SETTINGS
adb shell pm grant com.tjz.padguard android.permission.CAMERA
```

运行校验命令确认输出包含 `com.tjz.padguard/.admin.GuardDeviceAdminReceiver`：

```bash
adb shell dpm list-owners
```

## 第 4 步：收尾

1. 重新登录你的品牌账号，下载孩子日常需要的学习/生活 App。
2. 返回 **开发者选项** 关闭 **「USB 调试」**，拔掉数据线。
3. 继续阅读 [首次配置必做 4 件事](../first-setup/)。
