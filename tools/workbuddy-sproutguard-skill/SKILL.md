---
name: sproutguard-ai-config
description: 通过本机 ADB Loopback 授权通道控制青芽守护 (SproutGuard) 的全部设置（白名单、分类、四维控时、共享总池、睡眠时段、单应用专注、写作业模式、多孩子配额与一键回滚），免配置 mcp.json，支持 WorkBuddy、Claude Code 与 Codex。
---
# 青芽守护 AI 托管配置技能

当家长希望用自然语言配置孩子平板/手机上的「青芽守护 (SproutGuard)」时，按以下 4 步执行：

## 第 1 步：建立本机 ADB 隧道并拉起平板强授权页
1. 检查 `adb devices`（若未装 ADB，可下载绿色 platform-tools 解压即用）。
2. 执行端口转发与唤起授权页：
   ```bash
   adb forward tcp:18765 tcp:18765
   adb shell am start -n com.tjz.padguard/.ui.McpAuthConfirmActivity --es client "WorkBuddy"
   ```
3. 用通俗中文提示家长：在平板屏幕点击「验证家长身份并开启授权」，验证密码或指纹后，把屏幕上显示的 **6 位一次性配对码** 告诉你。

## 第 2 步：兑换短期令牌（无需改任何配置文件）
拿到 6 位码后调用：
```bash
curl -s -X POST http://127.0.0.1:18765/api/authorize \
  -H "Content-Type: application/json" \
  -d '{"code":"<6位配对码>"}'
```
保存返回的 `token`（仅当前会话有效，到期自动失效）。

## 第 3 步：先读取现状，再用大白话引导确认
- 调用 `POST http://127.0.0.1:18765/api/tool`（带上 `Authorization: Bearer <token>`）：
  - `{"name":"get_device_overview","arguments":{}}`
  - `{"name":"list_apps","arguments":{}}`
- 准确区分家长需求：
  - **“现在只能用某一个软件”** → 问清是临时（`set_single_focus`）还是以后长期只留这几个（`set_launcher_whitelist` + `hideOthers: true`）；
  - **“这个软件怎么设更合理？”** → 结合四维控时（单次、休息、日限、睡眠、共享总池）给出 2 个简单选项；
  - **执行任何修改前，先用 2~4 条简洁大白话列出改动清单请家长确认**。

## 第 4 步：执行修改并告知可随时回滚
- 每次配置写入前 App 都会自动留存快照；如家长不满意，调用 `{"name":"rollback_last_config","arguments":{}}` 即可一键恢复。
- 配置完成后提醒家长可在平板点击「立即停止并吊销授权」并拔掉数据线。
