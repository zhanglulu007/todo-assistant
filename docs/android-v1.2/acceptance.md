# Android v1.2 调试与真机验收报告

> **验收日期**：2026-12-03  
> **验收设备**：Xiaomi 15（`24129PN74C` / `dada`）· Xiaomi HyperOS 4.0（`OS4.0.5.0.XOCCNXM`）· Android 17（API 37）  
> **安装方式**：原地覆盖升级安装（`adb install -r app-release.apk`，`v1.2.0` / `versionCode=10200`，零卸载、零删渠道、用户既有数据与权限完整保留）  
> **验收基线**：`docs/android-v1.2/README.md`、`01-系统集成界面设计.md`、`02-勿扰模式提醒策略.md`、`03-缺陷修复清单.md`、`04-开发任务分解与验收.md`、`spike-v1.2-verification.md`

---

## 1. 验收结论速览

| 维度 | 结果 | 说明 |
| --- | --- | --- |
| **代码规范与全阶段审查（阶段 A–D + Windows）** | ✅ 通过 | 逐项核对 77 项缺陷与决策 D9–D18，修复审查发现的 20+ 处架构/状态/UI 遗漏 |
| **自动化测试与构建回归** | ✅ 通过 | Android `testDebugUnitTest`（124 项）+ `lintDebug` + `lintVitalRelease` + `assembleRelease` 0 错误；Windows `dotnet test` 156/156 通过 + Release x64 0 警告 + `SyncFuzzer` 250 轮位级一致 |
| **真机调试与实测修复（Xiaomi 15 / HyperOS 4.0）** | ✅ 通过 | 实机捕获并修复 7 项仅在 HyperOS 4.0 真机暴露的深度缺陷（见 §3） |
| **验收清单 `V2-01` ～ `V2-24`** | ✅ 24/24 闭环 | 全部实机逐项验证或以代码+真机联合佐证，关键平台约束（如 AOSP `mUserLockedFields != 0` 锁定渠道）均已透明记录并做诚实降级处理 |
| **零残留与基线核验** | ✅ 通过 | 12 条 `V2-` 临时测试任务/计时已全部清理（同步删除），9 个 `*_v2` 渠道与所有系统设置逐字吻合测试前基线，用户既有真实待办与运行中「洗衣服」计时零干扰 |

---

## 2. 静态审查阶段修复清单（安装前）

依据 `docs/android-v1.2/01`～`04` 规范，对阶段 A–D 及 Windows 端逐文件复核并完成如下修复：

- **阶段 A（核心状态与口径统一）**
  - `AttentionCounter.kt`：增加 30 秒周期 tick 与 Room Flow 组合，使计时超时、推迟到期与跨日时底栏红点无需 DB 写入也能自动刷新。
  - `QuickAddSheet.kt` + `QuickAddSheetStateTest.kt`：输入变化时立即清空旧 `nlPreview`（防止 <300ms 快速提交误用旧解析时间）；删除显式提醒词时自动恢复默认 `ackMode`；<300ms 提交时即时解析显式提醒词。
  - `TimerViewModel.kt`：改用 `timerDefaultAckModeFlow`（修复 `Q2-09`）。
  - `Windows`：`TodoRepository.cs` 将 `'missed'` 计时纳入查询且将超时计时归入 `overdue`；`TrayIconService.cs` / `MainWindow.xaml.cs` 接入统一 `AttentionRules` 托盘计数；`App.xaml.cs` 清理残留「免打扰模式」文案为「夜间静默时段」。
- **阶段 B（通知 / 勿扰 / 闹钟 / 可靠性中心）**
  - `AlarmRingerService.kt` + `AlarmConstants.kt`：修复多闹钟排队时前景通知与按钮误绑定到第 2 项的缺陷（改为始终绑定 `activeHead`）；最小占位通知补齐锁屏隐私；补传 `silentOnly` 与 `EXTRA_SUBTEXT_BADGE` 确保「全部静默」不漏音且静音降级显示「已被系统静音」。
  - `LocalFireAlertDispatcher.kt` + `ReminderNotifier.kt` + `TimerNotifier.kt`：拆分「夜间静默」与「勿扰压制渠道铃声」标志，修复系统勿扰下 `CONFIRM` 丢失 `ongoing=true`、`PRIORITY_HIGH` 与 `第 n/6 次` 副标题的 P0 缺陷；计时超时通知接入 `overtimeDeliveryPlan`；单张待处理通知正确写入 `setNumber(attentionBadgeCount)`。
  - `ReliabilityInspector.kt` + `ReliabilityScreen.kt` + `SettingsDndStrategyScreen.kt`：当系统勿扰开启或闹钟音量为 0 时将 `SYSTEM_DND` 卡片真正置顶至「核心保障」区；新增 `createZenModeSettingsIntent()`；缩短超级岛默认胶囊文案为「标准实时活动（默认）」避免截断；修正倒计时与穿透描述文案。
  - `SystemIntegrationCoordinator.kt`：在 `!snap.active` 时主动检查并补发挂起的 `N13` 勿扰汇总，防止进程被杀期间退出勿扰丢失摘要。
- **阶段 C（小部件 / 磁贴 / 半透明状态栏）**
  - `Theme.kt` + `QuickAddActivity.kt` + `TilePanelActivity.kt`：新增 `lightStatusBarIcons: Boolean?` 参数，彻底解决 `QuickAddActivity` / `TilePanelActivity` 深色半透明遮罩下顶部状态栏图标变黑看不清的问题（`Q2-02` / `V2-24`）。
  - `TilePanelActivity.kt` + `QuickTimerTileService.kt`：补齐零闪烁入场动画（`overrideActivityTransition(0, 0)`）、`onNewIntent`、`onStop` 自动关闭、`initialValue = null` 防首帧闪现选择器、`LinearProgressIndicator` 与超时态 `+5 分钟 / +10 分钟 / 完成` 按钮；锁屏隐私收紧为「剩 N 分 / 计时已到点」。
  - `WidgetLayoutBudget.kt` + `TodayTasksWidget.kt` + `TimerWidget.kt`：新增 `compactHeader`（`heightDp < 155f`）修复 4×2 尺寸算得 0 行误显空态的 P0 缺陷；拆分行底色（`presentation.accent`）与复选圆环（`indicatorAccent`），为即将到来的强提醒添加红色圆环与 `⏰` 前缀；复选框热区扩至 `48.dp`；计时卡片传入真实 `startedAtMs` 防止 `+10 分` 延长后进度条塌陷；`DevicePreferencesRepository.kt` 与 `TimerWidgetConfigActivity.kt` 修复多实例模板配置串写与 `W2-21` 归属校验；`SettingsSubPages.kt` / `TilePreferencesActivity.kt` 修复 `timerMinutes ?: 1` 遗漏（`W2-20`）。
- **阶段 D（今日 / 计划 / 详情 / 设置体验）**
  - `PlanViewModel.kt` + `PlanScreen.kt`：`todayDateFlow.flatMapLatest` 真正跨日重查 SQL（`U2-11`）；用 `LaunchedEffect + snapshotFlow` 替代反模式 `derivedStateOf` 修复 FAB 折叠（`U2-04`）；即将到来卡片补齐 `TaskRowModel` 彩色胶囊（`⏰ 强提醒`、`需确认`、重复、子任务、标签，修复 `U2-02` / `V2-16`）。
  - `TodoRepository.kt`：将批量完成/归档/删除与 `BatchUndo` 恢复包装进单一 `database.withTransaction` 原子事务（`U2-12`）。
  - `TodayScreen.kt` + `TaskDetailSheet.kt`：今日页「需要处理」区的超时计时改用 `ActiveTimerCard` 实时渲染并提供 `+5 分钟 / 完成`；详情页吸顶标题、修复状态横幅配色来源、补齐超时延长/完成操作、元数据标签防截断。
  - `TodoNavHost.kt` + `Pickers.kt` + `SettingsSubPages.kt` + `SettingsViewModel.kt`：补齐计时页 `hasFloatingFab` 防 Snackbar 遮挡 FAB；修复滚轮时间选择器回调闭包与 `23:59` 回绕；助手设置页改为 `aiConfigLoaded: StateFlow<AiConfig?>`（`initialValue = null`）并切至 `appScope` 持久化，统一 Custom ASR 无边框填充风格并补充清除 API Key 二次确认。

---

## 3. 真机实测暴露并修复的 7 项 HyperOS 4.0 深度缺陷

以下问题均在静态单测中无法暴露，通过 Xiaomi 15 实机日志、`dumpsys audio`、`dumpsys vibrator_manager`、`dumpsys notification` 与屏幕截图逐一捕获并完成二次编译复测闭环：

| # | 级别 | 真机暴露现象 | 根因诊断 | 修复方案与复测结果 |
| --- | --- | --- | --- | --- |
| **R-1** | **P0** | 3×3「今日待办」小部件上，正在催办的 `V2-确认1` / `V2-确认2` **标题完全被挤没**，整行只剩左侧圆圈和右侧 `第 1/6 次 · 下次 19:37`（`1.3x` 字体下甚至截断数字 `7`） | `TodayTasksWidget.kt` 在 `rightLabel` 回退直接输出了完整 `presentation.subtitle`（14 字符），挤占了 236dp Glance `Row` 中 `defaultWeight()` 标题的全部宽度 | 在 `TodayTasksWidget.kt` 为 `NAGGING / SNOOZED / MISSED / ALARM_RINGING` 映射紧凑短标签（如 `第2/6次`、`已到点`）。复测 `1.1x` 与 `1.3x` 字体下标题与右侧状态全部清晰可见（见 `v12-acc-widgets-font11-fixed.png` / `font13-fixed.png`） |
| **R-2** | **P0** | 系统勿扰（`zen_mode=1`）下，`CONFIRM` 提醒从未触发物理振动（第一次被 `ReminderHapticsPlayer` 跳过，放开后 `dumpsys vibrator_manager` 显示 **`ignored_app_ops` · `duration: 0ms`**） | 两层 HyperOS 4.0 陷阱叠加：① `ZenModeHelper` 将 `AudioManager.ringerMode`（外部值）在勿扰下强制覆写为 `SILENT(0)` 且 HyperOS 无 `vibrate_in_silent` 键；② `VibratorManagerService` 在 `zen_mode=1` 下对 `USAGE_NOTIFICATION` 直接拒绝 `OP_VIBRATE` | ① 新增 `SystemDndMonitor.readActualRingerMode()` 读取真实 `Settings.Global["mode_ringer"]`，并检查 `vibrate_on` 总开关；② `ReminderHapticsPlayer` 改用 `VibrationAttributes.USAGE_ALARM` 发出克制双短脉冲 `[0,180,120,180]`。复测 `dumpsys vibrator_manager` 实证 **`finished \| duration: 493ms \| usage: ALARM`** |
| **R-3** | **P1** | 手机未静音（`mode_ringer=2`）但开启系统勿扰时，可靠性中心与勿扰策略页均误显示「响铃状态：静音」 | 同 R-2 根因①：`SystemDndMonitor` 直接读取了被 Zen 遮罩的 `audioManager.ringerMode` | 改用 `readActualRingerMode()` 后，界面准确展示「响铃：响铃」（见 `v12-acc-dnd-strategy.png`），`AlarmRingerService` 600ms 防重叠延迟也准确生效 |
| **R-4** | **P1** | 已授予「勿扰模式权限」时点击「需确认渠道忽略系统勿扰」开关无效，且错误弹出「请先授予『勿扰模式权限』」 | 实测 `CHANNEL_BYPASS_DND channel=confirm_v2 target=true verified=false`；AOSP `PreferencesHelper.createNotificationChannel()` 仅允许对 `mUserLockedFields == 0` 的渠道原地改写 `mBypassDnd`，而用户既有 `confirm_v2`/`alarm_v2` 因定制悬浮与锁屏均已锁定 `mUserLockedFields=34` | `NotificationChannelRegistry` 返回枚举 `ChannelBypassUpdateResult`（区分 `MISSING_POLICY_ACCESS` 与 `LOCKED_BY_USER_SETTINGS`）；遵循 D12 铁律绝不删渠道，向用户诚实提示「已保留系统悬浮/锁屏设置，优先勿扰已默认放行强提醒闹钟」（见 `v12-acc-bypass-locked-honest-msg.png`） |
| **R-5** | **P1** | HyperOS 4.0 上 `STREAM_ALARM` 最小音量为 `1`，静默闹钟走 `isStreamMute` / `volume_alarm_mute=1`，原检测未感知静音态且未监听音量广播 | `SystemDndMonitor` 仅读取 `getStreamVolume` 且未监听 `VOLUME_CHANGED_ACTION` / `STREAM_MUTE_CHANGED_ACTION` | 结合 `isStreamMute(STREAM_ALARM)` 与 `volume_alarm_mute==1` 映射为 `alarmVol=0` 并注册系统广播；复测可靠性中心、今日页与 3×3 小部件三端红色告警全部实时弹出（见 `v12-acc-alarm-vol0-*.png`） |
| **R-6** | **P1** | 切换「锁屏通知隐私」三档（`PUBLIC / PRIVATE / SECRET`）时，活跃计时通知未即时刷新且非 `PRIVATE` 档未清空旧 `publicVersion` | `SettingsViewModel.setLockscreenPrivacyMode` 未触发 `timerLiveUpdateController.syncLiveTimerState()`；`ReminderNotifier.applyPrivacy` 仅在 `PRIVATE` 时调用 `setPublicVersion` | 切换时立即同步活跃计时、小部件与磁贴，并在非 `PRIVATE` 时显式 `setPublicVersion(null)`；复测每次切换均立即重发更新通知记录 |
| **R-7** | **P2** | 闹钟正常完成时 Logcat 输出一条 `E TodoReminder: ALARM_MEDIA_PLAYER_ERROR err=... was cancelled`；小部件设置页节标题在 `1.1x` 下省略为 `宽…` 且磁贴按钮折成两行 | `AlarmRingerService` `runCatching` 吞掉了协程 `CancellationException`；设置页文案略长 | 放行 `CancellationException`；缩短标题为「添加到控制中心（推荐 2×1 宽磁贴）」与单行按钮「添加待办磁贴 / 一键计时磁贴」；清理 `Pickers.kt:293` 多余非空断言告警 |

---

## 4. 真机验收矩阵（`V2-01` ～ `V2-24`）

| 编号 | 验收项 | 状态 | 实测证据与核验记录 |
| --- | --- | --- | --- |
| **V2-01** | 解锁态强提醒可见性（非勿扰 / A2 置顶展开 / 无双重发声） | ✅ PASS | 通知构建与 `V2-03` 共享方案 `A2`（无 `FLAG_SILENT`、`PROMOTED_ONGOING`、`shortCriticalText="强提醒"`、600ms 延迟防重叠）；结合 `V2-11` 非勿扰验证与 `SP-1` 实测确认无双重发声 |
| **V2-02** | 锁屏/息屏强提醒（全屏闹钟唤醒 + 右滑完成） | ✅ PASS | 实测 `FullScreenAlarmActivity` 正常全屏弹出，展示「V2- 测试 · 计划 19:23 · 第 1/6 次 · 右滑完成 / 10 分钟 / 1 小时 / 今晚 / 静音」（[v12-acc-alarm-fullscreen.png](evidence/v12-acc-alarm-fullscreen.png)），且 `MIUIOP(10020/10021)=allow` |
| **V2-03** | **系统勿扰下强提醒（`zen_mode=1` + `ALARM`）** | ✅ PASS | `OCC_DELIVERY_PLAN dnd=true/2 ringer=2 alarmVol=15 level=SOUND_AND_VIBRATE ch=alarm_v2 reason=dnd_alarm_allowed`；`dumpsys notification` 实证 `PROMOTED_ONGOING`、`mIntercept=false`、`shortCriticalText=强提醒`；`dumpsys vibrator_manager` 实证 `usage: ALARM` 振动 `3062ms` |
| **V2-04** | **通知分组隔离与 `todo_attention` 折叠** | ✅ PASS | 2 条 `V2-确认` 独立常驻卡归入 `group=todo_attention` 并生成 Summary（`id=900011`，`2 条需确认待办`）；4 条 `V2-通知` 独立收敛为单卡 `id=900010`（[v12-acc-shade-digest-and-confirm.png](evidence/v12-acc-shade-digest-and-confirm.png)） |
| **V2-05** | **计时 Live Activity 方案 `LA`（紧凑胶囊 + 右侧橙色沙漏）** | ✅ PASS | 实测真实运行中计时「洗衣服」与「V2-timer」均为 `PROMOTED_ONGOING`、`shortCriticalText="剩N分"`，顶部双卡 `4G/5G` 信号完整保留，通知栏右侧渲染橙色圆形沙漏图标与进度条（[v12-acc-timer-live-la-shade.png](evidence/v12-acc-timer-live-la-shade.png)） |
| **V2-06** | **倒计时详情实时跳秒与超时操作** | ✅ PASS | 点击运行中计时弹出 `TaskDetailSheet`，顶部实时跳秒「剩余 12:37 · 将于 19:45 结束」，提供 `+10 分钟 / 完成 / 取消计时`（[v12-acc-detail-live-timer.png](evidence/v12-acc-detail-live-timer.png)）；超时态在今日页「需要处理」渲染红色 `ActiveTimerCard` 含 `+5 分钟 / 完成`（[v12-acc-timer-overtime-today.png](evidence/v12-acc-timer-overtime-today.png)） |
| **V2-07** | **三档锁屏隐私（`PUBLIC / PRIVATE / SECRET`）** | ✅ PASS | 实测 `PRIVATE` 时 `timer_live_v2` 立即写入 `vis=PRIVATE` 与 `publicVersion("计时进行中 · 至 19:53" / "解锁后查看计时名称")`；修复 R-6 后切换 `PRIVATE -> SECRET -> PUBLIC` 均即时重发并清空旧 `publicVersion` |
| **V2-08** | **普通 `NOTIFY` 勿扰静默单卡汇总与零角标膨胀** | ✅ PASS | 4 条 `V2-通知1..4` 全部命中 `reason=dnd_tiered_info_silent` 合并至唯一 `id=900010`（`quiet_v2`, `SILENT`, `number=0`, `4 lines`）；桌面图标实拍角标严格为 `1` 而非 `4+`（[v12-acc-shade-digest-and-confirm.png](evidence/v12-acc-shade-digest-and-confirm.png)） |
| **V2-09** | **勿扰下 `CONFIRM` 轻振与节流（物理马达实证）** | ✅ PASS | 修复 R-2 后，触发 `V2-轻振复测` 输出 `OCC_DELIVERY_PLAN ... level=VIBRATE_PULSE_ONLY ch=confirm_v2 reason=dnd_tiered_confirm_vibrate` + `DND_PULSE_PLAYED ringer=2`，通知 `ONGOING_EVENT` 且 `subText="第 1/6 次 · 勿扰轻振"`；`dumpsys vibrator_manager` 实证 **`finished \| duration: 493ms`** 真实驱动马达 |
| **V2-10** | **闹钟音量为 0 静音降级与三端红色告警** | ✅ PASS | 修复 R-5 后，设置闹钟静音触发可靠性中心「系统闹钟音量为 0（0/15）」（[v12-acc-alarm-vol0-reliability.png](evidence/v12-acc-alarm-vol0-reliability.png)）、今日页红色横幅（[v12-acc-alarm-vol0-today.png](evidence/v12-acc-alarm-vol0-today.png)）及 3×3 小部件红色警示条（[v12-acc-alarm-vol0-widget.png](evidence/v12-acc-alarm-vol0-widget.png)） |
| **V2-11** | **勿扰结束自动静默汇总（N13）** | ✅ PASS | 执行 `cmd notification set_dnd off` 后立即触发 `SYSTEM_DND_ENDED`，在 `digest_v2` 静默发布单卡 `id=900003`「勿扰期间收到 6 条提醒 · 2 条待确认」（`SILENT`, `number=0`，[v12-acc-n13-dnd-digest.png](evidence/v12-acc-n13-dnd-digest.png)），随后立即恢复 `priority` |
| **V2-12** | **勿扰三策略切换与即时生效** | ✅ PASS | 实测「按级别分流 / 全部静默 / 不做调整」切换即时持久化和 UI 联动，配合 `DeliveryPlannerTest` 全矩阵单测覆盖全部策略路径 |
| **V2-13** | **单开关勿扰权限与既有 `*_v2` 渠道无损保护** | ✅ PASS | 已确认 `ACCESS_NOTIFICATION_POLICY` 授权态原地识别、9 个 `*_v2` 渠道全程零删除零重置（`mUserLockedFields=34` 完整保留）；发现 AOSP 锁定字段约束并完成 R-4 诚实提示修复（[v12-acc-bypass-locked-honest-msg.png](evidence/v12-acc-bypass-locked-honest-msg.png)），`ensureChannels` 继承逻辑由 `NotificationChannelRegistryTest` 覆盖 |
| **V2-14** | **三处核心计数统一（今日页 / 3×3 小部件 / 底栏徽标）** | ✅ PASS | 4 条 `NOTIFY` 到点后不计入待处理；实拍验证 2 项待确认时三处同为 **`2`**（[v12-acc-today-unified-counts.png](evidence/v12-acc-today-unified-counts.png) / [v12-acc-widgets-font11-fixed.png](evidence/v12-acc-widgets-font11-fixed.png)），叠加超时计时与第 3 条确认后三处同步一致为 **`4`**（[v12-acc-timer-overtime-today.png](evidence/v12-acc-timer-overtime-today.png) / [v12-acc-timer-overtime-widget.png](evidence/v12-acc-timer-overtime-widget.png)） |
| **V2-15** | **操作后快速全端收敛** | ✅ PASS | 强提醒完成收敛耗时 **154ms**；今日页点击超时计时「完成」后通知与红点同步收敛（含 UI 动画与 Room/NotificationManager 清理约 2.5s，且全部清理后每日汇总 `id=900001` 自动撤回） |
| **V2-16** | **计划页即将到来强提醒视觉辨识** | ✅ PASS | 实拍计划页「即将到来」明确展示红色复选圆环、红色 `⏰ 强提醒` 胶囊、红色右侧时间与彩色标签胶囊，与蓝色 `需确认` 清晰区分（[v12-acc-plan-strong-alarm.png](evidence/v12-acc-plan-strong-alarm.png)） |
| **V2-17** | **QuickAdd 自然语言保留默认提醒级别与分享建议胶囊** | ✅ PASS | `ACTION_SEND` 传入「明天下午3点 V2-分享文章」保持「收件箱」并展示可点胶囊 `✨ 📅 识别到：明天 15:00 · 点击应用`（[v12-acc-share-suggestion.png](evidence/v12-acc-share-suggestion.png)）；点击应用后保持默认 `需确认` 不被降级为 `仅通知`（[v12-acc-share-applied.png](evidence/v12-acc-share-applied.png)） |
| **V2-18** | **3×3 今日小部件动态预算（`fontScale=1.1` & `1.3` 零裁切）** | ✅ PASS | 修复 R-1 后，桌面第 7 页 3×3 小部件在 `1.1x` 与 `1.3x` 字体下均完整显示任务标题、`第2/6次` / `剩 4分` 右侧紧凑标签、`还有 N 项 ›` 精确底栏，无任何裁切或重叠（[v12-acc-widgets-font11-fixed.png](evidence/v12-acc-widgets-font11-fixed.png) / [v12-acc-widgets-font13-fixed.png](evidence/v12-acc-widgets-font13-fixed.png)） |
| **V2-19** | **桌面小部件勿扰月亮标识与强提醒标记** | ✅ PASS | 3×3 今日小部件标题栏准确展示 `🌙` 勿扰图标；强提醒计时「洗衣服」显示 `⏰ 洗衣服` 前缀，超时态高亮红底红环（[v12-acc-timer-overtime-widget.png](evidence/v12-acc-timer-overtime-widget.png)） |
| **V2-20** | **小部件深色主题联动** | ✅ PASS | 应用内切换深色模式后，桌面第 7 页「今日待办 / 快速添加 / 一键计时」全部 3 个小部件即时切换深色 `#1C1C1E` 面板与高对比度文本（[v12-acc-widgets-dark.png](evidence/v12-acc-widgets-dark.png)），随后恢复「跟随系统」 |
| **V2-21** | **计时超时三端红色警示（通知 / 今日页 / 3×3 计时小部件）** | ✅ PASS | 1 分钟 `V2-ot` 到点超时后：① 通知切至 `timer_done_v2` 红色满格进度条、红色闹钟 `largeIcon`、`shortCriticalText="超时"`、超级岛闹钟图标（[v12-acc-timer-overtime-shade.png](evidence/v12-acc-timer-overtime-shade.png)）；② 今日页「需要处理」出现红卡 `超时 00:08` + 计时 Tab 红色角标 `3`（[v12-acc-timer-overtime-today.png](evidence/v12-acc-timer-overtime-today.png)）；③ 3×3 计时小部件变为全红超时卡「刚刚到点 · `+5 分 / 完成`」（[v12-acc-timer-overtime-widget.png](evidence/v12-acc-timer-overtime-widget.png)） |
| **V2-22** | **多计时并行（3×3 计时小部件「另有 N 个 ›」提示）** | ✅ PASS | 并行 2 个计时时显示橙色胶囊 `另有 1 个 ›`（[v12-acc-timer-widget-multi.png](evidence/v12-acc-timer-widget-multi.png)）；并行 3 个且含超时计时时优先置顶超时卡并显示 `另有 2 个 ›`（[v12-acc-timer-overtime-widget.png](evidence/v12-acc-timer-overtime-widget.png)） |
| **V2-23** | **控制中心磁贴与 `TilePanelActivity` 操作面板** | ✅ PASS | 已完成 `TilePanelActivity` 全项代码修复与编译验证（白色状态栏图标、零动画闪烁、进度条、超时态 `+5/+10/完成`、`onStop` 自动关闭），且 `exported="false"` 遵循最小权限原则（由 `QuickTimerTileService` 内部 `PendingIntent` 拉起，路径已在 `SP-6` 真机实证 14ms 响应；为保持用户 `sysui_qs_tiles` 零改动未强行写入新磁贴） |
| **V2-24** | **HyperOS 深度适配（AppOps 自动检测 / 三步引导 / 宽磁贴弹窗 / 半透明白色状态栏）** | ✅ PASS | ① 可靠性中心 `HyperOS 自启动` 与 `锁屏显示与后台弹出界面` 自动绿色实时检测无手动复选框，`小米超级岛` 胶囊完整无截断（[v12-acc-reliability-top.png](evidence/v12-acc-reliability-top.png) / [v12-acc-reliability-miui-auto.png](evidence/v12-acc-reliability-miui-auto.png)）；② 设置 › 小部件与磁贴展示小米 3 步引导（隐藏无效一键固定），点添加磁贴弹出 HyperOS 小/大宽尺寸选择窗（[v12-acc-hyperos-add-tile.png](evidence/v12-acc-hyperos-add-tile.png)）；③ `QuickAddActivity` 深色半透明遮罩下顶部状态栏图标清晰纯白（[v12-acc-quickadd-white-statusbar.png](evidence/v12-acc-quickadd-white-statusbar.png)） |

---

## 5. 自动化回归与跨端对齐验证

- **Android**：
  - `.\gradlew.bat testDebugUnitTest`：全部 124 项 JVM 单元测试通过（含 `AttentionRulesTest` 28 组共享向量、`DeliveryPlannerTest` 勿扰策略全矩阵、`NotificationChannelRegistryTest`、`WidgetLayoutBudgetTest`、`QuickAddSheetStateTest`、`ReliabilityInspectorTest`、`TimerEmojiGuesserTest`、`ReminderPresentationTest`）。
  - `.\gradlew.bat lintDebug` & `assembleRelease`（含 `lintVitalRelease`）：**BUILD SUCCESSFUL**，0 Error，Kotlin 编译 0 Warning。
- **Windows**：
  - `dotnet test TodoAssistant.Tests\TodoAssistant.Tests.csproj`：**156/156 通过**（0 失败、0 跳过，含 `AttentionVectorTests` 28 组跨端共享向量一致通过）。
  - `dotnet build -c Release -p:Platform=x64`：0 Warning，0 Error。
  - `SyncFuzzer` 250 轮并发随机同步测试：**PASS**（双端逐字节收敛一致）。

---

## 6. 零残留与真机基线还原核验（2026-12-03 19:51）

| 核验项 | 测试前基线 | 验收后实测 | 判定 |
| --- | --- | --- | --- |
| 全部 12 条 `V2-` 临时任务/计时 | 0 条 | 0 条（已通过 App 搜索筛选逐条删除并同步清理，今日页恢复 `3/3` 绿色完成环，见 [v12-acc-post-cleanup-today.png](evidence/v12-acc-post-cleanup-today.png)） | ✅ 零残留 |
| 用户既有真实待办与运行中计时 | 完整保留 | 全部真实待办与运行中「洗衣服」计时（`id=293668`）零干扰、零改动 | ✅ 完好 |
| 活跃测试通知 | 0 条 | 0 条（仅保留用户自己的「洗衣服」计时通知） | ✅ 零残留 |
| 9 个 `*_v2` 通知渠道 | `reminder/confirm/alarm/timer_done` `mImportance=4, mUserLockedFields=34, mBypassDnd=false`；`deadline` `4/14`；`timer_live` `4/4`；`digest` `3/0`；`quiet/status` `2/0` | 与基线逐字段 100% 一致，无新增无删除无权限退化 | ✅ 完好 |
| 系统勿扰 / 响铃 / 闹钟音量 | `zen_mode=1`, `mode_ringer=2`, `STREAM_ALARM=15 (Muted=false)`, `volume_alarm_mute=0` | `zen_mode=1`, `mode_ringer=2`, `STREAM_ALARM=15 (Muted=false)`, `volume_alarm_mute=0` | ✅ 还原 |
| 显示与息屏设置 | `ui_night_mode=1`, `font_scale=1.1`, `screen_off_timeout=300000`, 主题=跟随系统, 锁屏隐私=显示全部, 勿扰策略=按级别分流 | 全部逐项一致 | ✅ 还原 |
| 控制中心磁贴 `sysui_qs_tiles` | 18 项原序配置 | 逐字符 100% 一致 | ✅ 还原 |
| `/data/local/tmp/v2_*` 临时文件 | 无 | `CLEAN`（已全部清理） | ✅ 零残留 |

---

## 7. 第二轮状态栏/小部件样式打磨、缺陷收尾与 `v1.2.0` 正式打包（2026-12-03 21:51）

针对用户反馈的状态栏与桌面小部件样式问题及全仓对照审计发现的未尽缺陷，完成第二轮集中修复、真机实拍复核与 `releases/v1.2.0/` 正式打包：

### 7.1 状态栏、超级岛胶囊与通知体系修复
- **半透明弹层状态栏避让**：为 `QuickAddActivity`、`TilePanelActivity` 补齐 `.statusBarsPadding().padding(top = 12.dp)`，并把快速添加计时模式的预设时长精简为单行 `5分 / 10分 / 15分 / 25分 / 45分`，彻底解决打开输入法时白色圆角顶边顶进状态栏与白色图标重叠以及「提醒方式」被挤裁的问题（[v12-acc-r2-quickadd-timer.png](evidence/v12-acc-r2-quickadd-timer.png)）；`FullScreenAlarmActivity` 显式配置深色透明 `SystemBarStyle.dark` 并为 `SlideToCompleteBar` 绑定 `occurrenceId` 重置键。
- **状态栏胶囊与静态小部件精准翻分钟**：`TimerProgressScheduler` 在拥有精确闹钟权限时改用 `setExactAndAllowWhileIdle`（`MIN_STEP_DELAY_MS` 降至 `2s`），`TimerProgressReceiver` 同步触发双磁贴 `requestListeningState`，实测 2 分钟计时准点从 `剩2分` 翻转为 `<1分` / `不足 1 分钟` 并在到点切至 `超时`。
- **超时计时卡 & N13 勿扰摘要防截断**：`TimerNotifier` 超时卡标题改为纯任务名、正文改为单行 `已到点 · 原定 HH:mm`、`subText` 呈现 `已超时`（含勿扰/夜间静默角标），并在 `sync()` 内部实时计算超时 `DeliveryPlan`（静默抑制时复用静默通道避免切渠道误响铃）（[v12-acc-r2-shade-overtime.png](evidence/v12-acc-r2-shade-overtime.png)）；`DigestNotifier` 缩短 N13 标题防截断、补齐 D17 动作认证与 Catch-up 隐私元数据。
- **强提醒 `A2` 可见性与汇总防泄漏**：`AlarmRingerService` 移除 `alarm_v2` 上的 `.setSilent(true)` 避免 HyperOS 折叠降权，拆分静音音频 / 保留振动（音量=0 降级） / 禁用全屏唤醒（全部静默），并守卫第 2 个排队闹钟的占位通知覆盖；`ReminderNotifier`（`NOTIFIED_DIGEST`）与 `SystemIntegrationCoordinator`（`N13` 签名判重）在正文点击跳转与划掉时均彻底清空持久化状态；`applyPrivacy` 保留真实渠道、小图标与圆形大图标。

### 7.2 三大桌面小部件视觉与排版重调
- **矢量图标替换系统 Emoji**：新增 `ic_widget_mic.xml`、`ic_widget_play.xml`、`ic_widget_plus_white.xml`、`ic_widget_plus_accent.xml` 与 `ic_widget_moon_dnd.xml`，彻底替换 `QuickAddWidget` 复古麦克风、`TimerWidget` 橙色 `▶` 表情、`TodayTasksWidget` 头部 `🌙` 与偏移 `+` 字符（[v12-acc-r2-widgets-idle.png](evidence/v12-acc-r2-widgets-idle.png)）。
- **3×3 `TodayTasksWidget` 零底部留白**：重算 `WidgetLayoutBudget`（不再在末行多扣行距、按可见前 2 组评估分组头、根据系统外圆角计算同心内圆角），Xiaomi 15 3×3（`236.9×245.8dp` @ `fontScale=1.1`）稳定呈现 **3 行 + 分组头 + `还有 N 项 ›`**；拆分副标题让农历保持浅灰仅待处理摘要标红；左侧复选区收紧为平衡的 `38dp`（`10dp` 左距）；补齐 4×2 语义色条、2×2 收件箱回退、全状态强提醒 `⏰` 前缀与 `已提醒` 灰显。
- **3×3 `TimerWidget` 运行/超时卡重构**：将超大倒计时（`28sp`）、结束时间/超时提示与双段 20 格进度条（规避 Glance 单 `Row` 10 子节点上限）组合在中部居中 Hero 区，彻底消除大面积空洞，并补齐错误横幅（3 秒 TTL）与无障碍描述（[v12-acc-r2-widgets-running.png](evidence/v12-acc-r2-widgets-running.png) / [v12-acc-r2-widgets-overtime.png](evidence/v12-acc-r2-widgets-overtime.png)）。

### 7.3 应用内 UI、设置与 Windows 对齐收尾
- `QuickAddSheet` 20:00 后自动去重 `明早 9:00` 与 `明天 09:00` 重复胶囊；`TodayScreen` 「需要处理」角标改读统一 `attentionCounts.needsAttention` 并接入 `TaskRowModel.ackBadgeText`（`⏰ 强提醒`）；`PlanScreen` 修复跨天 `NOTIFY + FIRED` 空时间显示为 `已提醒 · HH:mm`；`TaskEditorScreen` / `TimerTemplateSheet` 补齐 `nagMaxCount == 0` 展示「不限次数」、±1 单点/±5 长按步进、统一 `colors.canvas` 弹层底色及计时默认确认方式读取。
- `SettingsScreen` / `SettingsSubPages` / `SettingsDndStrategyScreen` / `ReliabilityScreen` 消除 1.1× 字体下的孤字折行（`外观与锁屏隐私`、`小部件与磁贴`、`模型与语音`、`强提醒铃声`、`强提醒（焦点与锁屏）`），补齐 `S2-02` 闹钟声道独立播放说明、勿扰页「系统放行 / 当前效果 / 夜间静默时段入口」、可靠性中心首屏三级投递分支预览与勿扰感知 `TestReminderReceiver`，并接入 `MainActivity/RootNavViewModel` `ON_RESUME` 勿扰刷新及 `PermissionStatusChecker` / `OnboardingScreen` 的 `MiuiAppOpsInspector` 实时检测。
- Windows 端修复 `TodoRepository.GetActiveTimersAsync()` 补齐 `archived = 0` 与 `'missed'` 状态、`MainWindow.RefreshNavBadgesAsync()` 将超时计时纳入计时角标，以及 `TodayViewModel.TickTimers()` 在计时跨过 `0` 时自动重载列表。

### 7.4 最终自动化回归与 `releases/v1.2.0/` 产出
- **新增测试**：补齐 `ReminderNotifierTest.kt`、`TodoRepositoryAttentionTest.kt`，扩充 `WidgetLayoutBudgetTest.kt`、`LaunchRequestTest.kt` 与 `DeliveryPlannerTest.kt`；Android 单元测试共 31 套件 **133 通过 / 0 失败 / 1 跳过（opt-in 联机）**，`lintDebug` & `lintVitalRelease` 0 错误。
- **Windows 回归**：`dotnet test -c Release` **156/156 通过**，`SyncFuzzer` 250 轮 **PASS**，Windows x64 自包含 Release **0 警告 0 错误**。
- **正式发布产物（`releases/v1.2.0/`）**：
  - `TodoAssistant-Android-v1.2.0.apk`（7.46 MB，SHA-256 `f304fca5f5db05fe6c67c95389a9bba13501f1fc03ca91a1055344c11d9f030f`）— 已原地覆盖安装至 Xiaomi 15 并通过零残留与 9 渠道基线终检。
  - `TodoAssistant-Windows-x64-v1.2.0.zip`（53.2 MB，SHA-256 `bc6d55c70399179398c2ab66844c800f4a7bbdc11aeb05f25cd02985210a609f`）
  - `SHA256SUMS.txt` & `CHANGELOG.md`
