# 待办助手 (TodoAssistant) — Android

Native Kotlin + Jetpack Compose (Material 3) Android client for **待办助手 / TodoAssistant** (`com.todoassistant`, `minSdk = 34`, `compileSdk = 37`, `targetSdk = 36`).

This milestone (**M0**) contains the application shell, persistent RFC 9562 UUIDv7 device identity, and two real-device technical spikes accessible under **设置 → 开发者 / 诊断**:

- **Spike 1 — Reliable Exact Alarms on HyperOS**: `AlarmManager.setAlarmClock()`, high-importance notification channel (`提醒`) with `完成` / `10分钟后` actions, full-screen strong-reminder activity (`FullScreenAlarmActivity`), Room `spike_alarm_log` persistence with cold-start detection, boot/time-change rescheduling (`BootReceiver`), and a live 6-item HyperOS permission guide.
- **Spike 2 — LAN mDNS Discovery & Ping**: API 34+ `NsdManager.registerServiceInfoCallback` discovery for `_todoassist._tcp` with `WifiManager.MulticastLock`, manual `host:port` override, `GET /api/v1/ping` via OkHttp with RTT and clock-offset (`serverTime - (sendTime + rtt / 2)`) reporting, and a live `ConnectivityManager.NetworkCallback` monitor.

## Prerequisites

- JDK 21 (`JAVA_HOME` configured)
- Android SDK (`ANDROID_HOME` configured, platform `android-37.0`, build-tools `37.0.0` or `36.1.0`)

## Build & Unit Tests

Run inside `android/` (PowerShell):

```powershell
# Run JVM unit tests (UUIDv7 monotonicity/RFC 9562 + Ping protocol & MockWebServer)
.\gradlew.bat testDebugUnitTest

# Build debug APK
.\gradlew.bat assembleDebug

# Both in one command
.\gradlew.bat testDebugUnitTest assembleDebug
```

Debug APK output: `app\build\outputs\apk\debug\app-debug.apk`.

## Install & Run on Real Device (ADB)

Replace `$serial` with your device serial or wireless ADB address (e.g. `192.168.50.7:33413`):

```powershell
$adb = "$env:ANDROID_HOME\platform-tools\adb.exe"
$serial = "192.168.50.7:33413"

# Connect (wireless ADB)
& $adb connect $serial

# Install debug APK
& $adb -s $serial install -r .\app\build\outputs\apk\debug\app-debug.apk

# Grant runtime notification permission
& $adb -s $serial shell pm grant com.todoassistant android.permission.POST_NOTIFICATIONS

# Launch app
& $adb -s $serial shell am start -n com.todoassistant/.MainActivity
```

## ADB Debug Commands (Spike 1 Verification)

`DebugScheduleReceiver` is declared in `app/src/debug/` only (never shipped in release builds) and logs under tag `TodoAlarmSpike`.

```powershell
# Schedule a normal test alarm in 15 seconds
& $adb -s $serial shell am broadcast `
  -a com.todoassistant.DEBUG_SCHEDULE `
  -n com.todoassistant/.reminder.DebugScheduleReceiver `
  --ei seconds 15 --ez strong false

# Schedule a strong (full-screen intent) test alarm in 20 seconds
& $adb -s $serial shell am broadcast `
  -a com.todoassistant.DEBUG_SCHEDULE `
  -n com.todoassistant/.reminder.DebugScheduleReceiver `
  --ei seconds 20 --ez strong true

# Schedule a 1-minute alarm (defaults: minutes=1, seconds=0, strong=false)
& $adb -s $serial shell am broadcast `
  -a com.todoassistant.DEBUG_SCHEDULE `
  -n com.todoassistant/.reminder.DebugScheduleReceiver

# Inspect registered AlarmClock entries in AlarmManager
& $adb -s $serial shell dumpsys alarm | Select-String -Pattern "todoassistant" -Context 1,3

# Simulate background process death (DO NOT use `am force-stop`, which Android intentionally uses to cancel all app alarms)
& $adb -s $serial shell am kill com.todoassistant

# Read Spike 1 logs (schedule, fire delay, cold-start flag, notification actions, boot reschedule)
& $adb -s $serial logcat -d -s TodoAlarmSpike

# Clear logcat before a new test run
& $adb -s $serial logcat -c
```

## Manual Verification Checklist (HyperOS / Xiaomi 15)

1. Open **设置 → 开发者 / 诊断** and verify all 6 permission items (especially **忽略电池优化** and **小米自启动管理**; also lock the app in Recents).
2. Schedule a `+5 分钟` or `+30 分钟` alarm, lock the screen (or simulate Doze via `adb shell dumpsys deviceidle force-idle`), and verify firing delay and notification delivery.
3. Tap **完成** and **10分钟后** on the notification (and on the full-screen strong-reminder screen) to confirm Room state transitions (`done` / `snoozed` + rescheduled `+10 分钟`).
4. Start the Windows sync server on the same LAN, tap **开始发现** to verify `_todoassist._tcp` discovery + TXT records (`id`, `v`, `name`), and tap **Ping** to confirm RTT and clock offset.
