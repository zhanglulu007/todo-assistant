# 智能待办助手 · 方案 v2

> 目标一句话：**"不会漏掉的提醒"** —— 提醒要可靠地到达，该确认的事没确认就一直追着你，两端数据自动保持一致。

## 0. 已确认的决策

| # | 决策 |
|---|---|
| 1 | 不计开发工作量，**呈现效果和性能优先** → 两端都用**原生技术栈**开发 |
| 2 | 电脑**经常开机** → 电脑作为常驻同步中心，手机主动连接即可 |
| 3 | 提醒**两端都弹**，一端确认后另一端尽快取消后续提醒 |
| 4 | 大模型用 **DeepSeek 官方 API / 其他 OpenAI 兼容 API**，不考虑本地模型 |
| 5 | 系统日历：**待定**（先做成可配置项，默认"仅显示"） |
| 6 | MVP = 可靠提醒 + 确认机制 + 局域网同步；大模型是后续功能，用于**文字/语音 → 操作** |

---

## 1. 产品定位与提醒模型

### 1.1 差异点

| 差异点 | 说明 |
|---|---|
| **提醒可靠性优先** | 在 HyperOS 上用闹钟级精确提醒，可选再写入系统日历作为第二道保障 |
| **"确认型"提醒** | 没点"完成"就按策略反复提醒；一端确认后，另一端自动取消 |
| **计时模板** | 洗衣服、煮饭这类事一键开始倒计时，到点提醒并要求确认 |
| **私有同步** | 局域网同步，以修改时间为准，不依赖云 |
| **自然语言**（后续） | 一句话或一段语音，转成新建、修改、完成、推迟等操作 |
| **原生体验** | Android 用 Material 3 Expressive，Windows 用 Fluent / Mica，两端都符合系统原生风格 |

### 1.2 提醒类型 = 触发方式 × 提醒策略

**触发方式**

| 类型 | 例子 |
|---|---|
| 一次性定时 | 周五 15:00 开会 |
| 固定周期（RRULE） | 每周一 9:00 写周报；每月 10 号还信用卡 |
| **完成后间隔** | 换床单、浇花（下次时间 = 上次完成时间 + N 天） |
| **计时模板** | 洗衣服 45 分钟、煮饭 30 分钟 |
| 截止日 + 多次提前提醒 | 提前 3 天、1 天、2 小时各提醒一次 |
| 农历周期 | 家人农历生日 |
| 工作日周期（含法定节假日和调休） | 每个工作日早上打卡 |
| 情境触发（后续） | "下次打开电脑时提醒"、"连上家里 Wi-Fi 时提醒" |
| 收件箱 | 还没定时间的事 |

**提醒策略**

| 策略 | 行为 |
|---|---|
| 仅通知 | 弹一次就算完成 |
| **需确认** | 每 N 分钟重复提醒，直到你点完成、跳过或稍后（可设上限次数） |
| 强提醒 | 全屏 + 响铃，相当于闹钟 |
| 错过汇总 | 过期未确认的事项，第二天早上或打开电脑时汇总推送一次 |

通知上直接提供操作按钮：`完成` / `10 分钟后` / `1 小时后` / `今晚`。另外支持免打扰时段（夜间只记录不弹出）和子任务清单。

---

## 2. 技术选型：双原生

| 端 | 技术栈 | 选它的理由 |
|---|---|---|
| **Android** | **Kotlin + Jetpack Compose（Material 3 Expressive）** | 动画和交互效果最好；直接使用 AlarmManager、CalendarContract、Glance 小部件、快捷设置磁贴（Tile）、Live Updates 等系统能力，不需要桥接层 |
| **Windows** | **C# / .NET 10 + WinUI 3（Windows App SDK）** | 微软官方的现代 UI 框架，原生 Fluent 外观和 Mica 背景；原生 Toast 通知支持按钮，也能在应用未运行时唤起；后台常驻占用低 |

### 2.1 两套代码怎么保证一致

两端各写一份实现，靠三样东西对齐：

1. **共享协议规范** `spec/`：同步协议、数据结构（JSON Schema）、HLC 规则、合并规则、周期展开规则
2. **黄金测试向量** `spec/vectors/*.json`：一批"输入 → 期望输出"用例（HLC 比较、记录合并、RRULE 展开、农历和调休计算），**两端的单元测试跑同一批用例**
3. **跨端集成测试**：在 PC 上启动同步服务，用一个模拟客户端跑随机修改序列，断言两端最终数据完全一致

农历和节假日两端都用 **6tail 的 lunar 库**（有 Java 和 C# 两个版本，内置法定节假日和调休数据），算法同源，结果天然一致。

> [!NOTE]
> 也考虑过用 Rust 写共享核心，再通过 UniFFI 生成 Kotlin 和 C# 绑定。但需要共享的逻辑本身不多（HLC、合并、周期展开），引入 Rust 会带来交叉编译和绑定层调试的成本，收益有限，所以没有采用。

### 2.2 主要依赖

| 用途 | Android (Kotlin) | Windows (C#) |
|---|---|---|
| UI | Jetpack Compose + Material 3 | WinUI 3 + CommunityToolkit |
| 架构 | ViewModel + Hilt | CommunityToolkit.Mvvm + 依赖注入 |
| 数据库 | Room（SQLite） | Microsoft.Data.Sqlite + Dapper |
| 序列化 | kotlinx.serialization | System.Text.Json（源码生成） |
| RRULE | dmfs `lib-recur` | `Ical.Net` |
| 农历 / 节假日 | `cn.6tail:lunar` | `lunar-csharp` |
| 网络 | OkHttp（HTTP + WebSocket） | 内嵌 Kestrel（HTTP + WebSocket 服务端） |
| 局域网发现 | `NsdManager`（mDNS） | Win32 DnsService API 注册 mDNS 服务 |
| 后台 / 通知 | AlarmManager、WorkManager、NotificationCompat | AppNotificationManager、托盘图标（H.NotifyIcon）、RegisterHotKey |
| 桌面入口 | Glance 小部件、快捷设置磁贴、分享入口 | 托盘、全局热键快速输入、开机自启 |
| 打包 | 侧载 APK（无应用商店权限政策限制） | 免打包（unpackaged）+ Velopack 安装与自动更新 |

---

## 3. 整体架构

```mermaid
flowchart TB
    Spec["spec/ 协议规范 + 黄金测试向量"]

    subgraph Android["Android：Kotlin + Compose"]
        AUI["界面 / 小部件 / 磁贴 / 分享"]
        ADom["领域层：模型、HLC、合并、周期引擎"]
        ARoom["Room 本地库"]
        AAlarm["AlarmManager + 提醒接收器"]
        ACal["系统日历映射（可选）"]
        ASync["同步客户端<br/>NSD 发现 + HTTP/WS"]
        ATrig["触发器：网络回调、WorkManager、前台、开机"]
    end

    subgraph Windows["Windows：C# + WinUI 3"]
        WUI["窗口 / 托盘 / 热键快速输入"]
        WDom["领域层：模型、HLC、合并、周期引擎"]
        WDb["SQLite 本地库"]
        WToast["调度器 + 原生 Toast"]
        WSrv["同步服务<br/>Kestrel + mDNS 广播"]
    end

    Spec -.->|"同一批测试向量"| ADom
    Spec -.->|"同一批测试向量"| WDom
    ASync <-->|"局域网 / Tailscale"| WSrv
    ASync -.->|"预留"| Cloud["云同步：WebDAV"]
    WSrv -.->|"预留"| Cloud
    ADom -.->|"后续"| LLM["DeepSeek API + 语音识别 API"]
    WDom -.->|"后续"| LLM
```

**目录结构**

```
todo-assistant/
├─ spec/                 # 协议文档、JSON Schema、黄金测试向量
├─ android/              # Gradle 工程（Kotlin + Compose）
│  └─ app/src/main/java/.../{domain,data,sync,reminder,calendar,ui,widget}
├─ windows/              # .NET 解决方案
│  ├─ TodoAssistant.Core/     # 领域层 + 同步（纯 .NET 类库，可单独测试）
│  ├─ TodoAssistant.App/      # WinUI 3 应用
│  └─ TodoAssistant.Tests/
└─ tools/sync-fuzzer/    # 跨端随机同步一致性测试
```

---

## 4. 数据模型

```mermaid
erDiagram
    TASK ||--o{ OCCURRENCE : "生成实例"
    OCCURRENCE ||--o{ ACTION_LOG : "操作记录"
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

- **实例 ID 确定性生成**：两端各自展开同一条周期任务，得到的实例 ID 相同，合并时不会重复
- **ActionLog 只追加不修改**：没有冲突；"上次完成时间"、统计数据都从这里算
- 每张表在本地额外维护一个 `local_seq`（本地写入序号，不参与同步），用于增量同步

```mermaid
stateDiagram-v2
    [*] --> pending
    pending --> fired: 到点
    fired --> snoozed: 稍后
    snoozed --> fired: 到点
    fired --> done: 完成
    fired --> skipped: 跳过
    fired --> missed: 超过宽限期
    missed --> done: 补确认
    pending --> done: 提前完成
    done --> [*]
    skipped --> [*]
```

---

## 5. 同步设计

### 5.1 以修改时间为准：HLC + LWW

```
HLC = (物理毫秒, 计数器, 设备ID)   按字典序比较
```

HLC（混合逻辑时钟）能容忍两台设备的系统时钟有偏差，同时保证"真实时间上后发生的修改一定胜出"。合并时，每条记录取 HLC 较大的版本（LWW，后写者胜）。删除操作不直接抹掉记录，而是写入**墓碑并永久保留**，防止已删除的数据被同步"复活"。

| 情况 | 结果 |
|---|---|
| 手机在外修改了 A，电脑没动 | 同步后电脑采用手机版本 |
| 两端都改了 A | 后改的一方胜出 |
| 一端删除，另一端修改 | 比较 HLC，谁晚听谁的 |
| 两端都完成了同一个实例 | 实例 ID 相同，自动合并 |

第一版按整条记录合并；数据结构上预留**按字段合并**的扩展空间（例如手机改标题、电脑改时间，两处修改都能保留）。

### 5.2 增量 + 全量兜底

- 每次只拉取"对端 `local_seq` 大于上次同步位置"的记录。这种方式在任何拓扑下都正确，以后加入云同步也不会漏数据
- 每次同步顺便比对一次全量摘要（所有记录的 `id` + `hlc` 做哈希），不一致就全量交换。数据量只有几百 KB，满足"全量同步、本地完整保存"的要求

### 5.3 拓扑与安全

- **电脑**：托盘常驻，运行同步服务（Kestrel，HTTP + WebSocket），并通过 mDNS 广播 `_todoassist._tcp`
- **手机**：主动发现并连接电脑。App 在前台时保持 WebSocket 长连接，两端实时双向推送
- **配对**：电脑显示二维码（地址、设备 ID、32 字节密钥），手机扫一次即可。之后每个请求用 HMAC 签名，载荷用 AES-GCM 加密
- **发现兜底**：mDNS 失败时依次尝试 UDP 广播、上次成功连接的 IP、手动填写 IP。安装程序会自动添加 Windows 防火墙规则
- **在外同步**：两端都装 Tailscale 后，手机在外也能直接连到家里的电脑，不需要额外开发

```mermaid
sequenceDiagram
    participant P as 手机
    participant W as 电脑（常驻同步服务）
    P->>W: 发现（mDNS / 上次 IP）+ HMAC 握手
    P->>W: 请求 seq > N 的变更，附带我的摘要
    W-->>P: 变更列表 + 电脑端摘要
    P->>P: 按 HLC 合并
    P->>W: 推送我的变更（seq > M）
    W->>W: 按 HLC 合并，刷新提醒调度
    W-->>P: 确认新的同步位置
    Note over P,W: 摘要不一致时触发全量交换
    Note over P,W: App 在前台时保持 WebSocket，双向实时推送
```

### 5.4 自动同步时机

| 端 | 触发时机 |
|---|---|
| **手机** | 本地变更（防抖 2 秒）· App 回到前台 · **连上 Wi-Fi、切换网络、VPN 连通** · 在通知上点了完成或稍后（**立即同步**）· **提醒弹出前快速核对**（见 5.5）· WorkManager 每 15 分钟 · 开机 · 下拉刷新 |
| **电脑** | 启动 · 从睡眠唤醒 · 网络变化 · 本地变更（手机有长连接时立即推送）· 退出前把未同步数据推送出去 · 启动或唤醒时发 UDP 上线广播，手机若在线就立刻来同步 |

### 5.5 两端都弹时的去重：提醒前快速核对

在电脑上点了完成之后，手机怎么知道不用再弹了？国内的小米手机通常没有 Google 推送服务（FCM），电脑无法主动唤醒手机。所以反过来，**由手机在每次弹提醒前去电脑那里核对一下**：

```mermaid
sequenceDiagram
    participant A as 手机 AlarmManager
    participant R as 提醒接收器（Kotlin）
    participant W as 电脑
    A->>R: 到点（含重复提醒的第 n 次）
    R->>W: 快速增量同步（超时 1.5 秒）
    alt 电脑上已完成或已推迟
        R->>R: 不弹通知，取消剩余的重复提醒
    else 未完成，或电脑不可达
        R->>R: 照常弹出通知，排下一次重复提醒
    end
```

- 反方向（手机上点完成）：手机立即推送给电脑，电脑取消对应的 Toast 和后续提醒
- **电脑不可达时一定照常弹出**，核对只用来减少重复，不能影响提醒可靠性

---

## 6. 提醒可靠性

### 6.1 Android / HyperOS

| 措施 | 说明 |
|---|---|
| `setAlarmClock()` | 闹钟级精确提醒，Doze 模式下也会触发 |
| `USE_EXACT_ALARM` | 侧载安装，没有应用商店的权限政策限制 |
| 重复提醒由接收器"接力"安排 | 每次触发后再排下一次；同时**预先多排一个兜底闹钟**，防止接收器被系统打断导致后续提醒丢失 |
| 系统事件后重新注册 | 开机、时区变化、App 更新、修改系统时间后，重新注册所有闹钟 |
| 首次启动引导 | 自启动、省电策略设为"无限制"、在最近任务里锁定、开启锁屏通知和悬浮通知 |
| 强提醒 | 全屏 intent + 闹钟音频通道 |
| 计时任务（如洗衣服） | 用 Live Updates（ProgressStyle）显示倒计时进度，并适配 HyperOS 焦点通知 / 超级岛（需真机验证） |
| 系统日历（待定） | 每个任务可选 `off` / `display`（日历里只显示，不提醒）/ `remind`（由日历负责提醒，仅适用于"仅通知"类任务）。"需确认"类必须由 App 自己提醒 |

### 6.2 Windows

- 开机自启，常驻托盘；关闭窗口时释放界面资源，后台常驻占用低
- 内部调度器按时触发 Toast 通知（带完成、稍后按钮）；另外注册系统计划 Toast 作为兜底
- 从睡眠唤醒后，立即补发睡眠期间错过的提醒（汇总成一条通知）
- 全局热键（如 `Alt+Shift+Space`）呼出 Fluent 风格的快速输入框

---

## 7. 大模型（后续阶段）

```mermaid
flowchart LR
    V["语音"] --> ASR["语音识别 API"] --> T["文本"]
    I["文字输入"] --> T
    T --> DS["DeepSeek<br/>function calling"]
    DS --> Ops["操作列表<br/>新建 / 修改 / 完成 / 推迟 / 删除 / 查询"]
    Ops --> C["预览卡片，用户确认"] --> DB["写入本地库，然后同步"]
```

- **文字转操作**：DeepSeek（`deepseek-chat`）通过 function calling 输出结构化的操作列表，例如"把今晚倒垃圾推到明天，洗衣服开始计时"会解析成两个操作。Prompt 里带上当前时间、时区、节假日，以及相关任务的摘要，让模型能定位"那件事"指的是哪条任务
- **语音**：DeepSeek 本身不支持语音识别，需要另接一个识别服务。抽象成统一的 `ASR` 接口，候选有：硅基流动 SenseVoice（OpenAI 兼容的转写接口）、阿里云百炼 Paraformer、讯飞。手机端可选系统识别作为兜底
- **安全**：所有修改都必须经过预览确认，删除需要二次确认。API Key 只存在本地（Android Keystore / Windows DPAPI），不参与同步
- **离线兜底**：本地规则解析器处理"明天下午 3 点"、"每周一"等常见说法

---

## 8. 开发环境与路线

### 8.1 环境现状（已检测）

| 项 | 现状 | 需要做 |
|---|---|---|
| JDK | 21 ✅ | — |
| Android SDK | `D:\dev\AndroidSdk`，platforms 34–36，build-tools 37 ✅ | 把 `platform-tools` 加入 PATH（adb） |
| .NET | 只有 SDK 6.0 ❌ | 安装 **.NET 10 SDK**（winget） |
| Visual Studio | 2022 Professional 17.12 | 命令行构建足够；如需在 IDE 中调试 WinUI 3，需要对应的工作负载 |
| Windows | 11 22H2 (22621) ✅ | 支持 Mica 和 Windows App SDK |
| 真机 | 小米 15 | 打开 USB 调试，连接电脑 |

### 8.2 路线

```mermaid
flowchart LR
    M0["M0 环境 + 技术验证"] --> M1["M1 单机核心"] --> M2["M2 局域网同步"] --> M3["M3 系统集成"] --> M4["M4 文字/语音转操作"] --> M5["M5 云同步"]
```

| 阶段 | 内容 | 验收标准 |
|---|---|---|
| **M0** | 搭建环境和两端工程骨架；写 `spec` 初稿；在真机上验证：①杀进程、Doze 状态下闹钟是否准时 ②Windows Toast 按钮回调 ③手机通过 mDNS 发现电脑并完成一次 HTTP 往返 | 三项验证都通过 |
| **M1** | 数据模型、周期引擎（含农历和调休）、增删改查界面、提醒调度、确认/稍后/重复提醒、计时模板、托盘、热键、黄金测试向量 | 两端都能独立使用 |
| **M2** | HLC、合并、扫码配对、增量+全量同步、全部自动触发点、WebSocket、提醒前快速核对、跨端随机一致性测试 | 离线修改后两端自动收敛；随机测试全部通过 |
| **M3** | 系统日历（按最终决定实现）、小部件、磁贴、分享入口、Live Updates、错过汇总、免打扰 | 日常使用不需要打开 App |
| **M4** | DeepSeek 文字转操作、语音识别接入、预览确认、离线规则解析 | 常见说法解析准确率超过 90% |
| **M5** | WebDAV 云同步 | 在外面也能同步 |

> [!IMPORTANT]
> M0 的真机验证需要你配合：小米 15 打开**开发者选项 → USB 调试**，并用数据线连接电脑。有些步骤需要你在手机上手动操作和观察（例如锁屏放置 30 分钟后看提醒是否准时）。

---

## 9. 仍待确认

1. **系统日历模式**：可以先按"每个任务可配置、默认仅显示"来做，以后再定
2. **应用名称和包名**：暂定 `TodoAssistant`，包名 `com.<你的标识>.todoassistant`
3. **语音识别服务**：到 M4 再定，届时需要你注册 API Key
