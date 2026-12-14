# HyperOS 4 免 Root 原生小组件堆叠与超级岛白名单（路径 A）技术方案

> **真机调研基线**：Xiaomi 15（`24129PN74C / dada`），国行 HyperOS 4 `OS4.0.5.0.XOCCNXM`，Android 17（API 37），Bootloader 已锁定（`locked=1`）、未 Root。
> **相关系统组件**：`MiuiSystemUI 17.03.260226.r`、`MiuiHome RELEASE-8.01.02.9262`、`com.xiaomi.xmsf 7.5.88-C`。
> **调研日期**：2026-12-13（适用范围：小米 15 / 小米 18 等搭载 HyperOS 4 的国行机型，已完成双轨实现、真机验收并随 `v1.4.0` 正式发布）。
> **前置参考**：[archive/android-v1.1/spike-hyperisland.md](archive/android-v1.1/spike-hyperisland.md)

---

## 1. 背景与目标

在 `v1.1`–`v1.3` 中，Android 端已通过 **Android 16/17 原生 Live Updates（`POST_PROMOTED_NOTIFICATIONS` + `ProgressStyle`）** 实现免 Root 超级岛展示，并通过 Glance + 原生 XML 实现了三款桌面小部件。但在 HyperOS 4 真机使用中，仍有两项体验可进一步突破：

1. **桌面小组件原生堆叠（+ 可选原生柔光玻璃）**：当前 `com.todoassistant` 的小部件在小米桌面无法拖入原生堆叠组（`itemFlags=0`），视觉圆角也未接入澎湃 OS 4 原生容器。
2. **国行原生 `miui.focus.param` 超级岛（路径 A）**：国行 ROM 下非白名单应用发送小米私有 `miui.focus.param` 协议会被 `com.xiaomi.xmsf` 在线鉴权拒绝，导致 `HyperIslandParamBuilder` 的私有大/小岛模板（如折叠态秒级倒计时、定制大岛排版与自定义图标）无法生效。

本文整理 2026-12-13 在未 Root 小米 15 上的真机逆向与实测结论，沉淀为后续可直接落地的工程方案与分阶段实现清单。

---

## 2. 方案一：HyperOS 4 桌面原生小组件堆叠（免 Root）

### 2.1 真机逆向与实测结论

检查 `MiuiHome.apk`（`libapp_launcher.so` 与 `libapp.so`）并在未 Root 小米 15 原生桌面上部署独立对照探针 `com.hypertest.probe`（包含三组 2×2 原生 `AppWidgetProvider`），结果如下：

- **判定门禁**：
  - `MiuiHome` 拖放控制器 `WidgetStackDropHandler` 要求拖入项与目标项均满足 `isMiuiWidget == true`、尺寸相同且非 `1×1`。
  - Rust 层 `MiuiWidgetUtils::is_miui_widget` 直接读取 `<receiver>` 的 `ActivityInfo.metaData.getBoolean("miuiWidget")`，**不校验小米平台签名，也不校验应用包名白名单**。
- **三组对照实测结果**：

| 对照组件 | `<receiver>` 附加 `<meta-data>` | 桌面识别状态 | 视觉效果 | 原生堆叠结果 |
| --- | --- | --- | --- | --- |
| `Plain2x2`（无标记） | 无 | `isMiuiWidget=false`，`itemFlags=0` | 直角原始 RemoteViews | 拒绝：`dragItem is not miui widget` |
| `MiuiTagA2x2` | `miuiWidget=true` + `supportBackgroundBlur=true` | `isMiuiWidget=true`，`supportBackgroundBlur=true`，`itemFlags=32` | 自动套用 HyperOS 4 原生大圆角 + 柔光玻璃底板 | **成功**（可作为堆叠目标/成员） |
| `MiuiTagB2x2` | 仅 `miuiWidget=true` | `isMiuiWidget=true`，`supportBackgroundBlur=false`，`itemFlags=32` | 自动套用原生大圆角，保留自身背景 | **成功**（拖到 `MiuiTagA2x2` 上自动生成原生 `itemType=1003` 堆叠容器，上下滑动切换流畅） |

> **关于其他第三方 App 小组件（如喜马拉雅）的边界说明**：
> 若其他厂商的已签名 APK 未声明 `miuiWidget=true`（实查喜马拉雅未声明，QQ 音乐虽内置 `MIUIWidgetProvider2x2` 但需从澎湃组件库入口添加），在**不 Root** 的前提下无法绕过系统桌面门禁把它们直接拖入小米原生堆叠组；免 Root 仅能依赖第三方桌面（会导致澎湃全面屏手势失效）或点击弹窗式 `AppWidgetHost` 容器 App（如 `Popup Widget` 类工具）。但对**本项目自研的 `com.todoassistant`**，直接在 Manifest 声明即可原生生效。

### 2.2 本项目改造设计

#### 1) Manifest 元数据接入（核心改动）

修改 [android/app/src/main/AndroidManifest.xml](../android/app/src/main/AndroidManifest.xml) 中的桌面小部件 `<receiver>` 声明：

- **`TodayTasksWidgetReceiver`**（支持 2×2 / 4×2 等多尺寸）：新增 `<meta-data android:name="miuiWidget" android:value="true" />`。
- **`TimerShortcutsWidgetReceiver`**（默认 2×2）：新增 `<meta-data android:name="miuiWidget" android:value="true" />`。
- **`QuickAddWidgetReceiver`**（默认 1×1）：HyperOS 4 明确禁止 `1×1` 参与堆叠，暂不加 `miuiWidget`（或仅在后续提供 2×1/2×2 形态时再评估）。

```xml
<receiver
    android:name=".widget.TodayTasksWidgetReceiver"
    android:exported="true"
    android:label="@string/widget_today_label">
    <intent-filter>
        <action android:name="android.appwidget.action.APPWIDGET_UPDATE" />
    </intent-filter>
    <meta-data
        android:name="android.appwidget.provider"
        android:resource="@xml/widget_today_info" />
    <!-- HyperOS 4 原生小组件资格声明：允许免 Root 原生堆叠与圆角裁切（非小米 ROM 自动忽略） -->
    <meta-data
        android:name="miuiWidget"
        android:value="true" />
</receiver>
```

#### 2) 原生柔光玻璃背景（`supportBackgroundBlur`）二期评估

在实测中，`supportBackgroundBlur=true` 会由 `MiuiHome` 自动提供系统级柔光玻璃底板。接入时需注意：
- **避免双层不透明背景叠加**：当前 `TodayTasksWidget` 与 `TimerWidget` 自绘了浅/深色卡片背景 drawable；若开启 `supportBackgroundBlur=true`，需在 HyperOS 4 检测到支持时自动切换为**透明根容器**，否则自带背景会遮住系统柔光玻璃或造成发灰。
- **壁纸对比度验证**：透明根容器在极亮/极暗/高饱和彩色壁纸下的文字、计时环形表盘与复选框可读性需真机实测；建议先在 Phase 1 仅加 `miuiWidget=true` 稳定上线原生堆叠，Phase 1.5 再按需试点 `supportBackgroundBlur=true`（或结合用户开关控制）。

#### 3) 兼容性与边沿规则

| 项 | 规则与处理 |
| --- | --- |
| **非小米设备** | AOSP 及其他厂商 ROM 完全忽略未知 `<meta-data>`，零回归风险 |
| **旧实例升级** | 升级 APK 前已放在桌面上的旧小部件实例（`itemFlags=0`）可能保留旧记录；需真机验证重启桌面后是否刷新，若不刷新则在更新说明与诊断页提示“移除后重新添加到桌面” |
| **尺寸匹配** | HyperOS 4 仅允许**同尺寸**（如 `2×2` 与 `2×2`、`4×2` 与 `4×2`）小部件叠放；`TodayTasksWidget` 当前支持自由缩放（如被用户拉成 `3×3`），非标准尺寸无法与 `2×2` 互叠，必要时核对 `widget_today_info.xml` 默认网格尺寸 |
| **桌面圆角与内边距** | 开启 `miuiWidget=true` 后系统会统一施加较大连续曲率圆角（Squircle），需实机检查四角按钮（如右上 `+` 按钮、左下统计文案）是否被裁切 |
| **Glance 刷新机制** | 保持既有 `HyperIslandSupport.usesStaticWidgetTimerCountdown(context)` 分钟级文本刷新，不声明 `miuiWidgetRefresh=exposure` 等私有高频刷新约定，避免意外触发额外重绘 |

---

## 3. 方案二：国行超级岛白名单免 Root 绕过（路径 A：Shizuku + `xmsf` 防火墙）

### 3.1 真机逆向与实测机理

反汇编小米 15 `MiuiSystemUI.apk`（`NotificationSettingsManager`、`NotificationProviderPublic`）并结合真机 `logcat` 实测，完整还原国行 HyperOS 4 超级岛白名单校验链路：

```mermaid
sequenceDiagram
    participant App as com.todoassistant
    participant NMS as NotificationManagerService
    participant FP as SystemUI FocusPlugin
    participant XMSF as com.xiaomi.xmsf (scope=20032)

    App->>NMS: notify(extras: miui.focus.param + miui.focus.pics)
    NMS->>FP: onNotificationPosted
    FP->>FP: canShowFocus(pkg) 仅查本地开关 (默认 true)
    FP->>FP: 预渲染模板 onInflateSuccess
    FP->>XMSF: 发起国行 Focus 云端鉴权
    alt 默认状态：xmsf 可联网
        XMSF-->>FP: 校验未进白名单 -> onAuthFailed (~70ms)
        FP->>FP: removeFocusNotificationByKey / removeIslandDataByKey
    else 路径 A：ADB/Shizuku 阻断 xmsf 联网
        XMSF-->>FP: 在线校验不可达 -> Fail-Open 返回 onAuthSuccess
        FP->>FP: addDynamicIslandView -> 原生超级岛正常渲染
    end
```

1. **为什么 `canShowFocus` 之前返回 `true` 却上不了原生 `param_v2` 岛**：
   - `NotificationProviderPublic.call("canShowFocus")` 仅读取本地 SharedPreferences 开关（未手动关闭时为 `-1 != 0`，即 `true`），并不查 XMS 白名单。
   - 真正的白名单门禁在 `NotificationSettingsManager.isInSupportBlockFocusXmsList`（数据源为 `content://com.xiaomi.xms.auth.AuthDataProvider` 的 `scope=20032` 缓存，普通应用与 ADB Shell 均无 `miui.permission.USE_INTERNAL_GENERAL_API` 权限读写）与 `FocusPlugin` 收到通知后向 `com.xiaomi.xmsf` 发起的在线鉴权。
   - 国际版 ROM（`IS_INTERNATIONAL_BUILD == true`）跳过此限制；国行 ROM（`OS4.0.5.0.XOCCNXM`）强制校验。
2. **真机实测结果（三组对照）**：
   - **默认国行态 + `miui.focus.param`**：`FocusPlugin: onAuthFailed` → 被立即撤销。
   - **路径 A（`cmd connectivity set-chain3-enabled true` + `set-package-networking-enabled false com.xiaomi.xmsf`）+ `miui.focus.param`**：`FocusPlugin: onAuthSuccess` → `DynamicIslandService: Receive dynamic island info add` → **非白名单第三方应用实机成功上小米原生超级岛**。
   - **路径 B（恢复 `xmsf` 联网 + Android 16/17 原生 `POST_PROMOTED_NOTIFICATIONS` + `ProgressStyle`）**：`FocusPlugin: onAuthSuccess`、`focus=T promoted=T`、`section=1:1003:Focus` → **无需白名单、无需 Shizuku、不影响 MiPush，直接上超级岛 + 锁屏 + AOD**。

### 3.2 路径 A 与路径 B 的产品定位对比

| 维度 | 路径 B：Android 16/17 原生 Live Update（**默认主路径**） | 路径 A：Shizuku 阻断 `xmsf` + `miui.focus.param`（**可选进阶增强**） |
| --- | --- | --- |
| **前置门槛** | 零门槛（仅需系统通知设置开启“实时动态”） | 需安装并激活 **Shizuku**（无线调试免 Root，重启手机后需重连） |
| **超级岛表现力** | 系统统一转换的 `ProgressStyle` 胶囊与展开卡片（受系统模板约束） | 解锁小米私有 `param_v2` 完整能力（折叠小岛秒级 `sameWidthDigitInfo.timerInfo` 倒计时、自由配色/大岛模板/独立图标） |
| **对系统推送影响** | **无任何影响** | 持续阻断 `com.xiaomi.xmsf` 联网会影响依赖小米推送（MiPush）的其他 App 离线推送（需通过“瞬时窗口阻断”策略尝试缓解） |
| **系统升级稳定性** | 高（Android 官方标准 API） | 中（依赖 HyperOS 对 `xmsf` Fail-Open 策略及 Shell 级防火墙接口未收紧） |

**架构原则**：
- **路径 B 始终作为默认开启、零副作用的主路径**；
- **路径 A 设计为默认关闭的「高级增强（Shizuku）」实验特性**，在无 Shizuku、权限失效或调用失败时**无缝静默回退到路径 B**，绝不影响提醒可靠性。

### 3.3 路径 A 在本项目中的技术设计

#### 1) 顺带修复既有能力探测缺陷（Phase 0）

在 [HyperIslandSupport.kt](../android/app/src/main/java/com/todoassistant/platform/hyperos/HyperIslandSupport.kt#L42-L44) 中：
- `supportsDynamicIsland()` 当前读取 `Settings.System.getInt(..., "support_dynamic_island", 0)`，但实测 HyperOS 4 小米 15 上该键值位于 `Settings.Global`（`Settings.System` 返回 `0`，`Settings.Global` 返回 `1`）。
- 后续应改为优先读 `Settings.Global`，再回退 `Settings.System`。
- `HyperIslandCapability` 的状态文案应区分：`canShowFocus` 仅表示“本机焦点通知开关未关闭”，不等同于“已通过国行 XMS 白名单”；在国行 ROM 下，完整 `param_v2` 上岛需配合 Shizuku 路径 A（或官方上架授权）。

#### 2) 可选 Shizuku 桥接层（`platform/hyperos/shizuku/`）

参考开源项目 `D4vidDf/HyperBridge` 的免 Root 防火墙调用思路（并通过本次小米 15 真机 `cmd connectivity` 确认 Shell 级 UID 2000 具备权限）：

- **依赖引入**：`dev.rikka.shizuku:api` + `dev.rikka.shizuku:provider`（在 Manifest 注册 `ShizukuProvider`，未安装 Shizuku 时完全不崩溃）。
- **核心组件 `XmsfFirewallController`**：
  1. 查询 `com.xiaomi.xmsf` 的 `uid`（`PackageManager.getPackageUid("com.xiaomi.xmsf", 0)`）。
  2. 通过 `ShizukuBinderWrapper` 包装系统 `connectivity`（`android.net.IConnectivityManager`）或回退 `network_management`（`android.os.INetworkManagementService`）Binder，反射调用：
     - `setFirewallChainEnabled(chain = 9, true)`（`FIREWALL_CHAIN_OEM_DENY_3`，对应 `cmd connectivity set-chain3-enabled true`）
     - `setUidFirewallRule(chain = 9, xmsfUid, rule)`（`2 = DENY` 阻断联网，`0 = ALLOW` 恢复联网）
  3. 或通过 `Shizuku.newProcess` / `UserService` 执行等价系统调用并加 3 秒超时与异常兜底。
- **两种运行策略（核心研究点：最小化 MiPush 副作用）**：
  - **策略 1：瞬时窗口阻断（优先验证，推荐默认）**
    - 仅在 `TimerNotifier` / `ReminderNotifier` 投递带 `miui.focus.param` 的通知前短暂禁用 `xmsf` 联网，投递完成后延迟 `300–500ms`（待 `FocusPlugin` 完成 `onAuthSuccess` 回调）立刻在 `finally` 中恢复 `xmsf` 联网并关闭 `chain3`。
    - **待真机验证点**：
      1. 恢复 `xmsf` 联网后，已上岛的超级岛卡片是否保持存活？
      2. 后续调用 `notify(sameId, updatedNotif)` 更新进度/文本时，`FocusPlugin` 是否会再次向 `xmsf` 鉴权（如果会，则每次更新包住瞬时窗口即可）？
      3. 若瞬时窗口可行，即可在不破坏全机 MiPush 推送的前提下实现原生 `param_v2` 超级岛！
  - **策略 2：计时期间阻断（回退兜底）**
    - 仅当瞬时窗口在实机上被后续校验回收时，才作为可选兜底模式：仅在存在活跃倒计时/强提醒期间阻断 `xmsf`，全部计时结束或应用关闭开关时自动恢复 `xmsf` 联网。
- **安全与自恢复保障**：
  - 设置页明确标注「实验功能 · 需要 Shizuku · 可能短暂影响小米系统推送（MiPush）」；
  - 提供**一键恢复 `com.xiaomi.xmsf` 联网**按钮及实时状态检测（读取 `get-package-networking-enabled`）；
  - 任何异常、超时、进程退出或关闭开关时均尝试恢复 `xmsf` 为 `ALLOW`，绝不留下“永久断网的 `xmsf`”。

#### 3) `HyperIslandParamBuilder` 协议完善（适配 HyperOS 4 `param_v2`）

在本次探针实测日志中还观察到两条有价值的 `FocusPlugin` 细节：
- `D FocusPlugin: areaAModule is empty`、`D FocusPlugin: parseOS2DefaultIslandData`：若只传 `param_island` 而不补全焦点卡片 `baseInfo` / `picInfo` / `chatInfo`（或 `highlightInfo` + `progressInfo`），通知栏焦点卡片会回退到基础模板。
- 后续实现路径 A 时，应按 HyperOS 4 `param_v2` 规范补齐：
  - **折叠小岛（`smallIslandArea`）**：左侧语义图标 + 右侧原生秒级倒计时 `sameWidthDigitInfo.timerInfo`（`timerType = -1` 倒数 / `1` 超时正数），真正解决路径 B 小岛只能静态显示“剩N分”的遗憾；
  - **展开大岛（`bigIslandArea`）**：标题、预计完成时间、进度条 `progressInfo`、`actions` 快捷按钮（`完成` / `+10 分钟`）绑定真实的 `PendingIntent`；
  - **锁屏显示控制**：结合 `islandProperty`（锁屏 `0` / 解锁 `1` / 强提醒 `2`）与现有 3 档锁屏隐私策略（`LockscreenPrivacy`）联动。

---

## 4. 实施进展、真机 Spike 实测结论与验收清单

### Phase 0：基础探测修正（已完成并实机验证）
- [x] 修改 [HyperIslandSupport.kt](../android/app/src/main/java/com/todoassistant/platform/hyperos/HyperIslandSupport.kt)：`supportsDynamicIsland()` 优先读取 `Settings.Global` 并回退 `Settings.System`，优化能力文案区分本机焦点开关与国行 XMS 白名单；补充单元测试 [HyperIslandSupportTest.kt](../android/app/src/test/java/com/todoassistant/platform/hyperos/HyperIslandSupportTest.kt)。
  - **小米 15 真机验证**：`proto=3, supportIsland=true, canShowFocus=true`。

### Phase 1：HyperOS 4 桌面小组件原生堆叠与自由缩放双轨方案（已完成并真机验证）
- [x] **小米 18（`M261DB` / `OS4.0.6.0.XEQCNXM`）真机对比实测结论**：
  - 对照小米 18 上已成功堆叠为 `itemType=1003`、`itemFlags=32`、`productId=None` 的第三方小部件（`com.hypermedia.widget`），确认 `miuiWidget="true"` + 固定卡片尺寸（`2×2: 110dp×110dp`、`4×2: 250dp×110dp`）是 HyperOS 4 原生堆叠的关键标记；
  - **关键限制**：HyperOS 4 会将声明 `miuiWidget="true"` 的 `<receiver>` 锁定为固定卡片尺寸并忽略 `resizeMode`，若直接加在主 `TodayTasksWidgetReceiver` 上会导致无法自由拉伸为 `3×3`；
  - 未上架小米应用商店的侧载应用不能走“桌面长按图标 → 小部件”（该入口会查云端接口 `POST /component/store/impl/tail` 返回 `code=32007: app not in market`），而是通过 **App 内 `AppWidgetManager.requestPinAppWidget` 一键添加**（`com.miui.home/.launcher.AddItemActivity`）或桌面编辑态「支持安卓小部件的应用」拖出。
- [x] **双轨 Provider 架构落地**（[AndroidManifest.xml](../android/app/src/main/AndroidManifest.xml)、[TodayTasksWidgetReceiver.kt](../android/app/src/main/java/com/todoassistant/widget/TodayTasksWidgetReceiver.kt)、[WidgetUpdater.kt](../android/app/src/main/java/com/todoassistant/widget/WidgetUpdater.kt)）：
  - `TodayTasksWidgetReceiver`（`今日待办`）：**不声明 `miuiWidget`**，默认 `3×3`（`180dp×180dp`、`minResize 110dp×110dp`、`resizeMode="horizontal|vertical"`），保留 `2×2～4×4` 自由拖拉能力，无缝兼容旧 `3×3` 实例；
  - `TodayTasksStack2x2WidgetReceiver`（`今日待办 (2×2 堆叠)`，`110dp×110dp` + `miuiWidget="true"`）与 `TodayTasksStack4x2WidgetReceiver`（`今日待办 (4×2 堆叠)`，`250dp×110dp` + `miuiWidget="true"`）：专用 HyperOS 4 原生堆叠卡片，共享 `TodayTasksWidget` Glance 实例并自动同步刷新；
  - `TimerShortcutsWidgetReceiver`（`一键计时`，`110dp×110dp` + `miuiWidget="true"`）：HyperOS 4 上默认 `2×2` 原生可堆叠，非小米设备自动忽略 `miuiWidget` 并保持 `horizontal|vertical` 自由缩放；
  - 在 [SettingsSubPages.kt](../android/app/src/main/java/com/todoassistant/ui/settings/SettingsSubPages.kt)「小部件与磁贴」页分区提供「自由缩放版（默认 3×3）」与「HyperOS 原生堆叠版（2×2 / 4×2 / 一键计时）」一键添加按钮。
- [x] **HyperOS 4 150×150dp 紧致 2×2 显示修复**（[widget_timer_idle.xml](../android/app/src/main/res/layout/widget_timer_idle.xml)、[widget_timer_active.xml](../android/app/src/main/res/layout/widget_timer_active.xml)、[TimerWidget.kt](../android/app/src/main/java/com/todoassistant/widget/TimerWidget.kt)、[widget_today_compact.xml](../android/app/src/main/res/layout/widget_today_compact.xml)、[widget_today_medium.xml](../android/app/src/main/res/layout/widget_today_medium.xml)、[TodayTasksWidget.kt](../android/app/src/main/java/com/todoassistant/widget/TodayTasksWidget.kt)）：
  - `TimerWidget` 2×2 环形表盘容器从固定 `96dp`/`86dp` 改为 `match_parent` + `ImageView scaleType="fitCenter"` 自适应高度并按紧凑高度缩放表盘字号，彻底消除小米 18 `150×150dp`（`450×450px @ 480dpi`）下橙色圆环上下裁切；
  - `TodayTasksWidget` 2×2 头部改为首行「日期 + 紧凑圆钮 (`22dp/24dp`)」、次行「满宽状态副标题」，消除勿扰开启时 `"12月1…"` / `"周日·已…"` 截断，并完善清空/全部完成态下的明日预告与状态卡片排版；同时收紧 `4×2` 与 `3×3` 垂直留白避免 `150dp` / `240dp` 高度贴边。

### Phase 2：路径 A 超级岛 Shizuku 可选增强（代码已完成，真机 Shizuku 全链路实测通过）
- [x] 引入 `dev.rikka.shizuku:api` + `dev.rikka.shizuku:provider` (`13.1.5`)，在 Manifest 注册 `rikka.shizuku.ShizukuProvider` 与 `<queries>`，补充 R8 规则；封装 [ShizukuAvailability.kt](../android/app/src/main/java/com/todoassistant/platform/hyperos/shizuku/ShizukuAvailability.kt) 与 [XmsfFirewallController.kt](../android/app/src/main/java/com/todoassistant/platform/hyperos/shizuku/XmsfFirewallController.kt)（基于 `ShizukuBinderWrapper` + `IBinder.SHELL_COMMAND_TRANSACTION` 直调 `connectivity` 服务并保留 AIDL 反射兜底，在 `transact()` 后立即回收 Parcel 并关闭本地管道写端以消除 EOF 阻塞，单次耗时约 `1–2ms`；含超时、`NonCancellable` `finally` 恢复、预存 `chain3` 状态保护及进程崩溃启动自恢复），补充 8 组单测 [XmsfFirewallControllerTest.kt](../android/app/src/test/java/com/todoassistant/platform/hyperos/shizuku/XmsfFirewallControllerTest.kt)。
- [x] **真机专项 Spike 结论（Xiaomi 15 / `OS4.0.5.0.XOCCNXM` / API 37）**：
  1. **瞬时窗口阻断（~450ms）实测成功**：`FocusPlugin` 在通知投递后约 `2–9ms` 完成 `onAuthSuccess`，约 `36–58ms` 完成 `onInflateFinish` 并执行 `InitToBigIsland`；在 `450ms` 后恢复 `com.xiaomi.xmsf:allow` 并关闭 `chain3` 后，原生 `param_v2` 超级岛（含 `bigIslandArea.sameWidthDigitInfo.timerInfo` 秒级倒计时、`smallIslandArea.combinePicInfo` 环形进度及 `baseInfo` / `progressInfo` / `textButton` 焦点卡片）持续稳定存活，且零 `areaAModule is empty` 告警。
  2. **每次 `notify()` 更新均需包裹瞬时窗口**：实测在 `xmsf=allow` 状态下直接调用 `notify(sameId, updated)` 会触发 `FocusPlugin: onAuthFailed` 并回收岛；包裹 450ms 瞬时窗口后立即再次 `onAuthSuccess` 并平滑更新。
  3. **路径 A 与路径 B 必须互斥**：实测若同一条通知同时设置 `FLAG_PROMOTED_ONGOING` / `ProgressStyle` 与 `miui.focus.param`，HyperOS 4 的 LiveUpdate 转换器会优先用通用 `miui.focus.pic_liveupdate`（静态 `"剩N分"`）覆盖私有 `param_v2`。因此 `TimerNotifier` 与 `AlarmRingerService` 已改为严格互斥——仅在 Path A 实际启用且 Shizuku 窗口就绪时发送纯 `param_v2`，否则 100% 平滑回退 Path B。
  4. **自定义 `miui.focus.rv` 本地拦截与「05 琉璃叠卡」双方案落地**：小米 15 实测 `miui.focus.rv` 在 `FocusNotificationController.fetchAuthResult` 即触发本地 `canCustomFocus`（只读系统 APK 资源 `R.array.config_canShowCustomFocusPackages`）校验，0ms `onAuthFailed` 不走 `xmsf`。
     - **超级岛原生模板（`param_v2`）**：计时器采用 `chatInfo`（44dp 05 琉璃叠卡方标 + `appIconPkg="none"` 去重复角标 + 实时蓝/红 `HyperChronometer`）+ 右侧圆形 `actions` + 底部连续天蓝→靛蓝/绯红渐变 `progressInfo`（无 `picForward` 避免拉伸）；非进度场景采用 `highlightInfo`/`baseInfo` + 右侧 `picInfo` + 双胶囊 `textButton`；顶部挖孔胶囊为单行图标+标题+等宽实时读秒。
     - **共存模式 1:1 三行通知栏卡片（方案 2）**：[NotificationCardRenderer.kt](../android/app/src/main/java/com/todoassistant/reminder/notify/NotificationCardRenderer.kt) 与 `notif_timer_expanded.xml` 升级为 1:1 三行「05 琉璃叠卡」（44dp 琉璃方标 + 标题/预计完成 + 右侧 31dp 蓝/红实时倒计时 + 天蓝→靛蓝渐变进度条 + 满宽 `+10 分钟 / 完成` 双胶囊）；共存模式下超级岛伴随通知 `TIMER_LIVE_CAPSULE` 设置 `isShowNotification=false` 隐藏通知栏重复卡片，并改发到静默分区 `CHANNEL_QUIET_V2` + 独立 `setGroup`，实机验证彻底避免 HyperOS `g:Aggregate_AlertingSection` 自动聚合触发的延迟 `onAuthFailed`。
- [x] 完善 [HyperIslandParamBuilder.kt](../android/app/src/main/java/com/todoassistant/platform/hyperos/HyperIslandParamBuilder.kt) 与 [NotificationIconCache.kt](../android/app/src/main/java/com/todoassistant/reminder/notify/NotificationIconCache.kt)，并更新单测 [HyperIslandParamBuilderTest.kt](../android/app/src/test/java/com/todoassistant/platform/hyperos/HyperIslandParamBuilderTest.kt)。
- [x] 在「设置 → 外观与锁屏隐私」与「开发者选项」新增默认关闭的「HyperOS 私有超级岛增强（Shizuku · 实验）」开关、策略切换（瞬时窗口 / 活跃期间兜底）、实时 Shizuku 与 `xmsf` 状态诊断、授权/拉起按钮及「一键恢复小米推送」应急按钮；同步更新 `ReliabilityInspector` 与 `LiveUpdateDiagnostics`。
- [x] 无 Shizuku 回归验证（小米 15 安装 Release APK 实测）：无 Shizuku 时零崩溃、状态准确显示「未安装」、默认 100% 走路径 B、`com.xiaomi.xmsf` 保持 `allow` 且 `chain3` 为 `disabled`；全套单元测试与 `lintDebug` / `assembleRelease` 全部通过。
- [x] **有 Shizuku 真机全链路实测（Xiaomi 15 + 官方 Shizuku `v13.6.0` / ADB Shell UID 2000）**：
  - 授权后 `ShizukuAvailability` 实时报告 `READY (uid=2000, ver=13)`，`XmsfFirewallController.inspectStatus()` 1–2ms 零警告读回 `xmsfReachable=true, chain3=false, xmsfAllowed=true`；
  - 完整计时器生命周期（新建并启动 → `+10 分钟` 延长更新 → 跳过清理）均走应用内真 Shizuku 通道：`FocusPlugin: onAuthSuccess`、`DynamicIslandService: Receive dynamic island info add/remove`、`LIVE_UPDATE_CHECK hasHyperParam=true promotedFlag=false` 全部验证通过，且每次投递约 `450ms` 后自动 `XMSF_RESTORE allowOk=true chainOk=true`，实测与系统真值一致（`chain:disabled` / `com.xiaomi.xmsf:allow`）；
  - `emergencyRestoreXmsf()` 一键恢复在约 `2ms` 内完成并回读确认 `xmsf=allow / chain3=disabled`。
