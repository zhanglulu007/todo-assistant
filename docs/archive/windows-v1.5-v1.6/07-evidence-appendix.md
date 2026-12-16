# 07 · 跨端对照、源码证据与事实核查附录

本附录完整归档方案编制过程中的**全量底层源码证据链**，包括：
1. 三轮独立深度核查方法说明；
2. **Windows vs Android 全页面 / 全特性逐行对照矩阵**（含行号证据与对应方案工作项）；
3. **双端设置项（Settings）完整对照表**；
4. **跨端规范（`spec/` / `docs/` / `README` / `CHANGELOG`）承诺履行核查表**；
5. **方案事实核查台账**（初版 18 项偏差更正记录、6 项 WinUI 3 / Win32 免打包技术可行性结论、事件订阅与内存泄漏逐文件排查结论）；
6. **全量 182 个有效工作项编号分布总览**。

> **路径前缀约定**：
> - `A/` = `android/app/src/main/java/com/todoassistant/`
> - `W/` = `windows/TodoAssistant.App/`
> - `WC/` = `windows/TodoAssistant.Core/`

---

## 1. 核查方法论与三轮交叉验证

为确保方案没有信息遗漏或失真，本方案经历了三轮独立交叉核验：

| 轮次 | 核查对象与手段 | 核心产出 |
|---|---|---|
| **第一轮：既有审计吸收** | 完整通读 [`analysis/`](../../../analysis/README.md) 全部 7 份审计报告、抽检实机浅色/深色/窄窗/弹窗截图与 UIA 控件树 | 吸收全部既有 P0（9 项）、P1（16 项 + 跨端差异）、P2 及 12 项实机视觉交互证据（V1–V12），映射为 `S-01..S-38` 与 `U-01..U-16` 基础项 |
| **第二轮：三大独立专项全量深挖** | ① **Android 全特性对齐深挖**：遍历 `android/` 全部 Compose 页面、ViewModel、`widget/`、`tile/`、`reminder/`、`strings.xml`、`AndroidManifest.xml` 与 `CHANGELOG.md`；<br>② **Windows 未登记缺陷与交互深挖**：逐文件通读 `W/Views/*.xaml(.cs)`、`W/ViewModels/*.cs`、`W/Controls/*.cs`、`W/Services/*.cs`、`WC/` 状态机与仓储；<br>③ **方案事实与可行性核查**：对初版方案中 70+ 条行号、函数名、计数断言及 6 项 Win32/WinUI 技术方案逐一核实 | ① 发现初版 4 处 Android 能力漏记/误记，新增 `F-23..F-32`；<br>② 新挖出 **45 项** 原 `analysis/` 与初版均未收录的缺陷和体验断点（`N-17..N-61`，含高危 P1 `N-17` 旧 Toast 复活已完成任务）；<br>③ 检出并更正初版 18 处表述偏差（如 `S-02` D5 静默通知条款、`S-05` 字典类型、`N-16` 调色板路径等），确认 ~50 项核心断言完全准确 |
| **第三轮：跨端源码落点复核** | 直接核验 Android `TodoRepository.kt` 中的 `LocalBackupBundle` JSON 备份结构、`AdhocTimerDao`（`adhoc_timer_tasks`）、`timer_template_meta` 及 `spec/recurrence.md` 原文条款 | 确保 Windows 端备份格式（`F-14`）、临时倒计时（`F-23`）、计时模板元数据（`F-25`）与 Android 端本地表设计及跨端 LWW 协议 100% 兼容 |

---

## 2. Windows vs Android 全特性逐项对照矩阵

### 2.1 今天页（Android `TodayScreen` vs Windows `TodayPage`）

| 特性 / 交互细节 | Android 实现证据 | Windows 现状 | Windows 代码证据 | 方案工作项 |
|---|---|---|---|---|
| `-1…+5` 天日期切换条（带待办圆点计数、`selectDate`、「回到今天」） | `A/ui/today/TodayViewModel.kt:120-125, 228-236`；`TodayScreen.kt:253-270, 319-326` | **缺失**（仅固定显示当日） | `W/ViewModels/TodayViewModel.cs:104` | `U-08`、`I-03` |
| 公历 + 农历 + 节假日/调休副标题 | `A/ui/today/TodayScreen.kt:227-242` | **具备** | `W/ViewModels/TodayViewModel.cs:314-320` | —（保留） |
| 顶部完成进度环（统计口径一致） | `A/ui/today/TodayScreen.kt:203-206, 807` | **部分**（纯文本胶囊，且与底部已完成计数口径不一致） | `W/ViewModels/TodayViewModel.cs:130-138` | `U-08`、`N-40` |
| 同周期任务多次逾期合并为「已错过 N 次」单行 | `A/ui/today/TodayViewModel.kt:481-500` (`mergeRecurringAttentionItems`) | **缺失**（逐条平铺展示） | `W/ViewModels/TodayViewModel.cs:109` | `F-13`、`U-08` |
| 需要处理区批量「全部标记完成 / 全部推迟至今晚」+ 整批撤销 | `A/ui/today/TodayScreen.kt:407-425`；`TodayViewModel.kt:409-449` | **缺失** | — | `F-12`、`U-08` |
| 需要处理区超 3 条默认折叠 +「还有 N 项 ▾」 | `A/ui/today/TodayScreen.kt:207-212, 479-506` | **缺失**（全量展开） | `W/Views/TodayPage.xaml:198` | `F-12`、`U-08` |
| 行级快捷手势（右滑完成、左滑 +10m/改期） | `A/ui/today/TodayScreen.kt:1152-1213` | **不适用触屏**（但缺少等价列表键盘快捷键） | — | `I-11` |
| 行操作菜单（完成 / 10分 / 今晚 / **改时间…** / 跳过 / 编辑 / 删除） | `A/ui/today/TodayScreen.kt:1431-1482` | **部分**（有稍后预设与更多菜单，**无「改时间…」**） | `W/Views/TodayPage.xaml.cs:132-191` | `F-03`、`I-07` |
| 任意日期时间改期「改到…」及收件箱行内「安排…」 | `A/ui/today/TodayViewModel.kt:374-393` (`RescheduleDateSheet`) | **缺失**（收件箱仅能打开完整编辑弹窗改类型） | `W/Views/TodayPage.xaml:489-516` | `F-03`、`I-07` |
| 全动作撤销（完成 / 跳过 / 推迟 / 今晚 / 改期 / 删除） | `A/ui/today/TodayViewModel.kt:306-407` | **部分**（仅完成/跳过可重开，推迟/今晚/删除无撤销） | `W/ViewModels/TodayViewModel.cs:227-303` | `I-09`、`E-02b` |
| 进行中计时卡操作（完成 / +10 / **+5** / **取消**） | `A/ui/today/TodayScreen.kt:535-543` | **部分**（仅 `+10分` 与 `完成`，无 `+5` 和 `取消`） | `W/Views/TodayPage.xaml:172-173` | `F-24`、`U-10` |
| 收件箱预览（3 条 +「查看全部」跳转） | `A/ui/today/TodayScreen.kt:626-674` | **部分**（全量平铺，无跳转链接，且缺标签与子任务展示） | `W/Views/TodayPage.xaml:466-523` | `F-24`、`U-08` |
| 明日预览分组 + 空状态展示「明天第一项」 | `A/ui/today/TodayScreen.kt:604-615, 677-712` | **缺失**（今日为空时整页空白提示，即使明日有任务） | `W/Views/TodayPage.xaml:526-556` | `N-06`、`I-03`、`U-08` |
| 今日已完成折叠区 | `A/ui/today/TodayScreen.kt:715-745` | **具备**（含行内「撤销」重开按钮） | `W/Views/TodayPage.xaml:566-599` | —（保留并对齐口径） |
| 通知权限 / 可靠性警示横幅 | `A/ui/today/TodayScreen.kt:332-370` | **缺失**（仅藏在系统诊断页，首页无提醒被拦截告警） | `W/Services/NotificationService.cs:141-147` | `F-22`、`U-08` |
| 跨午夜自动翻转日期与查询窗口 + 时区变更监听 | `A/ui/today/TodayViewModel.kt:201-226` (`startMidnightRolloverLoop`) | **缺失**（仅在 `LoadAsync` 时算日期头，常驻跨夜不刷新） | `W/ViewModels/TodayViewModel.cs:88, 114` | `N-08`、`I-03` |
| 卡片行内直接展开并勾选子任务 | 仅展示子任务进度计数，勾选在详情弹层 | **Windows 独有优势** | `W/Views/TodayPage.xaml:300-320` | —（保留） |

### 2.2 计划页 vs 全部页（Android `PlanScreen` vs Windows `AllTasksPage`）

| 特性 / 交互细节 | Android 实现证据 | Windows 现状 | Windows 代码证据 | 方案工作项 |
|---|---|---|---|---|
| 四分段视图：`即将到来`（14 天按日分组）/ `收件箱` / `全部` / `已完成`（30 天） | `A/ui/plan/PlanViewModel.kt:29-34, 125-135`；`PlanScreen.kt:138` | **缺失**（仅有平铺的「全部」页） | `W/ViewModels/AllTasksViewModel.cs:125` | `F-01`、`I-01` |
| 搜索范围覆盖标题 + 备注 + **子任务标题** + **标签名**（防输入法掉字） | `A/ui/plan/PlanViewModel.kt:141-147`；`PlanScreen.kt:169` | **部分**（仅 `LIKE` 查标题与备注，且未转义 `%`/`_`） | `WC/Data/TodoRepository.cs:1091-1094` | `F-08`、`S-21` |
| 搜索关键词文本高亮 | `A/ui/plan/PlanScreen.kt:1363-1374` (`buildHighlightedText`) | **缺失** | — | `F-08` |
| 4 档排序：`下次提醒` / `创建时间` / `标题` / `类型`（持久化） | `A/ui/plan/PlanViewModel.kt:42-47, 183-195` (`PlanSortOrder`) | **缺失**（写死 `archived ASC, updated_at_ms DESC`，勾选子任务即乱序） | `WC/Data/TodoRepository.cs:1101` | `F-07`、`I-23`、`N-48` |
| 标签筛选条支持直接新建标签与删除标签 | `A/ui/plan/PlanScreen.kt:466-543, 760-790` | **部分**（仅 `ComboBox` 过滤，且下拉项无颜色圆点，无增删管理） | `W/Views/AllTasksPage.xaml.cs:198-211` | `F-05`、`U-06` |
| `进行中` / `已归档` 独立视图切换 | `A/ui/plan/PlanScreen.kt:437-462` | **部分**（「含已归档」开关混排，仅归档存在时空态误报暂无待办） | `W/ViewModels/AllTasksViewModel.cs:136-138` | `F-01`、`I-23`、`N-39` |
| 多选模式与批量操作（批量完成 / 归档 / 打标签 / 删除，≥2 条确认 + 整批撤销） | `A/ui/plan/PlanScreen.kt:366-405, 836-855`；`PlanViewModel.kt:344-405` | **缺失** | — | `F-04` |
| 从「已完成」历史恢复任务（带撤销） | `A/ui/plan/PlanViewModel.kt:302-314` | **缺失**（仅能看到当日已完成） | `W/Views/TodayPage.xaml:590` | `F-01` |
| 归档 / 删除任务带撤销 | `A/ui/plan/PlanViewModel.kt:316-341` | **部分**（删除有浮层确认但无撤销；归档无确认也无撤销） | `W/ViewModels/AllTasksViewModel.cs:212-224` | `I-09` |
| 9 档触发类型筛选芯片 & 列表行一键「开始计时」 | 无独立触发类型芯片条 | **Windows 独有优势** | `W/Views/AllTasksPage.xaml.cs:158-179`；`AllTasksViewModel.cs:205-210` | —（保留到计划页「全部」段） |

### 2.3 任务详情与编辑器（Android `TaskDetailSheet` / `TaskEditorScreen` vs Windows `TaskEditorDialog`）

| 特性 / 交互细节 | Android 实现证据 | Windows 现状 | Windows 代码证据 | 方案工作项 |
|---|---|---|---|---|
| 独立查看态详情面板（实时倒计时状态卡、规则/日历归属卡、快捷推迟/改期/完成/跳过） | `A/ui/detail/TaskDetailSheet.kt:285-765` | **缺失**（点击卡片直接弹出重型编辑弹窗） | `W/Views/TodayPage.xaml.cs:105-111` | `I-04`、`F-02` |
| 详情备注内 URL 自动识别与可点击跳转 | `A/ui/detail/TaskDetailSheet.kt:396-420` | **缺失**（纯文本输入框） | `W/Views/TaskEditorDialog.xaml` | `F-26`、`I-04` |
| 已跳过实例「恢复本次任务？」确认与恢复 | `A/ui/detail/TaskDetailSheet.kt:751-760` | **缺失** | — | `F-27`、`I-04` |
| 任务实例执行历史与多设备来源归因 | **双端均未在 UI 展示**（Windows 仓储已有方法但零调用） | **仓储已备、UI 缺失** | `WC/Data/TodoRepository.cs:1326, 1349` | `F-02`（B 类桌面增强） |
| 编辑器未保存修改关闭拦截（「放弃修改 / 继续编辑」） | `A/ui/editor/TaskEditorScreen.kt:222-223, 970-990` | **缺失**（按 `Esc` 或「取消」直接静默丢弃全部修改） | `W/Views/TaskEditorDialog.xaml:8-11` | `N-01`、`I-05` |
| 编辑中有未保存改动时点「归档」先提示保存 | `A/ui/editor/TaskEditorScreen.kt:998-1017` | **缺失**（直接归档并关闭，丢弃表单未存改动） | `W/Views/TaskEditorDialog.xaml.cs:891-897` | `N-34`、`I-05` |
| 所选提醒时间早于当前时间的内联警告 +「改到明天同一时间」 | `A/ui/editor/TaskEditorScreen.kt:231, 482` | **缺失**（允许直接保存过去时间，已过提前提醒被静默丢弃） | `W/Views/TaskEditorDialog.xaml.cs:782-829` | `N-22`、`I-05` |
| 子任务重命名与上下排序调整 | `A/ui/editor/TaskEditorScreen.kt:671-697` | **缺失**（仅支持新增、勾选、删除） | `W/Views/TaskEditorDialog.xaml.cs:569-629` | `F-29`、`I-05` |
| 任意自定义提前提醒分钟数添加 | `A/ui/editor/TaskEditorScreen.kt:1487-1534` | **部分**（仅能勾选 4 个固定预设；能保留已有自定义芯片但无法新建） | `W/Views/TaskEditorDialog.xaml:198-206` | `I-05` |
| 任务自身时区展示与按任务时区无损回显编辑 | `A/ui/editor/TaskEditorScreen.kt:809` | **缺陷**（回显用系统本地时区 `ToLocalTime()`，保存用任务时区，跨时区即漂移） | `W/Views/TaskEditorDialog.xaml.cs:167-175, 748` | `N-19`、`I-05` |

### 2.4 计时页（Android `TimerScreen` vs Windows `TimerPage`）

| 特性 / 交互细节 | Android 实现证据 | Windows 现状 | Windows 代码证据 | 方案工作项 |
|---|---|---|---|---|
| 临时快速倒计时（5/10/15/25/45/**自定义分钟+名称**，不存为永久模板，完成后自动软删） | `A/ui/timer/TimerScreen.kt:242-308, 490-499`；`AdhocTimerDao`；`TodoRepository.kt:1806` | **缺陷**（仅固定 4 档无自定义，且**创建永久模板「N 分钟快速倒计时」同步污染手机端**） | `W/ViewModels/TimerViewModel.cs:108-134` | `F-23`、`N-28` |
| 计时模板 Emoji 图标与标题智能猜测 | `A/ui/timer/TimerTemplateSheet.kt:61-89` (`TimerEmojiGuesser`)；本地表 `timer_template_meta` | **缺失** | — | `F-25`、`E-03` |
| 模板更多操作：再开一个 / 编辑 / **复制** / **前移** / **后移** / 删除（带撤销） | `A/ui/timer/TimerScreen.kt:509, 611-658`；`TimerViewModel.kt:171, 216` | **部分**（仅开始、编辑、删除确认无撤销；双击开始会误开两个） | `W/Views/TimerPage.xaml:288-309` | `F-25`、`N-26`、`I-09` |
| 常用预置模板去重隐藏 +「全部添加」 | `A/ui/timer/TimerScreen.kt:394-465` | **缺陷**（已存在「洗衣服」仍显示 `+ 洗衣服 · 45 分`，连点重复创建） | `W/ViewModels/TimerViewModel.cs:171-187` | `N-27`、`U-10`、`F-25` |
| 运行中计时支持 `+5` / `+10` / `完成` / `取消` | `A/ui/timer/TimerViewModel.kt:243-268` | **部分**（计时页缺 `+5`，今天页缺 `+5` 与 `取消`，两页样式尺寸不一致） | `W/Views/TimerPage.xaml:132-138` | `U-10`、`F-24`、`N-59` |

### 2.5 速记与智能助手（`QuickAdd` & `AiAssistant`）

| 特性 / 交互细节 | Android 实现证据 | Windows 现状 | Windows 代码证据 | 方案工作项 |
|---|---|---|---|---|
| 速记输入 **300ms 实时离线自然语言解析预览**（支持取消单条识别、手动预设优先） | `A/ui/quickadd/QuickAddSheet.kt:299-327, 696` | **缺失**（今天页内联速记完全无解析；速记浮窗必须手动按 `Ctrl+Enter` 走 AI） | `W/ViewModels/TodayViewModel.cs:166-218`；`QuickAddWindow.xaml.cs:260-280` | `F-18`、`U-13` |
| 速记时间预设含「周末」与「自定义…」，带「更多选项」转完整编辑器 | `A/ui/quickadd/QuickAddSheet.kt:702-812` | **部分**（仅 1小时后 / 今晚 / 明天09:00 / 收件箱 4 项） | `W/Views/QuickAddWindow.xaml:92-111` | `U-13`、`U-08` |
| 智能助手最近多轮对话历史记录与一键清空 | `A/ui/ai/AiAssistantScreen.kt:1011-1022`；`AiAssistantViewModel.kt:134` | **缺失**（单次覆盖式面板） | `W/Views/AiAssistantPage.xaml` | `F-28`、`U-11` |
| 语音转写失败后保留录音支持一键重试 / 切换系统语音 | `A/ui/ai/AiAssistantViewModel.kt:377` | **缺失**（失败后音频丢弃，且录音前未预检 ASR 配置） | `W/ViewModels/AiAssistantViewModel.cs:568-581` | `F-28`、`S-31` |

### 2.6 系统通知按钮与提醒呈现（`ReminderPresentation` vs `NotificationService`）

| 提醒类别 | Android 通知动作组（`A/domain/presentation/ReminderPresentation.kt`） | Windows Toast 现状（`W/Services/NotificationService.cs:756-758`） | 偏差影响与方案工作项 |
|---|---|---|---|
| `confirm` / `alarm` 到点 | `完成` · `10 分钟后` · `今晚`（`:115-117, 142-144`） | 固定三按钮：`完成` · `10分钟后` · `1小时后` | 缺「今晚」与可选「跳过」；`alarm` 已有 `scenario="alarm"` 但缺循环铃声 → `F-10` |
| `notify` 仅通知 | `完成` · `1 小时后`（`:167-168`） | 同上固定三按钮 | 按类型精简对齐 → `F-10` |
| `timer` 倒计时到点 | `完成` · `+5 分钟` · `+10 分钟`（`:60-62`） | 同上固定三按钮（走 `SnoozeOccurrenceAsync` 而非延长语义） | 改为 `+5` / `+10` 延长语义并修正延长后时长文案 → `F-10`、`N-11`、`N-53` |
| `deadline` 提前预警 | `知道了` · `已完成`（`:190-191`） | 同上固定三按钮（首按钮即 `完成`） | **易误触**：点提前 3 天预告的「完成」会直接终结截止任务本身 → `N-23`（M2 优先修） |
| 应用内完成后撤销已弹通知 | 本地完成/跳过/删除立即清除系统通知栏对应通知 | **严重漏撤**：仅远端同步合并和点 Toast 自身时移除；本地操作不移除，且点残留 Toast 的推迟会**复活已终态任务** | **P1 高危缺陷** → `N-17`（M1 热修） |
| 每日错过汇总通知 | 支持「全部清除」与查看 | 仅「查看今日待办」（`:792-800`） | 保持简洁，确保静默顺延对齐 → `S-02` |
| 展示状态文案黄金向量 | 实现 `ReminderPresentation` 并通过 `presentation_vectors.json`（42 条） | **未实现**（8 / 9 份向量） | M5 移植并接入第 9 份黄金向量 → `E-02a` |

---

## 3. 双端设置项（Settings）完整对照表

### 3.1 双端已对齐的设置组（13 组）
外观主题（跟随系统/浅/深）、默认提醒方式、默认催办间隔、默认最多催办次数、默认日历同步模式、夜间静默（总开关/起止时间/强提醒穿透）、每日错过汇总（开关/时间/发送测试）、LLM 接口地址/模型/API Key/连通性测试、ASR 提供商/接口地址/模型/独立 Key、优先离线解析开关、已配对设备列表与解除配对。
- Android 证据：`A/data/preferences/DevicePreferencesRepository.kt:1001-1024`。
- Windows 证据：`WC/Settings/SettingsStore.cs:13-42`、`W/Views/SettingsPage.xaml:24-725`。

### 3.2 Android 已有、Windows 缺失的设置项

| Android 设置键 / 功能 | Android 代码位置 | 桌面端相关性评估 | 处置计划 |
|---|---|---|---|
| 本地数据备份（JSON 导出与合并导入） | `A/ui/settings/SettingsSubPages.kt:1642-1714`；`TodoRepository.kt:2708` (`LocalBackupBundle`) | **高**：双端格式完全可互通 | `F-14`（M4 落地同构 JSON 互导 + 自动快照） |
| `timer_default_ack_mode`（计时默认提醒方式） | `SettingsSubPages.kt:257` | **高**：Windows 目前硬编码 `Confirm`（`TimerViewModel.cs:129`） | `F-30` / `I-06`（M3） |
| `quick_add_default_preset`（速记默认时间） | `SettingsSubPages.kt:278` | **高**：Windows 固定选第 0 项「1 小时后」 | `F-30` / `I-06`（M3） |
| `default_lead_reminders_json`（截止默认提前提醒） | `SettingsSubPages.kt:300` | **中–高**：Windows 编辑器固定默认勾选 `3d/1d/2h` | `F-30` / `I-06`（M3） |
| `plan_sort_order`（计划页排序持久化） | `A/ui/plan/PlanViewModel.kt:253-256` | **高**：配合计划页上线 | `F-07` / `F-30`（M4） |
| `quiet_hours_extra_windows_json`（多段静默如午休） | `SettingsSubPages.kt:571` | **中**：Android 本地增强设置（不在跨端 `spec/` 中） | `F-30`（M4） |
| `alarm_ringtone_uri` / `alarm_ring_timeout_seconds` | `SettingsSubPages.kt:391-435` | **中**：桌面端映射为系统 `Looping.Alarm*` 音效选择 | `F-10` / `F-30`（M4） |
| `lockscreen_privacy_mode`（锁屏通知隐私） | `SettingsSubPages.kt:1869` | **低–中**：WinRT 无单通知锁屏遮蔽 API，提供隐私文案模式与系统跳转 | `F-32`（M4） |
| 系统日历同步开关 / 立即同步 / 清除日历事件 | `A/ui/screens/SettingsViewModel.kt:587-619` | **无原生对应**：Windows 无内置本地日历写入集成 | `N-02` 先收进高级并注明「仅 Android 生效」；`F-16` 可选做 ICS 导出 |
| 触感反馈、超级岛/实时胶囊模式、桌面小组件/磁贴、HyperOS AI 键、手动远端端点（客户端专用） | `SettingsSubPages.kt:802-837, 1894-1920, 2093`；`SettingsViewModel.kt:707` | **平台不适用**（Windows 为同步服务端） | 不移植 |

### 3.3 Windows 独有设置与参数差异
- **Windows 已有 UI 的独有项**：开机自动启动（`SettingsPage.xaml:73-89`）、全局速记热键开关（`:114-133`，待扩展键位录制 `I-24`）、一键添加防火墙规则（`:658`）、打开本地数据目录（`:745`）、LLM 模型预设下拉（`:470-477`）。
- **`settings.json` 已有字段但无 UI**：`DeviceName`、`SyncPort`（默认 52817）、`UdpDiscoveryPort`（默认 52818）（`WC/Settings/SettingsStore.cs:14-16`），可在 `U-09`「设置 › 高级」中按需暴露只读或高级编辑。
- **取值范围不一致**：催办间隔 `DefaultNagIntervalMinutes` 在 Windows 允许最大 `240`，Android 钳位 `1..180`（`A/ui/editor/TaskEditorViewModel.kt:702`），将在 `E-10` 中统一规范说明。

---

## 4. 跨端规范与文档承诺核查表

| 规范 / 文档出处 | 明确承诺内容 | Windows 当前实际行为与证据 | 核查结论 | 对应工作项 |
|---|---|---|---|---|
| [`spec/recurrence.md:208-213`](../../../spec/recurrence.md) | 夜间静默抑制（v1.1 D5）时：① 仍执行 `onFire` 落库；② **必须投递静默非弹窗通知**；③ 将后续催办 `nextFireAtMs` 延后至静默结束；④ 每日汇总若落入静默期同样延后 | 仅记 `quiet_hours_suppressed` 日志：既**无静默通知**，也**未调用 `ComputeDeferredNextFireMs`**，导致夜间催办耗尽变 `MISSED`（`W/Services/ReminderOrchestratorService.cs:250-258, 557-585`） | **违反规范 MUST** | `S-02`（M1） |
| [`spec/recurrence.md:176`](../../../spec/recurrence.md) | 全局速记快捷键默认 `Alt+Shift+Space`，且**用户可配置（configurable）** | 修饰键与虚拟键码在 `W/Services/GlobalHotkeyService.cs:88` 硬编码，仅提供启用/禁用布尔开关 | **未兑现可配置承诺** | `I-24` / `F-31`（M3） |
| [`spec/data-model.md:151`](../../../spec/data-model.md) | 撤销/恢复操作应还原先前状态，并在 `action_logs`（`reopen`）中写入 `{"undo":true,"from":...}` 载荷 | `WC/Data/TodoRepository.cs:862-868` 仅做简单重置且写入 `payload = null`，不删除自动生成的下一条间隔实例 | **部分背离规范** | `N-61`（M3）→ `E-02b`（M5） |
| [`spec/ai-assistant.md:48, 73-75`](../../../spec/ai-assistant.md) | 支持 `asrProvider=system` 或在禁用云端语音时顺畅引导使用 Windows `Win+H` 听写 | 录音按钮点击前不预检，录完才抛错；无一键唤起或聚焦输入框引导 `Win+H` 流程 | **体验断层** | `S-31`（M2） |
| [`docs/ui-design-system.md §1–§4`](../../../docs/ui-design-system.md) | iOS 语义强调色（`#007AFF`/`#0A84FF`）、绿色开关、无底线输入框、分组圆角列表容器、编辑器未保存返回拦截 | `App.xaml` 50+ 系统覆盖键失效；全部页一任务一独立卡片且常驻 3–4 按钮；编辑器 `Esc` 直接丢改动 | **视觉与交互未达规范** | `U-01`、`U-05`、`I-05`、`I-07` |
| [`windows/README.md:15`](../../../windows/README.md) | 提及托盘「免打扰模式」、声称 D5 已接入、提及开始菜单快捷方式、遗漏 `ai_secrets.json` | 托盘实际为「夜间静默时段」（`TrayIconService.cs:204`）；无开始菜单 `.lnk`（走纯注册表 COM） | **文档漂移** | `E-10` |
| [`CHANGELOG.md:162-163`](../../../CHANGELOG.md) | 将「离线/AI 自然语言实时解析预览」表述为双端特性；将引导页写为「3 步」 | 实时离线解析预览仅 Android 实现；Android 引导实际为 4 页（`OnboardingScreen.kt:133`） | **文档漂移** | `F-18`、`E-10` |

---

## 5. 方案事实核查台账与技术可行性结论

### 5.1 初版方案 18 项事实核查更正记录（均已在正文中修正）

| # | 初版方案中的表述 | 核查结论 | 源码真实证据 | 本版修正方式 |
|---:|---|---|---|---|
| 1 | `S-02` 初版写"静默期间不执行 `onFire`、不进 `Fired`" | **与规范冲突** | `spec/recurrence.md:209-212` 明确规定先执行 `onFire` 落库、**投递静默通知**，再将后续 `nextFireAtMs` 推迟至静默结束 | 已重写 `01 · S-02`：严格按规范执行 `onFire` + `SuppressPopup` 静默 Toast + 催办延后 |
| 2 | `F-02` 初版标称 Android `TaskDetailSheet` 已有实例历史 | **有误** | `A/ui/detail/TaskDetailViewModel.kt:32-34` 仅订阅当前实例与标签，无历史 UI；而 `WC/Data/TodoRepository.cs:1326, 1349` 已有查询方法 | `04 · F-02` 已更正：实例历史与设备归因标记为双端新增的 B 类桌面增强 |
| 3 | `F-07` 初版写 Android 排序含「最近更新」 | **有误** | `A/ui/plan/PlanViewModel.kt:42-47` 四档为：`下次提醒`、`创建时间`、`标题`、`类型` | `04 · F-07` 已对齐 Android 四档排序 |
| 4 | `F-14` 初版写 Android 无数据导出备份 | **有误** | `A/ui/settings/SettingsSubPages.kt:1642-1714` 与 `TodoRepository.kt:2708` 已实现 `LocalBackupBundle` JSON 导出与 LWW 合并导入 | `04 · F-14` 升级为 A 类跨端互通功能，采用完全相同的 JSON 信封结构 |
| 5 | `F-18` 初版写 Android 仅分享文本有解析 | **低估** | `A/ui/quickadd/QuickAddSheet.kt:299-327` 已实现 300ms 防抖实时离线自然语言解析预览与手动覆盖 | `04 · F-18` 升级为 A 类双端对齐功能，统一 300ms 防抖与交互 |
| 6 | `N-16` / `U-07` 初版写"新建标签不轮换颜色"并另拟新色板 | **部分有误** | `W/Views/TaskEditorDialog.xaml.cs:661` 已按 `_allTags.Count % 8` 轮换 `UiModels.cs:12-22` 的 8 色调色板；单色蓝源于 AI 执行器（`AiOperationExecutor.cs:174`）与同步缺色兜底（`TodoRepository.cs:1719`） | `01 · N-16` 与 `02 · U-07` 已更正：保留现有 `TagBadgeItem.Palette`，补齐 AI/同步入口按最少使用色分配 |
| 7 | `N-03` / `I-06` 初版写编辑器默认时间"分钟不取整" | **部分有误** | `TaskEditorDialog.xaml.cs:105-106` 已向下取整到 5 分钟 `(Minute / 5) * 5`；速记窗 `:225` 才是原始 `+60min` 不取整 | `01 · N-03` 与 `03 · I-06` 已精确区分两处现状 |
| 8 | `N-01` 初版写"点遮罩会关闭弹窗丢改动" | **不准确** | WinUI 3 `ContentDialog` 为模态框，点击遮罩不会关闭；仅 `Esc` 或「取消」会无提示丢改动 | `01 · N-01` 已删去"点遮罩" |
| 9 | `S-05` 初版写"`_recentActivations` 改为 `ConcurrentDictionary`" | **类型已存在** | `W/Services/NotificationService.cs:35` 已是 `ConcurrentDictionary`，缺陷在于 `:511-517` 先读后写非原子 | `01 · S-05` 已改为替换非原子读写为 `TryAdd` |
| 10 | `N-11` 初版写计时到点点 Toast 推迟会导致结束时间不同 | **影响描述不准** | 应用内 `+10` 已走 `Extend`；仅 Toast 走 `Snooze`，而对已到点计时 `max(now, due)+N` 与 `now+N` 结果一致 | `01 · N-11` 已更正为语义一致性与提供 `+5/+10` 专属按钮 |
| 11 | `S-08` 初版漏列编辑弹窗 `ShowAsync` 位点 | **位点不全** | 除新建与二维码外，各页编辑与 AI 删除确认另有 7 处 `ShowAsync` | `01 · S-08` 已补齐全量 12 处调用点 |
| 12 | `02` 初版写"38 处硬编码色，目标 ≤3" | **统计口径不严** | 实测匹配 45 行（扣 `Transparent` 39 行），其中标题栏按钮色 14 行与调色板 8 行为合法字面量 | `02` 已给出精确正则并豁免合法字面量，其余业务代码目标清零 |
| 13 | `U-14` 初版写"17 份 UIA 树从 72 降为 0" | **口径混同** | 8 个独立界面合计为 `72`；17 份导出文件含浅/深/窄窗重复，合计为 `140` | `02 · U-14` 与 `05` 门槛表已同时写明两个数字口径 |
| 14 | `I-07` 初版写完成"最近一次实例" | **措辞歧义** | Android `PlanViewModel.kt:343` 实为完成"最早一个非终态实例（含逾期）" | `03 · I-07` 已精确对齐 |
| 15 | `05` 初版写 CI "只跑 Core 测试和 Fuzzer" | **范围不准** | `.github/workflows/ci.yml` 还有 `android-tests` job；仅 Windows job 未编译 App | `05 · E-07` 已限定为 Windows job |
| 16 | `U-01` 初版称覆盖 `SystemAccentColor` 能"一次修好全家族包括黑字" | **技术不完整** | 浅色默认强调色取 `Dark1`、深色取 `Light2`，且按钮黑字由独立的 `TextOnAccentFillColorPrimary` 决定 | `02 · U-01` 已详列 `Dark1`/`Light2` 映射并将方案 C 列为必做项 |
| 17 | `U-02` 初版拟设 `RequestedTheme` 或 `dialog.Resources` 修遮罩 | **不足以生效** | 各弹窗已设 `RequestedTheme=ActualTheme` 仍呈亮灰；遮罩挂在应用级树且用 `ContentDialogSmokeFill` | `02 · U-02` 已改为双主题字典同步覆盖 + `Opened` 视觉树兜底 |
| 18 | `E-06` 初版泛称"主页面启用缓存" | **细节补充** | `AiAssistantPage.xaml.cs:41` 已设 `Required`，其余 5 页未开 | `05 · E-06` 已注明"除已开启的 AI 页外其余主页面" |

### 5.2 六项 WinUI 3 / Win32 免打包关键技术可行性核验

| 技术项 | 可行性结论 | 关键约束与实施要点 |
|---|---|---|
| **① `App.xaml` 强调色与原生控件覆盖（`U-01`）** | **可行（需组合方案）** | 后置合并 `FluentOverrides.xaml` + 正确映射 `SystemAccentColorDark1`（Light）/ `SystemAccentColorLight2`（Dark）+ 必做 `TextOnAccentFillColorPrimaryBrush` 与 `TextBox` 轻量样式覆盖；M0 用 `ThemeProbe` 像素实测敲定 |
| **② `ContentDialog` 深色遮罩修复（`U-02`）** | **可行** | 遮罩层 `SmokeLayerBackground` 绑定 `ContentDialogSmokeFill` 且跟随应用级（系统）主题；需同时覆盖 Light/Dark 应用字典中的 `ContentDialogSmokeFill`，并在 `DialogService` 保留 `GetOpenPopupsForXamlRoot` 视觉树着色兜底 |
| **③ 免打包任务栏跳转列表（`F-21`）** | **可行（有 3 个前提）** | 1) `ICustomDestinationList.SetAppID("TodoAssistant.App")`；2) 因无开始菜单 `.lnk`，必须调用 `SHGetPropertyStoreForWindow` 写入 `PKEY_AppUserModel_RelaunchCommand` / `RelaunchDisplayNameResource` / `RelaunchIconResource`；3) `Program.cs` 补 `--action=` 参数解析与单实例唤醒转发 |
| **④ 免打包任务栏图标角标（`F-21`）** | **可行（有托盘态限制）** | `ITaskbarList3.SetOverlayIcon` 支持 WinUI 3 HWND，须在 `TaskbarButtonCreated` 消息后调用并在 Explorer 重启后重设；窗口隐藏进托盘时无任务栏按钮，由托盘图标状态（`F-09`）互补 |
| **⑤ 免打包通知权限状态检测（`F-11` / `F-22`）** | **已验证可行** | `NotificationService.cs:89-95, 858-865` 已通过显式 AUMID 正常读取 `ToastNotifier.Setting`；注：Windows 不暴露专注助手开关 API，故专注助手采用图文引导说明 |
| **⑥ S0ix 现代待机唤醒通知（`S-34`）** | **可行** | Win32 `RegisterSuspendResumeNotification(hwnd, DEVICE_NOTIFY_WINDOW_HANDLE)` 投递 `WM_POWERBROADCAST` 至现有 `PowerMonitorService` 子类化窗口过程，退出时注销，叠加 60s 墙钟跳变兜底 |

### 5.3 事件订阅与定时器内存泄漏逐文件排查结论

针对"Transient ViewModel 与未缓存 Page 订阅单例事件是否引发内存泄漏"的专项逐行排查结论：**当前代码无真实持久泄漏**，具体核对如下：
- `TodayPage.xaml.cs:47/55`、`TimerPage.xaml.cs:46/54`、`AllTasksPage.xaml.cs:43/51`：`_orchestrator.RemindersUpdated` 均在 `OnNavigatedTo` 订阅、`OnNavigatedFrom` 解绑；页内 `_tickTimer` 也在 `OnNavigatedFrom` 停止（能耗问题仅发生在窗口隐藏到托盘不触发 `OnNavigatedFrom` 时，由 `S-13` 解决）。
- `AllTasksPage.xaml.cs:33`：`ViewModel.TagOptionsRefreshed += ...` 未显式 `-=`，但 `Page` 与 `Transient` ViewModel 生命周期一致，可一并由 GC 回收；在 `E-06` 改为缓存页面/长生命周期 VM 时，须同步移入 `Loaded`/`Unloaded` 或 `OnNavigatedTo`/`From` 成对管理。
- `AiAssistantPage.xaml.cs:93-107`（已缓存页）、`SettingsPage.xaml.cs:58-74`、`DiagnosticsViewModel.cs:52-59`：全部在离开页面时严格成对解绑。
- `SettingsPage` 配对二维码倒计时定时器在 `finally` 块中停止；`ReminderOrchestratorService` 内部定时器在 `Dispose` 中释放。

---

## 6. 全量工作项分布总览

本方案共编目 **183 个编号条目**（其中 `N-60` 已并入 `S-02`，实际 **182 个有效工作项**），无遗漏映射至 `06-execution-plan.md` 的 M0–M5 排期中：

| 类别前缀 | 编号区间 | 有效数量 | 所在主文档 | 角色与追踪关系 |
|---|---|---:|---|---|
| **`S`**（稳定性与已知缺陷） | `S-01` – `S-38` | **38** | [01-stability-and-defects.md](01-stability-and-defects.md) | 完整吸纳原 `analysis/06` 全部 P0/P1 技术缺陷，集中在 M1–M2 解决 |
| **`N`**（本次复核新发现问题） | `N-01` – `N-61`（`N-60` 并入 `S-02`） | **60** | [01-stability-and-defects.md §9](01-stability-and-defects.md) | 问题登记台账；其中数据/提醒高危项（如 `N-17`、`N-18`、`N-24`、`N-36`、`N-37`）在 M1–M2 独立排期，交互与视觉项指向具体 `U-xx` / `I-xx` / `F-xx` 在 M3–M4 闭环，避免工时重复计算 |
| **`U`**（界面与视觉升级） | `U-01` – `U-17` | **17** | [02-ui-visual-upgrade.md](02-ui-visual-upgrade.md) | 覆盖原 `V1–V12` 实机视觉缺陷、设计令牌、分组组件库、6 大页面重塑、动效与无障碍 |
| **`I`**（用户交互逻辑重构） | `I-01` – `I-25` | **25** | [03-interaction-redesign.md](03-interaction-redesign.md) | 覆盖导航重组、主从详情面板、渐进式编辑器、全链路撤销、防重复提交、浮层横幅、键盘流与术语格式统一 |
| **`F`**（功能完善与跨端对齐） | `F-01` – `F-32` | **32** | [04-feature-roadmap.md](04-feature-roadmap.md) | 覆盖 Android 全量特性对齐（A 类）、桌面原生增强（B 类）及跨端模型演进草案（C 类） |
| **`E`**（工程质量与交付保障） | `E-01` – `E-10` | **10** | [05-engineering-quality.md](05-engineering-quality.md) | 覆盖 Presentation 可测试分层、第 9 份黄金向量、SQLite 迁移框架、UI 自动化审计脚本、能耗预算与 CI 门禁 |
| **合计** | | **182** | | 全量排入 [06-execution-plan.md](06-execution-plan.md)（总计 `≈ 125 人日`，精简方案 `≈ 105 人日`） |
