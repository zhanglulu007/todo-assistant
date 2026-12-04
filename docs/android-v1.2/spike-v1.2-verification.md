# Android v1.2 阶段 0 真机实测验证报告（SP-1 ～ SP-6）

> **实测设备**：Xiaomi 15（`24129PN74C`, `dada`）
> **系统环境**：Xiaomi HyperOS 4.0（`OS4.0.5.0.XOCCNXM`） / Android 17（API 37）
> **屏幕与字体**：`1200×2670 px` · `density=3.25`（`369.2×821.5 dp`） · `fontScale=1.1` · 浅色模式（`ui_night_mode=1`）
> **隔离验证方式**：独立测试包 `com.todoassistant.spike`（对正式应用 `com.todoassistant` 零写入、零改动；验证完毕后已完整卸载并通过零残留核验）
> **实测日期**：2026-12-02

---

## 0. 核心结论速览（对 v1.2 方案的关键修正）

阶段 0 真机实测不仅验证了初始方案中的核心假设，还提前拦截了 **4 项若直接按常规 Android API 编码必在 HyperOS 4.0 踩坑的严重系统陷阱**，并额外跑通了 **MIUI 关键权限的自动检测能力**：

| 编号 | 验证专题 | 真机实测真相 | 对 v1.2 设计与任务的定稿修正 |
| --- | --- | --- | --- |
| **SP-1** | 强提醒可见性与防双重发声（`N2-01` / 决策 D10） | 1. **新建渠道陷阱**：HyperOS 4.0 对第三方应用**任何新建 `IMPORTANCE_HIGH` 渠道**均强制默认 `悬浮通知=OFF`、`声音=无`、`振动=OFF`、`锁屏=完全不显示`；而用户手机上现存 `alarm_v2` / `confirm_v2` / `reminder_v2` **已具备 `悬浮通知=ON` 与 `锁屏=显示通知及其内容`**。<br>2. **方案 `A2` 完胜**：移除 `.setSilent(true)` 并叠加 `EXTRA_REQUEST_PROMOTED_ONGOING=true` + `setShortCriticalText("强提醒")` 后，强提醒在常驻勿扰下**直接置顶通知栏第 1 位、默认展开大号「完成 / 10 分钟后」胶囊按钮、登上状态栏超级岛，并在息屏 AOD 与锁屏置顶区正常显示**。 | **严禁删除重建 `alarm_v3` / `reminder_v3`**（原地保留现存 `*_v2` 渠道，保护用户既有悬浮与锁屏授权）；`AlarmRingerService` 采用 **`A2` 晋升方案** + 启动前台服务前申请 `AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE`（普通响铃模式下延迟 600ms 起播渐强铃声防重叠；全新安装首次建 `alarm_v2` 时绑定 `silence_1s.wav`）。 |
| **SP-2a** | 系统勿扰矩阵、静音模式与一键穿透（决策 D13） | 1. 用户日常同时存在 **`zen_mode=1`（常驻勿扰，`priorityCategories=ALARMS\|MEDIA\|REMINDERS\|REPEAT_CALLERS`）** 与随时切换的 **`mode_ringer=0/2`（控制中心静音铃铛）**。<br>2. HyperOS 4.0 的渠道设置页**移除了「忽略勿扰」开关**，系统勿扰设置页**移除了应用/通知类别白名单入口**！`ACCESS_NOTIFICATION_POLICY`（`ACTION_NOTIFICATION_POLICY_ACCESS_DETAIL_SETTINGS` 单开关直达页）+ `channel.setBypassDnd(true)` 是**唯一可用路径**，且实测**对已存在渠道原地生效**（`mIntercept=false`）。<br>3. **覆写陷阱**：持有该权限期间，若 `ensureChannels()` 用默认构造的 `NotificationChannel`（`bypassDnd=false`）再次调用 `createNotificationChannel`，会**把已开启的 `mBypassDnd=true` 覆盖回 `false`**！ | 1. `SystemDndMonitor` 同时采集 `currentInterruptionFilter` 与 `AudioManager.ringerMode`。<br>2. 移除无效的新建 `confirm_dnd_v3` 渠道与跳渠道页兜底；勿扰下需确认提醒需要轻触觉时由应用侧可控调用短脉冲 `Vibrator`。<br>3. `NotificationChannelRegistry.ensureChannels()` **必须读取并继承 `existing?.canBypassDnd() == true`**。 |
| **SP-2b** | HyperOS 4.0 桌面角标公式（`N2-03` / 决策 D12） | HyperOS 4.0 移除了 `Notification.extraNotification` 字段，且**完全无视 `NotificationChannel.setShowBadge(false)`、`IMPORTANCE_LOW` 与分组 Summary 的 `setNumber(0)`**！系统桌面角标实测计算公式为：<br>$$\sum_{n \in \text{Active},\ \neg\text{Summary},\ \neg\text{Ongoing},\ \neg\text{Focus}} \max(1,\ n.\text{number})$$ | 废除无效的「新建无角标渠道 `reminder_v3`」方案；将普通 `NOTIFY` 与勿扰静默收纳提醒**折叠收敛为单张可替换的 `InboxStyle` 汇总卡片（`NotificationIds.NOTIFIED_DIGEST`）**，彻底杜绝多条普通提醒叠加出 `4 / 8` 角标；同时设置 `setNumber(needsAttentionCount)` 兼容原生启动器。 |
| **SP-3** | 计时胶囊文案、右侧语义大图标与 `N2-06` | 1. 不设 `shortCriticalText`（现网 `LD`）时胶囊拉宽铺满标题，挤掉双卡 `4G/5G` 信号与左侧通知图标；**方案 `LA`（`setShortCriticalText("剩25分")`）** 无论标题多长均保持紧凑胶囊，信号与图标完整保留。<br>2. `setLargeIcon` 圆形语义图标在 HyperOS 卡片右侧清晰渲染。<br>3. `N2-06` 根因查明：`POST_PROMOTED_NOTIFICATIONS` 为 `default` 是因应用通知页「实时动态」开关未手动拨开，但 `MIUIOP(10033)=allow` 仍放行上岛；拨开后 `rejectTime` 立即消失。 | 锁定方案 **`LA`（`"剩N分"` 分钟跳变 + 超时 `"超时"`）** + 右侧语义圆形 `largeIcon`（计时橙 `#FF9500` / 强提醒与超时红 `#FF3B30`）；可靠性中心补充「实时动态」开关说明。 |
| **SP-4** | 小组件 3×3 真实尺寸与一键固定（`W2-07`） | 1. 实测 3×3 桌面小组件物理像素为 `770×799 px` = **`236.9×245.8 dp`**，而现网 `SizeMode.Responsive` 命中 `SIZE_4X4(250×260 dp)` 导致 `fontScale=1.1` 下纵向溢出裁切。<br>2. **`AppWidgetManager.requestPinAppWidget` 在 HyperOS 4.0 上对非 MIUI Widget 静默失败**：桌面日志明确打印 `start_widget_detail_page return false: provider is not miui widget`，但向应用虚假返回 `true`。 | 4 个小组件统一改为 `SizeMode.Exact` 并按实际 `LocalSize.current` + 8dp 安全余量动态分配行数；**在 Xiaomi/HyperOS 设备上隐藏无效的「一键固定小组件到桌面」按钮**，改为清晰三步图文引导（非小米 ROM 保留原生调用）。 |
| **SP-5** | 息屏/锁屏可见性、FSI 拦截与 MIUI AppOps 自动检测 | 1. 当 `MIUIOP(10021)`（后台弹出界面）为 `ignore` 时，息屏闹钟触发 `fullScreenIntent` 被 `MIUILOG- Permission Denied Activity` 拦截；但**方案 `A2`（`PROMOTED_ONGOING`）依然穿透上屏显示在 AOD 息屏显示（`AODView: " 强提醒"`）及锁屏置顶焦点区（`focusNotifsHeight=257.0`）**！<br>2. 实测通过反射 `AppOpsManager.checkOpNoThrow(op, uid, pkg)` 在 Android 17 / HyperOS 4.0 上无需任何特殊权限即可直接读取 `10008`（自启动）、`10020`（锁屏显示）、`10021`（后台弹出界面）、`10033`（焦点通知），且核实正式包 `com.todoassistant` 当前四项均为 `allow(0)`！ | 可靠性中心（`ReliabilityInspector` + `PermissionStatusChecker`）升级为**自动实时读取 MIUI `AppOps`（`10008 / 10020 / 10021 / 10033`）真实状态**，彻底取代 v1.1 的“人工自查复选框”假状态（仅当反射在未来系统抛异常时回退手动确认）。 |
| **SP-6** | 控制中心磁贴弹窗缺陷与一键添加（`W2-05` / `W2-07`） | 1. 真机复现 `QuickTimerTileService.showDialog` 缺陷：`setItems(...)` 后调用 `setMessage(...)` 导致系统 `AlertController` **吞没全部操作列表项**，仅剩标题、剩余时间与「关闭」。<br>2. `startActivityAndCollapse(PendingIntent)` 拉起半透明 `TilePanelActivity` 仅耗时 **14ms**，全部操作按钮完整可用。<br>3. `StatusBarManager.requestAddTileService` 在 HyperOS 4.0 上正常弹出系统添加框，并支持选择**小尺寸（1×1 纯图标）**与**大尺寸（2×1 宽胶囊含动态副标题）**。 | 锁定 `TilePanelActivity` 半透明底部操作面板方案（决策 D16）；设置页保留双磁贴一键添加按钮，并在文案中提示用户**在系统弹窗中勾选右侧「宽尺寸」样式**以直接查看计时状态。 |

---

## 1. SP-1：强提醒可见性 A/B 实测与渠道重置陷阱

### 1.1 新建渠道重置陷阱（推翻「删除重建 v3 渠道」原假设）

在 `com.todoassistant.spike` 已开启应用级全部 8 项通知总开关（允许通知 / 实时动态 / 桌面角标 / 悬浮通知 / 锁屏通知 / 允许发声 / 允许振动 / 常驻通知）的前提下，代码新建标准高优渠道 `NotificationChannel("sp_fresh_full", ..., IMPORTANCE_HIGH)` 并显式传入默认铃声、震动、呼吸灯与角标后，打开系统渠道详情页实测如下：

| 对比项 | 新建高优渠道 `sp_fresh_full`（[sp1-fresh-channel-reset-trap.png](file:///D:/Code/BaiduSyncdisk/todo-assistant/docs/android-v1.2/evidence/sp1-fresh-channel-reset-trap.png)） | 现网已有渠道 `alarm_v2`（[sp2-real-alarm-v2-channel.png](file:///D:/Code/BaiduSyncdisk/todo-assistant/docs/android-v1.2/evidence/sp2-real-alarm-v2-channel.png)） |
| --- | --- | --- |
| `允许通知` | ON | ON |
| `悬浮通知`（横幅弹出） | **OFF（被系统强制默认关闭！）** | **ON（用户已授权，`mUserLockedFields=34`）** |
| `声音` / `振动` | **无 / OFF** | **凌波微步 / ON** |
| `在锁定屏幕上` | **完全不显示通知（被系统强制默认关闭！）** | **显示通知及其内容** |
| 私有状态可编程读取 | `content://statusbar.notification` 抛 `SecurityException`，第三方应用无法静默检测渠道级悬浮/锁屏子开关 | 同左 |

> [!CAUTION]
> **架构铁律**：在 HyperOS 4.0 上，一旦调用 `deleteNotificationChannel("alarm_v2")` / `"reminder_v2"` 并新建 `*_v3` 渠道，用户已开启的**悬浮通知**与**锁屏显示**子开关会瞬间归零且应用无法感知！因此 v1.2 **必须原地保留 `reminder_v2`、`confirm_v2`、`alarm_v2`、`timer_done_v2`、`deadline_v2`、`timer_live_v2`、`quiet_v2` 全部现存渠道 ID**，严禁删除重建。

### 1.2 强提醒 5 组变体真机对比（常驻勿扰 `zen_mode=1` 开启）

| 变体 | 构建特征 | `dumpsys notification` 关键标志 | 通知栏位置与展开态 | 状态栏超级岛 / 息屏表现 | 结论 |
| --- | --- | --- | --- | --- | --- |
| **`A0`**（现网 v1.1.0） | `setSilent(true)` + `fullScreenIntent` | `flags=...\|HIGH_PRIORITY\|SILENT`, `mIntercept=false` | **沉底排在第 3 位**（位于妙享桌面与聊天消息下方），**默认折叠无操作按钮**（[sp1-shade-a0-silent-buried.png](file:///D:/Code/BaiduSyncdisk/todo-assistant/docs/android-v1.2/evidence/sp1-shade-a0-silent-buried.png)） | 无胶囊、无横幅 | ❌ 复现 `N2-01` 根因 |
| **`A1`** | 移除 `setSilent`，绑定静音音频（`USAGE_ALARM`）+ `fullScreenIntent` | `flags=...\|HIGH_PRIORITY`, `mIntercept=false` | 普通通知流排序，未置顶焦点区 | 无胶囊 | ⚠️ 仅恢复基础高优，未置顶 |
| **`A2`**（**选定方案**） | 移除 `setSilent` + **`EXTRA_REQUEST_PROMOTED_ONGOING=true` + `setShortCriticalText("强提醒")`** + `fullScreenIntent` | `flags=...\|HIGH_PRIORITY\|PROMOTED_ONGOING`, `mIntercept=false`, `shortCriticalText=强提醒` | **强制置顶通知栏第 1 位**（压过妙享桌面与所有消息），**自动展开大号「完成 / 10 分钟后」双胶囊按钮**（[sp1-shade-a2-promoted-top.png](file:///D:/Code/BaiduSyncdisk/todo-assistant/docs/android-v1.2/evidence/sp1-shade-a2-promoted-top.png)） | 状态栏超级岛显示 **`[强提醒]`**；息屏进入 AOD（`AODView`）与锁屏焦点置顶区（`focusNotifsHeight=257.0`） | ✅ **视觉与触达全面最优** |
| **`A2b`** | 同 `A2` 但不挂 `fullScreenIntent` | `flags=...\|PROMOTED_ONGOING`, `airtimeCount=1` | 同 `A2` 置顶展开 | 解锁态上岛与横幅正常，但锁屏息屏不自动亮屏弹全屏页 | 仅作无 FSI 权限降级态 |
| **`A3`** | 原渠道不调 `setSilent`、不加 Promoted | `flags=...\|HIGH_PRIORITY\|FSI_REQUESTED_BUT_DENIED` | 普通卡片 | 在 `ringerMode=NORMAL` 下会触发渠道自带提示音 | ❌ 存在双重发声隐患 |

**现存 `alarm_v2` 防双重发声策略**：
- 当用户开启控制中心静音（`ringerMode == RINGER_MODE_SILENT` / `VIBRATE`）时，`STREAM_NOTIFICATION` 音量为 `0/15`，渠道自身不会发声，仅 `AlarmRingerService` 走 `USAGE_ALARM`（`15/15`）正常响铃。
- 当 `ringerMode == RINGER_MODE_NORMAL` 时，`AlarmRingerService` 在 `startForeground()` **之前**先在 `USAGE_ALARM` 上申请 `AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE` 压制系统通知音，并将自身 `MediaPlayer` 30%→100% 渐强起播延后 `600ms`；后续重响/刷新统一置 `.setOnlyAlertOnce(true)`。
- 对于全新安装（`getNotificationChannel("alarm_v2") == null`）的设备，首次创建 `alarm_v2` 时直接绑定 `res/raw/silence_1s.wav`（`USAGE_ALARM`），从源头阻止 HyperOS 回填默认铃声。

---

## 2. SP-2：系统勿扰模式、铃声模式、穿透授权与桌面角标公式

### 2.1 用户设备真实勿扰与铃声双状态
- `zen_mode = 1`（`INTERRUPTION_FILTER_PRIORITY`）：全天常驻开启；`NotificationManager.Policy` 为 `priorityCategories = ALARMS | MEDIA | REMINDERS | REPEAT_CALLERS`（`allowReminders=true`），`suppressedVisualEffects = 159`（压制 `PEEK` 等横幅视觉），`allowUnlocked = false`。
- `mode_ringer`：实测午间为 `0`（`RINGER_MODE_SILENT`，控制中心静音开启，`notifVol=0/15`、`alarmVol=15/15`），晚间为 `2`（`RINGER_MODE_NORMAL`，`notifVol=6/15`），而 `zen_mode=1` 始终保持开启。
- 动态注册 `NotificationManager.ACTION_INTERRUPTION_FILTER_CHANGED` 与 `AudioManager.RINGER_MODE_CHANGED_ACTION` 广播实测毫秒级实时送达。

### 2.2 四种勿扰状态 × 通知类别拦截矩阵（`mIntercept` 实测值）

| 渠道与 `Notification.category` | `OFF`（勿扰关） | `PRIORITY`（用户常驻勿扰） | `ALARMS`（仅闹钟） | `NONE`（完全静音） | `PRIORITY` + `setBypassDnd(true)` |
| --- | --- | --- | --- | --- | --- |
| `CATEGORY_ALARM` | `false` | **`false`（放行）** | **`false`（放行）** | `true` | **`false`** |
| `CATEGORY_REMINDER` | `false` | **`false`（放行但受 `suppressedVisualEffects=159` 约束）** | `true`（拦截） | `true` | **`false`** |
| `CATEGORY_EVENT` | `false` | **`true`（拦截）** | `true` | `true` | **`false`** |
| 未设 Category（`null`） | `false` | **`true`（拦截）** | `true` | `true` | **`false`** |
| `CATEGORY_PROGRESS` + `FLAG_PROMOTED_ONGOING`（计时进行中） | `false` | `mIntercept=true`，但 **`PROMOTED_ONGOING` 超级岛胶囊与置顶卡照常渲染**（`airtimeCount>0`） | 同左 | 同左 | **`false`** |

### 2.3 HyperOS 4.0 勿扰设置页与 `ACCESS_NOTIFICATION_POLICY` 实测
1. **渠道页与勿扰页无手动白名单入口**：实测 [sp2-real-alarm-v2-channel.png](file:///D:/Code/BaiduSyncdisk/todo-assistant/docs/android-v1.2/evidence/sp2-real-alarm-v2-channel.png) 与 [sp2-hyperos-dnd-settings.png](file:///D:/Code/BaiduSyncdisk/todo-assistant/docs/android-v1.2/evidence/sp2-hyperos-dnd-settings.png) 证实，HyperOS 4.0 既没有渠道级的「忽略勿扰」开关，也没有系统勿扰页的「允许打扰的应用/事件提醒」开关。
2. **单开关直达授权**：通过 `Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_DETAIL_SETTINGS, Uri.parse("package:$packageName"))` 可直接打开当前应用专属的「模式访问权限」单开关页（[sp2-policy-access-detail.png](file:///D:/Code/BaiduSyncdisk/todo-assistant/docs/android-v1.2/evidence/sp2-policy-access-detail.png)），无需在长列表中翻找应用。
3. **原地生效与防覆盖要求**：授权后调用 `existingChannel.setBypassDnd(true); nm.createNotificationChannel(existingChannel)` 实测对**已存在渠道直接生效**（`canBypassDnd()==true`，勿扰下 `mIntercept=false`）；但必须确保 `NotificationChannelRegistry.ensureChannels()` 每次运行时保留 `existing?.canBypassDnd() == true`，否则新建的默认 `NotificationChannel` 实例会将其重置回 `false`！

### 2.4 HyperOS 4.0 桌面角标计算公式实测（`N2-03`）
通过监控系统桌面 `Launcher.ApplicationsMessage`（`APPLICATION_MESSAGE_UPDATE`）广播实测 5 种角标控制手段：
- `Notification.extraNotification.setMessageCount(0)`：抛出 `NoSuchFieldException: extraNotification`（HyperOS 4.0 / Android 17 已移除该隐藏字段）。
- `NotificationChannel.setShowBadge(false)` + `IMPORTANCE_LOW`：发 3 条子通知 + 1 条 Summary（全部 `.setNumber(0)`），桌面依然收到 `update ... to 3`。
- 挂出 `Ongoing`（`confirm_v2` / `AlarmRingerService`）或 `PROMOTED_ONGOING` 焦点通知（`timer_live_v2`）：桌面角标保持 `null`（不计入角标）。
- **结论**：HyperOS 4.0 桌面角标仅统计**非 Summary、非 Ongoing、非焦点通知**的活跃卡片，每张至少按 `1` 累加。因此 v1.2 通过**将普通 `NOTIFY` 与勿扰静默提醒收敛为单张可替换的 `InboxStyle` 汇总通知（ID `900010`）**，从根本上消除多条普通提醒导致的角标膨胀。

---

## 3. SP-3：计时超级岛胶囊文案、右侧大图标与 `N2-06` 诊断

![SP-3 状态栏超级岛 6 种变体实测对比](file:///D:/Code/BaiduSyncdisk/todo-assistant/docs/android-v1.2/evidence/sp3-statusbar-strip.png)

| 行序 | 变体 | 任务标题 | `shortCriticalText` | 状态栏表现（见上图 [sp3-statusbar-strip.png](file:///D:/Code/BaiduSyncdisk/todo-assistant/docs/android-v1.2/evidence/sp3-statusbar-strip.png)） | 判定 |
| --- | --- | --- | --- | --- | --- |
| 第 1 行 | `LD`（现网） | `5 分钟倒计时` | 未设置 | 胶囊过宽铺满中段，**挤掉双卡 `4G / 5G` 信号与左侧微信图标** | ❌ 淘汰 |
| 第 2 行 | **`LA`（选定）** | `洗衣服` | **`剩25分`** | 胶囊紧凑，左侧通知图标与右侧 `4G + 5G + Wi-Fi 6 + 电量` 全部保留 | ✅ **选定** |
| 第 3 行 | **`LA`（长标题）** | `周报整理与提交给导师审阅` | **`剩12分`** | **即使任务标题长达 12 字，胶囊宽度依然恒定紧凑**，下拉展开后显示完整标题 | ✅ **选定** |
| 第 4 行 | `LB` | `洗衣服` | `15:27` | 宽度紧凑，但不如 `"剩N分"` 直观表达倒计时语义 | 备选 |
| 第 5 行 | `LC` | `洗衣服` | 未设置（短标题） | 短标题尚可，但长标题会退化为第 1 行挤压状态栏 | ❌ 不稳定 |
| 第 6 行 | **`LO`（超时态）** | `洗衣服` | **`超时`** | 紧凑醒目，清晰传达计时已超时待确认 | ✅ **超时态选定** |

- **通知栏展开卡片视觉（[sp3-shade-la-live-card.png](file:///D:/Code/BaiduSyncdisk/todo-assistant/docs/android-v1.2/evidence/sp3-shade-la-live-card.png)）**：`setLargeIcon` 生成的橙色圆形沙漏图标精准渲染在卡片右上角，与左侧应用图标、中部 `ProgressStyle` 进度条、底部 `+10 分钟 / 完成` 双胶囊按钮构成平衡布局。
- **`N2-06` 根因定论**：核查正式包 `cmd appops get com.todoassistant` 确认 `POST_PROMOTED_NOTIFICATIONS: default; rejectTime=...` 且 `MIUIOP(10033): allow`。原因是用户在应用通知设置页未手动打开 Android 16 新增的「实时动态」子开关（默认态为 `default`），HyperOS 凭 `MIUIOP(10033)=allow` 兜底放行了上岛，但框架侧记下一次 `default` 拒绝时间戳。在测试包打开「实时动态」开关后，`POST_PROMOTED_NOTIFICATIONS` 变为 `allow` 且 `rejectTime` 彻底消失。

---

## 4. SP-4：桌面小组件真实尺寸与 `requestPinAppWidget` 兼容性

1. **Xiaomi 15 桌面 3×3 小组件真实 dp 尺寸**：
   - 桌面宿主 `com.miui.home` 中 3×3「今日待办」小组件（`appWidgetId=1811`）实测屏幕物理边界为 `[357,170][1127,969]`，即 **`770×799 px` ÷ `3.25` = `236.9×245.8 dp`**。
   - 现网 `TodayTasksWidget` 使用 `SizeMode.Responsive(setOf(110×110, 250×110, 250×180, 250×260))`，在 3×3 下错误匹配或逼近高档位行数预算，叠加 `fontScale=1.1` 后底部行被裁切。
   - **定稿方案**：全部小组件切换为 `SizeMode.Exact`，直接按 `LocalSize.current` 真实宽高与 `fontScale` 计算可容纳行数，并预留 **`8dp` 纵向安全余量**（同时在 `DEBUG` 日志输出首次测得的 `LocalSize` 便于跨机型核对）。
2. **`AppWidgetManager.requestPinAppWidget` 在 HyperOS 4.0 上不可用**：
   - 无论是否附带 `EXTRA_APPWIDGET_PREVIEW`，调用 `requestPinAppWidget` 返回 `true` 后，桌面进程 `hyper_launcher_app` 均打印：
     `MiuiWidgetUtils, PIN_WIDGET_ADD_DIAG, start_widget_detail_page return false: provider is not miui widget`
     且桌面无任何弹窗或组件落位。
   - **定稿方案**：通过 `HyperIslandSupport.isXiaomiHyperOs()` 判断——在 Xiaomi/HyperOS 设备上**不展示无效的「一键固定小组件」按钮**，改为「双指捏合桌面 → 点击顶部『小部件』→ 滑到底部点击『Android 小部件』→ 选择『待办助手』」引导卡；非小米 Android 设备保留 `requestPinAppWidget`。

---

## 5. SP-5：息屏/锁屏表现与 MIUI AppOps 权限自动检测突破

1. **息屏唤醒与锁屏焦点置顶**：
   - 息屏（`mWakefulness=Dozing`）下由 `AlarmManager.setAlarmClock` 触发强提醒 `A2` 时，即使测试包未开启「后台弹出界面」（`MIUIOP(10021)=ignore`，触发 `MIUILOG- Permission Denied Activity` 拦截 `FullScreenActivity`），**`A2` 凭借 `PROMOTED_ONGOING` 依然成功点亮息屏 AOD 焦点卡片（[sp5-aod-a2-focus.png](file:///D:/Code/BaiduSyncdisk/todo-assistant/docs/android-v1.2/evidence/sp5-aod-a2-focus.png)，`AODView aodTitle=" 强提醒"`），并在亮屏锁屏界面占据置顶焦点通知位（`MiuiKeyguardNotificationInteractor: focusNotifsHeight=257.0, firstNormalNotifIndex=1`）**！
   - 核查正式包 `com.todoassistant` 的 `appops`：`USE_FULL_SCREEN_INTENT: allow` 且 **`MIUIOP(10021): allow`**、**`MIUIOP(10020): allow`**，因此在正式包中不仅 `A2` 焦点置顶生效，锁屏全屏响铃页 `AlarmActivity` 同样可正常弹出。
2. **MIUI 私有权限自动检测突破（取代人工复选框）**：
   - 真机实测在 Android 17 / HyperOS 4.0 普通应用沙箱内调用：
     ```kotlin
     val aom = context.getSystemService(AppOpsManager::class.java)
     val checkOp = AppOpsManager::class.java.getMethod(
         "checkOpNoThrow", Int::class.javaPrimitiveType, Int::class.javaPrimitiveType, String::class.java
     )
     val mode = checkOp.invoke(aom, opCode, Process.myUid(), context.packageName) as Int
     ```
     完全不受 Hidden API 拦截，返回值与系统设置开关 100% 实时对应（`0 = MODE_ALLOWED`，`1 = MODE_IGNORED`）：
     - `op = 10008`：**自启动**（正式包实测：`allow`）
     - `op = 10020`：**锁屏显示**（正式包实测：`allow`）
     - `op = 10021`：**后台弹出界面**（正式包实测：`allow`；测试包未开实测：`ignore`）
     - `op = 10033`：**焦点通知 / 超级岛**（正式包实测：`allow`）
   - **定稿收益**：v1.1 可靠性中心里因无法检测而被迫让用户手动打勾的 3 个「人工自查项」（导致用户在系统里早就开了权限、App 内却仍报黄色警告），在 v1.2 中可直接升级为**全自动实时检测**！

---

## 6. SP-6：控制中心磁贴弹窗修复与一键添加磁贴

1. **`TileService.showDialog` 吞按钮缺陷真机实锤**：
   - 复现现网 `QuickTimerTileService.kt:165` 写法（`.setItems(...)` 后调用 `.setMessage(...)`）：点击控制中心磁贴后弹出的系统对话框（[sp6-tile-showdialog-bug.png](file:///D:/Code/BaiduSyncdisk/todo-assistant/docs/android-v1.2/evidence/sp6-tile-showdialog-bug.png)）**完全丢失了 `+10 分钟 / 完成 / 取消计时` 三个操作项**，只剩标题、倒计时文本和「关闭」按钮。
2. **`TilePanelActivity` 半透明面板验证通过**：
   - 改用 Android 14+ 标准 `startActivityAndCollapse(PendingIntent)` 启动半透明底部/居中卡片 Activity（[sp6-tile-panel-activity.png](file:///D:/Code/BaiduSyncdisk/todo-assistant/docs/android-v1.2/evidence/sp6-tile-panel-activity.png)）：控制中心自动收起并在 **14ms** 内弹出完整操作面板，`+10 分 / 完成 / 取消计时` 按钮清晰可点。
3. **`StatusBarManager.requestAddTileService` 验证通过**：
   - 调用后立即弹出 HyperOS 原生「将功能块添加到“快捷设置”」对话框（[sp6-request-add-tile-dialog.png](file:///D:/Code/BaiduSyncdisk/todo-assistant/docs/android-v1.2/evidence/sp6-request-add-tile-dialog.png)），提供**左侧 1×1 纯图标**与**右侧 2×1 宽胶囊（带标题与动态副标题）**两种尺寸单选。设置页引导文案将明确推荐勾选右侧宽尺寸样式。

---

## 7. 测试包卸载与真机零残留核验记录（2026-12-02 21:26）

| 核验项 | 核验命令 | 实测结果 |
| --- | --- | --- |
| 测试包已彻底卸载 | `pm list packages \| grep todoassistant` | 仅剩 `package:com.todoassistant`（`com.todoassistant.spike` 已完全移除） |
| 活跃通知零残留 | `dumpsys notification` 检索 `com.todoassistant.spike` | `NotificationRecord` 数量 = **`0`** |
| 系统勿扰与显示设置还原 | `settings get global zen_mode` / `ui_night_mode` / `font_scale` | `zen_mode=1`、`ui_night_mode=1`、`font_scale=1.1`（与基线 `baseline-env.txt` 完全一致） |
| 控制中心磁贴还原 | `settings get secure sysui_qs_tiles` | 与测试前基线逐字符 100% 一致 |
| `/data/local/tmp` 临时文件清理 | `ls -la /data/local/tmp/` | 本次验证产生的 `.sh` / `.txt` / `.xml` / `.png` 全部清理完毕 |
| 正式包渠道与用户配置完好 | `dumpsys notification` 检查 `com.todoassistant` 全部 7 个 `*_v2` 渠道 | `reminder_v2` / `confirm_v2` / `alarm_v2` / `timer_done_v2` / `deadline_v2` / `timer_live_v2` / `quiet_v2` 的 `mImportance` 与 `mUserLockedFields` 与测试前分毫不差 |
