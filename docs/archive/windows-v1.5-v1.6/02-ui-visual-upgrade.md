# 02 · 界面与视觉升级方案

**目标**：让桌面端的实际渲染达到 [`docs/ui-design-system.md`](../../../docs/ui-design-system.md) 的标准，然后在此基础上补足桌面应用该有的质感：分组列表、悬停反馈、层级清晰的深色模式、克制的动效和完整的无障碍。

> [!NOTE]
> 本次核查的量化现状（已逐项复核）：
> - 页面 XAML 里硬编码的 `FontSize=` 有 **157 处**，全部在 `Views/`。
> - C# 硬编码颜色（`grep -E 'Colors\.\w+|FromArgb|"#[0-9A-Fa-f]{6}'`，范围 `Views/ViewModels/Controls`）共 **45 行匹配**，扣除 `Colors.Transparent` 后 39 行；其中标题栏按钮色 14 行（`ThemeResourceLookup.cs:28-47`）和标签调色板 8 行（`UiModels.cs:14-21`）必须保留字面量。
> - XAML 中 `AutomationProperties` 使用 **0 处**。
> - UIA 审计中 8 个独立界面的 `unnamedInteractive` 合计 **72**；17 份导出文件包含浅色、深色、窄窗重复，合计 140。
>
> 这些数字是 U-04、U-14、U-15 的度量基线。

---

## 1. 先把地基打好（M1）

### U-01 让 `App.xaml` 的系统主题覆盖真正生效（原 P0-8 / V1，含 N-09）

**现象**（像素采样）：内容画布 `#F9F9FB` / `#272729`（应为 `#F2F2F7` / `#111114`）；主按钮、开关、选中芯片是 `#0067C0` / `#4CC2FF` 配黑字（应为 `#007AFF` / `#0A84FF` 配白字）；文本框底部还有粗聚焦线。

**做法：先用 1 天在最小样例里实测哪种方案有效，再全面落地。** 原审计归因为"覆盖字典和 `XamlControlsResources` 平级"。实际结构是：`XamlControlsResources` 放在 `MergedDictionaries`（`App.xaml:9-11`），覆盖用的 `ThemeDictionaries` 在根级（`:14-402`）。而 WinUI 3 官方文档允许在这个位置覆盖主题资源，所以根因必须实测确认。

另外一个信号：`App.xaml:65/183/297` 已经覆盖了 `TextOnAccentFillColorPrimaryBrush`，深色下却仍是黑字，说明连"画刷级覆盖"本身都没有生效，不只是强调色派生的问题。

| 方案 | 做法 | 预期与限制 |
|---|---|---|
| A | 把覆盖内容拆成 `Themes/FluentOverrides.xaml`（含 `ThemeDictionaries`），放进 `MergedDictionaries` 并排在 `<XamlControlsResources/>` **之后** | 原审计推荐的方案，需要实测 |
| B | 在 App 级覆盖 **Color** 资源。注意派生关系：浅色主题下 `AccentFillColorDefault` 取自 `SystemAccentColorDark1`，深色主题下取自 `SystemAccentColorLight2`。所以 `#007AFF` 要放在 Light 字典的 `Dark1` 里，`#0A84FF` 要放在 Dark 字典的 `Light2` 里，其余档位按明度阶梯补齐 | 能一次改掉按钮、开关、选中态的强调色；**但修不了强调色上的黑字**（那是独立的 `TextOnAccentFillColorPrimary`）。社区反馈仅覆盖 Color 在 WinUI 3 中只部分生效 |
| C | 对仍不生效的控件用隐式 `Style` 做轻量样式覆盖（在 Style 或控件 `Resources` 里重定义 `ButtonForeground*`、`ToggleSwitchFillOn`、`TextControlBorderBrushFocused` 等键），或显式设置 `Background="{ThemeResource AppCanvasBrush}"` | **必做项**，不是兜底。至少覆盖强调色文字、文本框聚焦线和内容区画布 |

**落地步骤**：
1. 新建 `windows/samples/ThemeProbe`（不进解决方案的发布产物）：一页摆上 `AccentButton`、`ToggleSwitch`、`ToggleButton`、`TextBox`、`InfoBar`×4、`NavigationView`，分别套用 A / B / C，截图后采样像素。
2. 采用实测通过的组合，预计是 **A + B + C**。C 一定要做。
3. 把 [`App.xaml`](../../../windows/TodoAssistant.App/App.xaml)（639 行）拆成：
   - `Themes/Colors.xaml`：语义色，4 套主题字典
   - `Themes/FluentOverrides.xaml`：WinUI 内置键覆盖，**含 InfoBar 四种 Severity 的背景和图标色（修 N-09 深色橄榄绿）**
   - `Themes/Typography.xaml`：见 U-04
   - `Themes/Controls.xaml`：卡片、芯片、分段等样式
4. `MainWindow` 内容宿主 `Grid` 显式设置 `Background="{ThemeResource AppCanvasBrush}"`，加 `CornerRadius="8,0,0,0"` 和顶部、左侧的细描边，与透明的 Mica 侧栏形成层次。
5. 用 E-05 的截图采样脚本，跑 [`analysis/07 §2`](../../../analysis/07-ui-live-verification-and-visual-audit.md) 表格里的 9 个采样点，全部达标才算完成。

### U-02 深色弹窗的亮灰遮罩（原 P0-9 / V2，已按事实更正）
- **事实**：每个弹窗都已经设置了 `RequestedTheme = ActualTheme`（例如 `TodayPage.xaml.cs:78`），遮罩仍然是亮灰色。说明遮罩并不跟随弹窗自身的主题，而是按**应用级（系统）主题**解析。WinUI 模板里的遮罩元素是 `SmokeLayerBackground`，使用 `{ThemeResource ContentDialogSmokeFill}`；目前 `App.xaml` 没有覆盖任何遮罩相关的键。
- **步骤**（在 ThemeProbe 里逐个验证）：
  1. 在覆盖字典的 **Light 和 Dark 两套**里，都把 `ContentDialogSmokeFill` 和 `SmokeFillColorDefaultBrush` 设成深色安全值（如 `#80000000`）。因为遮罩走的是应用级主题，两套字典都要改。
  2. 如果仍不生效，就由 `DialogService` 在 `Opened` 事件中，用 `VisualTreeHelper.GetOpenPopupsForXamlRoot` 找到遮罩矩形，直接按当前 `ElementTheme` 设置 `Fill`。
- **验收**：Windows 浅色 + 应用深色时打开编辑弹窗，遮罩采样值 ≤ `#202020`。浅色应用下的遮罩观感不变差。

### U-03 深浅色层级规范化
| 层级 | Light | Dark | 用于 |
|---|---|---|---|
| Canvas | `#F2F2F7` | `#111114` | 内容区底 |
| Card | `#FFFFFF` | `#1C1C1E` | 分组卡片 |
| Elevated | `#FFFFFF` + 阴影 | `#2C2C2E` | 详情面板、弹窗、浮层、**分段器选中滑块** |
| InputFill | `#EFEFF4` | `#2C2C2E` | 输入框、分段底槽、次级按钮 |

- 修 V8：分段器选中滑块改用 `Elevated`，底槽用 `InputFill`，深色下选中项比底槽**更亮**。
- 卡片阴影：浅色用 `ThemeShadow`（`Translation Z=8`）；深色不加阴影，靠 1 px `#17FFFFFF` 描边区分层次。

---

## 2. 设计令牌与组件库（M3 前半段）

### U-04 排版与间距令牌化
- 在 `Themes/Typography.xaml` 定义 7 个文本样式：`PageTitle` 28/Bold、`SectionTitle` 14/SemiBold、`ItemTitle` 15/SemiBold、`Body` 14、`Caption` 12/Medium、`TimerHero` 32/Tabular、`Mono` 12。
- 定义间距常量 `SpacingXS=4 / S=8 / M=12 / L=16 / XL=24 / PagePadding=28`，以及圆角 `RadiusCard=12 / RadiusControl=8 / RadiusPill=999`。
- 把 157 处 `FontSize=` 替换成样式引用。验收标准：Views 里 `FontSize=` ≤ 10 处，只允许出现在图标字号上。

### U-05 分组列表容器（Grouped List）
- 新建 `Controls/GroupedSection.xaml`（`ContentControl`）：分组标题 + 计数胶囊 + 右侧可选动作，加一个圆角卡片容器。条目之间用**缩进 52 px 的细分隔线**（从勾选圆圈右侧开始）。
- 新建 `Controls/TaskRow.xaml`（`UserControl`），统一今天页、计划页、详情等处的任务行：

```
┌──────────────────────────────────────────────────────────────┐
│ ○  洗衣服                                   今天 18:00   ⋯  │  ← 主行：勾选 / 标题 / 右对齐时间 / 悬停时出现的更多
│    ↻ 每周日 · ⏰ 需确认 · ☑ 0/3 · ● ysyx ● 收尾              │  ← 元数据行：只显示有信息量的胶囊
└──────────────────────────────────────────────────────────────┘
```
- 信息降噪：「一次性」不显示徽章；`notify` 不显示提醒方式；只有 `confirm` / `alarm` 才显示「需确认」/「强提醒」。
- 修 N-10：取消"一个任务一张卡片"，同一分组共用一个卡片容器，列表密度提高约 40%（截图里 14 条任务从约 4 屏缩到约 2 屏）。

### U-06 交互状态补全
| 组件 | 补齐内容 |
|---|---|
| `TaskRow` | 悬停：底色 `CardHoverBrush` + 显示 `⋯` 和「稍后」按钮；按下：`CardPressedBrush` 并缩放 0.995；选中（多选 / 详情打开）：左侧 3 px 强调色条 + `AccentSoftBg`；键盘焦点：2 px 圆角焦点框；鼠标指针改为手形（修 V12） |
| `CircleCheckButton` | 补 `Pressed` / `Disabled` 状态；点击后锁定实心态 600 ms，不被 `PointerExited` 抹掉；动画播完后再通知 ViewModel 移除该行（修 V12、S-10） |
| `IosSegmentButtonStyle` | 未选项悬停时显示 `CardHoverBrush` 胶囊（修 V8 和悬停太弱）；补 `Disabled` |
| 次级 `Button` / 芯片 | 依赖 U-01 修好后，悬停底色差 ≥ 6%（现在只有 1.2%） |
| 标签选中态（V10） | 不用实心系统蓝。选中 = 标签色 18% 柔底 + 标签色 1.5 px 描边 + 右侧小 `✓`；未选 = `InputFill` + 标签色圆点 |
| `TagChip` | 在列表里可以点击：悬停加描边，点击按该标签筛选（V11）|
| `TagFilterCombo` | 下拉项加彩色圆点 |

### U-07 标签调色板（已更正：沿用现有调色板）
- 代码里已经有 8 色 iOS 调色板 `TagBadgeItem.Palette`（`UiModels.cs:12-22`：`#007AFF #5856D6 #34C759 #FF9500 #FF3B30 #06B6D4 #EC4899 #8E8E93`）。**它就是唯一的标签调色板，不再另定一套**，并写进 `docs/ui-design-system.md` 与 Android 对齐。
- 浅色柔底透明度 14%，深色 22%（按规范 §1.3）。
- 修 N-16：
  - AI 执行器（`AiOperationExecutor.cs:174`）和同步缺色兜底（`TodoRepository.cs:1719`）不再回落到 `#2563EB`，改为和编辑器一样从调色板分配。
  - 分配算法从"已有数 % 8"改成"使用次数最少的颜色"。
  - 已有的单一蓝色标签，在标签管理（F-05）里提供「重新分配颜色」。
- 标签管理见 F-05。

---

## 3. 页面级视觉重构（M3）

下面每页给出**目标结构**和**相对现状的主要改动**。信息架构的调整（导航项、入口合并）见 [03 · I-01](03-interaction-redesign.md)。

### U-08 今天页
```
今天                                             ◯ 3/7（进度环）
‹  12月16日 星期三 · 冬月初八  ›                    [回到今天]（仅非今天时）
[一][二][三•][四•][五][六][日]   ← 日期条：前 1 天 + 后 5 天，有待办的日子带圆点（对齐 Android）
[ 速记：输入后按 Enter；“明天下午3点开会” 会自动识别时间 …… ] [Enter ↵]

▸ 进行中计时（橙）           ← 与计时页共用同一个 TimerCard：环形 + 剩余 + [+5] [+10] [完成] [✕]
▸ 需要处理 3（红）  [全部完成] [全部推到今晚]   ← 默认显示 3 条，「还有 N 项 ▾」
▸ 今天 4
▸ 收件箱 2                    ← 预览 3 条 +「查看全部 →」，行内有「安排…」
▸ 接下来（明天 · 周四）       ← 新增（N-06），最多 5 条，带「查看计划 →」
▸ 今日已完成 3（折叠；跳过的项单独标「已跳过」）
```
- 去掉页头的「新建待办」按钮，全局入口统一放在标题栏（N-04）。
- 速记框的占位文案缩短到不被截断（修 V7）。热键提示绑定到热键的实际状态（N-46）。
- 时间段选择不再用 `ComboBox`，改成速记框下方的一行芯片，**只在输入框获得焦点时显示**。芯片与速记窗一致：1 小时后 / 今晚 / 明天 09:00 / 周末 / 收件箱 / 自定义…（对齐 Android `QuickAddSheet.kt:702-750`）。
- 空状态：换成品牌风格的琉璃勾选图标，文案"今天没有待办了"；下方显示"明天第一项：XX 09:00"，不再整页空着。
- 逐期的周期任务合并成一行"已错过 3 次"（对齐 Android `mergeRecurringAttentionItems`）。点「完成」时合并完成全部实例，并支持一次撤销。
- 进度环和「今日已完成」使用同一口径（N-40）。
- 通知不可达时（`ToastNotifier.Setting ≠ Enabled`），页面顶部显示可关闭的可靠性横幅（对齐 Android `TodayScreen.kt:332-370`），带「去开启」入口。

### U-09 设置页（修 N-13、V3、V7）
- 引入 `SettingsCard` / `SettingsExpander`（决策 D-5）。
- 结构改成**左侧二级目录 + 右侧内容**：通用 / 提醒与静默 / 智能助手 / 同步与设备 / 数据与备份 / 高级（诊断、日志、实验功能）/ 关于。窄窗时目录收成顶部的 `SelectorBar`。
- 顶部加设置搜索框，按卡片标题和描述过滤。
- 修 V3：`TimePicker` 改为 `HorizontalAlignment="Left"`，统一放进 `SettingsCard` 右侧的内容槽。
- 修 V7：禁用态只用 `IsEnabled=false`，去掉外层再叠一层 `Opacity=0.45`。
- 「关于」页：版本号、更新检查（F-17）、开源许可、数据目录、反馈渠道。

### U-10 计时页
- 抽出共用组件 `TimerCard`，今天页和计时页使用同一个（修 N-59：现在两页的内边距、进度环大小、字号、标题各不相同，今天页还没有取消按钮）。统一为：进度环 72 px、剩余时间 36 px（Tabular）、按钮 `+5` `+10` `完成` `✕取消`（对齐 Android）。超时后变红，并做呼吸动效（规范 §3.5）。
- **临时倒计时**（F-23）：芯片改为 5 / 10 / 15 / 25 / 45 / 自定义…；自定义可以填分钟数和可选名称。**不再生成模板**（修 N-28）。
- 模板卡片：
  - 显示 emoji（F-25）。
  - 运行中的模板，主按钮改成「运行中 · 12:34」，点击跳到计时卡。
  - 右键或「⋯」菜单：再开一个 / 编辑 / 复制 / 前移 / 后移 / 删除（可撤销）。
- 已经存在同名模板时，不再显示对应的预置芯片（修 N-27）；提供「全部添加」。新用户通过引导页（F-11）一次性添加。

### U-11 智能助手页
- 修 V5 和 N-54：去掉页头「离线模式」开关的 Header，改成「仅使用离线解析」文字加普通开关，与「配置接口」垂直居中对齐。状态徽章按实际使用的提供商显示（DeepSeek / OpenAI 兼容 / 离线），不再写死"DeepSeek 在线"。
- 改成**对话流**布局：上方按时间排列"指令 → 解析结果 / 执行回执"（保留最近 20 轮，可清空，对齐 Android `AiAssistantScreen.kt:1011-1022`），底部固定输入栏（多行输入 + 麦克风 + 发送）。
- 执行结果逐条显示在预览卡上（✓ / ✗ + 原因），不再全部堆到一条会自动消失的横幅里（N-31）。
- 预览卡：写操作用差异视图展示（`每周三 20:00 → 每周四 20:00`），删除类用红色描边。推迟时间的文案和执行器使用同一个计算函数（N-41）。删除确认显示任务标题，不展示 GUID；在查询结果里编辑或删除后，结果列表立即刷新（N-42）。
- 语音识别失败时保留录音，提供「重试识别」和「改用 Win+H」（对齐 Android VM:377）。
- 示例芯片只在会话为空时显示。

### U-12 诊断页（移入设置 › 高级）
- 顶部是给人看的"健康结论卡"：✅ 提醒正常 / ⚠ 防火墙未放行（附一键修复）/ ✅ 已连接 2 台手机。
- 技术细节（端口、mDNS 后端、WAL、HTTP 日志、事件日志）全部收进折叠区，默认收起。事件日志的时间，不是当天的事件要显示日期（N-52）。
- 新增「导出诊断包」（E-08）。保留「测试提醒」和「10 秒后测试」，并合并为类似 Android 可靠性中心的一键自检（`ReliabilityScreen.kt:339-391`）。

### U-13 速记窗
- 标题输入实时调用 `OfflineNaturalLanguageParser` 做**内联识别高亮**：识别到的时间短语加 `AccentSoftBg` 底色，下方预览显示"📅 明天 15:00 提醒 · 需确认"。用户可以点高亮处的 `×` 取消识别（详见 F-18）。
- 时间预设芯片在用户输入了可识别的时间后自动取消选中，避免两种意图打架。
- 修 V6 同类问题：窗口激活时只在首次打开时把焦点给标题框。
- 预设芯片补齐「周末」和「自定义…」；增加「更多选项 →」，带着已填内容打开完整编辑器（对齐 Android）。
- "计划提醒"预览在窗口激活时和每分钟刷新（N-45）。

---

## 3.5 视觉一致性（M3）

### U-17 组件与样式统一（修 N-59）
| 不一致之处 | 现状 | 统一为 |
|---|---|---|
| 卡片内边距 | `IosGroupedCardStyle` 的 18,14 被各页分别覆盖成 14,12 / 16,13 / 16,14 / 18,16 | 由 `GroupedSection` 和 `TaskRow` 统一控制，页面里不再写 `Padding` |
| 计时卡 | 今天页和计时页各写一套 | 共用 `TimerCard`（U-10） |
| 空状态 | 3 种图标形式、两种内边距、两种字号 | 新建 `EmptyState` 控件：56 px 圆形图标底 + 16 px 标题 + 13 px 说明 + 可选 CTA |
| 同一动作的按钮 | 「开始计时」在全部页没有图标，在计时页有 ▷；全部页「归档」是文字按钮，编辑和删除是图标按钮 | 建立"动作 → 图标 + 文案"对照表（与 I-19 术语表共用），所有入口引用同一份定义 |
| 预置芯片前缀 | 文字「+」和图标字形混用 | 统一使用图标字形 |
| 文本框圆角 | 10（速记、AI 输入）和 8 混用 | 一律使用 `RadiusControl = 8` |
| 分组标题 | `SectionTitleTextStyle` 和 `IosSectionHeaderStyle` 并存 | 只用 `SectionTitle`（U-04） |
| 固定宽度 | `TaskEditorDialog` 504 / 244，今天页 ComboBox 124，全部页标签列 168，速记窗 136 | 改用 `MinWidth` 加弹性列；在系统"文本大小 150%"下截图验收，不允许截断 |

---

## 4. 动效（M3 后半段）

| 场景 | 动效 | 实现 |
|---|---|---|
| 页面切换 | 内容从下方 12 px 淡入，280 ms，曲线 `0.22,1,0.36,1` | `Frame.ContentTransitions` + `EntranceThemeTransition`，或 `NavigationThemeTransition` |
| 列表增删 | 新增项淡入并展开高度；完成项打勾弹跳 → 200 ms 后淡出并收起高度 | `ItemsRepeater` + `ElementAnimator`（自定义 `AnimatedStackLayout`）|
| 详情面板 | 从右侧滑入 24 px 并淡入，260 ms | Composition `Translation` 隐式动画 |
| 撤销横幅 | 顶部下滑；倒计时进度条从满到空 | 已有 `AnimateFadeSlideIn` + `ProgressBar` |
| 悬停缩放 | 统一 1.01×，用于计时模板卡和可点击卡片；**任务行不缩放**，只变底色，保证列表稳定 | `MotionHelper.AttachHoverScale` |
| 系统"减少动画"偏好 | `UISettings.AnimationsEnabled == false` 时关闭所有非必要动效 | 在 `MotionHelper` 入口统一判断 |

---

## 5. 无障碍与高对比度（M3）

### U-14 自动化名称全覆盖（原 V9）
- 给所有图标按钮、图标 + 文字的复合按钮、`ComboBox`、标签 `ToggleButton` 设置 `AutomationProperties.Name`，数据模板里用 `x:Bind` 绑定动态名称，例如"删除 洗衣服"。
- 验收：用同一脚本重新采集 8 个独立界面，`unnamedInteractive` 从 **72 降到 0**；17 份全量导出合计从 140 降到 0。

### U-15 高对比度与主题解析
- `ThemeResourceLookup.GetBrush` 改为通过 `ActualTheme` 和 `AccessibilitySettings.HighContrast` 解析；`ElementTheme.Default` 按 `Application.RequestedTheme` 推断，不再一律当作 Light。
- 去掉 `InfoBadge`、`CircleCheckButton`、`ConfirmFlyoutHelper` 里硬编码的 `White`，改用 `TextOnAccentFillColorPrimaryBrush`。
- C# 硬编码颜色改成主题资源。验收：按上文的 grep 模式统计，扣除豁免项（标题栏按钮色 14 行、标签调色板 8 行、二维码黑白、`Colors.Transparent`）后为 **0**。
- 用"水生"和"沙漠"两套高对比主题截图验收。

### U-16 键盘焦点可见性（原 V6）
- 标题栏「速记」「新建」设 `IsTabStop` 但不抢初始焦点；页面导航完成后，把焦点交给页面的第一个逻辑控件（今天页 = 速记框；计划页 = 列表）。
- 焦点框只在键盘导航时出现，用系统 `UseSystemFocusVisuals` 默认行为，同时禁止程序化 `Focus(FocusState.Programmatic)` 后显示焦点框。

---

## 6. 视觉验收方法

1. **固定数据集**：E-04 提供一份脱敏的测试数据库，含 14 个任务、2 个进行中计时、3 个逾期、12 个标签。
2. **固定截图矩阵**：6 页 × {浅色, 深色, 高对比} × {1140×780, 860×620}，加上系统"文本大小 150%"一组，再加弹窗、速记窗和 10 个交互态。由 E-05 脚本自动采集到 `analysis/screenshots/after-<里程碑>/`。
3. **像素采样断言**：沿用 analysis/07 §2 的 9 个采样点，再加分组容器、分隔线和标签选中态的采样。
4. **对比报告**：每个里程碑结束时生成 before / after 对照（Markdown 轮播），放进版本说明。
