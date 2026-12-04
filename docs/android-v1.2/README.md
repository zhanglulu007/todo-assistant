# Android v1.2 · 系统集成、交互逻辑与勿扰适配改进方案

> **目标**：在 `v1.1.0` 正式版基础上，完成三项升级：
> 1. 重新设计**桌面小部件、状态栏通知（含超级岛 / Live Update）、锁屏通知**；
> 2. 修复**用户交互问题与运行逻辑缺陷**；
> 3. 针对「**系统勿扰常开**」的使用习惯，重构提醒与通知的投递逻辑。
>
> **输入**：[docs/android-v1.1-audit/](file:///D:/Code/BaiduSyncdisk/todo-assistant/docs/android-v1.1-audit/)（小米 15 / HyperOS 4.0 / Android 17 真机采集，共 34 项问题）+ 基于提交 `c2fc15c` 的全量源码复核 + 阶段 0 六项真机实测（[spike-v1.2-verification.md](file:///D:/Code/BaiduSyncdisk/todo-assistant/docs/android-v1.2/spike-v1.2-verification.md)）。
> **状态**：✅ **方案、真机验证与任务规划已全部定稿**（产品决策 D9–D18 与阶段 0 真机 Spike `SP-1`–`SP-6` 均已于 2026-12-02 完成；独立测试包已卸载并通过真机零残留核验；本目录仅含分析与开发文档，未改动任何业务代码）。
> **基线**：`com.todoassistant v1.1.0`（`versionCode=10100`），Glance 1.2.0，`minSdk 34 / targetSdk 36 / compileSdk 37`。

## 文档索引

| 文档 | 内容 |
|---|---|
| [spike-v1.2-verification.md](file:///D:/Code/BaiduSyncdisk/todo-assistant/docs/android-v1.2/spike-v1.2-verification.md) | **阶段 0 真机实测报告（SP-1～SP-6）**：强提醒 `A2` 晋升置顶、新建渠道重置陷阱、系统勿扰矩阵与单开关穿透、HyperOS 角标公式、计时胶囊实拍对比、小组件与磁贴实测、MIUI `AppOps` 自动检测与零残留核验（附图见 [evidence/](file:///D:/Code/BaiduSyncdisk/todo-assistant/docs/android-v1.2/evidence/)） |
| [01-系统集成界面设计.md](file:///D:/Code/BaiduSyncdisk/todo-assistant/docs/android-v1.2/01-系统集成界面设计.md) | 现存 `*_v2` 渠道原地保护策略、强提醒 `A2` 焦点置顶、状态栏胶囊与超级岛、单卡汇总收敛桌面角标、锁屏 3 档隐私与 AOD、今日 / 计时小部件 `SizeMode.Exact` 高度预算、磁贴半透明面板与外部速记 |
| [02-勿扰模式提醒策略.md](file:///D:/Code/BaiduSyncdisk/todo-assistant/docs/android-v1.2/02-勿扰模式提醒策略.md) | 系统勿扰（Zen）+ 铃声模式双状态机制、`SystemDndMonitor` + `DeliveryPlanner` 投递模型、默认策略矩阵、`ACTION_NOTIFICATION_POLICY_ACCESS_DETAIL_SETTINGS` 单开关穿透、MIUI `AppOps` 自动检测、测试矩阵 |
| [03-缺陷修复清单.md](file:///D:/Code/BaiduSyncdisk/todo-assistant/docs/android-v1.2/03-缺陷修复清单.md) | 审计 34 项的源码与真机复核结论 + 新发现 43 项，共 77 项（P0 5 · P1 31 · P2 41），逐条给出文件:行号、实锤根因与定稿修复方案 |
| [04-开发任务分解与验收.md](file:///D:/Code/BaiduSyncdisk/todo-assistant/docs/android-v1.2/04-开发任务分解与验收.md) | 阶段 0 Spike 完成归档 + 20 个开发任务（步骤、涉及文件、估时、验收标准）、版本规划、真机验收清单 `V2-01`–`V2-24`、Windows 跨端影响 |
| [mockups/system-surfaces-v1.2.html](file:///D:/Code/BaiduSyncdisk/todo-assistant/docs/android-v1.2/mockups/system-surfaces-v1.2.html) | 视觉稿：3×3 今日小部件（多态）、3×3 计时小部件（空闲 / 运行 / 超时）、状态栏胶囊、通知卡片、锁屏、勿扰提示 |

## 核心诊断（源码复核 + 阶段 0 真机实测定论）

> 以下结论综合了提交 `c2fc15c` 全量源码复核与 Xiaomi 15（HyperOS 4.0 / Android 17）真机实测结果，是 v1.2 开发实施的直接依据。

| # | 结论 | 证据 | 影响 |
|---|---|---|---|
| K1 | **强提醒「消失」的根因是 `setSilent(true)`，不是系统勿扰。** 去掉 `setSilent(true)` 并叠加 Android 16+ `EXTRA_REQUEST_PROMOTED_ONGOING=true` + `setShortCriticalText("强提醒")`（方案 `A2`）后，强提醒在常驻勿扰下**直接置顶通知栏第 1 位、自动展开大号操作按钮、登上超级岛，并在息屏 AOD 与锁屏置顶区正常显示** | [alarm-confirm-notifications.txt](file:///D:/Code/BaiduSyncdisk/todo-assistant/docs/android-v1.1-audit/dumps/alarm-confirm-notifications.txt)、[sp1-shade-a2-promoted-top.png](file:///D:/Code/BaiduSyncdisk/todo-assistant/docs/android-v1.2/evidence/sp1-shade-a2-promoted-top.png) | `T-B1` 采用方案 `A2` + 排他音频焦点防双响 |
| K2 | **用户手机长期同时处于 `zen_mode=1`（优先勿扰，放行闹钟与提醒）+ 随时切换的 `mode_ringer=0/2`（控制中心静音铃铛）**。勿扰放行 `CATEGORY_REMINDER`，导致「仅通知」在 `ringerMode=NORMAL` 时照样发声；而 `timer_live_v2` 虽 `mIntercept=true`，凭借 `PROMOTED_ONGOING` 超级岛胶囊与置顶卡依然正常展示 | [spike-v1.2-verification.md](file:///D:/Code/BaiduSyncdisk/todo-assistant/docs/android-v1.2/spike-v1.2-verification.md) §2 | `SystemDndMonitor` 同时监听勿扰过滤级别与 `AudioManager.ringerMode`（`T-B2`） |
| K3 | **代码对系统勿扰完全无感知**：全工程没有读取 `currentInterruptionFilter` 或 `notificationPolicy`，只有应用内「免打扰时段」(`QuietHoursEngine`) | 全局检索 `InterruptionFilter`，0 处 | 新增 `SystemDndMonitor` + `DeliveryPlanner`（见 `02`） |
| K4 | **「需要处理 / 逾期」存在 6 套分裂口径**（今日 / 计划 / 汇总 / 桌面角标 / 小部件 / 磁贴），且 `ReminderNotifier` 的 `attentionBadgeCount` 参数从未被任何调用方传入 | `TodoRepository.kt:491-526 / 688-698 / 853-862`、`ReminderNotifier.kt:224` | `N2-03`、`U2-03`、`U2-06`、`W2-04`、`W2-13` 同源统一修复（`T-A1`） |
| K5 | **3×3 小部件真机物理尺寸为 `236.9×245.8 dp`**（`770×799 px @ density=3.25`），而 `SizeMode.Responsive` 命中 `250×260 dp` 档位且行数写死（7 / 5 / 3），叠加 `fontScale=1.1` 导致纵向裁切 | `TodayTasksWidget.kt:88-90`、[spike-v1.2-verification.md](file:///D:/Code/BaiduSyncdisk/todo-assistant/docs/android-v1.2/spike-v1.2-verification.md) §4 | 全部小部件改用 `SizeMode.Exact` + 真实高度与字号预算 + `8dp` 安全余量（`T-C1`） |
| K6 | **计时磁贴 `TileService.showDialog` 吞按钮缺陷已在真机复现**：`setItems(...)` 后调用 `setMessage(...)` 导致系统对话框丢失全部 3 个操作按钮；改用 `startActivityAndCollapse(PendingIntent)` 打开半透明 `TilePanelActivity` 仅需 **14ms** 且按钮完整 | `QuickTimerTileService.kt:165`、[sp6-tile-showdialog-bug.png](file:///D:/Code/BaiduSyncdisk/todo-assistant/docs/android-v1.2/evidence/sp6-tile-showdialog-bug.png)、[sp6-tile-panel-activity.png](file:///D:/Code/BaiduSyncdisk/todo-assistant/docs/android-v1.2/evidence/sp6-tile-panel-activity.png) | 锁定 `TilePanelActivity` 方案（`T-C3`） |
| K7 | **`Q2-01` 快速添加提醒级别回退存在双重根因**：离线解析器始终用默认值填充 `resolvedAckMode`（`OfflineNaturalLanguageParser.kt:790`），无法区分「文本显式指定」与「默认回退」；且 `QuickAddSheet.kt:189, 215` 的 `remember(defaultSettings)` 会覆盖用户手选值 | `QuickAddSheet.kt:189 / 215 / 227 / 265`、`IosComponents.kt:412` | 解析结果增加显式标记，`QuickAddSheet` 以用户手选状态为唯一真相（`T-A3`） |
| K8 | **【HyperOS 重大陷阱】任何新建 `IMPORTANCE_HIGH` 渠道都会被强制默认关闭「悬浮通知」与「锁屏显示」**，而用户手机现存 `reminder_v2` / `confirm_v2` / `alarm_v2` 已开启这两项权限；同时若持有勿扰权限时用默认参数重建渠道，还会把已开启的 `mBypassDnd=true` 覆盖回 `false` | [sp1-fresh-channel-reset-trap.png](file:///D:/Code/BaiduSyncdisk/todo-assistant/docs/android-v1.2/evidence/sp1-fresh-channel-reset-trap.png)、[sp2-real-alarm-v2-channel.png](file:///D:/Code/BaiduSyncdisk/todo-assistant/docs/android-v1.2/evidence/sp2-real-alarm-v2-channel.png) | **严禁删除重建 `*_v3` 渠道**！原地保留全部现存 `*_v2` 渠道，且 `ensureChannels()` 强制继承 `existing.canBypassDnd()`（`T-B1`） |
| K9 | **【HyperOS 角标公式】系统无视 `setShowBadge(false)`、`IMPORTANCE_LOW` 与 Summary `setNumber(0)`**，仅对「非 Summary、非 Ongoing、非焦点通知」逐张累加 `max(1, number)` | [spike-v1.2-verification.md](file:///D:/Code/BaiduSyncdisk/todo-assistant/docs/android-v1.2/spike-v1.2-verification.md) §2.4 | 普通 `NOTIFY` 与勿扰静默卡片折叠为**单张可替换的 `InboxStyle` 汇总通知**，彻底终结多条普通提醒叠出 `4 / 8` 角标（`T-B4`） |
| K10 | **HyperOS 4.0 移除了渠道级「忽略勿扰」与勿扰页白名单开关，但支持单应用「模式访问权限」直达页与 MIUI `AppOps` 反射自动检测** | [sp2-policy-access-detail.png](file:///D:/Code/BaiduSyncdisk/todo-assistant/docs/android-v1.2/evidence/sp2-policy-access-detail.png)、[spike-v1.2-verification.md](file:///D:/Code/BaiduSyncdisk/todo-assistant/docs/android-v1.2/spike-v1.2-verification.md) §2.3 & §5 | 一键穿透直跳 `ACTION_NOTIFICATION_POLICY_ACCESS_DETAIL_SETTINGS`；可靠性中心通过 `checkOpNoThrow(10008/10020/10021/10033)` 自动实时检测自启动/锁屏/后台弹窗/焦点通知，取代人工复选框（`T-B3`） |
| K11 | **`requestPinAppWidget` 被小米桌面以 `provider is not miui widget` 静默拒绝；`requestAddTileService` 正常可用且支持 2×1 宽胶囊磁贴** | [sp6-request-add-tile-dialog.png](file:///D:/Code/BaiduSyncdisk/todo-assistant/docs/android-v1.2/evidence/sp6-request-add-tile-dialog.png)、[spike-v1.2-verification.md](file:///D:/Code/BaiduSyncdisk/todo-assistant/docs/android-v1.2/spike-v1.2-verification.md) §4 & §6 | 小米机型隐藏无效的小组件一键固定按钮、改用三步图文引导；保留双磁贴一键添加并引导勾选右侧宽尺寸样式（`T-C2`、`T-C3`） |

## 已确认的产品决策（2026-12-02，经阶段 0 真机实测校准定稿）

> 编号接续 v1.1 的 D1–D8。用户已确认 D9–D18 **全部采用推荐方案**；其中 D10、D12、D13 的底层实现路径已根据 `SP-1` / `SP-2` 真机结论完成无损防坑校准。

| # | 决策 | 定稿结论（含真机校准说明） | 未采用的备选 | 影响任务 |
|---|---|---|---|---|
| D9 | 系统勿扰开启时的默认投递策略 | ✅ **按级别分流**：仅通知 → `quiet_v2` 单卡静默收敛；需确认 → 可控轻振动（每 30 分钟最多振一次）+ 常驻卡片；强提醒 / 计时结束 → 照常响铃（依赖系统「允许闹钟」） | ① 全部遵循系统；② 视同应用夜间静默时段（全部推迟） | T-B2、T-B3 |
| D10 | 强提醒可见性与防双响方案 | ✅ **[SP-1 校准] 原地复用现存 `alarm_v2` 渠道**（保护用户既有悬浮与锁屏权限），移除 `setSilent(true)`，叠加 **`EXTRA_REQUEST_PROMOTED_ONGOING=true` + `setShortCriticalText("强提醒")`** 置顶展开，并在 `startForeground` 前申请 `AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE` 防双响（全新安装首次建 `alarm_v2` 时绑定 `res/raw/silence_1s.wav`） | 删除 `alarm_v2` 重建 `alarm_v3`（会导致 HyperOS 重置关闭悬浮与锁屏权限） | T-B1 |
| D11 | 统一「需要处理」口径 | ✅ `MISSED` ∪（已触发 / 已推迟到点且 `ack≠NOTIFY`）∪ 超时计时 ∪（跨天未完成且 `ack≠NOTIFY`）；**「仅通知」永远不计入**逾期、角标、汇总 | 维持各处现状 | T-A1（同步 spec 与 Windows） |
| D12 | 通知渠道演进策略 | ✅ **[SP-1/SP-2 校准] 原地保留全部现存 `*_v2` 渠道 ID，不删除旧渠道、不新建 `confirm_dnd_v3`**；`ensureChannels()` 仅原地更新描述并**强制继承 `existing.canBypassDnd()`**；普通提醒角标问题通过单张可替换 `InboxStyle` 汇总通知解决 | 新建 `reminder_v3` / `alarm_v3` / `confirm_dnd_v3`（在 HyperOS 4.0 上新渠道默认无悬浮、无锁屏，且 `setShowBadge(false)` 无效） | T-B1、T-B4 |
| D13 | 是否申请「勿扰权限」`ACCESS_NOTIFICATION_POLICY` | ✅ **[SP-2 校准] 可选申请**：引导跳转单应用直达页 `ACTION_NOTIFICATION_POLICY_ACCESS_DETAIL_SETTINGS`，授权后对既有 `confirm_v2` / `alarm_v2` 原地调用 `setBypassDnd(true)`，**绝不修改**系统勿扰状态（HyperOS 渠道页无勿扰开关，不做无效渠道跳转） | 不申请，只做跳转引导（在 HyperOS 4.0 上无手动入口可用） | T-B3 |
| D14 | 系统勿扰结束后是否补发「勿扰期间摘要」 | ✅ 默认开启，通过 `digest_v2` 静默投递，处理完自动撤销 | 不补发 | T-B3 |
| D15 | 小部件尺寸模式 | ✅ `SizeMode.Exact` + 按 `LocalSize` 真实高度与 `fontScale` 动态计算行数预算（预留 `8dp` 纵向安全余量） | 继续用 `SizeMode.Responsive` | T-C1、T-C2 |
| D16 | 计时磁贴的交互形态 | ✅ 半透明 Activity 面板 `TilePanelActivity`（`startActivityAndCollapse(PendingIntent)`），显示剩余时间和完整操作按钮 | `TileService.showDialog` | T-C3 |
| D17 | 锁屏通知操作是否需要解锁 | ✅ 「显示全部」模式下，完成 / 稍后无需解锁；「隐藏详情」模式下所有操作都需要解锁（`setAuthenticationRequired(true)`）；改时间、打开详情始终需要解锁 | 所有操作都需要解锁 | T-B6 |
| D18 | 应用内「免打扰时段」改名 | ✅ 改为「**夜间静默时段**」，与系统「勿扰模式」在名称上彻底区分 | 保持原名 | T-B3 |

## 实施路线图

```mermaid
flowchart LR
  SP["✅ 阶段 0 · 真机 Spike<br/>SP-1…SP-6 已完成"] --> HF["v1.1.1 热修复<br/>4 个 P0 + 勿扰最小可用（约 8 人日）"]
  HF --> A["阶段 A · 逻辑地基<br/>口径统一 / 展示层 / 快速添加"]
  A --> B["阶段 B · 通知 · 勿扰 · 锁屏"]
  A --> C["阶段 C · 小部件 · 磁贴"]
  A --> D["阶段 D · 应用内交互"]
  B --> E["阶段 E · 回归与真机验收<br/>V2-01…V2-24"]
  C --> E
  D --> E
```

1. **✅ 阶段 0（已完成，见 [spike-v1.2-verification.md](file:///D:/Code/BaiduSyncdisk/todo-assistant/docs/android-v1.2/spike-v1.2-verification.md)）**：已在 Xiaomi 15（HyperOS 4.0 / Android 17）上完成全部 6 项真机验证，锁定了强提醒 `A2`、渠道原地保护、计时胶囊 `"剩N分"`、小组件 `SizeMode.Exact`、磁贴 `TilePanelActivity` 与 MIUI `AppOps` 自动检测方案。
2. **v1.1.1 热修复（约 8 人日）**：`N2-01` 强提醒 `A2` 可见修复、`Q2-01` 快速添加防回退、`W2-01` 小部件 `SizeMode.Exact` 行数预算、`U2-01` 计划页筛选条，另加勿扰最小可用版（勿扰中「仅通知」静默收敛）。
3. **v1.2.0（约 45.5 人日）**：阶段 A 先行，B / C / D 三条线并行推进，最后按 `V2-01`–`V2-24` 完成真机验收。

## 保持不变（真机已验证良好，改造时不得回退）

- Live Update 零前台服务晋升（`FLAG_PROMOTED_ONGOING` + `ProgressStyle`），2 秒内多端状态收敛；
- **全部现存通知渠道 ID（`reminder_v2` / `confirm_v2` / `alarm_v2` / `timer_live_v2` / `timer_done_v2` / `deadline_v2` / `quiet_v2`）原地保留**，绝不删除重建以免丢失用户在 HyperOS 中已开启的悬浮与锁屏显示权限；
- 闹钟分级调度（决策 D4）、局域网同步与提醒前 `QUICK_CHECK_MERGED`；
- 今日页右滑完成 + 撤销、左滑改期；深链直达 `TaskDetailSheet`；
- 深色模式 OLED 配色；HyperOS 上 Glance 静态 `Column` 与分钟级倒计时文本的规避方案（`LazyColumn` 高度塌陷、`RemoteViews` `Chronometer` 显示异常）。
