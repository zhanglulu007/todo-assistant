# 更新日志 (Changelog)

本文件记录 **待办助手 (TodoAssistant)** 各正式版本的更新内容。

---

## [1.0.0] - 2026-11-30

首个正式版发布，完成双原生（Android + Windows）核心提醒、局域网无感双向同步、双端系统集成、DeepSeek 自然语言与语音助手及统一 iOS 风格 UI/UX 重构。

### 核心提醒与数据引擎
- 完整支持 **8 种触发方式**：一次性定时、固定周期（RFC 5545 RRULE）、完成后间隔、计时模板、截止日 + 多次提前提醒、农历年度周期（同源 6tail 算法）、中国法定工作日（内置 2026–2027 节假日与调休补班表）、收件箱。
- 完整支持 **3 种确认模式**：仅通知（`notify`）、需确认重复催办（`confirm`）、全屏强提醒（`alarm`）。
- 基于 **HLC + LWW + 墓碑机制 + 确定性实例 ID** 的双端一致存储，通过 7 份共享黄金测试向量验证。
- Android 侧采用 `AlarmManager.setAlarmClock()` 主闹钟 + 预埋兜底闹钟 + 开机/时区/时间变更自动重建；Windows 侧采用进程内调度器 + 原生 WinRT Toast（COM 冷启动回调）+ 睡眠唤醒补发。

### 局域网无感双向同步
- Windows 托盘常驻内置 Kestrel HTTP/WebSocket 同步服务端，支持 Win32 `DnsServiceRegister` mDNS 广播、UDP `52818` 发现兜底与上线广播。
- 5 分钟一次性二维码/配对码离线配对，全程 **AES-256-GCM 载荷加密 + HMAC-SHA256 双向签名（Encrypt-then-MAC）** 与 5 分钟重放窗口保护。
- 增量拉推 + 规范化 SHA-256 全量摘要自动兜底，支持前台 WebSocket 实时推送、全自动同步触发时机及 Android **提醒弹出前 1.5 秒快速核对去重**。
- 通过跨语言实时联调（Kotlin ↔ C#）及多节点时钟偏移随机并发压测（`tools/sync-fuzzer`）。

### 双端系统深度集成
- **Android**：系统日历本地独立日历映射（SHA-256 内容哈希去重）、Jetpack Glance 桌面小部件（今日待办 / 一键计时）、快捷设置磁贴、系统分享/文本划词速记弹窗、Android 16/17 Live Updates 实时倒计时通知、免打扰时段与每日错过汇总。
- **Windows**：Mica 原生窗口与全局快捷键（`Ctrl+1..6` / `Ctrl+N` / `Ctrl+K` / `F5`）、`Alt+Shift+Space` HiDPI 全局快速记录窗、托盘右键一键计时与免打扰开关、免打扰时段与每日错过汇总、开机自启路径自动同步。

### DeepSeek 智能自然语言与语音助手
- 支持 DeepSeek 官方及 OpenAI 兼容 Function Calling（默认 `deepseek-flash`，7 个标准化工具：新建、修改、完成/跳过、推迟、计时、删除、查询）。
- 支持 16kHz 16-bit 单声道 PCM WAV 录音 + DeepSeek 原生 `/v1/tools/asr` 语音转写、OpenAI 兼容 ASR 及系统语音兜底。
- 内置双端一致的离线确定性中文自然语言解析器（通过 31 条黄金向量），无网或无 Key 自动降级。
- 全程预览确认、单项勾选与删除二次确认；API 密钥仅本机硬件加密存储（AndroidKeyStore / Windows DPAPI），绝不同步。

### 界面与发版加固
- 统一浅色/深色/跟随系统双端 iOS 风格视觉与动效体系（分组圆角卡片、圆形勾选、环形倒计时、顶部/底部可撤销轻提示）。
- 修复 Android `TimerLiveUpdateController` API 36.1（`setRequestPromotedOngoing`）兼容保护，补充 HyperOS 自启动 `<queries>` 与 `data_extraction_rules.xml` 隐私备份隔离。
- 修复 Windows 升级/迁移安装目录后开机自启路径自动刷新，并新增 Windows 设置页版本展示、Android 外部 `keystore.properties` 正式签名支持及一键发版脚本 `tools/release.ps1`。
