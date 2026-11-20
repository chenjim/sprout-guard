# PadTimeGuard 演进路线与开源化计划（Roadmap）

> 本文档记录 PadTimeGuard 从“小米平板 5 专属守护”演进为“全品牌通用开源 Android 平板家长控时方案”的规划与关键约束。

## 1. 已完成里程碑

- **v2.0.0**：Apple iPadOS 极简风格重构（儿童端极简四列白卡 + 家长端左侧分栏与右侧分组白卡）。
- **v2.1.0**：离线端侧家长刷脸验证（CameraX + ML Kit 离线特征 + 眨眼活体 + PIN 兜底）。
- **v2.1.1 / v2.2.0**：彻底解决 HyperOS 第三方桌面全面屏手势失效问题，内置无障碍边缘手势引擎（左右侧滑返回 + 底部小白条上滑回儿童桌面 + 无障碍掉线自动回退底部安全两键防卡死）。
- **v2.2.1**：放行小米权限弹窗 `com.lbe.security.miui`，Device Owner 自动静默授相机权限，家长管理台会话期免误拦。
- **v2.3.0 / v2.3.1**：儿童桌面按分类分组排版；支持「允许后台/分享调用但不在桌面显示（如佳能打印）」；支持多家长离线人脸档案；右上角拆分「快捷」与「家长设置」，精简返回桌面为 2 种模式。
- **v2.4.0 / v2.4.1**：新增「音乐听书」独立分类与后台播歌软拦截模式，儿童桌面新增实时歌名播控胶囊；OTA 升级增加实时下载进度条；隐藏原生顶部状态栏并集成 Apple 风状态头，全面升级 Apple 圆角快捷菜单（先弹菜单选中后再验证）。
- **v3.0.0（开源通用版）**：抽离全品牌 `OemCompatibility` 适配层（动态解析系统桌面、权限弹窗与输入法，小米私有导航键值隔离）；全面支持手机竖屏 & 平板横屏双套自适应布局；提供全品牌通用激活脚本与低门槛 AI Agent（WorkBuddy 等）一键安装授权 Prompt。

## 2. 全品牌 Android 平板兼容性矩阵

| 品牌 / 系统 | 兼容现状 | 适配重点与已知注意事项 |
| :--- | :--- | :--- |
| **小米平板 5 / 7 / 7 Pro（HyperOS 1/2/3）** | 深度适配 | 需在开发者选项打开「USB 调试（安全设置）」，激活 Device Owner 前临时移除账号与双开；HyperOS 限制第三方桌面原生手势，已通过内置无障碍边缘手势解决。 |
| **联想小新 Pad / Y700（ZUI）** | 高兼容 | 对第三方桌面手势限制较松，标准 `dpm set-device-owner` 流程顺畅；需移除小米私有导航键写入依赖。 |
| **三星 Galaxy Tab（One UI）/ 原生 Android** | 高兼容 | 标准 Android Enterprise API 支持完善；三星机型需注意避开 Knox 安全文件夹冲突。 |
| **OPPO / 一加（ColorOS）& vivo（OriginOS）** | 可用但激活门槛高 | 部分 ColorOS 机型执行 `dpm set-device-owner` 可能误报多用户或预检拦截，往往需清空账号/双开或出厂后激活；激活后通知栏可能常驻设备管理员提示，需动态适配各自权限弹窗与桌面包名。 |

## 3. 开源化 4 步收口计划

1. **抽离厂商适配层（OEM Adapter）**
   - 将小米私有导航栏键值 `force_fsg_nav_bar` 限制在 `Build.MANUFACTURER` 为 Xiaomi/Redmi 时执行，其他品牌使用标准导航或可选内置边缘手势。
   - 改用 `PackageManager` 动态解析当前设备的系统权限控制器、默认输入法与系统桌面包名，去掉对 `com.miui.home` / `com.lbe.security.miui` 的硬编码依赖。
2. **清理个人硬编码与构建脱敏**
   - 将 `PolicyStore.DEFAULT_UPDATE_MANIFEST_URL` 改为默认空值（或指向开源仓库 Releases），由用户自行配置升级源。
   - 移除仓库文档和 CI 配置中的个人内网主机、路径与私钥指纹信息，提供标准 GitHub Actions / GitLab CI 开源构建模板。
3. **通用化激活脚本与 Dhizuku 探索**
   - 将 `scripts/activate_pad5.sh` 升级为全品牌通用的 `activate_device_owner.sh`（自动检测残留账号/多用户并输出分品牌排错指引）。
   - 评估接入 [Dhizuku](https://github.com/iamr0s/Dhizuku) 共享 Device Owner 权限模式，降低极客用户部署门槛。
4. **开源协议与社区文档**
   - 确定开源协议（建议 GPLv3 防商业套壳不回馈，或 Apache-2.0 / MIT 便于生态传播）。
   - 补充中英文 `README.md`、实机界面截图、架构图与各品牌激活避坑指南。
