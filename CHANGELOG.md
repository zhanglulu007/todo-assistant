# 更新日志 (Changelog)

本文件记录 **待办助手 (TodoAssistant)** 各正式版本的更新内容。

---

## [1.6.0] - 2026-12-16

完成升级路线 **M5（跨端对齐与工程化）** 全部必选与可选事项，实现双端 **9/9 共享黄金测试向量** 全覆盖、快照式 `UndoToken` 原子撤销、夏令时（DST）跨端一致、RFC 5545 ICS 日历导出/本机订阅、完成统计与 30 天趋势图、大文件局部类拆分、CI 黄金向量完备性门禁与 v2 模型演进草案，并同步双端版本号至 **`v1.6.0`（Android `versionCode 10600`，Windows `1.6.0.0`）**。

### 一、跨端语义与行为完全对齐（`E-02a` / `E-02b` / `E-02c`）
- **统一提醒展示模型与 9/9 黄金测试向量（`E-02a`）**：在 `TodoAssistant.Core/Presentation/` 1:1 移植 `ReminderPresentation`（12 类 `PresentationKind`、状态角标、时间摘要与 `IndicatorAccent` 跨表面色板），新增 `PresentationVectorTests` 一次性通过 `spec/vectors/presentation_vectors.json` 全部 42 组用例；全面接入「今天 / 计划 / 托盘迷你面板 / `TaskRow` / `CircleCheckButton`」，修复未来强提醒圈色与 `notify` 已投递/跨日灰化等跨表面语义漂移。
- **快照式 `UndoToken` 原子撤销体系（`E-02b` / `I-09b` / `N-61`）**：在 `TodoAssistant.Core/Undo/` 建立完整 `UndoToken` 模型（覆盖实例完成/跳过/推迟、任务新建/归档/删除/改期、收件箱排期、标签删除、批量打标与复合批处理）及单事务 `TodoRepository.UndoAsync(...)`——自动清理 `INTERVAL` 派生的下一次实例、复活完成自动软删的临时倒计时任务、精确恢复改期与实例字段快照并记录 `reopen`（`{"undo":true}`）日志；替换 App 内全部 9 处简易回调撤销入口。
- **夏令时（DST）跨端对齐与 `FREQ=YEARLY` 校验（`E-02c`）**：修正 Windows `TimeZoneHelper.LocalDateTimeToUtcMs` 与 `RecurrenceEngine.CalDateTimeToUtcMs`，在春季跳时（gap）完整平移间隙时长、秋季重时（overlap）选择较早 UTC 偏移量，与 Android `java.time` 逐位一致；向 `spec/vectors/recurrence_vectors.json` 增补 4 组 `America/New_York` DST 黄金用例（RRULE + 完成后间隔）并双端验证通过；补齐 `FREQ=YEARLY` 断言并统一默认催办间隔上限为 `1..180` 分钟。

### 二、ICS 日历导出/订阅与完成统计趋势（`F-16` / `F-19`）
- **RFC 5545 ICS 导出与本机只读日历订阅（`F-16`）**：新增 `IcsCalendarExporter`（RFC 5545 字段转义、75 字节 UTF-8 折行、`VALARM` 提醒与 60 天周期虚拟展开），支持在「设置 › 备份与导出」导出 `.ics` 文件或开启仅限 `127.0.0.1` / `::1` 访问的令牌认证订阅端点 `GET /api/v1/calendar.ics?token=<hex>`（恒定时间校验、可重置令牌、零写操作）。
- **完成统计与 30 天趋势图（`F-19`）**：新增只读统计聚合 `TodoRepository.GetCompletionStatsAsync`（基于 `action_logs`，绝不改动同步 Schema）；「今天」页副标题新增 `本周完成 N · 连续 M 天`，计划「已完成」分段顶部新增近 30 天完成总量、本周完成、连胜天数、按时完成率与逐日柱状趋势图（带日期/数量悬浮提示并自适应浅/深色主题）。

### 三、工程化拆分、自动化门禁与 v2 演进草案（`E-09` / `E-07b` / `F-20` / `E-10`）
- **核心大文件无损 `partial` 拆分（`E-09`）**：将 `TodoRepository.cs` 按职责拆分为 `Core / TaskCommands / OccurrenceCommands / Queries / SyncMerge / Reconcile / Undo / StatsAndExport / M4` 局部文件，将 `OfflineNaturalLanguageParser.cs` 拆分为 `Core / Intents / DateTime / Formatting / Regexes`，显著提升可维护性且保持外部 API 与测试零变动。
- **双端黄金向量门禁、代码规范与发版自动化（`E-07b` / `E-10`）**：新增 `windows/tools/ui-audit/check-golden-vectors.ps1` 强制校验 `spec/vectors/*.json` 全部文件均被 Windows 与 Android 测试套件引用，并接入 `.github/workflows/ci.yml` 与 `tools/release.ps1`；新增仓库级 `.editorconfig`；`tools/release.ps1` 发版时自动从 `CHANGELOG.md` 提取当前版本更新说明写入 `RELEASE_NOTES.md`。
- **v2 协议模型演进 RFC 草案（`F-20`）**：新增 [spec/drafts/v2-model-extensions.md](spec/drafts/v2-model-extensions.md)，面向未来 v2.0 规划优先级、四象限、重复规则结束条件、任务级日历模式同步与独立子任务同步协议及 v1→v2 兼容迁移路径，严格保持当前 `protocol_version = 1` 零破坏。

### 四、桌面端全量审计缺陷清零与稳定性精修（52 / 52 闭环）
- **崩溃与内存安全止血**：补齐 `IosSegmentButtonSelectedStyle` 修复「计划」页导航崩溃；修复 `TaskbarIntegrationService` x64 `PropVariant` 24B 对齐并将全部 Shell COM 调用封送至 UI STA 线程、释放 `IObjectArray` RCW；修复 `OnboardingDialog` 专注助手灰块、`TaskEditorDialog` 勾选蓝色标签隐形、`AllTasksPage` 多选单击双重翻转抵消并同步选中高亮；修复 `Interval` 同日「完成 → 撤销 → 再完成」原地复活墓碑避免丢失后续日程。
- **提醒引擎、同步安全与 AI 链路加固**：接入 `AlarmRingDurationSeconds` 强提醒循环铃声时长上限（到期静默替换保留操作中心卡片）；冷启动 Toast 动作重放排序至 `HandleCatchUpAsync` 之前；修复静默期提前提醒误延 `Alarm` 主截止点、静默期错过汇总当日改排、ICS 过滤 `CalendarMode.Off` 并输出 RFC 5545 合法 `STATUS:CONFIRMED`；WS 防重放键小写化、DPAPI 损坏密钥返回 `401`、畸形远端 HLC 事务内前置校验回滚；离线改期补全「下周一上午 / 明天下午 / 大后天 / M月D日」且拒绝静默 `+10m`；DeepSeek ASR 优先使用 `llmApiKey`；AI 批执行改用引用比较避免值相等崩溃，删除确认实时解析离线关键词对应真实任务标题；`VoiceRecorderService` 异步停录不再阻塞 UI 线程。
- **生命周期、网络与交互精修**：重构优雅异步退出路径（移除双重 `Dispose`、修复停服广播触发 `UpdateSettingsHealthDot` 空宿主崩溃，实测 `WM_CLOSE` 退出 `< 300ms`）；修复 Debug 文件日志过滤、`UiSafe` 合法日志文件名、`calendarSubscriptionToken` 诊断脱敏、快照恢复前 WAL checkpoint 与失败回滚、`FirewallService` 域配置与程序路径校验、`MdnsAdvertiserService` 切网 IP 刷新；下调主从分栏阈值至 `900px` 且窄窗单标题显示、`TimerCard` `< 640px` 自动双行紧凑、计划页筛选栏 `FlowWrapPanel` 防裁切、分组末行隐藏多余分隔线、`R` 改期浮层锚定选中行、速记晚间预设去重及「更多选项 →」完整继承 NL 周期规则、托盘面板速记与计时超时变红对齐主窗、清理不可达死代码 `DiagnosticsPage` 并同步 8 色标签调色板（`#32ADE6` / `#FF2D55`）。

### 五、双端版本同步、质量门禁与随包产物
- 双端版本号同步升级至 **`v1.6.0`**（Android `versionCode 10600`，Windows `1.6.0.0`），通过 Windows Core `266/266` + Presentation `30/30` 单元测试、M3 静态门禁 `0` 违规（零豁免）、**9/9 跨端黄金测试向量**、`SyncFuzzer` 250 轮一致性压测及 Android 单元测试与 Lint；发布目录与 GitHub Release 继续随包附带官方原版 **`shizuku-v13.6.0-release.apk`**，保持局域网同步协议 v1 与 JSON 全量备份 100% 互通。

---

## [1.5.4] - 2026-12-16

面向 Windows 桌面端完成升级路线 **M4（功能补齐与桌面原生生产力增强）** 全部 16 项能力，并同步双端版本号至 **`v1.5.4`（Android `versionCode 10504`，Windows `1.5.4.0`）**，保持跨端同步协议与 JSON 全量备份 100% 互通。

### 一、计划视图、改期、搜索、批量与标签管理
- **计划页四分段与持久化排序（`F-01` / `F-07`）**：新增 `即将到来`（14 天按日分组 + 置顶逾期）、`收件箱`、`全部`（含 `进行中 / 已归档` 切换）与 `已完成`（近 30 天分页加载）四分段及跨午夜自动刷新；对齐 Android 4 档排序（`下次提醒` 默认 / `创建时间` / `标题` / `类型`，已归档恒置底）并持久化。
- **任意日期/时间改期浮层（`F-03`）**：新增可复用 `RescheduleFlyoutHelper`（支持日历、5 档常用时刻胶囊、自定义 `TimePicker`、实时离线中文自然语言时间输入与 `Once/Deadline` 同步更新任务时间选项），覆盖任务行右键、详情面板、`R` 快捷键及收件箱「安排…」。
- **多选批量操作与全维度搜索（`F-04` / `F-08`）**：计划「全部」页支持 `Ctrl+A` / `Ctrl+Click` / 右键进入多选并弹出底部悬浮批量条（`完成 / 推迟 / 打标签 / 归档 / 删除 / 取消`），由单事务仓储批处理 API 支撑并可原子 `Ctrl+Z` 撤销；搜索范围扩展至标题、备注、子任务（`json_each`）与标签名并高亮匹配，标题栏新增全局搜索框（`Ctrl+F`）分组展示前 8 条命中。
- **标签管理中心（`F-05` / `N-15`）**：新增 `TagManagerDialog`（使用次数排序、新建、重命名推进 HLC 同步 Android、同名合并迁移关联、8 色调色板编辑、软删除撤销、一键重分配颜色），可从计划页标签下拉与 `设置 › 通用` 进入。

### 二、计时增强、悬浮小窗、托盘面板与任务栏集成
- **计时模板 Emoji、排序与悬浮小窗（`F-25` / `F-15`）**：1:1 移植 Android `TimerEmojiGuesser`（12 个候选图标）并落地本地 `timer_template_meta` 排序/图标管理（右键支持 `更改图标 / 复制模板 / 前移 / 后移`）；新增可拖拽置顶的 `FloatingTimerWindow`（最多 3 个堆叠、记忆位置、完成后自动关闭）。
- **托盘迷你面板、动态图标与任务栏集成（`F-09` / `N-12` / `F-21`）**：新增 `368×492` 失焦自动隐藏的 `TrayMiniPanelWindow`（活跃计时、前 8 条待办快速完成/推迟、底部速记）、托盘右键 `今天待办（N）` 子菜单及三态动态图标（常态 / 逾期红点 / 计时橙环）；集成 Win32 Jump List（`--action=quickadd|new|timer:<id>` 单实例转发）与 `ITaskbarList3` 任务栏角标。

### 三、分类型 Toast、隐私模式、首次引导、备份恢复与更新检查
- **分类型 Toast、循环闹钟音、多静默时段与隐私模式（`F-10` / `N-11` / `F-30` / `F-32`）**：新增 `ToastPayloadBuilder` 按 `alarm / confirm / notify / timer (+5/+10 延长) / lead` 精准生成操作按钮及循环铃声（`Notification.Looping.Alarm*`）；扩展 `QuietHoursEngine` 支持多个额外静默时段（如午休 12:30–14:00）；新增锁屏通知指引与「隐私模式（通知隐藏任务标题）」。
- **首次使用引导、跨端 JSON 备份/每日快照与更新检查（`F-11` / `F-22` / `F-14` / `F-17`）**：新增 4 步 `OnboardingDialog`（4 态通知送达与 `StartupApproved` 体检、专注助手提示、防火墙与手机扫码、AI/常用计时初始化）；支持与 Android `LocalBackupBundle` 100% 互通的 JSON 全量备份导入导出、UTF-8 BOM CSV 导出、每日自动 SQLite 快照（保留 7 份，恢复前自动创建 `.pre-restore` 并安全重启）及每周只读 GitHub Releases 更新检查。

### 四、双端版本同步与随包产物
- 双端版本号同步升级至 **`v1.5.4`**（Android `versionCode 10504`，Windows `1.5.4.0`），通过 Windows Core `200/200` + Presentation `25/25` 单元测试、M3/M4 静态门禁 `0` 违规、`SyncFuzzer` 250 轮一致性压测及 Android 单元测试与 Lint；发布目录与 GitHub Release 继续随包附带官方原版 **`shizuku-v13.6.0-release.apk`**。

---

## [1.5.3] - 2026-12-16

双端体验与能效全面跃升版本：**Windows 桌面端**完成升级路线 M3 界面视觉与交互体验全面重构（分组圆角设计语言、宽窗主从详情面板、渐进式任务编辑器、全链路可撤销反馈与键盘优先操作体系）；**Android 手机端**完成全量桌面小部件 **纯原生 XML `AppWidgetProvider` 迁移**（彻底移除 Jetpack Glance 与 `SessionWorker` 后台 45s 唤醒锁）及 **息屏感知 / 同步 / 计时全链路低功耗治理**，并同步双端版本号至 **`v1.5.3`（Android `versionCode 10503`）**。

### 一、Windows 端界面与交互全面重构（M3）
- **宽窗主从详情面板与历史时间线（`I-04` / `F-02` / `F-26` / `F-27`）**：在「今天」和「计划」页新增 `TaskDetailPane`（宽窗 ≥ 1100px 自动右侧 420px 常驻，窄窗平滑弹窗），支持标题/备注行内编辑、备注网址自动识别点击、子任务勾选与新增、未来 5 次提醒预览、带配对设备名的操作历史时间线，以及已跳过记录的一键「恢复本次」。
- **今天页 7 日日期带、重复逾期合并与批量清理（`I-03` / `F-12` / `F-13` / `N-06`）**：顶部新增可切换的前 1 天 + 后 5 天日期带（配任务指示圆点与 `Alt+←/→`、`Home` 快捷键）；同类周期任务的多次逾期自动折叠为「已错过 N 次」；「需要处理」区提供「全部完成」「全部推到今晚」单步批量清理（支持一次 `Ctrl+Z` 整体撤销）；新增「接下来」未来 3 日预告与圆形日进度环。
- **实时自然语言预览与连续速记（`F-18` / `I-08` / `U-13`）**：首页快添、速记浮窗与编辑器标题框统一支持 300ms 本地离线自然语言实时预览胶囊（可逐项取消）；速记浮窗改为连续录入模式（`Enter` 保存并留窗显示「已添加 N 条 · 撤销上一条」，`Shift+Enter` 保存并关闭，`Ctrl+Enter` 智能解析），新增「周末」预设与「更多选项 →」无缝转完整编辑器。
- **渐进式任务编辑器（`I-05` / `I-06` / `F-29` / `N-01` / `N-22`）**：将 8 种触发类型重组为 5 个日常意图分段（`某个时间 / 重复 / 截止日 / 倒计时 / 不提醒`），智能默认提醒时间自动避开 22:00–07:00 与夜间静默时段并标注「已避开夜间」；新增过去时间实时警告与「改到明天同一时间」一键顺延、子任务双击重命名与 `Alt+↑/↓` 排序、8 色均衡标签高亮及未保存草稿关闭保护。
- **自定义全局热键、关闭行为与更多默认设置（`I-14` / `I-24` / `F-30` / `F-31`）**：设置页支持录制自定义全局速记组合键（冲突自动回退并同步刷新托盘/标题栏提示）、配置点击关闭按钮行为（最小化托盘 / 直接退出）、自定义倒计时默认提醒强度、速记默认时间预设与截止日默认提前提醒节点。
- **助手 20 轮本地历史与 60 秒失败录音重试（`U-11` / `F-28` / `N-42`）**：助手页改为对话流布局并本地持久化最近 20 轮记录（`ai_turns.json`，不参与同步），预览卡片直接标注逐条执行结果（`✓ / ✗ + 原因`），语音转写失败时内存保留 60 秒录音支持一键「重试识别」或切「Win+H 听写」，删除确认始终解析真实任务标题并在编辑查询结果后即时刷新。
- **统一设计体系、共享组件与静态门禁（`U-03`–`U-17` / `I-01`–`I-25` / `E-07`）**：导航精简为 `今天 / 计划 / 计时 / 助手 ‖ 设置`（含异常红点提示与 `设置 › 高级与诊断` 人类可读健康结论卡）；沉淀 `GroupedSection`、`TaskRow`、`TimerCard`、`EmptyState`、`SettingsRow`、`HotkeyRecorderBox` 六大共享组件；全局悬浮单槽横幅队列消除页面抖动且 `Warning/Error` 永不自动消失；全面尊重系统动画开关、完善全量 UIA 无障碍名称、保留页面滚动/筛选及窗口状态；引入 `RelativeTimeFormatter`、`TaskSummaryFormatter`、`ActionCopyCatalog`、`UserFacingError` 统一全量文案与时间格式，并将 `check-m3-gates.ps1` 接入 CI 与发版流程。

### 二、Android 端纯原生小部件迁移与全链路低功耗优化
- **纯原生 XML 桌面小部件（彻底移除 Jetpack Glance 与 `SessionWorker`）**：
  - 移除 `androidx.glance` 依赖、ProGuard 反射规则与 `TodoGlanceColors`，三大桌面小部件（`TodayTasksWidget` 自由缩放 + HyperOS 4 2×2/4×2 原生堆叠、`TimerWidget`、`QuickAddWidget`）全面迁移为纯原生 `BaseNativeWidgetProvider` (`AppWidgetProvider`) + 响应式 `RemoteViews`（`WidgetThemeSpec.buildResponsiveRemoteViews` 按 `OPTION_APPWIDGET_SIZES` 精准渲染），彻底消除 Glance `SessionWorker` 每次更新持有 ~45s Partial WakeLock 的后台耗电；
  - 所有小部件 `updatePeriodMillis` 归零改为纯事件驱动，新增 Direct Boot 锁屏前安全占位布局 `widget_locked_placeholder.xml` 与浅/深色背景资源（`widget_surface_bg_{light,dark}` / `widget_danger_bg_{light,dark}`），并在 `TodoAssistantApp.onConfigurationChanged` 监听系统深浅色切换即时重绘跟随系统主题的小部件；
  - API 35+ 动态小部件预览改为按 `BuildConfig.VERSION_CODE` 仅注册一次，升级后自动一次性清理历史残留的 Glance `SessionWorker` / `sessionManagerKeepAlive` 任务；`TimerDialBitmapRenderer` 新增 1% 进度量化（`quantizeProgressPct`）与 `LruCache` 位图缓存减少重绘开销。
- **息屏感知计时与 HyperOS 超级岛零冗余唤醒**：
  - 新增 `ScreenStateTracker` 并接入 `SystemIntegrationCoordinator`（监听 `ACTION_SCREEN_ON / OFF / USER_PRESENT`，2s 去重）：倒计时运行中**息屏时彻底暂停每分钟 RTC 精确唤醒**，亮屏瞬间自动补刷通知与小部件；HyperOS 路径 A（原生 `HyperChronometer`）息屏期实现零进度闹钟，亮屏常规 Tick 且通知签名未变时直接跳过重发（`TimerNotifier.shouldSkipPathARepost`），消除每分钟触发 450ms `XmsfFirewallController` 阻断；
  - `ActiveTimerCard`（`TodoFormatting.kt`）与 `TaskDetailSheet` 的 1 秒实时倒计时协程改用 `repeatOnLifecycle(Lifecycle.State.STARTED)`，退入后台自动停表零空转。
- **后台同步与启动维护节能治理**：
  - `SyncWorker` 定期同步由 15 分钟优化为 **60 分钟**（`ExistingPeriodicWorkPolicy.UPDATE` 无缝迁移老安装），默认限定非计量网络（Wi-Fi，配置手动/Tailscale 端点则放行移动网络），并在 **夜间静默时段** 或 **息屏静置 ≥ 30 分钟** 时自动跳过定期唤醒（本地变更、前台、网络恢复、开机与提醒前 1.5s 核对不受影响）；
  - `SyncTriggerCoordinator` 改为仅在已配对且前台时监听 UDP 上线广播；`NetworkMonitor` 过滤非活跃网络并补齐并发同步锁与 IP/能力变化去重；`AppStartup.runStartupMaintenance` 引入单飞互斥锁与 3s 防重合并，在无新展开任务/无跨天/无活跃计时的静默冷启动中跳过全量小部件/日历/磁贴刷新风暴；同步新增单元测试 `PowerOptimizationPolicyTest`。

### 三、双端版本同步与随包产物
- 双端版本号同步升级至 **`v1.5.3`**（Android `versionCode 10503`，Windows `1.5.3.0`），发布目录与 GitHub Release 继续随包附带官方原版 **`shizuku-v13.6.0-release.apk`**。

---

## [1.5.2] - 2026-12-16

面向 Windows 端的 **稳定性、低功耗、安全加固与跨端语义对齐** 版本（涵盖升级路线 M2 全部事项）：新增 SQLite 版本化迁移框架（v2–v5）、零污染临时倒计时、DPAPI 同步密钥加密、滚转文件日志与脱敏诊断包导出、现代待机与托盘自愈，并同步更新共享规范与 Android 端。

### 新功能
- **临时倒计时与旧模板清理（`F-23` / `N-28`）**：计时页快捷倒计时芯片改用本地 `adhoc_timer_tasks` 表（v4 迁移），不生成永久计时模板、不污染「全部」列表和配对手机端，完成后自动软删除；设置页新增「清理旧快速计时模板」预览与一键安全清理工具。
- **滚转文件日志与诊断包导出（`E-08`）**：日志自动写入 `%LOCALAPPDATA%\TodoAssistant\logs\app-YYYYMMDD.log`（单文件 5 MB、保留 5 份，诊断页支持运行时切换 `Info / Debug` 级别）；新增「导出诊断包」一键打包日志、`startup-trace.log`、脱敏配置与状态摘要（严格排除数据库与密钥文件）。
- **SQLite Schema 版本化迁移框架（`E-03`）**：支持自动 `VACUUM INTO backups/pre-migrate-v{n}.db` 迁移前备份与失败只读保护降级，新增 v2（`sync_peers.shared_secret_enc`）、v3（`auto_vacuum=INCREMENTAL`）、v4（`adhoc_timer_tasks`）、v5（`timer_template_meta`）。

### 体验改进
- **后台能耗与常驻内存优化（`S-13` / `N-14` / `S-14` / `S-15` / `S-16` / `S-17`）**：窗口隐藏至托盘时彻底停止 1s 页面计时器（后台 Tick 归零）；后台启动延迟首屏导航、隐藏 5 分钟自动卸载页面并回收工作集；`spike_event_log` 改为 30s 批量落库与 6 小时定期裁剪（保留最近 2000 条且 30 天内 + `wal_checkpoint` + 7 天增量清理）；UDP 唤醒广播 3s 防抖并将网卡枚举移出 UI 线程。
- **跨午夜自动刷新与凌晨预设修正（`N-08` / `N-21`）**：新增 `DayChanged` 午夜切换自动刷新；同步修改 `spec/recurrence.md`、`nag_policy_vectors.json` 及 Android/Windows 双端逻辑——凌晨 `00:00–04:59` 时「明早 / 明天 09:00」解析为当天 09:00，「今晚」标签显示为「今天 20:00」。
- **Windows 系统集成增强（`S-34`–`S-38` / `N-56`–`N-58`）**：支持 S0ix 现代待机 `RegisterSuspendResumeNotification` + 60s 时钟跳变兜底；监听 `TaskbarCreated` 在 Explorer 重启后自动重建托盘图标并保留缓存计数；准确区分“静默中（至 HH:mm）”与计数去重；托盘启计时失败发送 Toast 提醒；检测 `StartupApproved\Run` 系统禁用状态并提供跳转系统设置入口；精细校验防火墙端口/方向/动作及 `-Program` 限定；跨屏拖动时响应 `WM_DPICHANGED` 重算最小窗口尺寸。

### 问题修复
- **数据与同步安全（`S-18`–`S-26` / `S-29`）**：SQLite 改为 `Cache=Private` 并统一连接 PRAGMA；`SettingsStore` 增加 `IOException` 退避重试与损坏 JSON 备份并保留原 `DeviceId`；同步推送外键违例返回 `400 orphan_reference` 且 HLC 改在事务提交后推进；搜索 `LIKE` 正确转义 `% _ \`；禁止直接启动已归档计时模板；同步对端密钥改为 DPAPI 加密存储（读到旧明文自动加密回写）；修复 WebSocket 同设备替换竞态、`hello` 帧乱序、300ms 尾沿合并防回发以及 10 分钟 LRU 升级防重放。
- **AI 与离线解析修复（`S-27` / `S-28` / `S-30`–`S-33` / `N-43`）**：DeepSeek ASR 强制使用 `LlmBaseUrl`，OpenAI 兼容 ASR 绝不回退泄露 `llmApiKey`；部分执行失败时仅移除已勾选且成功项；录音前预检 ASR 配置并提示 `Win+H` 系统听写；窗口隐藏自动取消录音；显式口述时长仅作用于本次计时不修改模板；同步双端及 `nl_parser_vectors.json`（34 条）补齐「明晚」、行首锚点、`二十[一-九]`、「零」、单字「分」边界用例。
- **交互与可靠性修复（`S-09` / `S-10` / `N-19` / `N-20` / `N-23` / `N-25` / `N-26` / `N-29` / `N-32` / `N-35` / `N-53`）**：编辑器按任务自身时区回显与保存；撤销已过期「完成」后恢复催办间隔；提前提醒 Toast 改为「知道了」按钮；修正计时 Toast 实际时长文案；速记、计时、编辑器全面加入防重复提交与并发确认；隐藏态速记补充 Toast 确认；设置页数字/时间项 600ms 防抖保存；`async void` 与剪贴板重试统一由 `UiSafe` / `ClipboardHelper` 兜底。
- **双端版本同步与随包产物**：Android 端同步升级至 **`v1.5.2`（`versionCode 10502`）**，合入 `S-03` 墓碑复活、`S-32` 34 条离线解析向量与 `N-21` 凌晨预设对齐；发布目录继续随包附带官方原版 **`shizuku-v13.6.0-release.apk`**。

---

## [1.5.1] - 2026-12-16

Windows 端 **核心提醒可靠性与视觉主题热修复** 版本（涵盖升级路线 M0 与 M1 全部事项）：抽出独立可测试的 `TodoAssistant.Presentation` 层，彻底修复全部 P0 提醒/线程/互操作/主题缺陷，并补齐自动化测试与 UI 像素审计基线。

### 新功能与工程化
- **工程基建与测试隔离（`E-04` / `E-05` / `E-06` / `E-01a` / `E-07a`）**：新增 `--data-dir` 与 `--no-tray` 隔离启动参数及脱敏演示库生成工具；建立 `windows/tools/ui-audit` 自动化截图、UIA 导出、像素断言与性能基线采集脚本；抽出无 WinUI 依赖的 `TodoAssistant.Presentation` 与测试工程；CI 增补 Presentation 测试与 Windows App Release x64 编译门禁。

### 问题修复
- **提醒链路与跨端一致（`S-01`–`S-06` / `N-17` / `N-18` / `N-24`）**：Toast 冷启动动作排队并带 30s 过期重放；按 `spec/recurrence.md` D5 完整落地夜间静默（`SuppressPopup` 静默投递 + 推迟后续催办 + 汇总推迟 + 结束后合并）；修复取消归档、改期对账、保留截止前推迟，并将 A→B→A 墓碑复活规则写入 `spec/recurrence.md` 同步双端及 `SyncFuzzer`；本地状态变化同步撤销旧 Toast 并补齐状态机终态守卫与完成/跳过幂等；修复唤醒补发抢锁与文案区分、Toast 原子去重、Deadline 误唤醒写库以及 emoji 代理对安全截断。
- **UI 线程、弹窗与原生互操作安全（`S-07` / `S-08` / `S-11` / `S-12` / `N-36` / `N-37`）**：语音转写后在 UI 线程同步文本并解析；新增 `DialogService` 非排队互斥门禁并迁移全部弹窗调用点；修复 Win32 mDNS 超时回调悬空与 `winmm` 录音 `waveInReset` / 停止竞态；补齐启动失败原生弹窗与非致命 UI 异常全局兜底。
- **设计系统与主题生效（`U-01` / `U-02` / `N-09`）**：将 `App.xaml` 拆分为 `Themes/{Colors,FluentOverrides,Typography,Controls}.xaml` 并置于 `XamlControlsResources` 之后，补齐 `SystemAccentColor` 色阶与 `DefaultContentDialogStyle` / 遮罩令牌覆盖，修复浅/深色强调色、iOS 绿开关、深色成功 InfoBar 与浅色系统下深色弹窗亮灰遮罩问题（像素断言 10/10 通过）。

---

## [1.5.0] - 2026-12-14

针对支持独立实体 AI 键的小米 **HyperOS 4.0（Android 17）** 机型（如小米 18）推出 **免 Root AI 实体键深度接管**、**顶部通知栏样式语音悬浮卡片** 与 **X 轴线性马达硬件预置震感体系**，实现「双击直达快捷方式/小程序扫一扫、长按原位语音记待办」的全链路快捷体验（技术方案见 [docs/hyperos4-ai-key-design.md](docs/hyperos4-ai-key-design.md)）。

### 一、HyperOS 4 物理 AI 键免 Root 接管（Shizuku UID 2000 常驻守护）
- **低功耗后台守护与三手势绑定**：
  - 新增 `AiKeyDaemonService`（Shizuku `daemon = true` 独立进程 `com.todoassistant:ai_key_daemon`）与 `AiKeyController` / `IAiKeyDaemon.aidl`：自动探测 `/dev/input/eventX` 上报 AI 键扫描码 `0x02b1`（`689`）的设备节点，以只读阻塞方式监听按键事件（空载零 CPU，绝不 `EVIOCGRAB`，不影响同节点音量键），应用被划掉后仍可即时触发；
  - 支持 **双击 / 长按 / 单击（扩展）** 三个手势槽位独立绑定：待办助手语音录入、快速新建、临时计时、任意已安装应用、或桌面固定快捷方式 / 支付宝小程序（自动解析 `dumpsys shortcut` 固定项）；
  - 开启前自动备份系统 `double_click_mi_ai_key` / `long_press_mi_ai_key` 原值并静音已接管槽位，关闭或点击 **「关闭接管并恢复系统默认 AI 键」** 即可完整还原；默认关闭息屏触发防放口袋误触，并支持 450/480/550ms 长按阈值可调。
- **桌面小程序自动点击扩展（「胖乖生活 · 扫一扫」开箱即用）**：
  - 支持在拉起目标小程序/应用后自动执行瞬时进程内 `UiAutomation` 节点定位与点击（启用 `FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES` 且点击确认后立即断开，不常驻无障碍服务）；
  - 双击默认预置 **「胖乖生活 · 扫一扫」**（实机冷/热启动直达支付宝扫码页），设置页提供一键开关可切换为仅打开主页。

### 二、顶部通知栏样式语音悬浮卡片（`AiVoiceOverlayActivity`）
- **原位悬浮，不打断当前应用**：
  - 新增状态栏下方圆角通知卡片样式透明浮层 `AiVoiceOverlayActivity`（无需申请额外悬浮窗权限、独立任务栈、不进最近任务），长按 AI 键即可在任意应用上方弹簧滑出并自动开始录音；
  - 支持 **按住说话松手自动结束**（长按触发后继续按住说话 > 1.2 秒松手即刻停录转写）、说完停顿 1.5 秒 VAD 自动停录及「改用系统语音」切换；
  - 卡片内无缝完成 **实时声波录音 → 语音转写 → 智能规划预览勾选 → 一键确认执行 / 撤销**（删除类操作保留二次确认弹窗），执行成功后 3 秒自动收起返回原应用；随时支持上滑卡片、点击空白或返回键收起，也可点右下角「完整助手 ›」跳转全屏页。
- **冷启动修复与失败态打磨**：
  - 修复 `AiAssistantViewModel` 冷启动读取 `aiConfigLoaded` 的竞态问题，消除首次直达语音录入误走默认配置的隐患；
  - 精细打磨悬浮卡片的失败态与无密钥提示（柔和警示标、保留录音一键「重试识别」、对称双胶囊按钮零挤压换行、取消与底栏重复按钮）。
- 设置页提供 **「语音录入使用顶部悬浮卡片」** 开关（默认开启，可随时切回全屏助手页）。

### 三、X 轴线性马达硬件预置震感升级（Prebaked）
- 摒弃高通开环 `oneshot` 拖尾震动，改为调用 `cmd vibrator_manager synced -B -f -u 50 prebaked`（`USAGE_HARDWARE_FEEDBACK`），直接激发小米 18 X 轴线性马达硬件预置短促波形，并去除长按语音时的二次重复震动；
- 内置 5 套震感风格（`AiKeyHapticStyle`）：**清脆机械（默认推荐）**、**快门弹跳**、**轻柔刻度**、**清脆双点**、**沉稳低频**，分别区分点击、长按确认与按住松手收尾三段触感；在 **「设置 → AI 实体键快捷动作 → 手感与场景选项」** 点选即可实时试震，并支持独立「试震长按」。

### 四、版本同步与随包产物
- Windows 端版本号同步升级至 **`v1.5.0`**，通过全量单元测试与 250 轮双客户端 `SyncFuzzer` 一致性压测，保持与 Android 端局域网加密同步协议 100% 兼容；
- 发布目录与 GitHub Release 继续随包附带官方原版 **`shizuku-v13.6.0-release.apk`**，同时服务于 HyperOS 4 超级岛增强与物理 AI 键快捷动作。

---

## [1.4.0] - 2026-12-14

围绕 **HyperOS 4.0（Android 17）** 真机日常体验完成两项核心突破：推出 **桌面小组件原生堆叠卡片 + 自由缩放双轨架构**（兼顾 `2×2`/`4×2` 原生堆叠与 `3×3` 自由拉伸，并修复紧致网格裁切），以及 **国行原生 `param_v2` 超级岛增强（Shizuku 免 Root 瞬时窗口）+「05 琉璃叠卡」1:1 三行通知卡双卡共存**；本次发布随包附带官方 **Shizuku `v13.6.0` APK**，方便小米机型一键配置超级岛增强体验（完整实测记录见 [docs/hyperos4-widget-stack-and-island-plan.md](docs/hyperos4-widget-stack-and-island-plan.md)）。

### 一、桌面小组件：HyperOS 4 原生堆叠卡片与自由缩放双轨方案
- **双轨小部件架构（不「一刀切」，堆叠与 3×3 兼得）**：
  - **自由缩放版「今日待办」**（`TodayTasksWidgetReceiver`）：保持不声明 `miuiWidget`，默认 `3×3`（支持 `2×2～4×4` 自由拖拉调整尺寸），完美兼容已有 `3×3` 桌面小部件升级；
  - **HyperOS 4 原生堆叠版「今日待办 (2×2 堆叠)」与「今日待办 (4×2 堆叠)」**（`TodayTasksStack2x2WidgetReceiver` / `TodayTasksStack4x2WidgetReceiver`）：声明 `miuiWidget="true"`（桌面识别 `itemFlags=32`），锁定标准 `2×2` / `4×2` 卡片尺寸，可直接与同尺寸系统或第三方小部件拖拽叠放并上下滑动切换；
  - **「一键计时」（`TimerShortcutsWidgetReceiver`）**：新增 `miuiWidget="true"`，在 HyperOS 4 上默认 `2×2` 原生可堆叠（非小米机型自动忽略该标记并保持自由缩放）。
- **应用内一键添加桌面小部件**：
  - 在 **「设置 → 小部件与磁贴」** 中按 **「自由缩放版（今日待办 3×3 / 快速添加 1×1）」** 与 **「HyperOS 原生堆叠版（今日待办 2×2 / 今日待办 4×2 / 一键计时 2×2 堆叠）」** 分区提供一键固定到桌面按钮（调用系统 `AppWidgetManager.requestPinAppWidget`），彻底解决侧载应用在小米桌面长按图标点击「小部件」触发应用商店校验失败的问题。
- **小米 18 等紧致网格（`150×150dp`）排版与显示修复**：
  - 修复 `TimerWidget` 2×2 环形表盘在 `150×150dp`（`450×450px @ 480dpi`）网格下橙色进度环上下裁切的问题：改为自适应高度 `match_parent` + `fitCenter` 与紧凑高度表盘字号缩放；
  - 重构 `TodayTasksWidget` 2×2 紧凑头部为双行布局（首行日期 + 22/24dp 紧凑圆钮，次行满宽副标题），消除勿扰开启时日期/状态文案被省略号截断的问题，优化清空/全部完成态的明日预告卡片，并收紧 `4×2` 与 `3×3` 纵向留白避免贴边。

### 二、超级岛：HyperOS 4 国行原生 `param_v2`（Shizuku 免 Root）与「05 琉璃叠卡」双卡共存
- **Shizuku 免 Root 瞬时窗口增强（路径 A · 默认关闭，按需开启）**：
  - 集成 `dev.rikka.shizuku:api` & `provider`（`13.1.5`），新增 `ShizukuAvailability` 与 `XmsfFirewallController`（通过 `ShizukuBinderWrapper` + `IBinder.SHELL_COMMAND_TRANSACTION` 直调 `connectivity` 服务并保留 AIDL 反射兜底，单次耗时约 `1–2ms`）；
  - 默认采用 **「瞬时窗口（推荐）」** 策略：仅在投递或更新带 `miui.focus.param` 的通知时开启约 `450ms` 瞬时窗口绕过国行 `com.xiaomi.xmsf` 云端白名单阻拦，随即在 `NonCancellable` `finally` 中自动恢复 `com.xiaomi.xmsf` 联网与原有 `chain3` 状态（含进程异常退出启动自恢复与「一键恢复小米推送」应急按钮），避免持续影响小米推送（MiPush）；同时提供「活跃期间阻断」兜底策略；
  - **路径 A / 路径 B 严格互斥与零风险回退**：未安装 Shizuku、未授权或未开启增强开关时，100% 平滑回退至 Android 16/17 原生 Live Updates（路径 B），零崩溃、不影响任何提醒可靠性。
- **原生 `param_v2` 超级岛模板与能力探测修正**：
  - 修复 `HyperIslandSupport.supportsDynamicIsland()` 优先读取 `Settings.Global` 并回退 `Settings.System`，在小米 15 / 小米 18 HyperOS 4 上准确探测超级岛协议 v3 能力；
  - 计时器原生大岛采用 `chatInfo`（44dp「05 琉璃叠卡」方标 + `appIconPkg="none"` 去除重复应用角标 + 实时蓝/红 `HyperChronometer` 倒计时）+ 右侧圆形 `actions` 快捷操作 + 底部连续天蓝→靛蓝/绯红渐变 `progressInfo`；顶部挖孔小岛支持原生等宽实时读秒与环形进度条；强提醒同步补齐 `param_v2` 路径 A 支持。
- **通知栏「05 琉璃叠卡」1:1 三行卡片与「双卡共存」深度打磨**：
  - 升级 `NotificationCardRenderer` 与 `notif_timer_expanded.xml` / `notif_timer_collapsed.xml` 为 1:1 三行「05 琉璃叠卡」（44dp 琉璃方标 + 标题/预计完成时间 + 右侧 31dp 蓝/红实时倒计时 + 连续天蓝→靛蓝/绯红渐变进度条 + 满宽 `+10 分钟 / 完成` 双胶囊）；
  - **「双卡共存」防聚合与点击体验优化**：伴随超级岛通知启用 `isShowNotification=false` 隐藏通知栏重复焦点卡片，并改发至静默分区 `CHANNEL_QUIET_V2` + 独立分组，彻底规避 HyperOS `g:Aggregate_AlertingSection` 自动聚合引发的延迟 `onAuthFailed` 回收；同时「双卡共存」与「仅超级岛」模式下轻点卡片直接进入应用任务详情，不再重复弹出顶部悬浮三行卡。
- **设置页与诊断面板升级**：
  - 在 **「设置 → 外观与锁屏隐私」** 与 **「开发者选项」** 新增「HyperOS 私有超级岛增强（Shizuku · 实验）」卡片，集成协议/超级岛/焦点开关探测、Shizuku 授权/一键启动、小米推送（`xmsf`）实时联网状态与「一键恢复小米推送」按钮，并同步更新 `ReliabilityInspector` 与 `LiveUpdateDiagnostics`。

### 三、版本同步与随包附带 Shizuku
- **随包附带官方 Shizuku**：本次发布目录与 GitHub Release 附带官方原版 **`shizuku-v13.6.0-release.apk`**（`moe.shizuku.privileged.api`，`13.6.0.r1086.2650830c`，已在 `SHA256SUMS.txt` 提供校验值），并扩展 `tools/release.ps1` 支持 `-ShizukuApkPath` 自动归档与哈希校验。
- **快速启用超级岛增强步骤（小米 HyperOS 4 免 Root）**：
  1. 安装 `TodoAssistant-Android-v1.4.0.apk` 与随包附带的 `shizuku-v13.6.0-release.apk`；
  2. 打开系统「开发者选项 → 无线调试」，在 Shizuku 内完成配对并点击「启动」激活服务；
  3. 打开待办助手 **「设置 → 外观与锁屏隐私」**，开启 **「启用私有超级岛协议（param_v2）」** 并点击 **「申请 Shizuku 授权」**（建议保持默认「瞬时窗口（推荐）」策略，实时展示模式可选「双卡共存」或「仅超级岛」）。
- **Windows 端版本号同步升级至 `v1.4.0`**，保持与 Android 端局域网加密同步协议 100% 兼容。

---

## [1.3.0] - 2026-12-04

双端全面焕新统一品牌视觉（**「05 琉璃叠卡」**应用图标），并对 Android 端（HyperOS 4.0 / Android 17）超级岛实时更新卡片、4 档展示模式、自绘浮卡与强提醒上岛协同完成深度打磨与真机实测。

### 双端统一品牌图标（「05 琉璃叠卡」）
- **Android 自适应图标全面焕新**：采用深海蔚蓝至深靛丝绒渐变（`#2563EB → #3730A3 → #1A1744`）配柔和天青/靛蓝环境光晕，叠加两层错落半透明磨砂琉璃卡片与纯净白色对勾（`ic_launcher_background.xml`、`ic_launcher_foreground.xml`），新增系统主题单色矢量图标 `ic_launcher_monochrome.xml` 并接入 `mipmap-anydpi-v26`。
- **Windows 端图标同步**：按 1:1 矢量规格重绘 `windows/TodoAssistant.App/Assets/app.png`（256×256）与多分辨率 `app.ico`（16/24/32/48/64/128/256），统一窗口标题栏、任务栏、系统托盘、Toast 通知与开始菜单快捷方式图标。

### Android 超级岛实时卡片精修与 4 档展示模式
- **4 档实时展示模式自由切换**：在 `DevicePreferencesRepository` 与「设置 → 提醒与勿扰 / 外观」中新增 **「仅超级岛（`island_only`）」** 选项，完整提供 `仅超级岛` / `岛+浮卡` / `双卡共存` / `仅彩色卡` 4 档模式，优化 `IosSegmentedControl` 在 4 项分段下的字体紧凑排版。
- **超级岛展开卡片视觉精修（`TimerNotifier` + `NotificationIconCache`）**：
  - 去掉右侧圆环大图标，释放主标题、实时倒计时与副标题（统一精简为 `预计 HH:mm 完成` / `共 N 个计时 · 预计 HH:mm 完成` / `已超时 · 原定 HH:mm`）横向呼吸空间；
  - 进度条升级为 **8 段等厚天青 → 湛蓝 → 钴蓝 → 靛蓝梯度渐变**（游标切分段内时最多 9 段且单段严格 `>= 40‰`，彻底规避 HyperOS / AOSP `NotificationProgressDrawable` 分段过密单条回退），搭配自定义 **镂空白蓝游标环**（`progressTrackerGlassRingIcon`）；
  - 底部双按钮在 Android 17+ 启用 `STYLE_ICON_AND_TEXT` 细线矢量小图标（`ic_action_extend_clock` / `ic_action_check`），次按钮「+10 分钟」为净白描边胶囊，主按钮「完成」启用 `EMPHASIS_PRIMARY` 实心主色胶囊；
  - 超级岛左侧圆标采用多层半透明磨砂叠卡矢量 `ic_stat_glass_check` 叠加宝蓝底色 `#2B42B8`，与桌面启动图标高度一致。
- **超级岛自绘浮卡与强提醒上岛协同**：
  - 新增原生 Compose 实时浮卡 `IslandOverlayActivity`（同步「05 琉璃叠卡」图标、大字号标题、`预计 HH:mm 完成` 与渐变进度条），支持 `岛+浮卡` 与 `双卡共存` 模式下点按胶囊快捷交互；
  - `AlarmRingerService` 同步补齐强提醒超级岛伴随/推广胶囊通道，`ReminderNotifier.applyPlatformPrivacy` 统一推广卡片锁屏隐私适配，`ReliabilityInspector` 与 `LiveUpdateDiagnostics` 精准区分「状态栏胶囊与实时活动」与「小米超级岛」权限状态。

---

## [1.2.0] - 2026-12-04

Android 端围绕 HyperOS 4.0（Android 17）日常真机体验完成全面升级：引入系统勿扰分级分流策略、全新定制通知栏卡片与大号胶囊交互、桌面小部件原生 XML 精确排版与环形表盘视觉重构、控制中心 Compose 面板，并同步对齐 Windows 端与跨端「需要处理」统一判定规范（完整设计文档见 [docs/archive/android-v1.2/](docs/archive/android-v1.2/README.md)）。

### 跨端规范与 Windows 对齐
- 新增第 9 份共享黄金测试向量 `spec/vectors/attention_vectors.json` 与纯领域规则 `AttentionRules`（决策 D11），双端统一「需要处理 / 逾期 / 计时进行中 / 今日待办 / 已提醒」判定口径，「仅通知」不再误计入任何红色逾期数字、角标或每日汇总。
- 按决策 D18 将应用内「免打扰时段」统一更名为「夜间静默时段」（`spec/recurrence.md`、Android 与 Windows 设置页/托盘文案同步更新，协议字段保持 100% 向后兼容）。
- 新增跨面语义色规范 `indicatorAccent`（`docs/ui-design-system.md` / `ReminderPresentation` / `TaskRowModel`），未到点强提醒在今日、计划、详情与小部件统一呈现红色圆圈描边与 `⏰ 强提醒` 标识。

### Android 系统勿扰分流、强提醒与定制通知栏卡片升级
- 新增系统勿扰实时监听 `SystemDndMonitor`、纯 JVM 投递规划器 `DeliveryPlanner`（覆盖 4 档系统勿扰 × 3 档铃声模式 × 闹钟音量 × 3 档策略）与 Room v6 本机表 `dnd_silenced_log`：
  - 默认「按级别分流」策略：系统勿扰期间「仅通知」静默收敛至 `quiet_v2` 单张汇总卡；「需确认」保留常驻卡并提供 30 分钟节流双短脉冲轻振（`ReminderHapticsPlayer`）；「强提醒」在系统允许闹钟时照常响铃置顶；
  - 系统处于完全静音或闹钟音量为 `0` 时，在可靠性中心、今日页、小部件与全屏页给出醒目红色告警；
  - 勿扰结束后静默推送 N13「勿扰期间收到 N 条提醒」摘要卡，任务全部处理后自动清除；
  - 新增设置子页「系统勿扰时」（`SettingsDndStrategyScreen`），支持 Android 14+ 单应用「模式访问权限」单开关直达（SP-2）并严格保护既有 `*_v2` 渠道与 `bypassDnd` 不被重置（SP-1 / D12）。
- 全新定制通知栏卡片（`NotificationCardRenderer` + `TimerLiveForegroundService` + `FOREGROUND_SERVICE_IMMEDIATE`）：适配 HyperOS 4.0 通知容器与深浅色模式，采用 `40dp` 语义圆标、`19.5dp` 粗体标题、`31dp` 等宽实时倒计时读数、`7dp` 圆角进度条与 `46dp` 饱满全宽胶囊操作按钮（亮蓝/警示红主按钮 + 浅灰半透明次按钮），点按启动即时弹出无延迟；强提醒新装渠道绑定 `res/raw/silence_1s.wav` 避免双响；普通仅通知收敛为单张 `NOTIFIED_DIGEST` 卡片并在点击后彻底清空状态，避免 HyperOS 桌面角标虚高。
- 锁屏通知升级为 3 档隐私（显示全部 / 隐藏详情 / 不在锁屏显示，决策 D17），隐藏详情下锁屏仅显示时间且所有操作需解锁，新增 48dp 语义圆形大图标缓存（`NotificationIconCache`）与超时计时后台刷新退避上限（30 分钟内每分、2 小时内每 5 分、2 小时后停止）。
- 可靠性中心接入 `MiuiAppOpsInspector` 反射实时检测小米自启动/锁屏显示/后台弹窗/焦点通知权限（移除手工勾选框），并将「按当前勿扰与音量状态演练提醒」提升至首屏顶部且直观预览三级投递分支。

### Android 桌面小部件视觉重构与快捷设置磁贴升级
- 三大桌面小部件（`TodayTasksWidget` / `TimerWidget` / `QuickAddWidget`）全面升级为 Glance `SizeMode.Exact` 承载原生 XML `RemoteViews`（`WidgetThemeSpec` 深浅色与有界字体缩放），彻底解决 HyperOS 大字号裁切与排版模糊：
  - **今日待办小部件**：采用大号日期抬头 + 极细分割线 + 右上角对称操作圆钮 + 底部「已完成 / 还有N项 ›」双栏结构；列表采用通透背景（仅计时中与强提醒/紧急项柔和底色强调），精确适配 `3×3` 实测高度（顶对齐、`34dp` 行高 + `4dp` 自然行距、`15.5dp` 大字号标题、稳定展示 4 项且上下高亮圆角零遮挡），并新增 `3×2 / 4×2` 专属布局（`widget_today_medium.xml`）与 3 秒乐观勾选态；
  - **一键计时小部件**：全新极简环形表盘设计（`TimerDialBitmapRenderer` 3× 抗锯齿平滑渐变圆环），空闲态中心清晰展示默认时长与快速启动入口，底部配 `5分 / 15分 / 25分` 中性快捷胶囊；计时中实时渲染弧形进度与 `+10分` / 深色 `完成` 胶囊按钮，支持超时警示态、独立 `appWidgetId` 模板配置与 `TimerEmojiGuesser` 关键词推断。
- 快捷设置计时磁贴彻底移除会崩溃/遮挡的 `showDialog(AlertDialog)`，改为半透明原生 Compose 浮层 `TilePanelActivity`；双磁贴均接入锁屏隐私脱敏与统一 `AttentionCounter` 计数，并在「小组件与磁贴」设置页为小米机型提供三步桌面引导与 Android 13+ 一键添加磁贴入口。

### Android 交互、快速添加与页面打磨
- 修复快速添加 `QuickAddSheet` 冷启动默认确认方式被延迟回写覆盖、隐式自然语言解析误降级及分享截断标题被改写问题，并为外部速记补齐深色系统状态栏图标与计时模式独立默认确认方式。
- `TaskDetailSheet` 新增专属计时器视图（逐秒读数、`+5 / +10 分钟` 延长、取消计时）与「已跳过」专属图标及二次确认；`WheelTimePicker` 支持 00↔23/00↔59 循环滚动、固定外部 `时/分` 标注与今日禁止选择过去时间。
- 完善 `PlanScreen` 跨零点自动刷新、滚动隐藏 FAB、标签栏固定「全部」与独立「进行中/已归档」行、批量删除确认与多选态隐藏底栏；补齐重新打开、收件箱排期、删除标签与批量完成全链路 `UndoToken` 撤销。
- 优化设置主列表精简结构（新增「外观与隐私」子页、应用内强提醒铃声试听选择器、超岛实验开关迁至诊断页）、助手页系统语音直切与友好模型名展示，以及助手设置页脏状态离开确认。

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
- 重构实时倒计时为 **零前台服务（Zero-FGS）Android 16/17 标准 Live Update**（`FLAG_PROMOTED_ONGOING` + `Notification.ProgressStyle` + `TimerProgressScheduler`），实测在 HyperOS 4.0 上免企业白名单自动晋升至顶部超级岛胶囊与展开卡片，并保留 HyperOS 超级岛实验开关与自动降级机制（详见 [spike-hyperisland.md](docs/archive/android-v1.1/spike-hyperisland.md)）。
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
- 全面升级 **快速添加（Android `QuickAddSheet`）与任务编辑器（`TaskEditorScreen`）**：Android 速记支持离线/AI 自然语言实时解析预览、底部操作栏紧贴键盘悬浮、渐进式折叠高级选项、催办次数支持「不限次数」与「自定义…」步进对话框，并修复编辑/改期时误补出过去实例与 RRULE 往返丢失问题。
- 新增 4 步首次启动引导（`OnboardingScreen`）与 7 项 **提醒可靠性中心**（`ReliabilityScreen` + 一键 `TestReminderReceiver` 10 秒链路自测 + 正确跳转系统 `ACTION_APP_NOTIFICATION_PROMOTION_SETTINGS`）。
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
