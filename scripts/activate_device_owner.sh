#!/usr/bin/env bash
set -euo pipefail

APK_PATH="${1:-}"
PKG_NAME="com.tjz.padguard"
ADMIN_COMPONENT="${PKG_NAME}/.admin.GuardDeviceAdminReceiver"

echo "=== 专注守护 (PadTimeGuard) 全品牌 Android 手机/平板 Device Owner 一键激活脚本 ==="

if ! command -v adb >/dev/null 2>&1; then
  echo "[错误] 未检测到 adb 命令，请先安装 Android Platform Tools："
  echo "  - macOS  : brew install android-platform-tools"
  echo "  - Windows: winget install Google.PlatformTools"
  echo "  - Linux  : sudo apt install android-tools-adb"
  exit 1
fi

echo "[1/5] 检测 USB 连接设备..."
adb wait-for-device
BRAND="$(adb shell getprop ro.product.manufacturer 2>/dev/null | tr -d '\r')"
MODEL="$(adb shell getprop ro.product.model 2>/dev/null | tr -d '\r')"
ANDROID_VER="$(adb shell getprop ro.build.version.release 2>/dev/null | tr -d '\r')"
echo "已连接设备：${BRAND} ${MODEL}（Android ${ANDROID_VER}）"

echo "[2/5] 检查多用户 / 应用双开 / 分身残留（激活 Device Owner 必须仅剩 User 0）..."
USERS_OUT="$(adb shell pm list users | tr -d '\r')"
echo "$USERS_OUT"
USER_COUNT="$(echo "$USERS_OUT" | grep -c "UserInfo{" || true)"
if [ "$USER_COUNT" -gt 1 ]; then
  echo "[提示] 检测到多个系统用户（常见原因：应用双开 User 999、手机分身或访客账号）。"
  echo "       请先在设备设置中关闭应用双开/分身，或执行 adb shell pm remove-user <用户ID> 后重试。"
  exit 1
fi

echo "[3/5] 检查系统残留账号..."
ACC_COUNT="$(adb shell dumpsys account | tr -d '\r' | grep -c "Account {" || true)"
if [ "$ACC_COUNT" -gt 0 ]; then
  echo "[警告] 检测到系统仍登录了 ${ACC_COUNT} 个账号（小米/OPPO/vivo/Google/微信等同步账号）。"
  echo "       若下方激活报错 already some accounts，请先在「设置 → 账号」临时退出所有账号（激活后再登回）。"
fi

if [ -n "$APK_PATH" ] && [ -f "$APK_PATH" ]; then
  echo "[4/5] 正在安装 APK: $APK_PATH ..."
  adb install -r "$APK_PATH"
else
  echo "[4/5] 未传入本地 APK 路径，直接检查并激活已安装的 ${PKG_NAME}..."
fi

echo "[5/5] 正在授予 Device Owner 设备所有者权限及基础权限..."
if ! adb shell dpm set-device-owner "$ADMIN_COMPONENT"; then
  echo ""
  echo "[激活未成功] 常见品牌排查建议："
  echo "  • 小米/红米 (HyperOS/MIUI)：打开「开发者选项 → USB 调试（安全设置）」，关闭应用双开并临时退出小米账号。"
  echo "  • OPPO/一加 (ColorOS)：打开「开发者选项 → 禁止权限监控」，退出欢太账号并关闭应用分身。"
  echo "  • vivo/iQOO (OriginOS)：打开「USB 安全调试」，临时退出 vivo 账号。"
  echo "  • 三星 (One UI)：临时退出三星/Google 账号，勿启用 Knox 安全文件夹。"
  echo "  • 联想 (ZUI)：临时退出联想/Google 账号后重试。"
  exit 1
fi

adb shell appops set "$PKG_NAME" GET_USAGE_STATS allow || true
adb shell pm grant "$PKG_NAME" android.permission.WRITE_SECURE_SETTINGS || true
adb shell pm grant "$PKG_NAME" android.permission.CAMERA || true

echo ""
echo "✅ 激活成功！后续在设备上完成以下 3 步即可移交使用："
echo "   1. 如刚才退出了品牌账号，现在可以重新登录并下载所需学习/生活软件"
echo "   2. 打开「专注守护」，设置 4–8 位家长密码（可选录入爸爸/妈妈多人离线人脸）"
echo "   3. 关闭开发者选项中的「USB 调试」即可安心使用（随时可在家长设置中一键解除管控）"
