# TodoAssistant 统一界面设计系统与交互重构规范（iOS 风格参考）

> 适用范围：Android（Jetpack Compose Material 3）与 Windows（WinUI 3 / Fluent 2）双原生客户端。
> 设计目标：**简洁清晰、轻重有别、配色克制、现代统一、交互合逻辑、动效顺畅**，以 Apple HIG（iOS 18 Reminders / Clock / Settings / Things 3）为视觉与交互标杆，同时尊重双端原生人体工学。

---

## 1. 色彩系统（Light / Dark 完整语义映射）

禁止在业务页面或 ViewModel 中硬编码单主题十六进制颜色；所有颜色必须通过主题 Token（Android `TodoColors` / `MaterialTheme.colorScheme`，Windows `App.xaml` `ThemeDictionaries`）解析，并自动响应主题切换（支持 `跟随系统` / `浅色` / `深色`）。

### 1.1 背景与层次（Grouped Canvas）

| 语义层级 | Light Mode | Dark Mode | 用途 |
| :--- | :--- | :--- | :--- |
| `Canvas`（画布底色） | `#F2F2F7` | `#000000` (Android) / `#111114` (Win Mica) | 页面全局底层背景 |
| `CardSurface`（主卡片） | `#FFFFFF` | `#1C1C1E` | 分组卡片、任务组、表单面板 |
| `CardElevated`（抬升/嵌套） | `#FFFFFF` | `#2C2C2E` | 弹窗、底部弹层、嵌套子卡、悬浮导航 |
| `InputFill`（输入框/轻胶囊底） | `#EFEFF4` | `#2C2C2E` | 搜索框、分段控制器底槽、次级按钮底 |
| `HairlineBorder`（细描边） | `#0F000000` (6% 黑) | `#17FFFFFF` (9% 白) | 卡片微轮廓（极轻，不喧宾夺主） |
| `Divider`（组内分隔线） | `#1F3C3C43` (12%) | `#59545458` (35%) | 分组列表项之间的缩进细分隔线 |

### 1.2 文字层级（4 级明暗梯度）

| 层级 | Light Mode | Dark Mode | 用途 |
| :--- | :--- | :--- | :--- |
| `TextPrimary` | `#1C1C1E` | `#F5F5F7` | 页面大标题、任务主标题、主要正文 |
| `TextSecondary` | `#636366` | `#98989F` | 副标题、时间摘要、备注预览、分段未选态 |
| `TextTertiary` | `#8E8E93` | `#6E6E73` | 占位符、辅助说明、已完成文字 |
| `TextDisabled` | `#C7C7CC` | `#48484A` | 禁用态文字与图标 |

### 1.3 克制的语义强调色（iOS System Colors，满足 WCAG AA ≥ 4.5:1）

| 语义 | Light 主色 / 浅底 / 浅底文字 | Dark 主色 / 浅底 / 浅底文字 | 用途 |
| :--- | :--- | :--- | :--- |
| **Accent（主蓝）** | `#007AFF` / `#E8F2FF` / `#005FCC` | `#0A84FF` / `#132842` / `#5AC8FA` | 主操作、选中态、普通任务强调、链接 |
| **Danger（警示红）** | `#FF3B30` / `#FFECEB` / `#C81E1E` | `#FF453A` / `#3A1918` / `#FF6961` | 逾期、强提醒、倒计时超时、删除确认 |
| **Warning（活力橙）** | `#FF9500` / `#FFF3E0` / `#B85C00` | `#FF9F0A` / `#382812` / `#FFB340` | 进行中计时、稍后推迟、催办提醒 |
| **Success（状态绿）** | `#34C759` / `#EAF8EE` / `#1E8E3E` | `#30D158` / `#14331E` / `#5DE27B` | 已完成、局域网在线、连通性正常 |
| **AI（星曜靛）** | `#5856D6` / `#EFEFFE` / `#4341B5` | `#5E5CE6` / `#222142` / `#9E9CF8` | 智能助手标识、自然语言解析、语音状态 |

> **标签调色板**：提供 8 个在浅色/深色均清晰可读的柔和语义色（蓝、靛、绿、橙、红、青、粉、灰），浅底使用 `14%`（浅色）/`22%`（深色）透明叠加，圆点与文字自适应对比度。

---

## 2. 排版层级（Typography）

- **Android**：系统默认 Sans-Serif + 定制 `TodoTypography`；数字/倒计时/时间统一使用 `fontFeatureSettings = "tnum"`（等宽数字对齐，**不再用粗糙的 `Monospace` 字体**）。
- **Windows**：`Segoe UI Variable`（中文回退 `Microsoft YaHei UI`）；倒计时/时间统一设置 `Typography.NumeralAlignment="Tabular"`，仅在纯诊断日志/URL 等技术字段使用等宽字体。

| 角色 | 字号（Android / Windows） | 字重 | 行高 | 说明 |
| :--- | :--- | :--- | :--- | :--- |
| `PageTitle`（页头大标题） | `28sp` / `28px` | Bold (700) | `34` | 所有一级页面统一的大标题风格 |
| `TimerHero`（计时主读数） | `34sp` / `32px` | SemiBold (600) | `40` | 启用 `tnum` / `Tabular` |
| `SectionTitle`（分组标题） | `14sp` / `14px` | SemiBold (600) | `20` | 配右侧胶囊计数，简洁克制 |
| `ItemTitle`（任务/卡片标题） | `16sp` / `15px` | Medium (500) / SemiBold | `22` | 最多 2 行，超长省略 |
| `Body`（正文/备注） | `14sp` / `14px` | Regular (400) | `20` | `TextSecondary` |
| `Caption / Pill`（时间/胶囊） | `12sp` / `12px` | Medium (500) | `16` | 元数据、状态徽章 |

---

## 3. 空间、圆角与核心组件规范

- **圆角阶梯**：分组主卡片 `16dp` (Android) / `12px` (Win)；次级输入与按钮 `12dp` / `8px`；胶囊徽章与分段控件 `999dp` (全圆角) 或 `10dp` / `8px`；弹层/底部 Sheet `24dp` 顶圆角。
- **间距阶梯**：页面左右留白 `16dp` (Android) / `28px` (Win)；分组卡片间距 `16dp` / `16px`；组内项垂直内边距 `12–14dp` / `12px`。
- **关键标志性组件**：
  1. **圆形完成勾选按钮（iOS Reminders 风格）**：`22–24dp` 圆形描边（点击热区 ≥ `44dp`），按 `PresentationModel.indicatorAccent` 统一着色（逾期 / 强提醒红、催办 / 计时橙、普通蓝、已提醒灰），点击后缩放弹跳填充并显示白色对勾。
  2. **分组圆角列表容器（Grouped Card Container）**：同一分组内的任务行或设置项共享一个圆角卡片容器，项间用缩进细分隔线区分，彻底消除"卡片套卡片、处处重边框"的杂乱感。
  3. **信息降噪规则**：普通 `一次性` 任务不再显示"一次性"文字徽章；仅在有**实际信息量**时显示小胶囊（重复规律、强提醒、稍后推迟、计时中、标签、子任务进度）。
  4. **分段控制器（iOS Segmented Control）**：用于 `提醒方式`、`日历同步`、`外观主题`、`配对方式` 等 2–3 选 1 控件，圆角底槽 + 白色/抬升滑块。
  5. **环形倒计时卡片（iOS Clock 风格）**：运行中的计时器配平滑环形进度弧 + 等宽数字剩余时间 + 清晰 `+10分` / `完成` / `取消` 按钮；超时态平滑过渡为警示红并伴随柔和呼吸动效。
  6. **文案去技术化**：清除面向用户的内部开发标签（`M4 智能语音助手`、`M3 预留`、`M0 技术验证`、`Spike 1/2`、`16kHz 单声道 PCM`、原始 `FREQ=WEEKLY;...` RFC 5545 字符串、`-m4` 原始后缀展示），全部替换为自然清晰的中文表达。

---

## 4. 交互与防误操作规范

1. **所有破坏性操作必须有二次确认或可撤销**：
   - 删除任务、删除计时模板、解除设备配对、清除 API 密钥、清除日历事件、清空诊断日志 → 确认弹窗 / 确认浮层（WinUI 3 在 `ContentDialog` 内使用确认 `Flyout`）。
   - 完成 / 跳过任务 → 立即提供可点击的 **撤销（Undo）** 轻提示（Android `Snackbar`，Windows 固定顶部不随滚动消失的全局 `InfoBar`）。
2. **双端高频手势与快捷键**：
   - **Android**：今日任务支持**右滑完成（绿底）、左滑推迟 10 分钟（橙底）**；底部栏选中/未选中区分实心/线性图标，并显示逾期数与运行计时数角标；所有含输入框的页面支持 `.imePadding()` 与合理 `imeAction`；返回编辑器时有未保存改动提醒。
   - **Windows**：主窗口标题栏适配 `Tall` 高度与动态 `RightInset`，设最小尺寸 `860×620`；支持 `Ctrl+1..6` 切页、`Ctrl+N` 新建、`Ctrl+K` 呼出速记、`F5` 刷新；导航项显示逾期/计时角标；任务卡片合并 5 按钮为 **圆点勾选 + `稍后 ▾` 下拉 + `···` 更多菜单**，点击卡片直接编辑；`QuickAddWindow` 完整适配 HiDPI 缩放、当前鼠标所在显示器居中、`Enter` 智能提交预览。
3. **关键功能 Bug 顺带彻底修复**：
   - **Android**：修复今日页计时 `+10分钟` 误调 `snoozeMinutes` 且未同步 `TimerLiveUpdateController` 的 Bug；修复编辑器 4 个数字框无法退格清空的 Bug；修复 `updateDate` 覆盖"每月最后一天"的 Bug；修复扫码页无效码死循环重试与相机权限永久拒绝无引导的 Bug；修复未配对下拉刷新与跨午夜日期不刷新的 Bug。
   - **Windows**：修复 `QuickAddWindow` HiDPI 物理像素缩放裁切与底部列重叠 Bug；修复 `AiAssistantPage` 示例词溢出与待执行区标题重叠 Bug；修复 `TaskEditorDialog` 编辑截止任务时丢失自定义提前提醒与 `TimePicker` 裁切、校验错误在视口外不可见的 Bug；修复 `AllTasksPage` 搜索竞态与"归档/恢复"固定文案；修复 `DiagnosticsPage` 嵌套滚动与主线程同步查防火墙卡顿。

---

## 5. 动效规范（iOS Fluid Motion）

- **核心曲线**：
  - 弹性微交互（点击缩放 `0.97f`、勾选弹跳、开关切换）：`Spring(dampingRatio = 0.82f, stiffness = 500f)` / WinUI Composition `SpringVector3NaturalMotionAnimation`。
  - 页面与容器过渡（导航推入/弹出、抽屉展开、列表重排）：`260–320ms` 缓出曲线（Cubic-Bezier `0.22, 1, 0.36, 1`）。
  - 实时反馈（环形倒计时进度平滑插值、多柱语音声波、录音/超时柔和呼吸脉动、扫码扫描光束）。
- **克制原则**：动效服务于空间关系和状态确认，绝不拖慢高频勾选与录入速度。

---

## 6. 品牌图标与实时更新卡片规范（v1.3）

### 6.1 双端统一品牌图标（「05 琉璃叠卡」）

- **底板渐变**：深海蔚蓝至深靛丝绒斜向渐变（`#2563EB → #3730A3 → #1A1744`），叠加柔和天青/靛蓝环境光晕。
- **前景主体**：两层错落半透明磨砂琉璃卡片叠加纯净白色对勾，兼具层级质感与小尺寸辨识度。
- **多形态同步**：
  - **Android**：自适应前景/背景矢量（`ic_launcher_foreground.xml` / `ic_launcher_background.xml`）、Material You 单色主题矢量（`ic_launcher_monochrome.xml`）及超级岛半透明叠卡小图标（`ic_stat_glass_check.xml` 配宝蓝底色 `#2B42B8`）。
  - **Windows**：1:1 重绘 `Assets/app.png`（256×256）与 7 尺寸多 DPI `Assets/app.ico`（16 / 24 / 32 / 48 / 64 / 128 / 256），统一标题栏、任务栏、托盘、Toast 与开始菜单快捷方式。

### 6.2 Android 16/17 与 HyperOS 4.0 超级岛实时卡片

- **4 档展示模式**：支持 `仅超级岛`（`island_only`）、`岛+浮卡`（`native`）、`双卡共存`（`coexist`）与 `仅彩色卡`（`custom`）自由切换；`IosSegmentedControl` 在 4 项分段下自动启用紧凑字号。
- **超级岛展开卡片结构**：
  - 去掉右侧圆环大图标，留足主标题、实时倒计时与精简副标题（`预计 HH:mm 完成` / `共 N 个计时 · 预计 HH:mm 完成` / `已超时 · 原定 HH:mm`）的横向空间；
  - 进度条采用 **8 段等厚梯度渐变**（游标切分段内最多 9 段，且每段严格 `≥ 40‰`，避免 AOSP / HyperOS `NotificationProgressDrawable` 过密分段回退单色），配自定义**镂空白蓝游标环**；
  - 底部操作按钮在 Android 17+ 启用 `STYLE_ICON_AND_TEXT` 细线矢量小图标，「+10 分钟」使用描边胶囊，主按钮「完成」启用 `EMPHASIS_PRIMARY` 实心主色胶囊。

