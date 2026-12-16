# 01 · 稳定性与缺陷修复方案

本文档覆盖两类缺陷：
- [`analysis/06`](../../../analysis/06-issues-gaps-and-recommendations.md) 已登记的 P0 / P1 / P2 问题，按根因链路归成 8 个工作包（S1–S8，`S-01`…`S-38`）。
- 本次复核中新发现的问题（§9，`N-01`…`N-61`）。

每项写明根因、修复步骤、涉及文件和验收方式。

> [!IMPORTANT]
> 执行顺序：
> - 先做 S1、S2、S3，加上 §9 中标为 M1 的 N 项（P0 和提醒链路 P1），进 M1 / v1.5.1。
> - 再做 S4–S8，加上标为 M2 的 N 项，进 M2 / v1.5.2。
> - 交互和视觉类 N 项随 M3 页面重构修复，修法写在 [02](02-ui-visual-upgrade.md) / [03](03-interaction-redesign.md)，这里只登记。
>
> 设计系统失效（原 P0-8 / P0-9）放在 [02 · U-01 / U-02](02-ui-visual-upgrade.md)，同样进 M1。

> [!NOTE]
> **核查说明**：本文所有行号、方法名和计数，都经过三轮独立复核：缺陷深挖、Android 对照、逐条事实核查（见 [07 附录](07-evidence-appendix.md)）。初版中 18 处不准确的表述已在本版更正，例如 S-02 与规范不符、S-05 的类型描述有误、N-01 / N-03 / N-11 / N-16 的描述不准。

---

## S1 · 提醒链路正确性（P0，M1）

提醒类应用的核心承诺是"该响的时候响，点了就生效"。下面各项都直接破坏这一点。

### S-01 Toast 冷启动时动作被丢弃（原 P0-2）
- **根因**：[`App.xaml.cs:132`](../../../windows/TodoAssistant.App/App.xaml.cs) 调用 `notificationService.Initialize()`，注册 COM 类对象；`:212` 的 `orchestrator.StartAsync()` 晚于它执行，handler 在 [`ReminderOrchestratorService.cs:75`](../../../windows/TodoAssistant.App/Services/ReminderOrchestratorService.cs) 才绑定。在这之前到达的 `occ_*` 动作，会被 [`NotificationService.cs:521-529`](../../../windows/TodoAssistant.App/Services/NotificationService.cs) 直接丢弃。
- **步骤**：
  1. `NotificationService` 增加 `ConcurrentQueue<ToastActivation> _pendingActivations`。handler 为空时把动作入队，并记一条 `toast_activation_deferred` 日志。
  2. `SetOccurrenceActionHandler(handler)` 绑定后，立即按顺序排空队列并重放。
  3. 冷启动（`StartedFromToast`）且动作是 `occ_done` / `occ_snooze*` 时，处理完不弹主窗，只发一条确认 Toast（"已完成「X」/ 已推迟到 HH:mm"）。
  4. 队列条目 30 秒过期。过期丢弃并记日志，避免对已变化的状态执行陈旧动作；状态校验见 N-17 的终态守卫。
- **验收**：退出应用 → 等提醒弹出 → 点「完成」→ 应用冷启动 → 该实例在库里为 `done`，并出现确认 Toast。单测覆盖"先激活、后绑定"的重放顺序。

### S-02 D5 夜间静默没有按规范处理（原 P0-3，按 spec 更正）
- **规范要求**：[`spec/recurrence.md`](../../../spec/recurrence.md)「Behavior when suppressed (v1.1 D5)」规定，触发被静默抑制时：
  1. **照常**执行 `onFire`，持久化实例和 ActionLog；
  2. **投递一条静默、非横幅的通知**，让用户醒来能看到；
  3. 如果还有后续催办（`nextFireAtMs != null`），把 `nextFireAtMs` 推迟到 `max(nextFireAtMs, computeQuietHoursEndMs(...))`；
  4. 被抑制且未确认的项，要进入每日错过汇总；汇总时间本身如果落在静默窗口内，也推迟到静默结束。
- **现状**：`ComputeDeferredNextFireMs` 只在测试里调用（`QuietHoursEngine.cs:88`、`DndSummaryVectorTests.cs:153`）。编排器 `:250-258`、`:557-585` 只写一条抑制日志：既**不投递静默通知**，也不推迟催办。
- **步骤**：
  1. `TodoRepository.ProcessFireAsync` 增加可选参数 `QuietHoursPolicy? quiet`。在 Core 层先执行 `onFire`，静默生效时再用 `ComputeDeferredNextFireMs` 推迟 `NextFireAtMs`，同一事务写库并盖 HLC。这样 D5 的计算逻辑可以直接单测。
  2. `NotificationService` 增加"静默投递"模式：Toast 设 `SuppressPopup = true`（只进操作中心，不弹横幅、不响铃）。需要和 Android 的 `quiet_v2` 渠道语义对齐。
  3. 每日汇总的定时器：如果计划时间落在静默窗口内，推迟到静默结束。
  4. 静默结束时，多个被推迟的催办会集中到点，复用 S-04 的汇总机制，合并成一条 Toast。
- **验收**：
  - `dnd_summary_vectors.json` 的推迟用例接入 `ProcessFireAsync` 集成测试。
  - 新增场景"23:00–07:00 静默，22:55 起每 10 分钟催办"：静默期间操作中心只有静默条目、没有横幅；`NagCount` 按 `onFire` 规则推进；07:00 恢复催办，不会在静默期间耗尽次数变成 `MISSED`。

### S-03 取消归档或改期回退后提醒丢失、重复（原 P0-5，4 个子问题）
- **涉及**：[`TodoRepository.cs:247-282`](../../../windows/TodoAssistant.Core/Data/TodoRepository.cs)（取消归档只调用了 `EnsureInitialOccurrencesInTxAsync`）、`:2147-2249`（编辑后的实例对账）
- **步骤**：
  1. **取消归档**：遍历该任务所有非终态、未删除的实例，按状态机重算 `NextFireAtMs`：`pending` 取 `ScheduledAtMs` 和提前提醒，`snoozed` 取 `SnoozeUntilMs`，盖新 HLC 和 `local_seq`；然后再调 `EnsureInitialOccurrencesInTxAsync`。
  2. **A→B→A 墓碑复活**：实例 ID 是确定性的（`taskId@scheduledAt`）。规则定为：**只要当前任务定义要求这个时间点有实例，而库里是墓碑，就复活**（`deleted=0`、`state=pending`、新 HLC）。新 HLC 大于旧墓碑，LWW 合并后各端都会收敛到"有实例"，这正符合用户最后一次编辑的意图。此规则须写入 `spec/recurrence.md`，并核对 Android 的实现，保证双端一致。
  3. **扩大对账范围**：对 `Once` / `Deadline`，`fired` / `snoozed` 的旧实例在改期后也要软删，保证同一任务只有一个活跃实例。
  4. **保留截止前的推迟**：只改备注、标题、标签时，不重算 `NextFireAtMs`；只有 `DueAtMs`、`LeadReminders`、`TriggerType` 变化才重算。即便重算，`SnoozeUntilMs > now` 时也保留推迟。
- **验收**：新增 `TodoRepositoryReconcileTests`，覆盖 4 个子场景 × `Once` / `Deadline` / `RRule`。SyncFuzzer 新增"改期来回 + 并发同步"场景，跑 250 轮收敛。

### S-04 唤醒补发和调度器抢锁，导致 Toast 刷屏（原 P1-3）
1. [`PowerMonitorService.cs:110-112`](../../../windows/TodoAssistant.App/Services/PowerMonitorService.cs) 调换顺序：先发 `SystemResumed`，由 `HandleCatchUpAsync` 拿 `_gate` 统一收口，结束后再调 `TriggerDueCheck()`。
2. 编排器增加 `_catchUpInProgress` 标志。期间 `OnReminderDue` 只登记、不单独弹窗，最后一并汇总。
3. 汇总文案按来源区分："休眠期间错过了 N 条" / "应用未运行期间错过了 N 条" / "夜间静默期间有 N 条"。同时修复冷启动时文案固定为"休眠期间"的问题。
- **验收**：模拟唤醒时有 5 条到期，只出现 1 条汇总 Toast。

### S-05 Toast 双通道去重不是原子操作（原 P1-4，按事实更正）
- `_recentActivations` **本来就是** `ConcurrentDictionary<string, DateTimeOffset>`（`NotificationService.cs:35`）。问题在 `:511-517` 的"先 `TryGetValue`、再用索引器赋值"，两步之间有窗口。改为一次 `TryAdd` 或 `AddOrUpdate` 原子判定，过期条目惰性清理。

### S-06 Deadline 误唤醒后的修正没有写库（原 P1-11）
- `ProcessFireAsync` 在 `LogAction == null` 但 `NextFireAtMs` 有变化时，同样要写库（不写日志）。补对应单测。

---

## S2 · UI 线程与弹窗安全（P0，M1）

### S-07 语音转写后跨线程写状态（原 P0-1）
- **涉及**：[`AiAssistantViewModel.cs:577-586`](../../../windows/TodoAssistant.App/ViewModels/AiAssistantViewModel.cs)
1. `DiagnosticsState` 增加 `Task RunOnUiAsync(Func<Task>)`：用 `TaskCompletionSource` 包装 `DispatcherQueue.TryEnqueue`，可以 await。
2. 改为 `await _diagnostics.RunOnUiAsync(async () => { InputText = asr.Text; await ParseInputAsync(); });`
3. ViewModel 基类增加 `[Conditional("DEBUG")] AssertUiThread()`，放在 `IsBusy` 等关键 setter 里。
- **验收**：录 3 秒语音，解析结果对应本次识别文本；Debug 构建下没有断言失败。

### S-08 多个 `ContentDialog` 同时打开导致崩溃（原 P0-4，补全调用点）
- 新建 `Services/DialogService.cs`：`Task<ContentDialogResult?> ShowAsync(ContentDialog)`，内部用 `SemaphoreSlim(1,1)`。已有弹窗打开时**直接返回 `null`，不排队**。同时提供 `IsDialogOpen`。
- **需要迁移的全部 `ShowAsync` 调用点**（含编辑弹窗）：
  - [`MainWindow.xaml.cs:484`](../../../windows/TodoAssistant.App/Views/MainWindow.xaml.cs)
  - `TodayPage.xaml.cs:73`（新建）、`:87-94`（编辑）
  - `AllTasksPage.xaml.cs:85`、`:101-106`
  - `TimerPage.xaml.cs:71`、`:87-92`
  - `AiAssistantPage.xaml.cs:296-301`（编辑）、`:353-364`（删除确认）
  - `SettingsPage.xaml.cs:143`、`:270-287`（配对二维码）
- 迁移后删除 `_isNewTaskDialogOpen`（`MainWindow.xaml.cs:36`）。各处已经设置了 `RequestedTheme = ActualTheme`，迁移时把这一步收进 `DialogService`。
- **验收**：编辑弹窗打开时连按 `Ctrl+N` 10 次，再双击卡片，应用不崩溃，也不会出现第二个弹窗。

### S-09 `async void` 与剪贴板异常兜底（原 P2，排在 M2）
- 新增 `UiSafe.Run(Func<Task>, string context)`：所有 `async void` 事件处理器的函数体包进去，异常写日志，再经 `ShellInfoBar` 用友好文案提示（文案规则见 N-55）。
- `ClipboardHelper.TrySetText`：捕获 `COMException` 后重试 2 次。
- `ConfirmFlyoutHelper` 里的 `_ = onConfirmedAsync()` 改为走 `UiSafe.Run`。
- 全局兜底见 N-37。

### S-10 列表重复刷新与动画被截断（原 P2，排在 M2）
- `TodayViewModel` / `TimerViewModel` 加上 `_loadSequence`（目前只有 `AllTasksViewModel` 有）。`RemindersUpdated` 加 150 ms 合并防抖；本地操作期间设 `_suppressNextExternalReload`。
- `AllTasksViewModel.ResetLoadCts()`：先 `Cancel()`，等旧任务结束后再 `Dispose()`。

---

## S3 · 原生互操作的内存安全（P0，M1）

### S-11 mDNS 超时后回调悬空（原 P0-6）
- 在 [`NativeMdnsInterop.cs`](../../../windows/TodoAssistant.App/Services/NativeMdnsInterop.cs) 声明 `DnsServiceRegisterCancel`。
- [`MdnsAdvertiserService.cs:182-200, 286-305`](../../../windows/TodoAssistant.App/Services/MdnsAdvertiserService.cs)：超时后先调 Cancel，再等回调最多 2 秒。委托用 `GCHandle` 固定，实例指针挂入"待回收"列表，确认回调已经到达后才释放。退出时如果回调始终没来，就让句柄随进程一起泄漏，这是最安全的做法。

### S-12 录音启动中途失败时 Use-After-Free（原 P0-7），以及停录竞态（原 P1-8）
- `CleanupHandlesUnsafe()`（`VoiceRecorderService.cs:327`）开头：只要 `_hWaveIn != 0`，就先 `waveInReset`，再 `UnprepareHeader` / `FreeHGlobal`。
- 停止路径用 `Interlocked.CompareExchange` 做单次门：自动停止和手动停止只有一个能拿到 WAV。
- `Cancel()` 不再组装 WAV，只做清理，省掉一次 3.84 MB 的分配。

---

## S4 · 后台能耗与数据膨胀（P1，M2）

实测数据：后台运行 11.8 h，CPU 累计 503 s，90 个线程、1916 个句柄；数据库 1.89 MB，且在持续增长。

| 编号 | 事项 | 步骤 | 验收 |
|---|---|---|---|
| S-13 | 页面里的 1 s 计时器在托盘态空转（含 N-14） | ① `MainWindow` 提供 `IsUserVisible` 和 `VisibilityChanged`；② `TodayPage` / `TimerPage` 只在"窗口可见**且**有进行中计时器"时运行 1 s 计时器；③ 其余情况改为对齐整分钟的 60 s 计时器，用来刷新相对时间文案 | 后台 1 h 内 Tick 次数为 0；12 h CPU < 100 s |
| S-14 | `spike_event_log` 无上限增长 | 每 6 h 维护一次：保留最近 2000 条且只保留 30 天内；之后执行 `PRAGMA wal_checkpoint(PASSIVE)`；每 7 天执行一次 `incremental_vacuum`（依赖 E-03 的 v3 迁移） | 数据库 < 1 MB 且稳定 |
| S-15 | 每个同步请求都单独写库 | 请求日志先进内存环形缓冲，每 30 s 批量落库；`/sync/pull` 的快速核对请求只计数、不落库 | 每小时写库次数下降 90% 以上 |
| S-16 | UDP 唤醒时广播两遍，且在 UI 线程枚举网卡 | `OnSystemResumed` 加 3 s 防抖；`GetAllNetworkInterfaces()` 挪到 `Task.Run`；`StopInternal()` 先 Cancel 并等待退出，再 Dispose | 一次唤醒只广播 3 轮 |
| S-17 | 后台常驻内存 215 MB | ① `--background` 启动时不创建 `MainWindow`（须先通过 M0 技术验证）；② 隐藏到托盘 5 分钟后，Frame 导航到空页并回收内存 | 工作集 ≤ 140 MB；若 ① 可行，目标 ≤ 120 MB |

> [!WARNING]
> S-17 ① 涉及 [`App.xaml.cs:134-183`](../../../windows/TodoAssistant.App/App.xaml.cs) 记录的"托盘先于主窗口初始化导致白屏"历史问题，`MainWindow` 目前在 `:135` 无条件创建。技术验证不通过，就只做 ②。

---

## S5 · 数据与存储可靠性（P1，M2）

| 编号 | 事项 | 步骤 |
|---|---|---|
| S-18 | 连接串用了 `Cache=Shared`，且连接级 PRAGMA 不一致 | [`AppDatabase.cs:37`](../../../windows/TodoAssistant.Core/Data/AppDatabase.cs) 改为 `Cache=Private`；新增统一的 `OpenConfiguredConnectionAsync()`（`foreign_keys` / `busy_timeout` / `synchronous=NORMAL`），绕开写锁的辅助方法也改用它 |
| S-19 | `SettingsStore` 遇到瞬时 IO 错误就重建配置 | [`SettingsStore.cs:109-114`](../../../windows/TodoAssistant.Core/Settings/SettingsStore.cs)：`IOException` 退避重试 3 次，仍失败就抛出，由启动流程提示用户（见 N-36）；`JsonException` 时先备份原文件，重建时**沿用原 `DeviceId`** |
| S-20 | 推送遇到外键违例返回 500，且 HLC 被污染 | 捕获 `SqliteException`（787），返回 `400 orphan_reference`；`_hlc.Receive` 挪到事务提交之后 |
| S-21 | `LIKE` 没有转义（`TodoRepository.cs:1093`） | 转义 `% _ \`，并加 `ESCAPE '\'` |
| S-22 | 已归档的计时模板仍能开始计时 | `StartTimerAsync` 拒绝已归档模板；UI 隐藏对应入口 |

## S6 · 同步服务端并发（P1，M2）

| 编号 | 事项 | 步骤 |
|---|---|---|
| S-23 | 同一设备两个连接，替换时有竞态 | `_wsClients` 用 `AddOrUpdate` 原子替换；被替换的旧连接异步关闭 |
| S-24 | `data_changed` 可能先于 `hello` 发出 | 先发 `hello`，再把连接加入客户端表 |
| S-25 | 广播没有合并，还会回发给来源设备 | 300 ms 尾沿防抖合并；跳过 `originDeviceId`；关闭前先标记 `_closing` |
| S-26 | WS 升级请求可被重放 | 用 10 分钟窗口的 LRU 记录 `(deviceId, ts, sig)`，重复签名返回 401 |

## S7 · AI 与密钥安全（P1，M2）

| 编号 | 事项 | 步骤 |
|---|---|---|
| S-27 | 切回 DeepSeek 后误用旧的 `AsrBaseUrl` | [`AsrClient.cs:97-100`](../../../windows/TodoAssistant.Core/Ai/AsrClient.cs)：DeepSeek 一律使用 `LlmBaseUrl` |
| S-28 | `OpenAiCompatible` 模式泄露 `llmApiKey` | `:124-126` 删除回退逻辑。按 `spec/ai-assistant.md §2.1`，只有 deepseek 继承 LLM Key |
| S-29 | `sync_peers.shared_secret_b64` 明文存储 | E-03 迁移 v2 新增 `shared_secret_enc`（DPAPI 加密）；读到旧明文后立即加密回写，并清空明文列 |
| S-30 | 部分执行失败时，未勾选的项也被移除 | `AiAssistantViewModel.cs:517-525`：只移除"已勾选且执行成功"的项 |
| S-31 | 录完音才提示 ASR 未配置 | 开始录音前先预检 ASR 配置；未配置时弹 InfoBar，提供「去配置」和「用 Win+H 系统听写」两个入口（对齐 `spec/ai-assistant.md` 的 system 回退） |
| S-32 | 离线解析的若干边界问题 | 补充：「明晚」、行首锚点、`二十[一-九]`、「零」、单字「分」。**先改 `nl_parser_vectors.json`，再同步修改双端** |
| S-33 | `start_timer` 忽略用户明确说出的时长 | 有显式时长时，本次按该时长计时，但不修改模板 |

## S8 · Windows 系统集成可靠性（P1，M2）

| 编号 | 事项 | 步骤 |
|---|---|---|
| S-34 | 现代待机（S0ix）下收不到休眠/唤醒通知 | 在现有 `WM_POWERBROADCAST` 子类化（`PowerMonitorService.cs:73-113`）的基础上，调用 `RegisterSuspendResumeNotification(hwnd, DEVICE_NOTIFY_WINDOW_HANDLE)`，退出时注销；另加"墙钟跳变超过 60 s"的兜底检测 |
| S-35 | Explorer 重启后托盘图标消失 | 监听 `TaskbarCreated` 消息后重建图标（重建时带上当前计数，见 N-56）；首次创建失败时按 5 s / 15 s / 60 s 退避重试 |
| S-36 | 自启被任务管理器禁用，界面仍显示"已开启" | 读取 `StartupApproved\Run` 中的状态，显示"已被系统禁用"，并提供跳转到系统设置的入口 |
| S-37 | 防火墙检测过于粗糙 | 同时比对端口、方向、动作、配置文件；规则加 `-Program` 限定程序；端口回退时给出提示 |
| S-38 | 跨显示器拖动后，最小尺寸没有按新 DPI 重算 | 处理 `WM_DPICHANGED` / `AppWindow.Changed`，重新计算最小尺寸 |

---

## 9. 复核新发现的问题（N-xx）

`N-01`…`N-16` 是初版补充核查的发现（本版已按事实核查更正）；`N-17`…`N-61` 是第二轮缺陷深挖和 Android 对照的新增项。"修复位置"一列指向具体的修复方案。

### 9.1 提醒与数据正确性

| 编号 | 级别 | 问题与证据 | 影响 | 修复 | 修复位置 / 里程碑 |
|---|---|---|---|---|---|
| **N-17** | **P1** | **在应用内完成任务后，旧 Toast 仍留在屏幕上，点它会让已完成的任务"复活"**。`RemoveOccurrenceToast` 只在远端合并（`ReminderOrchestratorService.cs:632-637`）和点 Toast 按钮（`:667`）时调用；应用内的完成、跳过、推迟、删除、归档（`TodayViewModel.cs:220-303`、`TimerViewModel.cs:143-169`、`AllTasksViewModel.cs:212-224`）都不撤销 Toast。confirm / alarm 类 Toast 会一直停留（`NotificationService.cs:150-157`）。`ReminderStateMachine.OnSnooze`（`:204-247`）不检查终态，还会清空 `CompletedAtMs` | 已完成、已跳过、已错过的实例被 Toast 上的「10 分钟后」改回 Snoozed，然后再次响铃 | ① 编排器订阅本地 `DataChanged`，对变为终态或被删除的实例统一 `RemoveOccurrenceToast`；② `OnSnooze` / `OnDone` / `OnSkip` 遇到终态时返回无操作结果（`LogAction = null`） | S1 · M1 |
| N-18 | P2 | **完成、跳过不是幂等操作**：`OnDone` / `OnSkip`（`ReminderStateMachine.cs:249-275`）不检查当前状态；`MarkDoneAsync`（`TodoRepository.cs:709-740`）每次都写日志，间隔任务还会再生成一条下次实例；勾选按钮在请求期间也不禁用 | 双击会产生重复日志，`CompletedAtMs` 被覆盖，间隔任务多出一条实例 | Core 层加终态守卫；UI 加防重复提交（见 I-20） | S1 · M1 |
| N-19 | P2 | **编辑器的时区不一致**：显示时用 `ToLocalTime()`，即系统时区（`TaskEditorDialog.xaml.cs:167-175`）；保存时用任务自身的时区重组时间（`:748-749`、`:950-955`） | 任务时区与系统时区不同时（例如在别处用手机创建、或出差后），只是打开再保存，时间就会偏移 | 显示改用 `TimeZoneHelper.UtcMsToZoned(dueMs, task.Timezone)`；编辑器里显示任务时区 | M2 |
| N-20 | P2 | **撤销一个已过期的「完成」后，提醒被悄悄关掉**：`OnReopen`（`:297-301`）在计划时间已过时把 `NextFireAtMs` 置空，而撤销正是走这条路径 | 误点完成再撤销后，任务变成永不再催办的 pending | M2 先把 `NextFireAtMs` 设为 `now + 催办间隔`；M5 用 `UndoToken` 恢复完整快照（E-02b） | M2 / M5 |
| N-21 | P2 | **凌晨使用"明早 / 明天 09:00"会多推一天**：`TodayViewModel.cs:191, 284-285`、`QuickAddWindow.xaml.cs:227`、`ReminderStateMachine.cs:359-372` 都写死了 `AddDays(1)`；而 00:30 时，因为早于 19:30，界面显示的是「今晚 20:00」 | 00:00–05:00 点「明早 09:00」，实际在约 32 小时后才提醒 | 05:00 之前，"明早 / 明天"指当天 09:00，「今晚」显示为「今天 20:00」。需同步修改 `spec/recurrence.md` 的预设定义和 nag 向量，双端一起改 | M2（需改规范） |
| N-22 | P2 | **保存过去的时间没有校验**：`TaskEditorDialog.xaml.cs:782-829` 允许 Once / Deadline / Interval 的首次时间早于现在；已经过去的提前提醒被静默丢弃（`:339-353`）。Android 有过去时间提示和"改到明天同一时间"（`TaskEditorScreen.kt:231, 482`） | 保存后立刻弹出提醒或直接变成逾期；提前提醒永远不会触发 | 字段下方提示"时间已过，将立即提醒"，并提供「改到明天同一时间」；对已过去的提前提醒做标注 | I-05 · M3 |
| N-23 | P2 | **提前提醒的 Toast 也带「完成」按钮**：`NotificationService.cs:756-758` 所有 Toast 共用同一组按钮。Android 的提前提醒是「知道了 · 已完成」（`ReminderPresentation.kt:190-191`） | 在提前 3 天的预告上点「完成」，会把截止任务本身关掉 | 提前提醒改为「知道了」+ 推迟 | F-10 · M2 |
| N-24 | P2 | **备注截断可能切断 emoji，导致 Toast 发送失败**：`NotificationService.cs:166-167` 用 `[..90]` 截断，可能切开 UTF-16 代理对；`LoadXml`（`:172`）会拒绝，`catch`（`:194`）只记日志（待运行时验证） | 这条提醒完全不会出现 | 按文本元素（`StringInfo`）截断，并过滤非法 XML 字符 | M1 |
| N-53 | P3 | **计时 Toast 文案不准**：`NotificationService.cs:701` 写的是"计时 {TimerMinutes} 分钟已到"，没有计入 +10 的延长；`TimerMinutes` 为 null 时显示"0 分钟" | 文案与实际不符 | 按实际时长生成文案 | M2 |

### 9.2 重复提交与计时模板

| 编号 | 级别 | 问题与证据 | 修复 | 修复位置 |
|---|---|---|---|---|
| N-25 | P2 | 今天页速记框连按两次 Enter 会创建两条任务：`TodayPage.xaml.cs:64-70` 用 `_ = QuickAddAsync()` 发出后不管，没有"进行中"标志；输入框在写库之后才清空；异常被吞掉 | `_isAdding` 守卫，先清空输入；捕获异常并提示 | I-20 · M2 |
| N-26 | P2 | 计时页双击「开始计时」会启动两个并行倒计时（仓储层为了避免 ID 冲突，主动 +1 s 放行，见 `TodoRepository.cs:663-669`）；双击快捷时长芯片会生成两个模板和两个计时（`TimerViewModel.cs:105-141`） | 请求期间禁用按钮；模板已在运行时，先确认"再开一个？" | I-20 · M2 |
| N-27 | P3 | 已经存在的常用模板仍显示「+ 洗衣服 · 45 分」芯片（截图 03；`TimerViewModel.cs:171-187`） | 隐藏或禁用同名的预置芯片 | U-10 · M3 |
| **N-28** | P2 | **快捷计时会生成永久模板，并同步到手机**：`TimerViewModel.cs:108-134` 会创建「N 分钟快速倒计时」模板。Android 的临时计时不保存为模板，完成后自动删除（`CHANGELOG.md:164`、`TimerScreen.kt:727`）。影响：模板网格、全部列表、托盘菜单、手机端都被这些模板污染 | 采用和 Android 相同的做法：新增本地表 `adhoc_timer_tasks` 标记临时任务，列表中排除，完成后自动软删除（Android `TodoRepository.kt:1806`）；另提供清理已有快速计时模板的一次性工具 | F-23 · M2 |
| N-29 | P2 | 编辑器保存时没有禁用主按钮：`:733-889` 用了 deferral，但没有设 `IsPrimaryButtonEnabled = false`（待验证），双击或 Enter 加点击可能创建两条任务 | 保存期间禁用主按钮 | I-20 · M2 |

### 9.3 交互逻辑与反馈

| 编号 | 级别 | 问题与证据 | 修复位置 |
|---|---|---|---|
| N-01 | P1 | **编辑器没有未保存修改的保护**：只处理了 `PrimaryButtonClick`（`TaskEditorDialog.xaml:11`、`.cs:733`），按 Esc 或「取消」修改直接丢失。Android 有这层保护（`TaskEditorScreen.kt:222-223, 970-990`） | I-05 · M3 |
| N-02 | P1 | **Windows 上显示「日历同步模式」，但完全不起作用**：`TaskEditorDialog.xaml:257`、`SettingsPage.xaml:176`；`Services/` 里 `CalendarMode` 的引用数为 0 | I-05 · M3 |
| N-03 | P2 | **默认提醒时间不合理**：编辑器取 `now + 1h` 并向下取整到 5 分钟（`TaskEditorDialog.xaml.cs:105-106`；`:169` 是编辑无时间任务时的回退值）；速记「1 小时后」用的是原始的 `now + 60min`，不取整（`QuickAddWindow.xaml.cs:225`）。深夜新建时，默认时间会落在凌晨 | I-06 · M3 |
| N-04 | P2 | 同一屏上有 3 个「新建」入口（截图 01） | I-02 · M3 |
| N-05 | P2 | 「系统诊断」放在一级导航 | I-01 · M3 |
| N-06 | P2 | 今天没有待办时，看不到之后的安排。Android 有「明天」预览和空状态里的"明天第一项"（`TodayScreen.kt:604-615, 677-712`） | I-03 · M3 |
| N-07 | P2 | 窗口位置、大小和所在页面都不保存，每次都在 `ResizeForDpi(1140,780)` 居中（`MainWindow.xaml.cs:83, 285-306`） | I-13 · M3 |
| N-08 | P2 | 跨过午夜不刷新：日期头只在构造函数（`:88`）和 `LoadAsync`（`:114`）里计算。Android 有 `startMidnightRolloverLoop`（`TodayViewModel.kt:212`） | M2 |
| N-09 | P2 | 深色模式下，成功 InfoBar 是浑浊的橄榄色（截图 10） | U-01 · M1 |
| N-10 | P2 | 「全部」页每张卡片常驻 3–4 个按钮，且每个任务一张独立卡片，违反设计规范 §3 / §4.2 | U-05 / I-07 · M3 |
| N-11 | P3 | **Toast 按钮缺少「跳过 / 今晚」，计时 Toast 用的是"推迟"而不是"延长"**：只有 Toast 路径走 `SnoozeOccurrenceAsync`（`ReminderOrchestratorService.cs:677-691`），应用内的 +10 已经用 `ExtendOccurrenceMinutesAsync`。对已到点的计时器，两者的结束时间实际相同，所以这是**语义与一致性**问题，不是时间算错 | F-10 · M4 |
| N-12 | P2 | 托盘菜单里看不到任何待办 | F-09 · M4 |
| N-13 | P2 | 设置页是 783 行的单页长滚动 | U-09 · M3 |
| N-14 | P3 | 1 s 计时器在没有进行中计时器时也在运行 | S-13 · M2 |
| N-15 | P3 | 标签不能改名、改色或删除；`SoftDeleteTagAsync`（`TodoRepository.cs:471`）已实现，但 UI 没有用到 | F-05 · M4 |
| N-16 | P3 | **标签颜色在部分入口退化为单一蓝色**（已更正）：编辑器其实会按"已有标签数 % 8"轮换颜色（`TaskEditorDialog.xaml.cs:661`，调色板在 `UiModels.cs:12-22`）；但 AI 执行器（`AiOperationExecutor.cs:174`）和同步时缺色的兜底（`TodoRepository.cs:1719`）都回落到 `#2563EB`。截图里 12 个标签有 11 个是同一种蓝色，来源就是这两条路径 | U-07 · M3 |
| N-30 | P2 | **全局提示条会把页面内容往下推**：`ShellInfoBar` 放在 Auto 行（`MainWindow.xaml:164-190`），每次出现或消失都让页面跳动约 50 px，连续完成多个任务时，下一次点击会落到错误的卡片上 | I-18 · M3 |
| N-31 | P2 | 错误提示 4.5 秒后自动消失（`MainWindow.xaml.cs:123-170`，所有级别都一样）；AI 执行结果把逐条的 ✓/✗ 拼进同一条横幅（`AiAssistantViewModel.cs:501-531`），失败信息来不及看清（也不符合 WCAG 2.2.1） | I-18 · M3 |
| N-32 | P2 | 从托盘或全局热键速记后**没有任何确认**：横幅显示在已隐藏的主窗口里（`QuickAddWindow.xaml.cs:479, 547-550`） | I-21 · M2 |
| N-33 | P2 | 速记窗里焦点在「取消」「前往智能助手」或 ✕ 上时按 Enter，**会直接执行 AI 写操作**（`QuickAddWindow.xaml.cs:251-257`） | I-21 · M3 |
| N-34 | P2 | 编辑器里点「归档任务」会丢弃未保存的修改（`:891-897`；方法是 `async void`，没有 try/catch）。Android 会先问"先保存再归档？"（`TaskEditorScreen.kt:998-1017`） | I-05 · M3 |
| N-35 | P2 | 设置页 NumberBox 每调一下就写一次 `settings.json`，并弹一次提示（`SettingsViewModel.cs:453-473, 501-555`）：从 10 调到 30 就是 20 次写盘、20 次 `SettingsSaved` 广播 | I-22 · M2 |
| N-36 | P2 | 启动失败时静默退出（`App.xaml.cs:216-221`），用户只会觉得"应用打不开"。修复：弹出原生对话框，显示日志路径和「打开数据目录」 | M1 |
| N-37 | P2 | 未处理的 UI 异常一律导致闪退：`OnUnhandledException`（`App.xaml.cs:489-492`）不设 `e.Handled`。修复：对非致命异常设 `Handled = true` 并提示错误，与 S-09 互为补充 | M1 |
| N-38 | P3 | 「全部」页的筛选条件每次切页都会重置（页面不缓存，VM 是 Transient，见 `App.xaml.cs:480`） | I-23 · M3 |
| N-39 | P3 | 「含已归档」开关没有计入"有筛选"的判断（`AllTasksViewModel.cs:136-138`）；只有归档任务时显示"暂无待办"，也不提示有归档 | I-23 · M3 |
| N-40 | P3 | 进度"已完成 x / y"和「今日已完成 (N)」统计口径不一致：后者把跳过和取消的计时也算进去了（`TodayViewModel.cs:130-138`） | I-03 · M3 |
| N-41 | P3 | 19:30 之后，AI 推迟预览仍写"今晚 20:00"，实际执行的是次日 09:00（`AiAssistantViewModel.cs:137`） | U-11 · M3 |
| N-42 | P3 | AI 删除确认在找不到标题时显示原始 GUID（`AiAssistantPage.xaml.cs:344`）；在查询结果里编辑或删除后，结果不刷新（`:301-312`） | U-11 · M3 |
| N-43 | P3 | 窗口隐藏到托盘后录音还在继续，最长 120 秒，结束后在后台转写并解析（`AiAssistantPage.xaml.cs:102-116`）。修复：窗口隐藏时取消录音 | M2 |
| N-44 | P3 | 速记窗走 AI 解析时，忽略用户已选的时间预设和提醒方式（`QuickAddWindow.xaml.cs:335-443`） | I-21 · M3 |
| N-45 | P3 | 速记窗的"计划提醒"预览会过时：只在打开窗口或切换芯片时计算（`:201-216`） | I-21 · M3 |
| N-46 | P3 | 热键提示文字写死为「Alt + Shift + Space」（`QuickAddWindow.xaml:55`、`TrayIconService.cs:217`、`TodayPage.xaml:63`、`MainWindow.xaml:71`），热键关闭或注册失败时仍然显示；`spec/recurrence.md:176` 承诺热键**可配置**，实际是写死的（`GlobalHotkeyService.cs:88`） | I-24 · M3 |
| N-47 | P3 | 保存或删除后的反馈因页面而异：`MainWindow` 显示"已保存待办。"，今天页、全部页、计时页新建或编辑后没有任何提示，删除提示也不一致 | I-09 / I-12 · M3 |
| N-48 | P2 | **「全部」按最后修改时间排序**（`TodoRepository.cs:1101`）：截图里 12月20日排在 12月19日前面；勾选一个子任务，顺序就会变 | I-23 / F-07 · M3 |
| N-49 | P3 | 「下次」时间没有考虑推迟（`UiModels.cs:332-336` 用的是 `ScheduledAtMs`），而 AI 上下文用的是 `SnoozeUntilMs ?? ScheduledAtMs` | I-23 · M3 |
| N-61 | P2 | **重开或撤销写入的日志 payload 为 null**（`TodoRepository.cs:862-868`），而 `spec/data-model.md:151` 要求带上 `{"undo":true,"from":…}` | E-02b · M5（M3 先补 payload） |

### 9.4 时间格式、文案与术语

| 编号 | 级别 | 问题与证据 | 修复位置 |
|---|---|---|---|
| N-50 | P3 | **同一个概念有 7 种时间格式**："今天 HH:mm" / "M月d日"（`UiModels.cs:141-149`）、"推迟至 MM-dd HH:mm"（`:154`）、"yyyy-MM-dd HH:mm"（`:372, 403`）、"下次 M月d日 HH:mm"（`:335`）、"HH:mm:ss"（`TimerViewModel.cs:101, 139`）、"计划提醒：yyyy-MM-dd HH:mm"（`QuickAddWindow.xaml.cs:215`）、Toast "MM-dd HH:mm"（`NotificationService.cs:681`）。跨年的条目缺少年份；分隔符随系统区域设置变化 | I-12 · M3 |
| N-51 | P3 | **周期规则摘要措辞有误、会丢信息**（`UiModels.cs:430-513`）：显示"每周周日"（截图 02）；`BYMONTHDAY=1,15` 被压缩成"每月"；忽略 `UNTIL`；`DueAtMs` 为空时凭空显示"09:00"（`:395-398`） | I-12 · M3 |
| N-52 | P3 | 诊断事件日志只显示 HH:mm:ss，但一次展示 200 条，可能跨越好几天（`DiagnosticsPage.xaml.cs:76-77`） | U-12 · M3 |
| N-54 | P3 | **术语混乱**：同一功能叫「速记 / 快速记录 / 快速添加 / 快速添加待办」；同一状态叫「已过期 / 错过 / 待处理 / 未确认 / 已错过」；「强提醒」有 3 种写法；「45 分」和「45 分钟」混用；引号有“”和「」两种；删除确认在没有配对设备时也写"并同步到其他已配对设备"；AI 状态始终显示"DeepSeek 在线"，即使用的是 OpenAI 兼容接口（`AiAssistantService.cs:88`）；切换到计时类型后，编辑器标题仍是"新建待办"；离线开关的说明文字含义颠倒 | I-19 · M3 |
| N-55 | P3 | **原始异常信息直接展示给用户**：`TaskEditorDialog.xaml.cs:674, 882`、`QuickAddWindow.xaml.cs:430, 490, 554`、`AiAssistantViewModel.cs:423, 538, 591`、`AiAssistantPage.xaml.cs:259`、`MainWindow.xaml.cs:195, 363`、`SettingsViewModel.cs:335, 389, 420, 680, 746` | I-12 · M3 |

### 9.5 托盘

| 编号 | 级别 | 问题与证据 | 修复 | 里程碑 |
|---|---|---|---|---|
| N-56 | P3 | 重建托盘图标后，Tooltip 里的计数丢失（`TrayIconService.cs:239`） | 重建时传入缓存的计数 | M2 |
| N-57 | P3 | Tooltip 里的"夜间静默已开启"指的是功能已启用，并不代表当前正处于静默；超时的计时器同时计入"待处理"和"计时中"（`MainWindow.xaml.cs:328-330`） | 只在静默窗口内显示"静默中（至 07:00）"；计数去重 | M2 |
| N-58 | P3 | 从托盘开始计时失败时没有任何提示（`App.xaml.cs:301-304`，只有 `Debug.WriteLine`） | 失败时发 Toast 提示 | M2 |

### 9.6 视觉一致性

| 编号 | 级别 | 问题与证据 | 修复位置 |
|---|---|---|---|
| N-59 | P3 | 今天页和计时页的计时卡片，内边距、进度环尺寸、字号、标题措辞都不一样，今天页还缺少取消按钮；各页卡片的内边距各自覆盖样式（14,12 / 16,13 / 16,14 / 18,16）；三套空状态样式不一致；同一个「开始计时」有两种样式；文本框圆角有 10 和 8 两种；分组标题有两种样式；多处固定宽度（504 / 244 / 124 / 168 / 136）在放大字体后可能被截断 | U-17 · M3 |
| N-60 | — | （已合并到 S-02）静默期间没有投递静默通知 | S-02 |

---

## 10. P2 杂项（随页面重构一起完成）

原 [`analysis/06 §3`](../../../analysis/06-issues-gaps-and-recommendations.md) 中的 P2 项，不单独排期，在重构对应页面时一并处理：

- **`TaskEditorDialog`**：
  - 标签还在加载时禁用保存；
  - 自定义 RRULE 时隐藏「间隔 / 次数」；
  - `BYMONTH` / `BYSETPOS` 能回显，无法表达时保留原串；
  - `GraceMinutes` 读取原值，不再写死 `120`（速记 `TodayViewModel.cs:208` 也写死了 120，一并修复）；
  - 子任务排序统一用 `SetSubtasks` 重排；
  - 收件箱不再保存隐藏的 `AckMode`。
- **`QuickAddWindow`**：
  - 收件箱强制 `CalendarMode.Off`；
  - 窗口高度展开到 510 时，按屏幕工作区钳位；
  - 预览打开后按 `Ctrl+Enter` 重新解析；
  - 重新激活窗口时恢复原来的焦点。
- **`SettingsPage`**：
  - API Key 保存失败时保留输入内容；
  - 外部回写配置时，跳过正在编辑的输入框；
  - 关闭每日汇总后，同步禁用「发送测试」；
  - 补上 `NetworkProfileWarning` 提示。
- **今天页**：
  - 19:30 之后，"明早 09:00"和"明天 09:00"两个预设重复（`TodayPage.xaml:72-73`）；
  - 收件箱卡片补上标签和子任务。
- **计时页**：
  - 完成计时后提供撤销；
  - 计时跨过 0 点时重新加载。
- **诊断页**：离线时显示空状态。
- **清理死代码**：以下项经复核确认没有任何引用，可以删除：
  - `UiConverters`
  - `IosPillBorderStyle`
  - `CardBorderStyle`
  - `CaptionSecondaryTextStyle`
  - `TagBadgeItem.DotBrush` / `TintBrush`
  - `MotionHelper.AttachImplicitOffsetAnimation`
