# 待办助手 (TodoAssistant) — Android

Native Kotlin + Jetpack Compose (Material 3) Android client for **待办助手 / TodoAssistant** (`com.todoassistant`, `minSdk = 34`, `compileSdk = 37`, `targetSdk = 36`, `versionName = 1.6.0`, `versionCode = 10600`).

## Implemented Milestones

- **M0 (Spikes)**: `AlarmManager.setAlarmClock()` exact alarms on HyperOS, high-importance notification channel, full-screen strong-reminder activity (`FullScreenAlarmActivity`), boot/time-change rescheduling (`BootReceiver`), API 34+ `NsdManager` discovery, `NetworkMonitor`, and HyperOS permission diagnostics.
- **M1 (Single-Device Core)**: Pure Kotlin `HlcClock`, `RecurrenceEngine` (all 8 trigger types incl. `lib-recur` RRULE, `cn.6tail:lunar` lunar calendar, bundled 2026–2027 Chinese workdays/holidays), `ReminderStateMachine`, Room SQLite schema & repository, primary + pre-armed backup exact alarms, and Material 3 UI.
- **M2 (LAN Bidirectional Sync)**:
  - **Crypto & Wire Spec**: Pure JVM `SyncCrypto` (HMAC-SHA256 key derivation & request/response signing, AES-256-GCM envelope encryption, `PairingUri`), `SyncModels` & `SyncDigest`, Room `sync_peers` + `local_seq` indexes, and hardware-backed `AndroidKeyStore` secret encryption (`SecretStorage`).
  - **Sync Engine & Discovery**: Incremental `pull -> LWW merge -> push -> digest check -> full-sync fallback`, endpoint resolution (`manual/Tailscale` → `lastKnown` → mDNS `_todoassist._tcp` → UDP `52818` `TODOASSIST_DISCOVER 1`), foreground authenticated WebSocket (`/api/v1/ws`), and UDP `TODOASSIST_ONLINE` listener.
  - **All Automatic Triggers**: Local mutation (2s debounce), app foreground, network/Wi-Fi/VPN changes (`NetworkMonitor`), notification actions (`完成`/`推迟`/`跳过` immediate push), **1.5s pre-fire quick check** (`OccurrenceAlarmReceiver`) with local alert dispatch (`LocalFireAlertDispatcher`), periodic 15-min WorkManager (`@HiltWorker`), boot sync (`BootReceiver`), and manual pull-to-refresh.
  - **Offline QR Pairing UI**: CameraX + ZXing QR scanner + paste-code fallback in `PairingScreen`, plus **局域网同步** management card in `SettingsScreen`.
- **M3 (System Integration)**:
  - **System Calendar (`CalendarContract`)**: Dedicated local calendar (`"待办助手"`), `calendar_event_mappings` with SHA-256 content-hash deduplication, honoring per-task `off` / `display` / `remind` modes.
  - **Home Screen Widgets (`Jetpack Glance 1.2.0`)**: `TodayTasksWidget` (solar + lunar header, reactive Room Flow updates, one-tap complete + M2 sync, `+` QuickAdd, HyperOS-safe layout & minute countdown), `TimerWidget` (running timer banner / balanced 2×2 idle preset grid + custom widget config), and `QuickAddWidget` (1×1 quick launch).
  - **Quick Settings Tiles (`TileService`)**: `QuickAddTileService` (`添加待办`) and `QuickTimerTileService` (`一键计时`, with `+10 分钟` extension when running and `TilePreferencesActivity` customization).
  - **Share & Text Selection (`QuickAddActivity`)**: Translucent Material 3 sheet (`QuickAddSheet`) handling `ACTION_SEND` (`text/plain`) and `ACTION_PROCESS_TEXT` (`添加为待办`), with inline offline/AI natural language parsing.
  - **Quiet Hours & Daily Missed Summary**: `QuietHoursEngine` (overnight window + silent delivery + deferred nag repeat + optional `alarm` bypass) and `MissedSummaryScheduler` / `DigestNotifier` daily digest (`08:30` default).
- **M4 (DeepSeek Natural Language & Voice Assistant)**:
  - **LLM Function Calling & Offline Fallback**: `LlmTodoClient` (`POST /v1/chat/completions`, default `deepseek-flash`, 7 standardized tools with lunar/holiday/active-task context) + pure-Kotlin `OfflineNaturalLanguageParser` passing all 34 shared offline parse vectors + 3 normalization vectors in `spec/vectors/nl_parser_vectors.json`.
  - **Voice Input (ASR)**: `WavVoiceRecorder` (`AudioRecord` 16kHz 16-bit mono PCM WAV) + `AsrClient` supporting DeepSeek native `POST /v1/tools/asr` (shared API key), optional OpenAI-compatible `/v1/audio/transcriptions`, and Android system `RecognizerIntent` fallback.
  - **Preview Confirmation & Security**: Dedicated `助手` tab (`AiAssistantScreen`) + `QuickAddSheet` smart parse, per-operation checkboxes, mandatory secondary `AlertDialog` confirmation for `delete_task`, and hardware `AndroidKeyStore` encryption for API keys (never synced).
- **v1.1 (System Surfaces, UX Overhaul & HyperOS 4.0 Hardening)**:
  - **Unified Presentation & Reliability Foundation**: Pure-Kotlin `ReminderPresentation` model (backed by `spec/vectors/presentation_vectors.json`), Room v4 → v5 migration (ephemeral timer flags), `UndoToken` snapshot-based undo/restore across tabs, `AppStartup` idempotent boot/unlock initialization, `DailyMaintenanceScheduler` (`00:00:30` daily rollover), tiered alarm scheduling (`setAlarmClock` vs `setExactAndAllowWhileIdle`), and `LocalFireAlertDispatcher` so online PC sync never suppresses phone notifications/alarms.
  - **Notification, Live Updates & HyperOS Super Island**: v2 notification channel architecture (`NotificationChannelRegistry`, `ReminderNotifier`, `TimerNotifier`, `DigestNotifier`), zero-FGS Android 16/17 promoted Live Updates (`FLAG_PROMOTED_ONGOING` + `Notification.ProgressStyle` + `TimerProgressScheduler`), experimental HyperOS Focus Notification (`HyperIslandSupport` / `HyperIslandParamBuilder`), dedicated `AlarmRingerService` (`.setSilent(true)` against HyperOS ringtone override) & lock-screen `FullScreenAlarmActivity`.
  - **Navigation, Onboarding & Accessibility**: 4-tab layout (`今天` / `计划` / `计时` / `设置`) + `LaunchRequest` deep-link routing, `TaskDetailSheet`, 4-step `OnboardingScreen`, 7-item **提醒可靠性中心** (`ReliabilityScreen` + `TestReminderReceiver`), progressive `TaskEditorScreen` (with `"不限次数"` & custom nag stepper), and 1.5× large-font accessibility pass verified on Xiaomi 15 (HyperOS 4.0 / Android 17).
- **v1.2 (System DND Strategy, Custom Shade Cards & Native XML Widget Redesign)**:
  - **System DND & Delivery Engine**: Real-time `SystemDndMonitor` + pure-JVM `DeliveryPlanner` + Room v6 `dnd_silenced_log`, 3-tier DND routing (`by_ack` default), `ReminderHapticsPlayer` throttled double-pulse vibration, N13 post-DND silent digest, `SettingsDndStrategyScreen` with Android 14+ single-app policy access shortcut, `MiuiAppOpsInspector` real-time MIUI permission detection, and in-place protection of existing `*_v2` channels.
  - **Unified Attention & Custom Shade Cards**: Cross-platform `AttentionRules` (`spec/vectors/attention_vectors.json`) + `AttentionCounter`, 3-tier `LockscreenPrivacy` + D17 action auth, single-card `NOTIFIED_DIGEST` badge consolidation, and redesigned HyperOS-native custom `RemoteViews` notification cards (`NotificationCardRenderer`, `TimerLiveForegroundService` with `FOREGROUND_SERVICE_IMMEDIATE`, 40dp semantic icon, 19.5dp title, 31dp live chronometer, 7dp rounded progress bar, and tall 46dp full-capsule buttons).
  - **Desktop Widgets & QS Tile Panel**: Native XML `RemoteViews` inside Glance `SizeMode.Exact` (`WidgetThemeSpec` light/dark + bounded `fontScale`): `TimerWidget` circular gradient ring dial (`TimerDialBitmapRenderer`) with `5分/15分/25分` idle pills & active `+10分`/`完成` capsules; `TodayTasksWidget` breathable 4-row layout (`34dp` rows + `4dp` gaps, zero pill clipping, soft highlight only on active timers & strong alarms, dedicated `3×2`/`4×2` medium layout); translucent Compose `TilePanelActivity` replacing `AlertDialog` on `QuickTimerTileService`.
- **v1.3 (05 Glass Card Brand Icon, 4-Mode Super Island & Live Card Polish)**:
  - **Adaptive & Monochrome Icon**: Redesigned app icon (`ic_launcher_background.xml`, `ic_launcher_foreground.xml`, `ic_launcher_monochrome.xml`) and translucent layered Super Island glyph (`ic_stat_glass_check.xml`) in the unified "05 琉璃叠卡" visual identity.
  - **4-Mode Live Display & Super Island Refinement**: Added `island_only`（「仅超级岛」）alongside `native`（「岛+浮卡」）, `coexist`（「双卡共存」）, and `custom`（「仅彩色卡」）, new Compose floating overlay `IslandOverlayActivity`, 8-segment full-thickness gradient progress bar (`<= 9` segments, `>= 40‰` min width) with hollow sapphire-white ring tracker (`progressTrackerGlassRingIcon`), Android 17 `STYLE_ICON_AND_TEXT` + solid primary `EMPHASIS_PRIMARY` Done pill, `AlarmRingerService` Super Island promotion companion, and refined `LiveUpdateDiagnostics` / `ReliabilityInspector`.
- **v1.4 (HyperOS 4 Native Widget Stacking, Shizuku `param_v2` Super Island & 05 Glass Card Coexistence)**:
  - **Dual-Track Desktop Widgets**: Kept free-resizable `TodayTasksWidgetReceiver` (default `3×3`, no `miuiWidget`) alongside dedicated HyperOS 4 native stackable providers `TodayTasksStack2x2WidgetReceiver` (`2×2`), `TodayTasksStack4x2WidgetReceiver` (`4×2`), and `TimerShortcutsWidgetReceiver` (`2×2`, `miuiWidget="true"`), with sectioned in-app one-tap `requestPinAppWidget` buttons in `SettingsWidgetsScreen` and Xiaomi 18 `150×150dp` tight-grid fixes (auto-fit `TimerWidget` dial ring & two-row `TodayTasksWidget` compact header).
  - **Optional Rootless Shizuku Path A Super Island**: Integrated `dev.rikka.shizuku:api` & `provider` (`13.1.5`), `ShizukuAvailability`, and `XmsfFirewallController` (1–2ms Shell transaction + AIDL fallback, ~450ms transient window with `NonCancellable` restore, startup self-heal, and one-tap MiPush recovery), strictly mutually exclusive with Path B Live Updates and silently falling back when Shizuku is absent.
  - **Native `param_v2` & 1:1 Three-Row "05 琉璃叠卡" Polish**: Fixed `HyperIslandSupport.supportsDynamicIsland()` (`Settings.Global` primary), refined `HyperIslandParamBuilder` (`chatInfo` with `appIconPkg="none"`, circular `actions`, continuous gradient `progressInfo`), upgraded `NotificationCardRenderer` to the 1:1 three-row glass card, isolated `TIMER_LIVE_CAPSULE` on `CHANNEL_QUIET_V2` with `isShowNotification=false` to prevent HyperOS alerting-section aggregation auth failures, and routed Coexist taps directly to task detail.
- **v1.5 (HyperOS 4 Physical AI Key, X-Axis Prebaked Haptics & Floating Voice Card)**:
  - **Rootless Shizuku AI Key Daemon**: Added `AiKeyDaemonService` (`com.todoassistant:ai_key_daemon`, UID 2000), `IAiKeyDaemon.aidl`, `AiKeyGestureDetector`, `PinnedShortcutParser`, `AiKeyController`, and `SettingsAiKeyScreen` — read-only blocking evdev `0x02b1` reader (zero idle CPU, never `EVIOCGRAB`), independent double-click / long-press / extended single-click slots, automatic backup & one-tap restore of HyperOS `double_click_mi_ai_key` / `long_press_mi_ai_key`, and transient in-process `UiAutomation` auto-tap (defaulting double-click to Alipay pinned mini-program 「胖乖生活 · 扫一扫」).
  - **X-Axis Hardware Prebaked Haptics**: Replaced legacy open-loop `oneshot` buzz with `cmd vibrator_manager synced -B -f -u 50 prebaked` (`USAGE_HARDWARE_FEEDBACK`) and 5 curated `AiKeyHapticStyle` presets (`清脆机械` default, `快门弹跳`, `轻柔刻度`, `清脆双点`, `沉稳低频`) with live click/long-press preview in Settings.
  - **Top-Anchored Notification-Style Floating Voice Card (`AiVoiceOverlayActivity`)**: Added translucent top-anchored Compose voice card (zero overlay permission needed, independent task excluded from recents) supporting hold-to-talk release stop, 1.5s VAD auto-stop, live waveform, in-card plan preview/confirm/undo, refined error/retry states, swipe-up dismiss, and `AiAssistantViewModel.aiConfigLoaded` cold-start race fix.
- **v1.5.1–v1.5.2 (Cross-Platform Spec & Semantic Parity)**:
  - Synchronized `TodoRepository` with the `spec/recurrence.md` `S-03` task-edit tombstone resurrection rule (`A → B → A` schedule round-trips cleanly resurrect matching occurrence tombstones with fresh HLC).
  - Synchronized `OfflineNaturalLanguageParser` with the expanded 34-case `spec/vectors/nl_parser_vectors.json` (`S-32`: `明晚`, anchored search prefix, lunar `二十[一-九]`, leading `零` minutes, single-char `分`).
  - Synchronized `ReminderStateMachine`, `AiOperationExecutor`, and `QuickAddSheet` with the `N-21` early-morning preset rule (`00:00–04:59` resolves 「明早 / 明天 09:00」 to today `09:00` and labels 「今晚」 as 「今天 20:00」).
- **v1.5.3 (Pure Native XML Widgets & Battery / Wakeup Optimization)**:
  - **Zero-Glance Native Widgets**: Removed `androidx.glance` dependencies, ProGuard reflection rules, and `TodoGlanceColors`, migrating all 5 desktop widget providers (`TodayTasksWidgetReceiver`, `TodayTasksStack2x2WidgetReceiver`, `TodayTasksStack4x2WidgetReceiver`, `TimerShortcutsWidgetReceiver`, `QuickAddWidgetReceiver`) onto pure `AppWidgetProvider` (`BaseNativeWidgetProvider`) + responsive `RemoteViews` (`WidgetThemeSpec.buildResponsiveRemoteViews`), eliminating Jetpack Glance `SessionWorker`'s ~45s Partial WakeLocks. Added Direct Boot locked placeholder (`widget_locked_placeholder.xml`), light/dark widget surface/danger drawables, `onConfigurationChanged` system theme refresh, one-time per-`versionCode` API 35+ dynamic previews with legacy Glance job cleanup, `updatePeriodMillis = 0`, and 1%-quantized `LruCache` dial bitmaps (`TimerDialBitmapRenderer`).
  - **Screen-Aware Power & Background Wakeup Governance**: Added `ScreenStateTracker` + `SystemIntegrationCoordinator` screen ON/OFF gating so active countdowns pause 1-minute RTC wakeups while screen is off (instant catch-up on wake), emit zero progress alarms for HyperOS Path A (`HyperChronometer`) when screen is off, and skip unchanged routine Path A reposts (`TimerNotifier.shouldSkipPathARepost`); moved `ActiveTimerCard` / `TaskDetailSheet` 1s UI ticks into `repeatOnLifecycle(STARTED)`; tuned `SyncWorker` to 60-minute unmetered-by-default periodic sync with quiet-hours & 30-min screen-off idle skipping, paired-foreground-only UDP listening, synchronized active-network filtering in `NetworkMonitor`, single-flight `AppStartup` coalescing, and unit tests in `PowerOptimizationPolicyTest`.
- **v1.5.4 (Dual-Platform Version Sync & Full JSON Backup Interoperability)**:
  - Synchronized Android release metadata (`versionName = 1.5.4`, `versionCode = 10504`) alongside Windows M4 (`v1.5.4`), maintaining 100% compatibility across LAN sync protocol v1 and `LocalBackupBundle` JSON backup import/export.
- **v1.6.0 (M5 Dual-Platform Alignment & DST Golden Vectors)**:
  - Synchronized Android release metadata (`versionName = 1.6.0`, `versionCode = 10600`) alongside Windows M5 (`v1.6.0`), verified against the expanded `spec/vectors/recurrence_vectors.json` (4 new `America/New_York` DST spring-forward/fall-back cases) and the dual-platform 9/9 golden-vector completeness gate.

## Prerequisites

- JDK 21 (`JAVA_HOME` configured)
- Android SDK (`ANDROID_HOME` configured, platform `android-37.0`, build-tools `37.0.0` or `36.1.0`)

## Build & Unit Tests

Run inside `android/` (PowerShell):

```powershell
# Run JVM unit tests (all 9 golden vectors + OkHttp MockWebServer tests) and Lint
.\gradlew.bat testDebugUnitTest lintDebug --no-configuration-cache

# Build Debug / Release APK (R8 minified + shrunk)
.\gradlew.bat assembleDebug
.\gradlew.bat assembleRelease --no-configuration-cache
```

APK outputs:
- Debug: `app\build\outputs\apk\debug\app-debug.apk`
- Release: `app\build\outputs\apk\release\app-release.apk` (uses `android/keystore.properties` if present, otherwise falls back to local debug keystore for seamless sideload upgrades)

## Install & Debug Commands (ADB)

```powershell
$adb = "$env:ANDROID_HOME\platform-tools\adb.exe"
$serial = "<device-ip>:<wireless-port>"

& $adb connect $serial
& $adb -s $serial install -r .\app\build\outputs\apk\debug\app-debug.apk
& $adb -s $serial shell pm grant com.todoassistant android.permission.POST_NOTIFICATIONS
& $adb -s $serial shell am start -n com.todoassistant/.MainActivity

# Debug-only ADB sync hooks (app/src/debug/ only, tag: TodoSyncDebug)
& $adb -s $serial shell am broadcast -a com.todoassistant.DEBUG_PAIR -n com.todoassistant/.sync.DebugSyncReceiver --es uri "todoassist://pair?..."
& $adb -s $serial shell am broadcast -a com.todoassistant.DEBUG_SYNC -n com.todoassistant/.sync.DebugSyncReceiver
& $adb -s $serial logcat -d -s TodoSync TodoSyncDebug TodoAlarmProd
```
