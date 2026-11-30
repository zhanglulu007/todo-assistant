# 待办助手 (TodoAssistant) — Android

Native Kotlin + Jetpack Compose (Material 3) Android client for **待办助手 / TodoAssistant** (`com.todoassistant`, `minSdk = 34`, `compileSdk = 37`, `targetSdk = 36`, `versionName = 1.0.0`, `versionCode = 10000`).

## Implemented Milestones

- **M0 (Spikes)**: `AlarmManager.setAlarmClock()` exact alarms on HyperOS, high-importance notification channel, full-screen strong-reminder activity (`FullScreenAlarmActivity`), boot/time-change rescheduling (`BootReceiver`), API 34+ `NsdManager` discovery, `NetworkMonitor`, and 6-item HyperOS permission guide under **设置 → 开发者 / 诊断**.
- **M1 (Single-Device Core)**: Pure Kotlin `HlcClock`, `RecurrenceEngine` (all 8 trigger types incl. `lib-recur` RRULE, `cn.6tail:lunar` lunar calendar, bundled 2026–2027 Chinese workdays/holidays), `ReminderStateMachine`, Room v2 schema & repository, primary + pre-armed backup exact alarms, and complete Material 3 UI (`今天` / `全部` / `计时` / `设置` / 任务编辑器).
- **M2 (LAN Bidirectional Sync)**:
  - **Crypto & Wire Spec**: Pure JVM `SyncCrypto` (HMAC-SHA256 key derivation & request/response signing, AES-256-GCM envelope encryption, `PairingUri`), `SyncModels` & `SyncDigest`, Room v2 → v3 migration (`sync_peers` + `local_seq` indexes), and hardware-backed `AndroidKeyStore` secret encryption (`SecretStorage`).
  - **Sync Engine & Discovery**: Incremental `pull -> LWW merge -> push -> digest check -> full-sync fallback`, endpoint resolution (`manual/Tailscale` → `lastKnown` → mDNS `_todoassist._tcp` → UDP `52818` `TODOASSIST_DISCOVER 1`), foreground authenticated WebSocket (`/api/v1/ws`), and UDP `TODOASSIST_ONLINE` listener.
  - **All Automatic Triggers**: Local mutation (2s debounce), app foreground, network/Wi-Fi/VPN changes (`NetworkMonitor`), notification actions (`完成`/`推迟`/`跳过` immediate push), **1.5s pre-fire quick check** (`OccurrenceAlarmReceiver`), periodic 15-min WorkManager (`@HiltWorker`), boot sync (`BootReceiver`), and manual pull-to-refresh.
  - **Offline QR Pairing UI**: CameraX + ZXing QR scanner + paste-code fallback in `PairingScreen`, plus **局域网同步** management card in `SettingsScreen`.
- **M3 (System Integration)**:
  - **System Calendar (`CalendarContract`)**: Dedicated local calendar (`"待办助手"`), Room v3 → v4 `calendar_event_mappings` with SHA-256 content-hash deduplication, honoring per-task `off` / `display` / `remind` modes.
  - **Home Screen Widgets (`Jetpack Glance 1.2.0`)**: `TodayTasksWidget` (solar + lunar header, one-tap complete + M2 sync, `+` QuickAdd) and `TimerShortcutsWidget` (running timer banner + one-tap template launch).
  - **Quick Settings Tiles (`TileService`)**: `QuickAddTileService` (`添加待办`) and `QuickTimerTileService` (`一键计时`).
  - **Share & Text Selection (`QuickAddActivity`)**: Translucent Material 3 sheet handling `ACTION_SEND` (`text/plain`) and `ACTION_PROCESS_TEXT` (`添加为待办`).
  - **Live Updates Countdown**: API 36/37 native `Notification.ProgressStyle` + `setRequestPromotedOngoing(true)` + `setShortCriticalText` + chronometer countdown (`TimerLiveUpdateService` / `TimerLiveUpdateController`) with direct `完成` and `+10分钟` buttons.
  - **Quiet Hours & Daily Missed Summary**: `QuietHoursEngine` (overnight window + optional `alarm` bypass) and `MissedSummaryScheduler` / `MissedSummaryReceiver` daily digest (`08:30` default).
- **M4 (DeepSeek Natural Language & Voice Assistant)**:
  - **LLM Function Calling & Offline Fallback**: `LlmTodoClient` (`POST /v1/chat/completions`, default `deepseek-flash`, 7 standardized tools with lunar/holiday/active-task context) + pure-Kotlin `OfflineNaturalLanguageParser` passing all 31 shared vectors in `spec/vectors/nl_parser_vectors.json`.
  - **Voice Input (ASR)**: `WavVoiceRecorder` (`AudioRecord` 16kHz 16-bit mono PCM WAV) + `AsrClient` supporting DeepSeek native `POST /v1/tools/asr` (shared API key), optional OpenAI-compatible `/v1/audio/transcriptions`, and Android system `RecognizerIntent` fallback.
  - **Preview Confirmation & Security**: Dedicated `助手` tab (`AiAssistantScreen`) + `QuickAddActivity` smart parse, per-operation checkboxes, mandatory secondary `AlertDialog` confirmation for `delete_task`, and hardware `AndroidKeyStore` encryption for API keys (never synced).

## Prerequisites

- JDK 21 (`JAVA_HOME` configured)
- Android SDK (`ANDROID_HOME` configured, platform `android-37.0`, build-tools `37.0.0` or `36.1.0`)

## Build & Unit Tests

Run inside `android/` (PowerShell):

```powershell
# Run JVM unit tests (all 7 golden vectors + OkHttp MockWebServer tests) and Lint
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
