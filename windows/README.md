# TodoAssistant — Windows Client & LAN Sync Server

Windows 11 native client and always-on LAN sync server for **待办助手 / TodoAssistant** (`v1.5.0`), built with **.NET 10 + WinUI 3 (Windows App SDK 1.8, unpackaged self-contained)** and embedded **Kestrel**.

## Implemented Milestones

- **M0 (Spikes)**: Unpackaged WinUI 3 shell with Mica & tray icon (`H.NotifyIcon.WinUI`), single-instance activation, WinRT `ToastNotificationManager` with short AUMID (`TodoAssistant.App`) & COM cold-start callbacks, embedded Kestrel `/api/v1/ping`, Win32 `DnsServiceRegister` mDNS (with `Makaretu.Dns.Multicast.New` fallback), and elevated firewall helper (`add-firewall-rule.ps1`).
- **M1 (Single-Device Core)**: `TodoAssistant.Core` domain (`HlcClock`, `RecurrenceEngine` with `Ical.Net` + `lunar-csharp` + 2026–2027 Chinese workdays/holidays, `ReminderStateMachine`, SQLite WAL repository), `ReminderOrchestratorService` (6-hour rolling expansion + sleep-resume catch-up summary), `Alt+Shift+Space` global hotkey Quick-Add window, and Fluent UI (`今天` / `全部` / `计时` / `设置` / `诊断`).
- **M2 (LAN Bidirectional Sync)**:
  - **Crypto & Merge Engine** (`TodoAssistant.Core/Sync/`): `SyncCrypto` (HMAC-SHA256, AES-256-GCM, `PairingUri`), `SyncMergeEngine` (LWW + canonical SHA-256 digest), `PairingSessionManager` (5-minute single-use sessions), `SyncProtocolProcessor`, and SQLite `sync_peers` table.
  - **Server, WebSocket & UDP Discovery**: Authenticated encrypted `POST /api/v1/pair`, `/api/v1/sync/pull`, `/api/v1/sync/push`, `GET /api/v1/ws` (live `data_changed` push + `ping`/`pong`), UDP `52818` `TODOASSIST_DISCOVER 1` responder & `TODOASSIST_ONLINE` announcer on startup / sleep wake / network change, and automatic local Toast/scheduler cancellation when occurrences are completed/snoozed on Android.
  - **QR Pairing UI**: Pure-C# QR code dialog (`Net.Codecrete.QrCodeGenerator`) in **设置 → 局域网同步与配对** with countdown timer, copyable pairing URI, paired device list, and instant auto-close on pairing completion.
- **M3 (System Integration)**:
  - **Quiet Hours & Daily Missed Summary** (`QuietHoursEngine` + `ReminderOrchestratorService`): Configurable overnight quiet hours with optional `alarm` bypass (silently logs fires without disturbing), plus daily missed/unconfirmed digest Toast on scheduled time, startup, and sleep resume.
  - **Enhanced System Tray**: One-click timer template submenu (`一键开始计时`) and live DND toggle (`免打扰模式`) right from the taskbar tray icon, synchronized with Settings UI.
- **M4 (DeepSeek Natural Language & Voice Assistant)**:
  - **LLM Function Calling & Offline Fallback** (`TodoAssistant.Core/Ai/`): `LlmTodoClient` (`deepseek-flash` default, 7 tools + lunar/holiday/active-task context), `OfflineNaturalLanguageParser` (100% pass on all 31 shared M4 vectors), and `AiOperationExecutor`.
  - **Voice Input (ASR)**: Pure Win32 `winmm.dll` 16kHz 16-bit mono WAV recorder (`VoiceRecorderService`) + `AsrClient` supporting DeepSeek native `POST /v1/tools/asr` (shared key) and optional OpenAI-compatible `/v1/audio/transcriptions`.
  - **Fluent UI & DPAPI Security**: Dedicated `智能助手` page (`AiAssistantPage`), `QuickAddWindow` (`Alt+Shift+Space`) inline AI parse, per-operation preview checkboxes + `ContentDialog` double-confirmation for `delete_task`, and Windows DPAPI (`CryptProtectData`, CurrentUser) encryption in `%LOCALAPPDATA%\TodoAssistant\ai_secrets.json` (never synced).
- **v1.1 (Cross-Platform Spec & State Machine Alignment)**:
  - Synchronized `ReminderStateMachine` with v1.1 shared spec (`spec/recurrence.md` & `spec/vectors/nag_policy_vectors.json`): deadline lead-reminder snooze semantics (preserving `PENDING` and remaining lead/due triggers), terminal state guards, and D3 `notify` timer auto-completion on due.
  - Synchronized `QuietHoursEngine.ComputeDeferredNextFireMs` with D5 quiet-hours nag deferral (`spec/vectors/dnd_summary_vectors.json`).
- **v1.2 (Unified Attention Semantics & Quiet Hours Terminology)**:
  - Added `AttentionRules` (`TodoAssistant.Core/Recurrence/AttentionRules.cs`) passing all 9 shared golden vector suites including `spec/vectors/attention_vectors.json` (Decision D11: `notify`-only tasks never inflate overdue counts or daily summaries).
  - Unified in-app quiet-hours terminology to 「夜间静默时段」 across Settings and tray UI (Decision D18, 100% wire-compatible).
- **v1.3 (Unified "05 琉璃叠卡" Brand Icon Sync)**:
  - Synchronized `Assets/app.png` (256×256) and multi-DPI `Assets/app.ico` (16/24/32/48/64/128/256) to match Android's layered frosted-glass "05 琉璃叠卡" icon across title bar, taskbar, system tray, Toast notifications, and Start Menu shortcut.
- **v1.4 (Release Baseline Alignment)**:
  - Aligned Windows release version (`v1.4.0`) and verification gates (`TodoAssistant.Tests` + `SyncFuzzer`) with the Android `v1.4.0` HyperOS 4 stacking widget & Super Island release, maintaining 100% LAN sync wire compatibility.
- **v1.5 (Release Baseline Alignment)**:
  - Aligned Windows release version (`v1.5.0`) and verification gates (`TodoAssistant.Tests` + `SyncFuzzer`) with the Android `v1.5.0` HyperOS 4 physical AI Key & floating voice card release, maintaining 100% LAN sync wire compatibility.

## Build, Test & Run

From the repository root (`todo-assistant/`):

```powershell
# Unit & golden-vector tests
dotnet test windows/TodoAssistant.Tests/TodoAssistant.Tests.csproj

# Build Debug / Release & Publish self-contained x64 bundle
dotnet build windows/TodoAssistant.sln -c Debug
dotnet build windows/TodoAssistant.sln -c Release
dotnet publish windows/TodoAssistant.App/TodoAssistant.App.csproj -c Release -p:Platform=x64 -o "$env:LOCALAPPDATA\Programs\TodoAssistant"

# Launch installed Release build (normal window / background tray)
& "$env:LOCALAPPDATA\Programs\TodoAssistant\TodoAssistant.App.exe"
& "$env:LOCALAPPDATA\Programs\TodoAssistant\TodoAssistant.App.exe" --background
```

## Windows Firewall Rule

The LAN sync server listens on TCP `52817` (HTTP/WS) and UDP `52818` (discovery fallback / online broadcast). Configure via **设置 → 配置 Windows 防火墙规则 (UAC)** or Administrator PowerShell:

```powershell
powershell -NoProfile -ExecutionPolicy Bypass -File .\windows\tools\add-firewall-rule.ps1
```

## Local Data Paths

- Settings & persistent `deviceId` (UUIDv7): `%LOCALAPPDATA%\TodoAssistant\settings.json`
- SQLite database (WAL mode): `%LOCALAPPDATA%\TodoAssistant\todoassistant.db`
- Crash logs (if any): `%LOCALAPPDATA%\TodoAssistant\*.log`
