# 04 · 功能完善路线图

本文档列出桌面端需要补齐的功能，按来源分为三类：

| 类别 | 含义 | 是否只改 Windows |
|---|---|---|
| **A 类** | Android 已有，Windows 缺失或只有部分 | 是 |
| **B 类** | 桌面用户默认期待的能力，两端都还没有 | 是 |
| **C 类** | 涉及数据模型或同步协议 | 否，本轮只出规范草案 |

> [!IMPORTANT]
> **"要不要改规范"的判定规则**：往 `tasks` / `occurrences` / `tags` / `task_tags` / `action_logs` 新增字段或新增语义的，属于 C 类。只读这几张表、只动本地 `settings.json` 或**本地专用表**（不参与同步，Android 也有同样做法，例如 `adhoc_timer_tasks`、`timer_template_meta`）的，属于 A / B 类。

> [!NOTE]
> 本版已按独立的 Android 对照复核更正了初版中 4 处 Android 列的错误：F-02 Android 并**没有**实例历史；F-07 的排序项不对；F-14 Android **已有** JSON 备份；F-18 Android **已有**实时离线预览。另新增 F-23–F-32。逐条证据见 [07 附录 §2](07-evidence-appendix.md)。

---

## 1. 功能差距总表

| 编号 | 功能 | Android 现状（证据） | Windows 现状 | 类别 | 改规范 | 里程碑 |
|---|---|---|---|---|---|---|
| F-01 | 计划页：即将到来（14 天，按天分组）/ 收件箱 / 全部 / 已完成（30 天） | ✅ `PlanViewModel.kt:29-34, 125-135` | ❌ 只有「全部」 | A | 否 | M4 |
| F-02 | 任务详情：状态、信息、操作、恢复已跳过 | ✅ `TaskDetailSheet.kt`；**没有实例历史** | ❌ 点击直接打开编辑器 | A（实例历史为 B） | 否 | M3 / M4 |
| F-03 | 改到任意时间「改到…」，收件箱「安排…」 | ✅ `rescheduleItem` / `rescheduleTo`；`scheduleInboxTaskWithUndo` | ❌ 只有 3–4 个固定预设 | A | 否 | M4 |
| F-04 | 多选与批量（完成 / 归档 / 打标签 / 删除，≥2 条删除需确认，可批量撤销） | ✅ 只在「全部」段 `PlanScreen.kt:366-405` | ❌ | A | 否 | M4 |
| F-05 | 标签管理：新建、删除（可撤销）+ 改名、改色、合并 | ⚠ 只能新建和删除；不能改名、改色 | ⚠ 只能新建；`SoftDeleteTagAsync` 没有入口 | A + B | 否（按 LWW 更新已有字段） | M4 |
| F-06 | 快照级撤销 `UndoToken`（覆盖所有动作） | ✅ | ⚠ 只能重开，payload 为 null | A | 否（需对齐 `data-model.md:151`） | M3 UI / M5 内核 |
| F-07 | 排序：下次提醒 / 创建时间 / 标题 / 类型（持久保存） | ✅ `PlanViewModel.kt:42-47` | ❌ 固定按 `updated_at` 排序 | A | 否 | M3（默认排序）/ M4 |
| F-08 | 搜索：标题、备注、子任务、标签名，高亮匹配 | ✅ 计划页内搜索 | ⚠ 只搜标题和备注 | A；全局搜索为 B | 否 | M4 |
| F-09 | 托盘迷你面板，托盘待办子菜单 | —（类似能力：小组件） | ❌ | B | 否 | M4 |
| F-10 | 通知按钮按类型区分 | ✅ alarm / confirm：完成·10 分钟·今晚；notify：完成·1 小时；计时：完成·+5·+10；提前提醒：知道了·已完成。**没有「跳过」** | ⚠ 所有类型都是完成·10 分钟·1 小时；已有 `scenario="alarm"`，但没有循环铃声 | A（跳过为 B） | 否 | M2（提前提醒）/ M4 |
| F-11 | 首次启动引导（4 页） | ✅ `OnboardingScreen.kt:133` | ❌ | A | 否 | M4 |
| F-12 | 需要处理区：批量完成 / 批量推迟 + 撤销，默认折叠到 3 条 | ✅ `TodayViewModel.kt:409-449` | ❌ | A | 否 | M3 |
| F-13 | 逾期的周期任务合并显示"已错过 N 次" | ✅ `TodayViewModel.kt:481-500` | ❌ | A | 否 | M3 |
| F-14 | 本地 JSON 备份：导出 / 合并导入 + 自动快照 | ✅ JSON 导出和合并导入 `SettingsSubPages.kt:1642-1714`，`exportFullBackupJson` / `importBackupJson`（`TodoRepository.kt:2708`） | ❌ | **A**（自动快照为 B） | 否 | M4 |
| F-15 | 计时悬浮小窗 | ✅ 类似能力：计时小组件、实时卡片、磁贴 | ❌ | B | 否 | M4 |
| F-16 | 日历导出（ICS）/ 本机订阅 | ✅ 系统日历同步 | ❌（N-02） | B | 否（端点需在规范中登记） | M5（可选） |
| F-17 | 检查更新 | ❌ | ❌ | B | 否 | M4 |
| F-18 | 速记实时离线解析预览（可取消识别） | ✅ 300 ms 防抖实时预览 `QuickAddSheet.kt:299-327` | ❌ 只能 Ctrl+Enter 调 AI | **A** | 否 | M3 |
| F-19 | 完成统计与趋势 | ❌ | ❌ | B | 否 | M5（可选） |
| F-20 | 优先级 / 置顶 / 不提醒的截止日 / 子任务提醒 | ❌ | ❌ | C | **是** | 本轮只出草案 |
| F-21 | 任务栏跳转列表 + 图标角标 | — | ❌ | B | 否 | M4 |
| F-22 | 通知可达性检查与可靠性横幅 | ✅ `ReliabilityScreen` + 今天页横幅 | ⚠ 诊断页里有 `_notifier.Setting` 和测试提醒，但没有引导 | A | 否 | M4 |
| **F-23** | **临时倒计时：不生成模板，完成后自动删除；支持自定义分钟数和名称** | ✅ 本地表 `adhoc_timer_tasks`（`AdhocTimerDao`），列表中排除，完成后软删除（`CHANGELOG.md:164`） | ❌ 会生成永久模板，并同步到手机（N-28） | A | 否（本地表） | **M2** |
| **F-24** | 今天页的计时卡：+5 / +10 / 取消；收件箱预览 + 查看全部 | ✅ `TodayScreen.kt:535-543, 626-674` | ⚠ 只有 +10 和完成 | A | 否 | M3 |
| **F-25** | 计时模板增强：emoji（可自动猜测）、复制、前移 / 后移、再开一个、预置模板「全部添加」、删除可撤销 | ✅ `TimerTemplateSheet.kt:61-89`、`TimerScreen.kt:611-658`；emoji 和排序存在本地 `timer_template_meta`（`TodoRepository.kt:804-845`） | ⚠ 只能开始、编辑、删除 | A | 否（本地表，不同步） | M4 |
| **F-26** | 备注中的网址可点击 | ✅ `TaskDetailSheet.kt:396-420` | ❌ | A | 否 | M3 |
| **F-27** | 恢复已跳过的实例（带确认） | ✅ `TaskDetailSheet.kt:751-760` | ⚠ 只能在今日已完成列表里点「撤销」 | A | 否 | M3 |
| **F-28** | AI 最近对话记录 + 清空；保留录音、可重试识别 | ✅ `AiAssistantScreen.kt:1011-1022`、VM:134、VM:377 | ❌ | A | 否 | M3 |
| **F-29** | 子任务改名、调整顺序 | ✅ `TaskEditorScreen.kt:671-697` | ❌ 只能添加、勾选、删除 | A | 否 | M3 |
| **F-30** | 设置项补齐（见 §3） | ✅ | ❌ | A | 否 | M3 / M4 |
| **F-31** | 全局热键可配置 | — | ❌ 写死（`spec/recurrence.md:176` 承诺可配置） | 规范承诺 | 否 | M3 |
| **F-32** | 锁屏通知隐私 | ✅ 3 种模式（`LockscreenPrivacy.kt`） | ❌ | A（Windows 能做的有限） | 否 | M4（只做说明和跳转） |

**Windows 独有、需要保留的能力**：
- 「全部」页按触发类型筛选（`AllTasksPage.xaml.cs:158-179`）
- 在列表里直接开始计时（`AllTasksViewModel.cs:205-210`）
- 今天页行内勾选子任务（`TodayPage.xaml:300-311`）
- 开机自启、全局热键、防火墙一键放行、打开数据目录、模型预设下拉框

重构时不能丢掉这些。

---

## 2. 详细设计

### F-01 计划页（取代「全部」）
- **即将到来**：从今天起 14 天内的实例；逾期项置顶并标红。按天分组："今天 · 周三" / "明天 · 周四" / "周五 12月18日"，每组旁有「＋」可在当天新建（I-06）。
  - 数据：`TodoRepository` 新增 `GetUpcomingAsync(fromMs, toMs)`，在 `GetActiveUpcomingFiresAsync`（`:1170`）的 SQL 基础上按本地日期分桶；时间取 `SnoozeUntilMs ?? ScheduledAtMs`。
- **收件箱**：所有 `inbox` 任务，每行有「安排…」（F-03）。
- **全部**：保留现有的类型芯片、标签、含归档筛选，加上排序（F-07）。「进行中 / 已归档」改为切换（对齐 Android），不再和其他任务混在一起显示。
- **已完成**：近 30 天，按完成时间倒序，可加载更多，支持「恢复」（可撤销）。
  - 数据：新增 `GetCompletedAsync(sinceMs, limit, offset)`。
- **列表结构**：`ItemsRepeater` 依靠有效视口，放在现有的 `ScrollViewer > StackPanel` 结构里仍然能虚拟化，所以**不需要为了性能重构**。但为了让分段条、搜索、筛选固定在顶部，并让分组标题吸顶，改为"固定头部 + 列表区单独 `ScrollViewer`"的结构，同时配合 I-11 的行级键盘焦点。上线前用 2000 条任务测滚动帧率（E-06）。
- **跨午夜**：自动刷新分组标题（N-08）。

### F-02 任务详情
交互见 [03 · I-04](03-interaction-redesign.md)。功能上的补充：
- **实例历史（B 类，Android 也没有）**：时间线展示每次 `fire` / `snooze` / `done` / `skip` / `miss`，标出操作来自哪台设备（`action_logs.device_id` 映射到已配对设备的名称）。完成后建议回馈给 Android 端也实现。
- **"后续 5 次提醒"预览**：周期任务调用 `RecurrenceEngine.Expand` 计算。

### F-03 改到…与安排…
- 浮层包含三部分：日历、时间芯片（09:00 / 12:00 / 15:00 / 18:00 / 20:00 / 自定义）、自然语言输入框（如"下周一上午"，调用 `OfflineNaturalLanguageParser.ParseSnooze`）。
- 对**单次实例**执行 `SnoozeOccurrenceAsync(untilMs)`，不改任务规则。对 `Once` / `Deadline`，另外提供"同时修改任务时间"复选框（依赖 S-03 的对账修复）。
- 收件箱任务的「安排…」：把任务改为 `Once`，并设置时间，可撤销。
- 入口：任务行的「稍后 ▾」、详情面板、右键菜单、快捷键 `R`。

### F-04 多选与批量
- 进入多选：`Ctrl+单击`、`Shift+单击`、`Ctrl+A`，或右键 →「选择」。
- 底部浮出操作条：完成 · 推迟 ▾ · 打标签 ▾ · 归档 · 删除 · 取消选择。
- 批量删除 ≥ 2 条时用 `ContentDialog` 确认；其余操作直接执行，并支持一次撤销整批。
- 仓储层新增 `BatchAsync(IEnumerable<op>)`：单个事务完成，只触发一次 `DataChanged`，WS 只广播一次。

### F-05 标签管理
- **入口**：计划页标签筛选下拉框底部的「管理标签…」；设置 › 通用 › 标签。
- **能力**：
  - 新建；
  - 改名；
  - 改色：沿用现有调色板 `TagBadgeItem.Palette`，见 U-07；
  - 删除：软删除，可撤销，提示"不会删除关联的待办"；
  - 按使用次数排序；
  - 「重新分配颜色」：针对 N-16 遗留的一片蓝色标签。
- **数据**：新增 `UpdateTagAsync(id, name?, colorHex?)`，生成新 HLC，走现有的 LWW 同步。Android 读取 `name` / `color_hex` 来展示，所以改名和改色能直接同步过去（M4 安排一次 Android 联调确认）。建议之后把改名和改色能力也回馈给 Android。
- **同名合并**：改名后与已有标签重名时，提示"合并到已有标签？"。确认后迁移关联关系，再软删除当前标签。

### F-07 排序
- 新增本地设置 `PlanSortOrder`，选项与 Android 一致：**下次提醒（默认）/ 创建时间 / 标题 / 类型**。已归档的始终排在最后。
- 是否额外加 Windows 独有的「最近更新」，待评审决定，默认不加。
- M3 先把默认排序从 `updated_at` 改成"下次提醒"（I-23），M4 再提供可选的排序项。

### F-08 搜索
- **计划页搜索**（A 类）：搜索范围是标题、备注、子任务标题、标签名，并高亮匹配处。子任务 JSON 用 `json_each` 展开匹配；`LIKE` 按 S-21 转义。输入法组字期间不触发搜索（参考 Android 的 P-02）。
- **全局搜索**（B 类）：标题栏搜索框，快捷键 `Ctrl+F`，输入时显示前 8 条结果，按"今天 / 即将到来 / 其他 / 已归档"分组；按 `Enter` 跳到计划页「全部」段，并带上关键词。

### F-09 托盘迷你面板
- 单击托盘图标，弹出 360×480 的无边框窗口，失焦后自动隐藏：
  - 顶部：进行中的计时；
  - 中部：「需要处理」和「今天」的前 8 条，可以直接完成或稍后；
  - 底部：速记输入框 +「打开主窗口」。
- 右键菜单新增「今天待办（N）」子菜单。
- 托盘图标状态：有逾期时显示红点，有计时时显示橙色圈，生成 3 种 `.ico` 变体。Tooltip 修复见 N-56 / N-57。

### F-10 通知按钮（与 Android `ReminderPresentation` 对齐）
| 类型 | 按钮 | 说明 |
|---|---|---|
| alarm / confirm | 完成 · 10 分钟后 · 今晚 | 对齐 Android；「今晚」按 N-21 修正后的规则计算 |
| notify | 完成 · 1 小时后 | 对齐 Android |
| 计时到点 | 完成 · +5 分钟 · +10 分钟 | 走 `ExtendOccurrenceMinutesAsync`（N-11） |
| 提前提醒 | 知道了 · 已完成 | **M2 先修**（N-23） |
| 「跳过」 | 放在「稍后」的 `<selection>` 下拉框里，作为 Windows 扩展 | B 类 |

- alarm 模式下，`scenario="alarm"` 已经存在（`NotificationService.cs:154`），需要补上循环提示音 `ms-winsoundevent:Notification.Looping.Alarm`。铃声和响铃时长读取新增的设置项（F-30）。
- 静默投递（`SuppressPopup`）见 S-02。

### F-11 首次启动引导（含 F-22）
共 4 步，可以跳过，之后可以在设置 › 关于里重新打开：
1. **欢迎**：介绍三个核心能力，演示快捷键。
2. **确保提醒能送达**：
   - 检测 `ToastNotifier.Setting`，覆盖四种状态：`DisabledForApplication` / `DisabledForUser` / `DisabledByGroupPolicy` / `DisabledByManifest`（`NotificationService.cs:858-865` 已有描述）；
   - 检测开机自启，包括 S-36 的系统禁用状态；
   - 每项提供「去开启」：`ms-settings:notifications`、`ms-settings:startupapps`；
   - 说明专注助手 / 勿扰模式的影响。这类状态无法通过 API 读取，所以**只做说明**；
   - 一键发送测试提醒。
3. **连接手机**（可选）：显示二维码，检测防火墙。
4. **智能助手**（可选）：填写 Key，或选择只用离线解析；勾选常用计时模板。

另外：通知不可达时，今天页显示可靠性横幅（U-08）。

### F-14 本地备份 / 导出 / 恢复（与 Android 格式互通）
- **JSON 格式与 Android 完全一致**：`{"version":1,"exportedAtMs":…,"changeset":<SyncChangeset>}`（Android `LocalBackupBundle`）。changeset 由 `ExportChangesSinceAsync(sinceSeq: 0, full: true)` 生成。**Android 导出的文件可以在 Windows 导入，反之亦然。**
- **导入**：走 `MergeRemoteChangesAsync` 做 LWW 合并，天然幂等，导入后提示"新增 / 更新了 N 条"。
- **自动快照**（B 类）：每天第一次启动时，或每天 03:00，执行 `VACUUM INTO backups/todoassistant-YYYYMMDD.db`，保留 7 份。
- **从快照恢复**：先停止服务，当前库改名为 `.pre-restore`，替换后重启。需要明确提示："恢复后，手机上更新的数据会在下次同步时覆盖"，这是 LWW 的语义。
- **导出 CSV**：只导出任务列表，用于表格分析。

### F-15 计时悬浮小窗
- 计时卡右上角「⧉ 悬浮」：打开 220×88 的置顶小窗，显示环形进度、剩余时间、完成按钮；可拖动，记住位置；多个计时时竖向堆叠，最多 3 个。

### F-16 日历导出（可选）
- 「导出 ICS」：导出未来 60 天的实例。
- 「本机订阅」：`GET /api/v1/calendar.ics?token=…`，只读，带令牌。**需要在 `spec/protocol.md` 登记。**

### F-17 检查更新
- 启动 24 小时后检查，之后每 7 天一次，读取 GitHub Releases 的 latest。有新版本时显示红点和更新说明，「下载」按钮打开浏览器，**不做静默更新**。可以关闭。

### F-18 速记实时离线预览（对齐 Android）
- 在今天页速记框、速记窗、编辑器标题框中，输入停顿 300 ms 后（与 Android 一致）调用 `OfflineNaturalLanguageParser`，只提取时间、周期、提醒方式等修饰词。
- 识别出的片段用浅色底高亮，下方显示胶囊 `📅 明天 15:00` `↻ 每周三` `⏰ 需确认`；点 `×` 取消该项识别。用户手动选了预设，优先级高于识别结果（对齐 `QuickAddSheet.kt:696`）。
- 保存时去掉标题里已被识别的时间短语，可撤销。
- 多条指令、修改、删除，仍然走 `Ctrl+Enter` 的 AI 解析。

### F-19 完成统计（可选）
- 今天页小字显示"本周完成 23 · 连续 5 天"。「已完成」段顶部显示近 30 天的趋势图和准时率。数据只读 `action_logs`。

### F-20 需要跨端规范的候选（本轮只出草案）
| 候选 | 模型变化 | 草案需要回答的问题 |
|---|---|---|
| 优先级 / 星标 | `tasks.priority` | 与排序、注意口径（D11）如何联动 |
| 置顶 | `tasks.pinned_at_ms` | 与排序、今天页的关系 |
| 不提醒的截止日 | 新的触发语义 | 是否进入注意口径和汇总 |
| 子任务提醒 | `SubtasksJson` 结构扩展 | 是否生成实例 |
| 附件 / 链接 | 新表 | 同步体积、加密 |

流程：`spec/` 草案 → 双端评审 → 黄金向量 → Room 迁移与 Windows 迁移（E-03）同时上线。

### F-21 任务栏集成（M0 先做技术验证）
- **跳转列表**：用 Win32 `ICustomDestinationList` 实现，入口为速记、新建、开始计时（常用模板）。前提条件：
  1. 在 `BeginList` 前调用 `SetAppID("TodoAssistant.App")`。进程 AUMID 已经在 `ToastComActivator.cs:15, 36` 设置。
  2. 应用**没有开始菜单快捷方式**，AUMID 只注册在 `HKCU\Software\Classes\AppUserModelId`（`ToastComActivator.cs:51`）。要让固定到任务栏的图标匹配运行中的应用、并在退出后保留跳转列表，需要通过 `SHGetPropertyStoreForWindow` 设置窗口的 `PKEY_AppUserModel_RelaunchCommand` / `RelaunchDisplayNameResource` / `RelaunchIconResource`，或者生成一个带 AUMID 的 `.lnk`。
  3. `Program.cs` 目前只解析 `--background` 和 Toast 参数（`:29-33`）。需要新增 `--action=quickadd|new|timer:<id>` 的解析，并接入单实例转发。
- **任务栏角标**：调用 `ITaskbarList3.SetOverlayIcon`。须在收到 `TaskbarButtonCreated` 消息后调用，Explorer 重启后要重新设置。**限制**：窗口隐藏到托盘时没有任务栏按钮，也就看不到角标，这时由托盘图标状态（F-09）提示；角标还受系统"显示任务栏角标"设置的影响。

### F-23 临时倒计时（M2，修 N-28）
- 与 Android 一致：通过 E-03 迁移新增本地表 `adhoc_timer_tasks(task_id TEXT PRIMARY KEY, created_at_ms)`，**不参与同步**。
- 临时计时创建的任务在模板网格、全部列表、托盘模板菜单、AI 模板上下文中都排除；完成或取消后自动软删除任务。
- 芯片：5 / 10 / 15 / 25 / 45 / 自定义（分钟数 + 可选名称）。
- **迁移**：已有的「N 分钟快速倒计时」模板，在设置 › 数据里提供一次性的「清理快速计时模板」，带预览和确认；不自动删除。
- **跨端注意**：临时计时的任务本身仍会同步（Android 也是如此：`adhoc_timer_tasks` 只是本地标记）。完成后软删除，这条删除同样会同步（Android `TodoRepository.kt:1806-1813`）。撤销完成时要把已自动删除的临时任务一并复活（Android `:2352-2355`），纳入 I-09 / E-02b 的撤销覆盖范围。

### F-24 今天页计时卡与收件箱预览（M3）
- 与计时页共用 `TimerCard`（U-10），提供 +5 / +10 / 完成 / 取消。
- 收件箱默认显示 3 条，加「查看全部 →」，跳到计划页收件箱。

### F-25 计时模板增强（M4）
- emoji：沿用 Android 的 12 个候选，并根据标题自动猜测（移植 `TimerEmojiGuesser`）。emoji 和排序存放在本地表 `timer_template_meta(task_id, emoji, sort_order)`，与 Android 结构一致；**不同步**，两端各自保存，Android 也是如此。
- 菜单：再开一个、编辑、复制、前移、后移、删除（可撤销）。
- 预置模板：已存在的隐藏（N-27），提供「全部添加」。

### F-26 / F-27 / F-29（M3，随详情和编辑器重构）
- **F-26**：备注里的网址用 `RichTextBlock` + `Hyperlink` 渲染，点击用默认浏览器打开。
- **F-27**：详情里，已跳过的实例显示「恢复本次」，确认后重开。
- **F-29**：子任务双击改名、拖动或 `Alt+↑↓` 调整顺序；按 Delete 删除，可撤销。

### F-28 AI 对话记录与重试（M3，随 U-11）
- 保留最近 20 轮，持久化在本地（不同步），可以清空。
- 语音识别失败时保留 WAV（只在内存中，60 秒后丢弃），提供「重试识别」。

### F-30 设置项补齐
| 设置 | Android key | Windows 用途 | 里程碑 |
|---|---|---|---|
| 计时默认提醒方式 | `timer_default_ack_mode` | 取代写死的 Confirm（`TimerViewModel.cs:129`） | M3 |
| 速记默认时间预设 | `quick_add_default_preset` | 速记窗和今天页速记框的默认芯片 | M3 |
| 默认提前提醒 | `default_lead_reminders_json` | 截止任务的默认提前提醒 | M3 |
| 额外静默时段（例如午休） | `quiet_hours_extra_windows_json` | 多段静默窗口。这是 Android 的**本地设置**，规范里没有。Windows 实现时 `QuietHoursEngine` 要支持多个窗口，并新增 Windows 自己的单测；是否写进规范由双端评审决定 | M4 |
| 强提醒铃声 / 响铃时长 | `alarm_ringtone_uri` / `alarm_ring_timeout_seconds` | Toast 循环铃声的选择（系统内置的几种 `Looping.*`） | M4 |
| 关闭窗口行为 | — | I-14 | M3 |
| 热键 | — | I-24 / F-31 | M3 |
| 检查更新开关 | — | F-17 | M4 |
| 计划页排序 | `plan_sort_order` | F-07 | M4 |

催办间隔的上限不一致：Windows 设置页是 240，Android 是 1–180（`TaskEditorViewModel.kt:702`），而 `spec/recurrence.md:111` 只规定了 `>= 1`。建议在规范中明确 UI 的取值范围（推荐 1–180），双端统一。同步过来的超范围值照常生效，只在编辑时钳位。

### F-32 锁屏通知隐私（M4，范围有限）
- Windows 不提供单条 Toast 级别的锁屏隐私 API，锁屏是否显示内容由系统"在锁屏上显示通知"设置控制。
- 在设置 › 提醒中增加说明，并提供 `ms-settings:notifications` 跳转。
- 提供可选的「隐私模式」：Toast 正文只显示"有 1 条待办提醒"，不显示标题；解锁后在应用内查看。

---

## 3. 规范 / 文档承诺与 Windows 现状对照

| 来源 | 承诺 | Windows 现状 | 处理 |
|---|---|---|---|
| `spec/recurrence.md:176` | 全局热键 `Alt+Shift+Space`，**可配置** | 写死（`GlobalHotkeyService.cs:88`） | I-24 / F-31 |
| `spec/recurrence.md`（D5） | 静默期间**投递静默通知** + 推迟催办 | 只记日志 | S-02 |
| `spec/data-model.md:151` | 撤销 / 恢复写入 `reopen` 日志，带 undo payload | payload 为 null | N-61 / E-02b |
| `spec/ai-assistant.md:48, 73-75` | `asrProvider=system`，回退到 Win+H | 只有"禁用云端语音"选项，没有引导 | S-31 |
| `windows/README.md:15` | 托盘"免打扰模式" | 已改名为"夜间静默时段" | E-10 |
| `CHANGELOG.md:162` | "离线 / AI 自然语言实时解析预览"（写成双端都有） | 实际只有 Android | F-18 |
| `CHANGELOG.md:163` | 引导"3 步" | Android 实际是 4 页 | E-10（修正文档） |

---

## 4. 本轮明确不做

| 项 | 原因 |
|---|---|
| Windows 11 小组件 | 需要 MSIX 包标识和 Widget Provider，与"免打包 ZIP"的发布方式冲突。改由托盘面板（F-09）和悬浮计时（F-15）覆盖 |
| 全屏闹钟界面（对应 Android 的 `FullScreenAlarmActivity`） | 桌面端用 `scenario="alarm"` 加循环铃声已经足够；全屏窗口打扰太大 |
| 分享目标 / 处理选中文本 | 免打包应用没有分享目标；可以用"复制内容后按速记热键自动带入剪贴板"代替（可作为 F-18 的小扩展） |
| 云同步 / 账号 / 多人协作 | 与"局域网直连、零云端"的产品定位冲突 |
| 与 To Do / Outlook 双向同步 | 维护成本高；用 F-16 的单向 ICS 导出代替 |
| 触感反馈、超级岛、磁贴 | 平台不适用 |
