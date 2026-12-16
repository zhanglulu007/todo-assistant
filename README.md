<p align="center">
  <img src="docs/assets/app-icon.png" alt="待办助手 TodoAssistant" width="108" height="108" />
</p>

<h1 align="center">待办助手 · TodoAssistant</h1>

<p align="center">
  <strong>「不会漏掉的提醒」</strong>—— 闹钟级可靠提醒、确认追办机制、私有局域网无感双向同步、双端深度原生集成与可选 DeepSeek 自然语言 / 语音助手。
</p>

<p align="center">
  <a href="https://github.com/zhanglulu007/todo-assistant/releases/tag/v1.6.0"><img src="https://img.shields.io/badge/release-v1.6.0-2563EB?style=flat-square" alt="Release v1.6.0" /></a>
  <img src="https://img.shields.io/badge/Android-14%E2%80%9317%20%7C%20Kotlin%20%2B%20Compose-3DDC84?style=flat-square&logo=android&logoColor=white" alt="Android Kotlin Compose" />
  <img src="https://img.shields.io/badge/Windows-11%20%7C%20.NET%2010%20%2B%20WinUI%203-0078D4?style=flat-square&logo=windows&logoColor=white" alt="Windows .NET 10 WinUI 3" />
  <a href="LICENSE"><img src="https://img.shields.io/badge/license-MIT-6366F1?style=flat-square" alt="MIT License" /></a>
</p>

---

## 核心特性

### 1. 不会漏掉的提醒引擎
- **8 种触发方式**：一次性定时、`RFC 5545` 固定周期（RRULE）、完成后间隔（如换床单/浇花）、一键计时模板（如洗衣服/煮饭/番茄钟）、截止日 + 多次提前预警、农历周期（两端同源 `6tail` 算法）、中国法定工作日（内置节假日与调休补班表）、收件箱。
- **3 种确认模式**：
  - `仅通知`：到点推送一次，不污染逾期角标与汇总；计时型到点自动收口；
  - `需确认`：常驻通知并按策略重复催办（支持固定次数与不限次数），直到点击完成 / 跳过 / 推迟；
  - `强提醒`：独立闹钟音频通道 + 锁屏全屏强提醒页 + 焦点置顶，支持在系统允许闹钟时穿透勿扰。
- **系统勿扰分级分流 & 夜间静默**：实时监听 Android 系统勿扰与闹钟音量，默认「按级别分流」（仅通知单卡静默、需确认节流轻振、强提醒照常响铃），勿扰结束自动推送静默摘要；双端支持夜间静默时段与每日错过汇总。

### 2. 私有局域网无感双向同步（免云端）
- **Windows 常驻同步中心**：托盘内置 Kestrel HTTP / WebSocket 服务端，通过 mDNS (`_todoassist._tcp`) 与 UDP `52818` 自动广播；手机端支持局域网自动发现或 Tailscale 远程直连。
- **离线扫码配对 + 端到端加密**：5 分钟一次性二维码离线配对，全程 **AES-256-GCM 载荷加密 + HMAC-SHA256 双向签名（Encrypt-then-MAC）** 与重放窗口保护；密钥由 `AndroidKeyStore` / Windows `DPAPI` 本机加密保存。
- **HLC + LWW 自动收敛**：混合逻辑时钟 + 墓碑机制 + 确定性实例 ID + 全量规范化 SHA-256 摘要兜底，并通过 9 份共享黄金测试向量与 `SyncFuzzer` 多节点时钟偏移并发压测验证。
- **提醒前 1.5 秒快速核对去重**：手机端弹出提醒前自动向电脑核对，一端已处理则另一端静默收敛；电脑不可达时始终照常弹出，绝不牺牲提醒可靠性。

### 3. 双原生深度系统集成
- **Android（Kotlin + Jetpack Compose，针对 Android 14–17 / HyperOS 4.0 深度打磨）**：
  - **超级岛与实时倒计时 4 档模式 + Shizuku 原生增强**：自由切换 `仅超级岛` / `岛+浮卡` / `双卡共存` / `仅彩色卡`；默认采用零门槛 Android 16/17 原生 Live Updates（`FLAG_PROMOTED_ONGOING` + 8 段梯度渐变 `Notification.ProgressStyle`），并支持通过可选 **Shizuku 免 Root 瞬时窗口** 解锁国行 HyperOS 4 原生 `param_v2` 超级岛（折叠小岛秒级倒计时、大岛快捷按钮与「05 琉璃叠卡」1:1 三行通知卡共存），无 Shizuku 自动平滑回退；
  - **纯原生 XML 桌面小部件（原生堆叠 + 自由缩放双轨）与控制中心磁贴**：基于 `AppWidgetProvider` + 响应式 `RemoteViews`（零 Jetpack Glance / `SessionWorker` 后台唤醒锁开销，含 Direct Boot 锁屏占位与 LRU 环形表盘缓存），提供自由缩放版「今日待办（默认 3×3）」与「快速添加（1×1）」，以及 HyperOS 4 专用原生堆叠版「今日待办 2×2 / 4×2」与「一键计时 2×2」（应用内一键固定到桌面），搭配 2 款快捷设置磁贴（含半透明 Compose 计时面板 `TilePanelActivity`）；
  - **息屏感知与低功耗治理**：倒计时在息屏期间暂停每分钟 RTC 唤醒并在亮屏瞬间补刷（HyperOS 路径 A 息屏零进度闹钟且亮屏无变更跳过重发）；后台定期同步为 60 分钟非计量网络策略并在夜间静默 / 息屏深睡期自动跳过；启动维护单飞合并去重，前台计时协程随生命周期暂停；
  - **物理 AI 键接管与顶部语音悬浮卡片（小米 18 / HyperOS 4，可选 Shizuku）**：免 Root 后台常驻监听实体 AI 键（支持双击 / 长按 / 扩展单击独立绑定，默认双击直达「胖乖生活 · 扫一扫」、长按呼出顶部通知栏样式语音悬浮卡片），内置 5 套 X 轴线性马达硬件预置震感并支持按住说话松手自动转写、卡片内确认执行与一键撤销；
  - **全局入口与日历映射**：系统分享 / 文本划词速记弹窗、独立本地系统日历映射（SHA-256 去重）、7 项提醒可靠性自检中心与 MIUI 权限实时检测。
- **Windows（C# / .NET 10 + WinUI 3，免打包自包含）**：
  - 原生 Fluent 2 / Mica 分组圆角设计语言（浅/深色统一 iOS 风格令牌与深色安全弹窗遮罩）、与 Android 9/9 黄金向量完全对齐的 `ReminderPresentation` 状态呈现与快照式 `UndoToken` 原子撤销、`今天 / 计划 / 计时 / 助手 ‖ 设置` 导航、今天页本周完成与连胜统计、计划页 4 分段（`即将到来 / 收件箱 / 全部 / 已完成` 含 30 天完成趋势图）与 4 档排序、任意时间改期浮层（`R`）、多选批量操作条（`Ctrl+A` / 原子 `Ctrl+Z` 撤销）、标签管理中心、标题栏全局搜索（`Ctrl+F` 覆盖子任务与标签）、宽窗主从详情面板与渐进式 5 意图任务编辑器；
  - 托盘迷你待办面板（368×492 失焦自动隐藏）+ 三态动态托盘图标 + Win32 Jump List 与任务栏角标、可拖拽置顶悬浮计时小窗（最多 3 个堆叠）与计时模板 Emoji/排序、分类型 Toast 操作按钮与强提醒循环铃声、多额外静默时段与通知隐私模式、4 步首次使用引导、与 Android 100% 互通的 JSON 全量备份 / CSV 导出 / RFC 5545 ICS 日历导出与本机只读订阅（`127.0.0.1` + Token）/ 每日自动 SQLite 快照恢复、每周只读版本更新检查，以及「设置 › 高级与诊断」脱敏诊断包导出。

### 4. DeepSeek 自然语言与语音助手（可选）
- 支持 DeepSeek 官方及 OpenAI 兼容 Function Calling（7 个标准工具：新建、修改、完成/跳过、推迟、计时、删除、查询），附带当前时间、农历/节假日与活跃任务上下文。
- 支持 16kHz 16-bit PCM WAV 录音 + DeepSeek `/v1/tools/asr`、OpenAI 兼容 ASR 及 Android 系统语音兜底。
- 内置双端一致的**离线确定性中文自然语言解析器**（无网或无 Key 自动降级）；所有操作均需预览勾选确认，删除强制二次确认，API Key 仅本机硬件加密存储、绝不同步。

---

## 目录结构

```text
todo-assistant/
├── android/                  # Android 客户端（Kotlin + Jetpack Compose，minSdk 34 / compileSdk 37）
├── windows/                  # Windows 客户端与内嵌 Kestrel 同步服务（.NET 10 + WinUI 3）
│   ├── TodoAssistant.Core/   # 领域模型、HLC、周期引擎、同步协议、SQLite 迁移、AI 解析
│   ├── TodoAssistant.Presentation/       # 无 WinUI 依赖的提醒编排器与状态协调层
│   ├── TodoAssistant.App/    # WinUI 3 主应用、系统托盘、全局热键、Kestrel 服务
│   ├── TodoAssistant.Tests/  # Core 单元测试、v1→v5 迁移测试与共享黄金向量校验
│   ├── TodoAssistant.Presentation.Tests/ # Presentation 编排与回归测试
│   └── tools/                # 防火墙脚本、脱敏演示库生成与 UI 像素/UIA 审计工具
├── spec/                     # 跨端共享协议规范、中国法定节假日表与 9 份黄金测试向量
├── docs/                     # 产品架构、统一 UI 设计系统与历史里程碑设计归档
└── tools/
    ├── release.ps1           # 双端一键测试、构建、打包与 Windows 本地部署脚本
    └── sync-fuzzer/          # 真实 Kestrel + SQLite WAL 跨节点随机并发一致性压测工具
```

---

## 安装与上手

从 [Releases](https://github.com/zhanglulu007/todo-assistant/releases) 页面下载最新正式版（`v1.6.0`）：

1. **Windows 端**：解压 `TodoAssistant-Windows-x64-v1.6.0.zip`，运行 `TodoAssistant.App.exe`（免安装自包含）。
   - 如需局域网同步，可在「设置 → 局域网同步与配对」一键配置 Windows 防火墙规则（放行 TCP `52817` 与 UDP `52818`），或以管理员身份运行 [windows/tools/add-firewall-rule.ps1](windows/tools/add-firewall-rule.ps1)。
2. **Android 端**：安装 `TodoAssistant-Android-v1.6.0.apk`（需 Android 14 / API 34 及以上）。
   - 首次启动按引导进入「提醒可靠性中心」完成通知、精确闹钟与自启动授权；
   - 打开 Windows 端「设置 → 生成配对二维码」，手机端扫码即可完成局域网加密配对；
   - **桌面小部件添加（小米 HyperOS 4）**：进入 **「设置 → 小部件与磁贴」** 一键添加「自由缩放版（今日待办 3×3）」或「HyperOS 原生堆叠版（今日待办 2×2 / 4×2、一键计时 2×2）」；
   - **（可选）HyperOS 4 超级岛与实体 AI 键增强**：安装 Release 随包附带的官方 `shizuku-v13.6.0-release.apk`，通过系统无线调试激活 Shizuku 后，可在 **「设置 → 外观与锁屏隐私」** 开启 `param_v2` 私有超级岛增强，或在 **「设置 → AI 实体键快捷动作」** 开启物理 AI 键接管、自定义手势与试震 5 套 X 轴硬件震感（未安装 Shizuku 时所有核心提醒与同步功能照常工作）。

---

## 从源码构建与测试

### 环境要求
- **Windows 端 / 压测工具**：[.NET 10 SDK](https://dotnet.microsoft.com/)（构建 WinUI 3 需 Windows 10/11 环境；核心单测与 `SyncFuzzer` 跨平台可运行）
- **Android 端**：JDK 21、Android SDK（`platforms;android-37.0`、`build-tools;37.0.0` 或 `36.1.0`）

### 常用命令（PowerShell）

```powershell
# 1. Windows 单元测试（Core + Presentation + 共享黄金测试向量）与 Release 构建
dotnet test windows/TodoAssistant.Tests/TodoAssistant.Tests.csproj -c Release
dotnet test windows/TodoAssistant.Presentation.Tests/TodoAssistant.Presentation.Tests.csproj -c Release
dotnet build windows/TodoAssistant.sln -c Release -p:Platform=x64

# 2. 跨节点随机并发同步一致性压测
dotnet run --project tools/sync-fuzzer/SyncFuzzer.csproj -c Release -- --seed 20261128 --rounds 250 --clients 2

# 3. Android 单元测试、Lint 与 Release APK 构建
Push-Location android
.\gradlew.bat testDebugUnitTest lintDebug assembleRelease --no-configuration-cache
Pop-Location

# 4. 双端一键验证与打包（产物输出至 releases/v1.6.0/，可选附加 -ShizukuApkPath 归档 Shizuku APK）
powershell -NoProfile -ExecutionPolicy Bypass -File .\tools\release.ps1 -Version 1.6.0
```

> 说明：Android Release 构建在存在 `android/keystore.properties` 时使用外部正式签名密钥；否则回退至本机签名以便开发自用与侧载覆盖升级。详细构建与调试命令见 [android/README.md](android/README.md) 与 [windows/README.md](windows/README.md)。

---

## 文档导航

- **架构与设计**：[docs/design.md](docs/design.md) · [docs/ui-design-system.md](docs/ui-design-system.md) · [docs/README.md](docs/README.md)
- **跨端协议规范**：[spec/data-model.md](spec/data-model.md) · [spec/protocol.md](spec/protocol.md) · [spec/recurrence.md](spec/recurrence.md) · [spec/ai-assistant.md](spec/ai-assistant.md) · [spec/drafts/v2-model-extensions.md](spec/drafts/v2-model-extensions.md)
- **客户端指南**：[android/README.md](android/README.md) · [windows/README.md](windows/README.md) · [tools/sync-fuzzer/README.md](tools/sync-fuzzer/README.md)
- **版本记录**：[CHANGELOG.md](CHANGELOG.md)

---

## 许可证

本项目基于 [MIT License](LICENSE) 开源。
