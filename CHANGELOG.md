# 更新日志 (Changelog)

本文件记录 **待办助手 (TodoAssistant)** 各正式版本的更新内容。

---

## [1.1.0] - 2026-12-02

Android 端系统集成界面与交互易用性全面升级，并同步更新双端共享协议规范、黄金测试向量与 Windows 核心状态机，完成小米 15（HyperOS 4.0 / Android 17）两轮真机深度回归验收。

### 跨端规范与状态机升级（Android + Windows）
- 新增第 8 份共享黄金测试向量 `spec/vectors/presentation_vectors.json` 及纯领域展示状态模型 `ReminderPresentation`，统一今日页、详情页、通知与小部件的状态表达（含「仅通知」跨天不再误算逾期，决策 D2）。
- 同步双端状态机（`ReminderStateMachine`）与规范（`spec/recurrence.md`、`spec/data-model.md`、`spec/vectors/nag_policy_vectors.json`）：
  - 终态守卫：已完成/已跳过的实例重复触发或二次操作不再重复生成动作日志或额外间隔实例；
  - 截止预警稍后语义：截止日提前预警点击推迟后保持 `PENDING`，保留未触发的后续预警与最终截止提醒；
  - 决策 D3：「仅通知」模式计时器到点后自动标记完成并收口，不再无限停留超时态；
  - 支持通用撤销快照恢复（`* --(undo/restore)--> 任意先前状态`）。
- 同步双端免打扰催办延后逻辑（`QuietHoursEngine.ComputeDeferredNextFireMs` 与 `spec/vectors/dnd_summary_vectors.json`，决策 D5）：免打扰期间静默投递至通知栏，重复催办顺延至免打扰结束。
- Android 与 PC 局域网联机并发提醒保护：新增 `LocalFireAlertDispatcher` 与远端 `FIRED` 同步触发补发通道，确保 Windows 端先触发并同步实例后，Android 端仍按自身设置弹出通知或全屏强提醒。

### Android 通知、锁屏、实时活动与 HyperOS 超级岛
- 升级为 **v2 语义通知渠道体系**（`NotificationChannelRegistry` / `ReminderNotifier` / `TimerNotifier` / `DigestNotifier`），按仅通知、需确认催办、强提醒、实时计时、计时完成、每日汇总分级分流并同步维护分组汇总通知。
- 重构实时倒计时为 **零前台服务（Zero-FGS）Android 16/17 标准 Live Update**（`FLAG_PROMOTED_ONGOING` + `Notification.ProgressStyle` + `TimerProgressScheduler`），实测在 HyperOS 4.0 上免企业白名单自动晋升至顶部超级岛胶囊与展开卡片，并保留 HyperOS 超级岛实验开关与自动降级机制（详见 [spike-hyperisland.md](docs/android-v1.1/spike-hyperisland.md)）。
- 独立 `AlarmRingerService` 负责强提醒铃声/渐强音量/震动控制，并对通知构造显式启用 `.setSilent(true)` 规避 HyperOS 4.0 对 `alarm_v2` 渠道回填默认铃声导致的双重重叠；全屏强提醒页 `FullScreenAlarmActivity` 适配锁屏弹出与防误触交互。
- 新增分级闹钟调度（强提醒/需确认主触发使用 `setAlarmClock`，其余使用 `setExactAndAllowWhileIdle`）、`AppStartup` 幂等启动与解锁初始化、`DailyMaintenanceScheduler` 每日 `00:00:30` 自动跨天维护。

### Android 桌面小部件与快捷设置磁贴
- 全面改造 Jetpack Glance 桌面小部件数据管道：改为响应式 Room `Flow` 驱动 + 全操作路径同步刷新 + 统一 iOS 浅/深色语义配色，修复小部件状态滞后问题。
- 重构三大桌面小部件：`TodayTasksWidget`（日期+农历抬头、分块固定列表兼容 HyperOS 4.0 桌面避免 `LazyColumn` 高度塌陷、一键完成/刷新/+速记）、`TimerWidget`（运行中横幅/均衡 2×2 模板网格与自定义模板配置页）及新增 1×1 `QuickAddWidget` 速记入口。
- 针对 HyperOS 4.0 桌面 `RemoteViews.setChronometer` 倒计时基准偏移缺陷，自动切换为分钟级原生 Glance 文本并由 `TimerProgressScheduler` 按分钟翻页刷新。
- 快捷设置磁贴升级：`QuickTimerTileService` 支持运行中「+10 分钟」延长原计时（不再误调用 `snooze`），并支持通过 `TilePreferencesActivity` 自定义默认模板。

### Android 交互与易用性改造
- 信息架构升级为 **4 个主 Tab（今天 / 计划 / 计时 / 设置）**：「计划」整合即将到来、收件箱、全部任务与已完成；全链路统一 `LaunchRequest` 深链跳转（含跨日期自动切换今日页目标日期）。
- 新增 `TaskDetailSheet` 详情半弹窗、`UndoToken` 全链路快照级撤销（恢复 HLC/催办进度/撤销自动生成的下一次间隔实例）与悬浮在 FAB 上方的 Root Snackbar。
- 全面升级 **快速添加（`QuickAddSheet`）与任务编辑器（`TaskEditorScreen`）**：支持离线/AI 自然语言实时解析预览、底部操作栏紧贴键盘悬浮、渐进式折叠高级选项、催办次数支持「不限次数」与「自定义…」步进对话框，并修复编辑/改期时误补出过去实例与 RRULE 往返丢失问题。
- 新增 3 步首次启动引导（`OnboardingScreen`）与 7 项 **提醒可靠性中心**（`ReliabilityScreen` + 一键 `TestReminderReceiver` 10 秒链路自测 + 正确跳转系统 `ACTION_APP_NOTIFICATION_PROMOTION_SETTINGS`）。
- 计时页支持快速临时倒计时（Room v5 标记，完成后自动软删除，不污染同步协议）、模板编辑与稳定顶部锚点滚动；助手页补齐模板填充光标定位；完成 1.5× 大字号无障碍适配及全局语义配色清理。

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
