# 待办助手 (TodoAssistant) · 产品与架构设计

> 一句话定位：**「不会漏掉的提醒」** —— 闹钟级可靠提醒、确认追办机制、双端私有局域网无感双向同步、深度原生系统集成，外加可选的 DeepSeek 自然语言与语音助手。

当前基线版本：**`v1.6.0`**（Android `com.todoassistant` + Windows 自包含桌面客户端）。

---

## 1. 核心架构决策

| # | 决策 | 说明 |
|---|---|---|
| 1 | **双端全原生技术栈** | 追求系统级呈现效果、低占用与底层能力直接访问，不引入跨平台桥接层 |
| 2 | **PC 为局域网常驻同步中心** | Windows 端托盘常驻内置 Kestrel 服务，Android 端通过 mDNS / UDP / Tailscale 自动发现并连接 |
| 3 | **双端同时提醒 + 确认即收敛** | 提醒两端独立可靠触发；任一端完成/推迟后，另一端尽快取消后续催办或通知 |
| 4 | **确定性协议 + 黄金测试向量对齐** | `spec/` 共享规范 + 9 份跨端黄金测试向量（`spec/vectors/*.json`）保证 Kotlin 与 C# 行为逐位一致 |
| 5 | **私有化优先，AI 可选降级** | 核心提醒、局域网同步与离线中文规则解析完全离线可用；接入 DeepSeek / OpenAI 兼容 API 后增强复杂自然语言与语音识别 |
| 6 | **本地硬件加密存储凭据** | 配对密钥与 AI API Key 分别由 `AndroidKeyStore` 与 Windows `DPAPI` 本机加密保存，绝不参与同步或明文落盘 |

---

## 2. 产品定位与提醒模型

### 2.1 核心特性

| 维度 | 说明 |
|---|---|
| **闹钟级可靠提醒** | Android 端基于分级 `AlarmManager`（`setAlarmClock` + 预埋兜底闹钟 + 开机/时区/时间重建）与系统勿扰分级分流；可选同步至系统本地日历作为第二道视图保障 |
| **确认型重复催办** | 未点击「完成 / 跳过 / 推迟」前按间隔持续催办（支持固定次数与不限次数），任一端处理后另一端自动收敛 |
| **一键计时模板** | 洗衣服、煮饭、番茄钟等高频场景一键开跑；Android 16/17 实时更新（HyperOS 4.0 超级岛 4 档展示模式 + 桌面环形表盘小部件 + 控制中心面板）与 Windows 托盘右键同步支持 |
| **私有局域网同步** | 离线扫码配对，全链路 AES-256-GCM 加密 + HMAC-SHA256 双向签名，HLC + LWW 自动收敛，配合 Tailscale 可无缝远程同步 |
| **自然语言与语音助手** | 一句话或一段语音转结构化操作（新建 / 修改 / 完成 / 推迟 / 计时 / 删除 / 查询），全程预览勾选确认，无网自动降级本地确定性解析器 |
| **统一视觉与原生体验** | 双端统一 iOS 风格设计系统（见 [ui-design-system.md](ui-design-system.md)）与「05 琉璃叠卡」品牌图标，兼顾 Android Material 3 与 Windows Fluent / Mica 原生人体工学 |

### 2.2 提醒模型 = 8 种触发方式 × 3 种确认模式

**触发方式（`trigger_type`）**

| 类型 | 场景示例 |
|---|---|
| 一次性定时（`once`） | 周五 15:00 开会 |
| 固定周期（`rrule`） | 每周一 9:00 写周报；每月 10 号还信用卡（RFC 5545） |
| 完成后间隔（`interval`） | 换床单、浇花（下次时间 = 上次完成时间 + N 天） |
| 计时模板（`timer`） | 洗衣服 45 分钟、煮饭 30 分钟、快速临时倒计时 |
| 截止日 + 提前提醒（`deadline`） | 提前 3 天、1 天、2 小时分阶段预警 + 截止提醒 |
| 农历周期（`lunar`） | 家人农历生日、传统节日（两端同源 6tail 农历算法） |
| 中国法定工作日（`workday`） | 每个法定工作日打卡（内置法定节假日与调休补班表） |
| 收件箱（`inbox`） | 暂未排期的灵感与待办 |

**确认模式（`ack_mode`）**

| 模式 | 行为 |
|---|---|
| 仅通知（`notify`） | 到达时投递一次；跨日后不再误计入逾期、红点或错过汇总；计时型到点自动收口 |
| 需确认（`confirm`） | 常驻通知卡片并按策略重复催办，直到点击完成、跳过或推迟；支持系统勿扰下节流轻振 |
| 强提醒（`alarm`） | 独立闹钟音频通道 + 锁屏全屏强提醒页 + 超级岛焦点置顶，系统允许闹钟时穿透勿扰 |

通知卡片直接支持快捷操作：`完成` / `10 分钟后` / `1 小时后` / `今晚`（计时支持 `+10 分钟` / `完成`）。同时支持**夜间静默时段**、**系统勿扰分级分流**、**每日错过汇总**与**子任务清单**。

---

## 3. 双原生技术栈与一致性保障

### 3.1 技术选型对比

| 模块 | Android（Kotlin） | Windows（C# / .NET 10） |
|---|---|---|
| UI 框架 | Jetpack Compose + Material 3 | WinUI 3（Windows App SDK 1.8，Mica） |
| 架构 / 注入 | ViewModel + Hilt | CommunityToolkit.Mvvm + DI |
| 本地数据库 | Room（SQLite WAL，含迁移 Schema） | Microsoft.Data.Sqlite + WAL |
| 序列化 | kotlinx.serialization | System.Text.Json |
| 周期规则（RRULE） | dmfs `lib-recur` | `Ical.Net` |
| 农历 / 节假日 | `cn.6tail:lunar` | `lunar-csharp` |
| 网络与同步 | OkHttp（HTTP + WebSocket） | 内嵌 Kestrel（HTTP + WebSocket 服务端） |
| 局域网发现 | `NsdManager` + UDP `52818` | Win32 `DnsServiceRegister` + UDP `52818` |
| 提醒与系统集成 | `AlarmManager`、`WorkManager`、`CalendarContract`、纯原生 XML 小部件（`AppWidgetProvider`）、`TileService`、Live Updates / 超级岛、息屏感知低功耗治理 | 进程内调度器、WinRT Toast（COM 冷启动激活）、`H.NotifyIcon.WinUI` 托盘、`RegisterHotKey` 可自定义全局热键 |
| 安全存储 | `AndroidKeyStore`（AES-GCM） | Windows DPAPI（`CryptProtectData`） |
| 分发形式 | 侧载 Release APK（R8 混淆压缩） | 免打包自包含 x64 ZIP |

### 3.2 跨端行为一致性保障

两端分别以原生语言实现领域层，通过三层机制确保行为完全一致：

1. **共享协议规范（`spec/`）**：明确定义数据模型（`data-model.md`）、同步加密与线协议（`protocol.md`）、周期/状态机/勿扰/注意口径（`recurrence.md`）及 AI 工具契约（`ai-assistant.md`）。
2. **9 份黄金测试向量（`spec/vectors/*.json`）**：覆盖 HLC、LWW 合并、同步加解密、8 种周期与节假日/夏令时（DST）展开、催办状态机、静默汇总、自然语言离线解析、展示状态模型（`ReminderPresentation`）及统一「需要处理」口径；Android 与 Windows 单元测试均 9/9 全覆盖加载同一套 JSON 向量断言，并由 CI 门禁 `check-golden-vectors.ps1` 自动校验。
3. **跨节点并发一致性压测（`tools/sync-fuzzer/`）**：拉起真实 Kestrel 服务与多节点独立 SQLite WAL 数据库，模拟时钟偏移与随机离线并发写删改，验证规范化 SHA-256 摘要与全表逐行收敛。

---

## 4. 整体架构与代码组织

```mermaid
flowchart TB
    Spec["spec/ 协议规范 + 9 份黄金测试向量"]

    subgraph Android["Android：Kotlin + Jetpack Compose"]
        AUI["主界面 / 浮卡 / 桌面小部件 / 磁贴 / 分享速记"]
        ADom["领域层：模型、HLC、合并、周期引擎、状态机"]
        ARoom["Room SQLite (WAL)"]
        AAlarm["分级 AlarmManager + 勿扰分流 + Live Updates / 超级岛"]
        ACal["系统日历映射（CalendarContract）"]
        ASync["同步客户端（NSD / UDP + HTTP / WS）"]
    end

    subgraph Windows["Windows：C# / .NET 10 + WinUI 3"]
        WUI["Fluent 主窗 / 托盘 / Alt+Shift+Space 速记"]
        WDom["TodoAssistant.Core：领域层 + 同步引擎 + AI 解析"]
        WDb["SQLite (WAL)"]
        WToast["调度器 + 原生 WinRT Toast"]
        WSrv["内嵌 Kestrel（HTTP / WS + mDNS / UDP）"]
    end

    Spec -.->|"同一批测试向量"| ADom
    Spec -.->|"同一批测试向量"| WDom
    ASync <-->|"LAN / Tailscale（AES-256-GCM + HMAC）"| WSrv
    ADom -.->|"可选"| LLM["DeepSeek / OpenAI 兼容 API + ASR"]
    WDom -.->|"可选"| LLM
```

```text
todo-assistant/
├── android/                  # Android 客户端（Kotlin + Jetpack Compose）
├── windows/                  # Windows 客户端与同步服务端（.NET 10 + WinUI 3）
│   ├── TodoAssistant.Core/   # 纯 .NET 领域层、周期引擎、同步协议、AI 解析
│   ├── TodoAssistant.App/    # WinUI 3 桌面应用、托盘与内嵌 Kestrel
│   └── TodoAssistant.Tests/  # 单元测试与 9 份黄金向量验证
├── spec/                     # 跨端协议规范、法定节假日表与黄金测试向量
├── docs/                     # 架构设计、UI 规范与历史版本设计归档
└── tools/
    ├── release.ps1           # 双端测试、构建、打包与部署脚本
    └── sync-fuzzer/          # 多节点并发同步一致性压测工具
```

---

## 5. 数据模型与状态机

```mermaid
erDiagram
    TASK ||--o{ OCCURRENCE : "生成实例"
    OCCURRENCE ||--o{ ACTION_LOG : "操作日志"
    TASK }o--o{ TAG : "标签"

    TASK {
        uuid id "UUIDv7"
        string title
        string notes
        enum trigger_type "once/rrule/interval/timer/deadline/lunar/workday/inbox"
        string rrule
        int interval_days
        int timer_minutes
        datetime due_at
        json lead_reminders "提前提醒列表"
        string timezone
        enum ack_mode "notify/confirm/alarm"
        json nag_policy "间隔、上限次数"
        enum calendar_mode "off/display/remind"
        string hlc
        bool deleted
    }
    OCCURRENCE {
        string id "task_id + 计划时间，确定性生成"
        uuid task_id
        datetime scheduled_at
        enum state "pending/fired/snoozed/done/skipped/missed"
        datetime snooze_until
        string hlc
    }
    ACTION_LOG {
        uuid id
        string occurrence_id
        enum action "done/skip/snooze/start_timer"
        string device_id
        datetime at
    }
```

- **确定性实例 ID**：双端各自展开周期任务得到相同实例 ID，离线并发完成也不会产生重复记录。
- **只追加操作日志（`action_logs`）**：无写冲突，精确支撑「完成后间隔」与统计审计。
- **本地递增序号（`local_seq`）**：仅本机维护、不参与同步，用于严格单调的增量游标拉推。

```mermaid
stateDiagram-v2
    [*] --> pending
    pending --> fired: 到点触发
    fired --> snoozed: 稍后推迟
    snoozed --> fired: 推迟到点
    fired --> done: 完成
    fired --> skipped: 跳过
    fired --> missed: 超过宽限期
    missed --> done: 补确认
    pending --> done: 提前完成
    done --> pending: 撤销恢复
    skipped --> pending: 撤销恢复
```

> 完整字段与边沿规则见 [spec/data-model.md](../spec/data-model.md) 与 [spec/recurrence.md](../spec/recurrence.md)。

---

## 6. 局域网无感双向同步

### 6.1 HLC + LWW 与增量兜底

- **混合逻辑时钟（HLC）**：`(物理毫秒, 计数器, 设备ID)` 按字典序比较，容忍双端时钟偏差并确保后发修改胜出；删除写入永久墓碑防止数据复活。
- **增量 + 规范化摘要兜底**：按对端 `local_seq` 增量拉推；每次同步校验全量记录 `(id, hlc)` 规范化 SHA-256 摘要，发现漂移自动回落全量交换。

### 6.2 拓扑、安全与发现

- **服务端（Windows）**：Kestrel 监听 TCP `52817`（HTTP + WebSocket），广播 mDNS `_todoassist._tcp`，并通过 UDP `52818` 响应发现请求及在开机/唤醒/切网时发送上线广播。
- **客户端（Android）**：按 `手动/Tailscale → 上次可达地址 → mDNS → UDP 52818` 顺序解析端点；前台保持已认证 WebSocket 长连接实现秒级推送。
- **离线扫码配对**：Windows 生成 5 分钟一次性二维码（地址、设备 ID、32 字节共享密钥），配对成功后全部 HTTP/WS 载荷采用 **AES-256-GCM 加密 + HMAC-SHA256 双向签名（Encrypt-then-MAC）** 与 5 分钟重放窗口保护。

### 6.3 提醒前快速核对去重

```mermaid
sequenceDiagram
    participant A as Android AlarmManager
    participant R as OccurrenceAlarmReceiver
    participant W as Windows Kestrel 服务端
    A->>R: 到达提醒时间（含催办第 n 次）
    R->>W: 提醒前快速增量同步（1.5 秒超时）
    alt Windows 端已完成 / 跳过 / 推迟
        R->>R: 静默收敛，取消后续催办
    else 尚未处理，或电脑不可达
        R->>R: 照常投递本地提醒并排下一次闹钟
    end
```

- 电脑不可达时**始终照常弹出**，核对机制仅用于去重，绝不降低提醒可靠性。
- 反向场景（手机端处理）立即推送至 Windows，Windows 取消对应 Toast 与调度器条目；同时支持 PC 先触发同步 `FIRED` 后，Android 仍经 `LocalFireAlertDispatcher` 补发本机提醒。

---

## 7. 双端系统深度集成

### 7.1 Android（Android 14–17 / HyperOS 4.0）

- **分级闹钟与可靠性自检**：强提醒与需确认主触发使用 `setAlarmClock()`，其余使用 `setExactAndAllowWhileIdle()`；内置 7 项**提醒可靠性中心**（含 MIUI `AppOps` 实时反射检测、系统勿扰/闹钟音量告警与 10 秒链路自测）。
- **系统勿扰分级分流**：实时监听 `ZenMode`、`AudioManager` 真实响铃状态与闹钟音量，默认「按级别分流」（仅通知单卡静默、需确认节流轻振、强提醒穿透响铃），勿扰结束后推送静默汇总卡；原地保护既有 `*_v2` 渠道与用户权限配置。
- **超级岛与实时倒计时（4 档模式 + Shizuku 可选增强）**：支持 `仅超级岛` / `岛+浮卡` / `双卡共存` / `仅彩色卡` 自由切换；默认走零门槛 Android 16/17 原生 Live Updates（`FLAG_PROMOTED_ONGOING` + 8 段梯度渐变 `Notification.ProgressStyle`），并可选通过 Shizuku 瞬时窗口解锁国行 HyperOS 4 原生 `param_v2` 超级岛（秒级倒计时小岛 + 定制大岛 + 1:1 三行「05 琉璃叠卡」共存），无 Shizuku 自动平滑回退。
- **桌面入口、系统日历与低功耗治理**：纯原生 XML `AppWidgetProvider` + 响应式 `RemoteViews` 小部件（彻底移除 Jetpack Glance 与 `SessionWorker` 后台唤醒锁，保留双轨架构：自由缩放版今日待办默认 3×3 / 1×1 速记 + HyperOS 4 原生堆叠版今日待办 2×2 & 4×2 / 环形表盘一键计时 2×2，支持应用内一键固定到桌面、Direct Boot 锁屏占位与 LRU 表盘缓存）、2 个控制中心磁贴（含半透明 `TilePanelActivity`）、系统分享与划词速记、按任务可配置的 `CalendarContract` 本地日历映射，以及息屏感知计时/60 分钟非计量定期同步/启动单飞合并全链路低功耗优化。
- **物理 AI 键与顶部语音悬浮卡片（HyperOS 4 · 可选 Shizuku）**：UID 2000 只读 `evdev` 常驻守护进程接管独立 AI 实体键（双击 / 长按 / 扩展单击三槽位绑定、5 套 X 轴硬件预置 Prebaked 震感、桌面固定小程序自动定位点击），长按在状态栏下方弹出通知卡片样式透明语音浮层（`AiVoiceOverlayActivity`），不离开当前应用即可完成录音、转写、预览确认与一键撤销。

### 7.2 Windows（Windows 11）

- **原生常驻与桌面效率**：WinUI 3 + Mica 分组圆角设计语言（`今天 / 计划 / 计时 / 助手 ‖ 设置` 导航、与 Android 一致的 `ReminderPresentation` 状态呈现与快照式 `UndoToken` 原子撤销、今天页本周完成与连胜统计、计划页 4 分段与 30 天完成趋势图、任意时间改期浮层、多选批量条、标签管理中心、标题栏全局搜索、宽窗主从详情面板、7 日日期带、渐进式任务编辑器与 20 轮本地助手对话历史）；托盘迷你面板（`368×492`）与三态动态图标、Win32 Jump List 与任务栏角标、置顶可拖拽悬浮计时小窗、可自定义全局热键连续速记窗、4 步首次使用引导、与 Android 互通的 JSON 备份 / CSV 导出 / RFC 5545 ICS 导出与仅本机令牌订阅（`GET /api/v1/calendar.ics`）/ 每日自动 SQLite 快照恢复，以及每周只读更新检查与脱敏诊断包导出。
- **可靠提醒**：进程内滚动调度器 + 分类型 WinRT 原生 Toast（含强提醒循环铃声、计时 `+5/+10` 延长、通知隐私模式与冷启动 COM 回调）+ 多静默时段 + 睡眠唤醒错过补发汇总。

---

## 8. DeepSeek 自然语言与语音助手

```mermaid
flowchart LR
    V["语音录音 (16kHz PCM WAV)"] --> ASR["DeepSeek /v1/tools/asr<br/>OpenAI 兼容 ASR / 系统语音"] --> T["文本"]
    I["自然语言输入"] --> T
    T --> DS["DeepSeek / OpenAI 兼容<br/>Function Calling（7 工具）"]
    T -.->|"无网 / 无 Key 兜底"| Off["双端一致离线确定性解析器"]
    DS --> Ops["结构化操作预览（逐项勾选）"]
    Off --> Ops
    Ops --> DB["确认写入本地库并同步"]
```

- 支持 `create_task`、`update_task`、`complete_occurrence`、`snooze_occurrence`、`start_timer`、`delete_task`、`query_tasks` 共 7 个标准工具。
- 每次调用附带当前时间、时区、农历/节假日与活跃任务摘要，精准消歧；所有操作需用户预览确认，`delete_task` 强制二次确认弹窗。
- 完整工具 Schema 与降级策略见 [spec/ai-assistant.md](../spec/ai-assistant.md)。
