#!/usr/bin/env bash
set -euo pipefail

PORT="${1:-18765}"
CLIENT="${2:-WorkBuddy}"

echo "1/2 建立本机 ADB Loopback 隧道 (127.0.0.1:${PORT})..."
adb forward "tcp:${PORT}" "tcp:${PORT}"

echo "2/2 在平板/手机端拉起青芽守护家长授权确认页..."
adb shell am start -n com.tjz.padguard/.ui.McpAuthConfirmActivity --es client "${CLIENT}"

cat <<EOF

✅ 已拉起平板授权页！
请在平板上验证家长密码或指纹，然后把屏幕上显示的 6 位一次性配对码告诉 ${CLIENT}。

如需在 WorkBuddy / MCP 客户端中一次性配置 Streamable HTTP MCP（后续永不改配置）：
{
  "mcpServers": {
    "sproutguard": {
      "type": "http",
      "url": "http://127.0.0.1:${PORT}/mcp"
    }
  }
}
EOF
