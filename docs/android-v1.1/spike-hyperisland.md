# HyperOS 超级岛（Focus Notification）与 Android 16/17 Live Update 真机调研结论（T-B4）

> **调研设备**：Xiaomi 15 (`24129PN74C`, `dada`)
> **系统版本**：HyperOS 4.0 (`OS4.0`) / Android 17 (API 37)
> **被测包**：`com.todoassistant` `v1.1.0` (`versionCode=10100`, Release)
> **调研日期**：2026-12-02

---

## 1. 能力探测与权限核实

| 检查项 | 真机实测值 | 结论 |
| --- | --- | --- |
| `Settings.System.getInt("notification_focus_protocol", 0)` | `3` | HyperOS 4.0 超级岛协议 v3 已启用 |
| `content://miui.statusbar.notification.public` -> `canShowFocus` | `true` | 应用具备焦点通知授权 |
| `NotificationManager.canPostPromotedNotifications()` | `true` | Android 16+ Live Update 权限已授权 |
| `Notification.FLAG_PROMOTED_ONGOING`（`dumpsys notification`） | **已置位** | 无前台服务（零 FGS）下成功晋升为实时活动 |
| 跳转设置 Action：`Settings.ACTION_APP_NOTIFICATION_PROMOTION_SETTINGS` | 解析至 `AppNotificationSettingsActivity` | 可用；原先 `ReliabilityInspector` 中手写的 `android.settings.MANAGE_APP_PROMOTED_NOTIFICATIONS` 无匹配 Activity，已统一修复 |

---

## 2. 实际渲染行为分析

### 2.1 状态栏超级岛与通知栏
1. **折叠小岛胶囊**：计时器启动后，顶部超级岛立即出现沙漏图标胶囊 `[⌛]`；未显示秒级数字。
2. **日志根因**：`logcat` 中 `DynamicIslandEventCoordinator` 日志显示，HyperOS 4.0 忽略了第三方未进白名单应用传入的自定义 `miui.focus.param` JSON，改为将符合 Android 16+ 标准的 `FLAG_PROMOTED_ONGOING` + `Notification.ProgressStyle` 自动转换为系统焦点样式 `miui.focus.pic_liveupdate`。
3. **点击展开卡片 & 下拉通知栏**：
   - 展开后卡片与下拉通知栏 `ProgressStyle` 卡片均正常渲染，Chronometer 实时倒数准确，底部操作按钮（`+10 分钟` / `完成`）可正常触发且完成后 2 秒内胶囊与卡片同步收敛。
   - 需注意：**通知正文不应再写入静态剩余时间**（如 `"剩 14:59 · 至 09:54"`），否则会与上方实时跳动的 Chronometer 数值（如 `13:08`）自相矛盾；v1.1.0 修订版已改为仅展示 `"至 HH:mm 结束"`。

### 2.2 附带发现的 HyperOS 4.0 系统兼容陷阱（已纳入代码规避）
1. **`alarm_v2` 通道被系统强行回填默认铃声与震动**：即使创建渠道时设置了 `setSound(null, null)` 与 `enableVibration(false)`，HyperOS 4.0 在 `dumpsys notification` 中仍给 `alarm_v2` 赋予了 `StoneSkimming_preview` 与震动（`mUserLockedFields=34`）。因此 `AlarmRingerService` 的前台与全屏通知 Builder **必须显式调用 `.setSilent(true)`**，防止与 `MediaPlayer` + `Vibrator` 双重重叠。
2. **HyperOS 4.0 桌面（`com.miui.home`）Flutter 桥接 `RemoteViews` 两处严重缺陷**：
   - Glance `LazyColumn`（底层 `ListView` + `defaultWeight()`）在桌面高度塌陷为 `0px`，改为固定上限的分块 `Column` 后恢复正常；
   - `RemoteViews.setChronometer` + `setChronometerCountDown(true)` 未扣除 `SystemClock.elapsedRealtime()`，导致倒计时显示约 `100:xx:xx` 且每秒触发一次 `INFLATE_BUILD_BEGIN`。现已通过 `HyperIslandSupport.usesStaticWidgetTimerCountdown(context)` 在 Xiaomi/HyperOS 3/4 上自动回退为分钟级原生 Glance 文本（`TimerProgressScheduler` 按分钟翻页刷新），精准秒级倒计时仍由系统超级岛 / 实时活动通知与应用内页承担。

---

## 3. 架构结论与保留策略

- **主路径坚持 Android 16+ 标准 Live Update（`FLAG_PROMOTED_ONGOING` + `ProgressStyle` + 零 FGS）**：在 HyperOS 4.0 上无需厂商私有白名单即可稳定上岛并支持交互操作。
- **保留 `HyperIslandParamBuilder` 实验开关**：在支持的 HyperOS 设备（`protocolVersion >= 3`）上默认开启、不支持设备上在设置页置灰禁用，保持向前兼容。
- **清理过期卡片需覆盖双渠道**：进程重启后扫描清理遗留计时通知时，需同时覆盖 `timer_live_v2` 与 `timer_done_v2` 中带 `FLAG_ONGOING_EVENT` 的超时进行中卡片，避免遗留僵尸通知。
