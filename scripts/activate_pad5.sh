#!/usr/bin/env bash
set -euo pipefail

APK_PATH="${1:-pad-time-guard-debug.apk}"
ADMIN_COMPONENT="com.tjz.padguard/.admin.GuardDeviceAdminReceiver"

echo "=== 小米平板 5 (澎湃 OS 1) Device Owner 一键检查与激活脚本 ==="

if ! command -v adb >/dev/null 2>&1; then
  echo "[错误] 未检测到 adb 命令，请先安装 Android Platform Tools (brew install android-platform-tools)"
  exit 1
fi

echo "[1/4] 检查平板 USB 连接状态..."
adb wait-for-device
adb devices

echo "[2/4] 检查多用户与双开残留 (需仅剩 User 0)..."
USERS_OUT="$(adb shell pm list users)"
echo "$USERS_OUT"
USER_COUNT="$(echo "$USERS_OUT" | grep -c "UserInfo{" || true)"
if [ "$USER_COUNT" -gt 1 ]; then
  echo "[提示] 检测到多个系统用户（如应用双开 User 999 或手机分身）。"
  echo "       请先在平板设置中关闭应用双开/手机分身，或运行 adb shell pm remove-user <ID> 清理次要用户后重试。"
  exit 1
fi

if [ -f "$APK_PATH" ]; then
  echo "[3/4] 正在安装管控软件 APK: $APK_PATH ..."
  adb install -r "$APK_PATH"
else
  echo "[3/4] 未找到本地 $APK_PATH，跳过安装步骤，直接尝试激活已安装的包..."
fi

echo "[4/4] 正在授予最高级 Device Owner 设备所有者权限..."
adb shell dpm set-device-owner "$ADMIN_COMPONENT"
adb shell appops set com.tjz.padguard GET_USAGE_STATS allow || true
adb shell pm grant com.tjz.padguard android.permission.WRITE_SECURE_SETTINGS || true

echo ""
echo "✅ 激活成功！现在你可以："
echo "   1. 重新在小米平板 5 上登录小米账号并下载需要的学习/娱乐软件"
echo "   2. 打开平板上的「平板专注守护」，设好家长密码并在管理台开启一次「使用情况统计权限」"
echo "   3. 关闭开发者选项中的 USB 调试即可安心移交使用！"
