# 05 · 工程质量与交付保障方案

**目的**：保证 01–04 的改动可以验证、不会回退。

现状：
- Core 层测试扎实：63 个测试方法（47 个 `[Fact]` + 16 个 `[Theory]`），展开后共 156 个用例（来自 analysis/01 的 `dotnet test` 实测）；黄金向量 8/9；SyncFuzzer 覆盖。
- **`TodoAssistant.App` 的测试覆盖率为 0**。
- CI 的 Windows job 也不编译 App 工程。

原审计指出：只要给编排器和 AI ViewModel 补上单测，3 个 P0 都能提前拦住。

---

## E-01 让 App 层可测试（M0 起步，贯穿全程）

**问题**：ViewModel 和编排服务直接依赖 `DispatcherQueue`、`SolidColorBrush`、WinRT Toast，`net10.0` 的测试工程引用不了。

**做法：抽象接口，下沉逻辑**
1. 新建 `windows/TodoAssistant.Presentation`（`net10.0`，不依赖 WinUI），放进：
   - `ReminderOrchestrator` 的**核心逻辑**（调度、补发、静默、汇总、Toast 动作处理），依赖 `INotificationSink`、`IPowerEvents`、`IClock`、`IUiDispatcher` 这些接口；
   - `UndoService`、`RelativeTimeFormatter`、`TaskSummaryFormatter`、`TaskRowModel` 构建逻辑、默认时间算法（I-06）；
   - 各 ViewModel 中和 UI 无关的状态机（AI 解析流程、速记流程、计划页分组）。
2. `TodoAssistant.App` 只保留 WinUI 适配层：`WinRtNotificationSink`、`DispatcherQueueUiDispatcher`、画刷转换。
3. 新建 `windows/TodoAssistant.Presentation.Tests`，用 `FakeClock`、`FakeNotificationSink`、`ImmediateDispatcher` 驱动。
4. 第一批必须有的测试（对应 P0 和新发现的 P1）：
   - `Orchestrator_ColdStartActivation_IsReplayedAfterHandlerBound`（S-01）
   - `Orchestrator_QuietHours_DeliversSilentAndDefersNag`（S-02，按规范断言静默投递和推迟）
   - `Orchestrator_Resume_ProducesSingleSummaryToast`（S-04）
   - `Orchestrator_LocalDone_RemovesToast` 和 `StateMachine_SnoozeOnTerminal_IsNoop`（N-17）
   - `Repository_MarkDoneTwice_IsIdempotent`（N-18）
   - `AiFlow_VoiceTranscript_ParsesNewTextOnUiThread`（S-07，用 `AssertingDispatcher` 校验线程）
   - `DialogService_SecondShow_ReturnsNullWithoutThrow`（S-08）
   - `Presets_BeforeFiveAm_TomorrowMorningIsToday`（N-21）
   - `Editor_RoundTrip_PreservesTimeInTaskTimezone`（N-19）

> [!NOTE]
> 这是本方案里**唯一的结构性重构**，需要 4–5 人日。分两批做：M1 只抽出编排器和 AI 流程这两块必要部分；M3 再随页面重构抽出其余部分。

## E-02 跨端语义对齐（M5）
| 项 | 做法 |
|---|---|
| `ReminderPresentation` + 第 9 份黄金向量 | 在 Core 层移植 Android 的展示状态机，接入 `spec/vectors/presentation_vectors.json`（42 条）。今天页、计划页、托盘面板的状态文案和指示色**全部**改由它产出，消除双端文案漂移 |
| `UndoToken` 快照撤销 | Core 层新增 `UndoToken`，包含：实例快照、自动生成的间隔实例 ID、被自动删除的临时计时任务 ID、HLC。`MarkDone` / `MarkSkipped` / `Snooze` / `Archive` / `Delete` 都返回 token，`UndoAsync(token)` 恢复。`reopen` 日志写入 `{"undo":true,"from":…}` payload（`spec/data-model.md:151`，N-61）。替换 I-09 第一阶段的简化实现 |
| DST 策略对齐 | `TimeZoneHelper` 改为完整跳过整个缺口（和 `java.time` 一致），重叠时段取较早偏移；在 `recurrence_vectors.json` 增加 `America/New_York` 春秋两个转换日的用例，双端同时跑 |
| 测试方法名与内容不符 | `RecurrenceVectorTests.cs:143` 补上 `FREQ=YEARLY` 用例 |

## E-03 SQLite Schema 版本化迁移（M2）
- `AppDatabase.InitializeAsync` 读取 `meta.schema_version`，依次执行 `IReadOnlyList<Migration>`，每个迁移包含 `Version`、`Up(SqliteConnection, SqliteTransaction)`。
- 迁移前自动 `VACUUM INTO backups/pre-migrate-v{n}.db`；迁移失败时回滚事务，提示用户并以只读模式启动（不能直接崩溃）。
- 第一批迁移（全部是本地表或本地列，不参与同步）：
  - `v2`：`sync_peers` 新增 `shared_secret_enc`（S-29）
  - `v3`：`PRAGMA auto_vacuum=INCREMENTAL`，并执行一次 `VACUUM`（S-14）
  - `v4`：新建 `adhoc_timer_tasks(task_id PK, created_at_ms)`（F-23，与 Android Room v5 对应）
  - `v5`：新建 `timer_template_meta(task_id PK, emoji, sort_order)`（F-25，与 Android 对应）
  - `v6`：新建 `ai_turns`（F-28 对话记录，可选；也可以存成本地 JSON 文件）
- 测试：用 v1 的数据库夹具（从当前版本生成）跑迁移，校验数据完整性和 digest 不变。
- 规范：在 `spec/data-model.md` 写明"本地表（`meta`、`sync_peers`、`spike_event_log`、`adhoc_timer_tasks`、`timer_template_meta`）的 schema 版本独立于同步协议版本"。

## E-04 测试数据夹具（M0）
- `windows/tools/fixtures/build-demo-db.ps1`：通过 Core API 生成一份**脱敏**的演示库，包含 14 个任务（覆盖 8 种触发方式）、2 个进行中计时、3 个逾期、12 个标签（8 色）、30 天完成历史。
- 应用增加 `--data-dir <path>` 启动参数（`AppPaths` 内部已经接受 `dataDirectory` 参数，只差命令行接线）。使用该参数时，同时切换单实例键（`TodoAssistant.MainInstance.<hash>`）、唤醒事件名和同步端口（改用临时端口），并跳过开机自启和 COM 注册，保证测试实例能和正式实例同时运行，互不干扰，截图和手工测试时也不碰真实数据。

## E-05 UI 自动化截图与 UIA 审计脚本（M0）
- 把 analysis/07 用过的采集手段固化成 `windows/tools/ui-audit/`：
  - `capture.ps1`：用 `--data-dir` 启动演示库 → 按 `Ctrl+1..4` 切页 → 对每个"主题 × 尺寸"截图（基于 `PrintWindow` 或 `Windows.Graphics.Capture`）；
  - `uia-dump.ps1`：导出控件树，统计 `unnamedInteractive`、`clippedRight`、`zeroSize`；
  - `pixel-assert.json`：采样点和期望色，脚本输出通过或失败。
- 每个里程碑结束时运行，产物放进 `analysis/screenshots/after-<milestone>/`。

## E-06 性能与能耗预算（M0 测基线，M2 起作为门槛）
| 指标 | 基线（v1.5.0 实测） | 预算 | 测量方式 |
|---|---|---|---|
| 冷启动到主窗可交互 | 2.23 s | ≤ 1.8 s | `startup-trace.log` 打点 |
| 后台启动工作集 | 215.6 MB | ≤ 140 MB（S-17 成功则 ≤ 120 MB） | `Get-Process` 采样 |
| 托盘态 12 h 累计 CPU | ≈ 500 s | ≤ 100 s | 性能计数器 |
| 托盘态 UI 线程每小时 Tick 次数 | 3600 | 0 | ETW / 计数日志 |
| 数据库稳态体积 | 1.89 MB 且在增长 | < 1 MB 且不增长 | 文件大小 |
| 计划页 2000 条任务滚动 | — | ≥ 55 FPS，首屏 ≤ 300 ms | `CompositionTarget.Rendering` 计帧 |
| 切页耗时（今天 ↔ 计划） | 未测（每次都重建页面和 VM） | ≤ 120 ms | 打点 |

> 切页优化：除 `AiAssistantPage`（已启用 `NavigationCacheMode=Required`，见 `AiAssistantPage.xaml.cs:41`）以外，其余主页面也启用 `NavigationCacheMode="Enabled"`。ViewModel 改为单例或作用域级，不再每次切页都重建 `Transient` 实例（`App.xaml.cs:479-484`）。配合 S-13，页面不可见时暂停计时器。这也能顺带解决 N-38（切页后筛选条件丢失）。

## E-07 CI 扩展（M1 起）
现有的 [`.github/workflows/ci.yml`](../../../.github/workflows/ci.yml) 包含两个 job：
- Android job：`testDebugUnitTest lintDebug`；
- Windows job：只跑 `TodoAssistant.Tests` 和 SyncFuzzer，**不编译 App 工程**。

Windows job 需要增加：
1. `dotnet build windows/TodoAssistant.sln -c Release -p:Platform=x64`（App 工程编译，`TreatWarningsAsErrors` 只针对新增代码的 Nullable 警告）。
2. `dotnet test windows/TodoAssistant.Presentation.Tests`。
3. `dotnet format --verify-no-changes`（新增 `.editorconfig`）。
4. 黄金向量完整性检查：脚本校验 `spec/vectors/*.json` 中每个文件都被双端测试引用，防止再次出现 8/9 的情况。
5. 文案与格式扫描：扫描 XAML 和 C# 字符串，出现 I-19 停用词表中的词，或自定义时间格式串（`yyyy-MM-dd`、`MM-dd HH:mm` 等）绕开 `RelativeTimeFormatter`，就让构建失败。
6. `ex.Message` 扫描：禁止把 `ex.Message` 直接拼进用户可见字符串（N-55），用 Roslyn 分析器或 grep 实现。
7. 发布流水线：`tools/release.ps1` 生成 ZIP 时附带 SHA-256，并自动摘取 `CHANGELOG.md` 当前版本的段落作为 Release Notes（F-17 会读取）。

## E-08 日志与现场诊断（M2）
- 现在 DI 里只有 `Debug` 日志 provider，用户机器上出问题无从排查。新增一个轻量的文件日志 provider：`%LOCALAPPDATA%\TodoAssistant\logs\app-YYYYMMDD.log`，单个文件 5 MB，保留 5 份，默认 `Information` 级别，诊断页可以切到 `Debug`。
- 诊断页新增「导出诊断包」：把日志、`startup-trace.log`、脱敏后的 `settings.json`（去掉 URL 里的 query）、版本信息、诊断摘要打成 zip。**不包含**数据库和 `ai_secrets.json`。

## E-09 代码结构治理（随重构顺带完成）
| 文件 | 行数 | 拆分方向 |
|---|---:|---|
| `TodoRepository.cs` | 2898 | 按职责拆成 `partial`：`TaskCommands`、`OccurrenceCommands`、`Queries`、`SyncMerge`、`Reconcile` |
| `OfflineNaturalLanguageParser.cs` | 2176 | 拆成 `Regexes`、`ClauseSplitter`、`Intent/*Parser` |
| `TaskEditorDialog.xaml.cs` | 957 | I-05 重构时拆成 `TaskDetailPane` + `RuleEditor` + `TagPicker` + `SubtaskList` 几个 UserControl |
| `SettingsViewModel.cs` | 889 | 随 U-09 按设置分区拆成 6 个子 ViewModel |
| `App.xaml` | 639 | U-01 拆成 4 个主题文件 |

## E-10 文档与规范同步（每个里程碑收尾时）
- [`windows/README.md`](../../../windows/README.md)：「免打扰模式」改为「夜间静默时段」；D5 接入状态以 S-02 实际完成情况为准；去掉"开始菜单快捷方式"的描述；数据目录补上 `ai_secrets.json`、`backups/`、`logs/`。
- [`docs/ui-design-system.md`](../../../docs/ui-design-system.md)：补充桌面专属的组件规范（主从详情、右键菜单、多选操作条、托盘面板、键盘映射表）。
- [`spec/`](../../../spec/)：S-32 的解析向量、S-03 的墓碑复活规则、N-21 的凌晨预设定义、E-02 的 DST 向量、F-16 的 ICS 端点、E-03 的本地表版本说明、催办间隔的 UI 取值范围。
- `CHANGELOG.md`：每个版本列出"用户可感知的变化"和"修复的问题编号"。同时修正历史条目中的不实描述：`:162` 把实时解析预览写成了双端都有，`:163` 把引导写成了"3 步"。

---

## 质量门槛汇总（每个版本发布前必须满足）

| 门槛 | M1 | M2 | M3 | M4 | M5 |
|---|:-:|:-:|:-:|:-:|:-:|
| Core + Presentation 测试全绿 | ✅ | ✅ | ✅ | ✅ | ✅ |
| SyncFuzzer 250 轮收敛 | ✅ | ✅ | ✅ | ✅ | ✅ |
| 本版本修复的 P0 / P1 都有对应测试 | ✅ | ✅ | — | — | — |
| 像素采样断言通过 | 9/9 | 9/9 | 全部 | 全部 | 全部 |
| `unnamedInteractive`（8 个界面合计，基线 72） | — | — | 0 | 0 | 0 |
| 术语、时间格式、`ex.Message` 扫描（E-07 第 5–6 项） | — | — | ✅ | ✅ | ✅ |
| 性能预算（E-06） | — | ✅ | ✅ | ✅ | ✅ |
| 黄金向量 | 8/9 | 8/9 | 8/9 | 8/9 | **9/9** |
| 文档同步（E-10） | ✅ | ✅ | ✅ | ✅ | ✅ |
