# TodoAssistant — Windows Client & LAN Sync Server

Windows 11 native client and always-on LAN sync server for **待办助手 / TodoAssistant** (`v1.6.0`), built with **.NET 10 + WinUI 3 (Windows App SDK 1.8, unpackaged self-contained)** and embedded **Kestrel**.

## Implemented Milestones

- **M0 (Spikes & QA Infrastructure)**: Unpackaged WinUI 3 shell with Mica & tray icon (`H.NotifyIcon.WinUI`), single-instance activation, WinRT `ToastNotificationManager` with short AUMID (`TodoAssistant.App`) & COM cold-start callbacks, embedded Kestrel `/api/v1/ping`, Win32 `DnsServiceRegister` mDNS (with `Makaretu.Dns.Multicast.New` fallback), elevated firewall helper (`add-firewall-rule.ps1`), `--data-dir` / `--no-tray` isolated test launches, sanitized demo DB fixture generator (`windows/tools/fixtures/`), and UI pixel/UIA audit harness (`windows/tools/ui-audit/`).
- **M1 (Single-Device Core)**: `TodoAssistant.Core` domain (`HlcClock`, `RecurrenceEngine` with `Ical.Net` + `lunar-csharp` + 2026–2027 Chinese workdays/holidays, `ReminderStateMachine`, SQLite WAL repository), `TodoAssistant.Presentation` testable orchestrator & coordinator layer, `ReminderOrchestratorService` (6-hour rolling expansion + sleep-resume catch-up summary + midnight `DayChanged` rollover), `Alt+Shift+Space` global hotkey Quick-Add window, and Fluent UI (`今天` / `全部` / `计时` / `智能助手` / `系统诊断` / `设置`).
- **M2 (LAN Bidirectional Sync)**:
  - **Crypto & Merge Engine** (`TodoAssistant.Core/Sync/`): `SyncCrypto` (HMAC-SHA256, AES-256-GCM, `PairingUri`), `SyncMergeEngine` (LWW + canonical SHA-256 digest), `PairingSessionManager` (5-minute single-use sessions), `SyncProtocolProcessor` (including FK `400 orphan_reference` handling and 10-minute WS upgrade replay cache), and DPAPI-encrypted `sync_peers` secrets (`shared_secret_enc`).
  - **Server, WebSocket & UDP Discovery**: Authenticated encrypted `POST /api/v1/pair`, `/api/v1/sync/pull`, `/api/v1/sync/push`, `GET /api/v1/ws` (ordered `hello`, 300ms coalesced `data_changed` without origin echo, atomic per-device socket replacement), UDP `52818` `TODOASSIST_DISCOVER 1` responder & debounced `TODOASSIST_ONLINE` announcer, and automatic local Toast/scheduler cancellation on both local and remote mutations.
  - **QR Pairing UI**: Pure-C# QR code dialog (`Net.Codecrete.QrCodeGenerator`) in **设置 → 局域网同步与配对** with countdown timer, copyable pairing URI, paired device list, and instant auto-close on pairing completion.
- **M3 (System Integration)**:
  - **Quiet Hours & Daily Missed Summary (D5 Full Integration)**: Configurable overnight 「夜间静默时段」 with optional `alarm` bypass; suppressed notifications deliver silently (`SuppressPopup = true`) into Action Center, defer subsequent nag cycles to quiet-hours end via `QuietHoursEngine.ComputeDeferredNextFireMs`, defer digest delivery if scheduled inside quiet hours, and coalesce post-quiet bursts into a single summary Toast.
  - **Enhanced System Tray**: One-click timer template submenu (`一键开始计时`), live 「夜间静默时段」 toggle, `TaskbarCreated` auto-recreation preserving cached counts, active-window-only quiet tooltip (`静默中（至 HH:mm）`), deduplicated overtime timer counts, and Toast failure feedback.
- **M4 (DeepSeek Natural Language & Voice Assistant)**:
  - **LLM Function Calling & Offline Fallback** (`TodoAssistant.Core/Ai/`): `LlmTodoClient` (`deepseek-flash` default, 7 tools + lunar/holiday/active-task context), `OfflineNaturalLanguageParser` (100% pass on all 34 shared offline parse vectors + 3 normalization vectors), and `AiOperationExecutor`.
  - **Voice Input (ASR)**: Pure Win32 `winmm.dll` 16kHz 16-bit mono WAV recorder (`VoiceRecorderService`) + `AsrClient` supporting DeepSeek native `POST /v1/tools/asr` (strictly using `LlmBaseUrl`) and optional OpenAI-compatible `/v1/audio/transcriptions` (strictly isolated `asrApiKey`), plus pre-recording ASR configuration checks and `Win+H` system dictation hint.
  - **Fluent UI & DPAPI Security**: Dedicated `智能助手` page (`AiAssistantPage`), `QuickAddWindow` (`Alt+Shift+Space`) inline AI parse, per-operation preview checkboxes + `ContentDialog` double-confirmation for `delete_task`, and Windows DPAPI (`CryptProtectData`, CurrentUser) encryption in `%LOCALAPPDATA%\TodoAssistant\ai_secrets.json` (never synced).
- **v1.5.1 (Hotfix — Reliability, Presentation Layer & Design System)**:
  - Extracted `TodoAssistant.Presentation` & `TodoAssistant.Presentation.Tests`; fixed Toast cold-start activation queuing (`S-01`), D5 quiet-hours silent delivery & nag deferral (`S-02`), unarchive / schedule reconciliation / `A → B → A` tombstone resurrection synced with `spec/recurrence.md` and Android (`S-03`), wake catch-up coalescing & atomic dedup (`S-04/S-05/S-06`), local Toast cancellation + terminal/idempotency guards (`N-17/N-18`), UI-thread ASR parsing (`S-07`), centralized `DialogService` (`S-08`), mDNS & `winmm` interop safety (`S-11/S-12`), startup/global crash recovery (`N-36/N-37`), and full Light/Dark theme + dark dialog smoke overrides (`U-01/U-02/N-09`, 10/10 pixel assertions).
- **v1.5.2 (Stability, Energy, Security & Correctness)**:
  - Added versioned SQLite schema migrations (`v2`–`v5`) with automatic pre-migrate `VACUUM INTO backups/` and read-only fallback (`E-03`), `Cache=Private` unified PRAGMAs (`S-18`), `SettingsStore` IO retry & corrupt backup preserving `deviceId` (`S-19`), DPAPI-encrypted `sync_peers` (`S-29`), batched sync event logging & periodic pruning/checkpoint/vacuum (`S-14/S-15`), zero-idle tray timers & hidden-to-tray working-set reclamation (`S-13/N-14/S-17`), local-only ad-hoc timers + legacy quick-timer cleanup (`F-23/N-28`), Modern Standby S0ix + clock-jump resume detection (`S-34`), Task Manager `StartupApproved\Run` check (`S-36`), per-monitor DPI min-size updates (`S-38`), rolling file logs + sanitized diagnostic ZIP bundle (`E-08`), task-timezone editor round-trip (`N-19`), reopen nag resumption (`N-20`), and cross-platform pre-05:00 preset & NL parser edge-case alignment (`N-21/S-32`).
- **v1.5.3 (M3 UI & Interaction Refactor)**:
  - **Streamlined Navigation & Shell**: 5-item nav (`今天 / 计划 / 计时 / 助手 ‖ 设置` with health-dot badge & embedded `高级与诊断`), floating zero-shift global overlay banner queue (`BannerQueueService`, Warning/Error never auto-dismiss + Copy Details), unified `UndoService` (`Ctrl+Z` + 8s hover-pausable countdown bar), window bounds/page persistence, configurable close-to-tray behavior, and custom global hotkey recorder (`HotkeyRecorderBox`).
  - **Master-Detail & Progressive Editor**: 420px right-hand `TaskDetailPane` (with inline edit, clickable URLs, next-5 fire preview, device-attributed history timeline, skipped occurrence recovery) and progressive 5-intent `TaskEditorDialog` (smart night-avoiding default time, 300ms live offline NL preview, past-time warnings, subtask rename/reorder, colored 8-palette tag toggles, draft discard protection).
  - **Refactored Pages & QuickAdd**: Today 7-day date strip, merged recurring overdue rows (`已错过 N 次`) + one-click batch complete/snooze with atomic undo, Upcoming (`接下来`) preview, shared `TimerCard` (`+5/+10/完成/取消`), Plan persisted filters & next-fire default sort, AI 20-turn local conversation history (`ai_turns.json`) + per-item outcome badges + 60s failed-audio retry, categorized searchable Settings, and continuous-entry `速记` (`Enter` stays open, `Shift+Enter` closes).
  - **Quality Gates**: Added `windows/tools/ui-audit/check-m3-gates.ps1` enforcing copy consistency, `RelativeTimeFormatter` usage, `UserFacingError` sanitization, typography tokens, and theme color hygiene in CI.
- **v1.5.4 (M4 Feature Parity & Desktop-Native Productivity)**:
  - **4-Segment Plan Page & Sorting (`F-01` / `F-07`)**: `即将到来` (14-day grouped timeline + pinned overdue), `收件箱`, `全部` (with `进行中/已归档` switch & 4 persisted sort orders: `下次提醒` / `创建时间` / `标题` / `类型`, archived always last), and `已完成` (30-day history + load more), with midnight rollover.
  - **Arbitrary Date/Time Reschedule (`F-03`)**: Unified `RescheduleFlyoutHelper` (`改到…` / `安排…`) with `CalendarView`, quick time chips (`09:00/12:00/15:00/18:00/20:00`), custom `TimePicker`, live offline NL parser (`ParseRescheduleTargetMs`), optional task due-time update for `Once`/`Deadline`, and `R` keyboard shortcut.
  - **Multi-Select Batch Operations & Rich Search (`F-04` / `F-08`)**: Multi-select mode (`Ctrl+A` / `Ctrl+Click` / row context menu) with floating batch action bar (`完成 / 推迟 / 打标签 / 归档 / 删除 / 取消`) backed by single-transaction repository APIs & atomic `Ctrl+Z` undo; Plan search spans title, notes, subtasks (`json_each`), and tag names with match highlighting; TitleBar Global Search (`Ctrl+F`) groups top 8 hits (`今天 / 即将到来 / 其他 / 已归档`).
  - **Tag Manager & Timer Enhancements (`F-05` / `N-15` / `F-15` / `F-25`)**: `TagManagerDialog` (usage-count sort, rename with HLC advance, same-name merge, 8-color edit, soft-delete + undo, color reassignment); timer template emoji (`TimerEmojiGuesser` 1:1 Android port) & local `timer_template_meta` custom ordering, duplicate/icon/reorder context menu, and always-on-top draggable `FloatingTimerWindow` (up to 3 stacked).
  - **Tray Mini-Panel, Taskbar Integration & Type-Differentiated Toasts (`F-09` / `N-12` / `F-10` / `N-11` / `F-21` / `F-30` / `F-32`)**: 368×492 auto-hide `TrayMiniPanelWindow`, tray `今天待办（N）` submenu, 3-state dynamic tray icon (normal / overdue red dot / active timer orange ring), Win32 Jump List (`--action=quickadd|new|timer:<id>`) + `ITaskbarList3` overlay badge; per-type Toast action buttons (`alarm`/`confirm`/`notify`/`timer +5/+10`/`lead`), looping alarm sounds (`Notification.Looping.Alarm*`), multi-window extra quiet hours (`QuietHoursExtraWindowsJson`), and lockscreen/Toast privacy mode (`PrivacyHideToastTitle`).
  - **Onboarding, Cross-Platform Backup/Restore & Update Checker (`F-11` / `F-22` / `F-14` / `F-17`)**: 4-step first-launch `OnboardingDialog` (4-state notification & `StartupApproved` reachability + Focus Assist guidance + QR pairing + starter timers), Android-interoperable JSON `LocalBackupBundle` export/import, Excel-ready UTF-8 BOM CSV export, daily automatic SQLite `VACUUM INTO` snapshots (7-day retention) with safe `.pre-restore` recovery, and weekly read-only GitHub Releases update check.
- **v1.6.0 (M5 Cross-Platform Alignment & Engineering Quality)**:
  - **9/9 Shared Golden Vectors & `ReminderPresentation` (`E-02a` / `E-07b`)**: Ported pure-domain `ReminderPresentation` (`TodoAssistant.Core/Presentation/`) passing all 42 golden cases in `spec/vectors/presentation_vectors.json` (bringing Windows to 9/9 golden vectors), unified ring/status tones across Today, Plan, `TaskRow`, and `TrayMiniPanelWindow`, and added dual-platform completeness gate `check-golden-vectors.ps1` in CI and release pipelines.
  - **Snapshot-Based `UndoToken` (`E-02b` / `I-09b` / `N-61`)**: Implemented `UndoToken` hierarchy (`OccurrenceUndoToken`, `TaskArchiveUndoToken`, `TaskDeleteUndoToken`, `TaskCreateUndoToken`, `InboxScheduleUndoToken`, `TaskRescheduleUndoToken`, `TagDeleteUndoToken`, `BatchTagAssignUndoToken`, `BatchUndoToken`) with atomic single-transaction `TodoRepository.UndoAsync(...)` (cleaning up spawned `INTERVAL` next occurrences, reviving auto-deleted ad-hoc timer tasks, restoring exact snapshots, and logging `reopen` with `{"undo":true}`) wired across all App undo call sites.
  - **DST Recurrence Parity (`E-02c`)**: Aligned `TimeZoneHelper.LocalDateTimeToUtcMs` & `RecurrenceEngine` with `java.time` (full gap shift on spring-forward + earlier UTC offset on fall-back overlap), added 4 `America/New_York` DST golden cases to `spec/vectors/recurrence_vectors.json` verified on both Windows & Android, added `FREQ=YEARLY` test coverage, and aligned UI default nag interval to `1..180` minutes.
  - **ICS Calendar Export & Localhost Subscription (`F-16`)**: Added RFC 5545 `IcsCalendarExporter` (60-day read-only export with virtual recurring expansion & `VALARM`) and optional loopback-only token-authenticated `GET /api/v1/calendar.ics?token=<hex>` subscription endpoint on Kestrel.
  - **Completion Statistics & 30-Day Trend (`F-19`)**: Added read-only `GetCompletionStatsAsync` (from `action_logs`) driving `本周完成 N · 连续 M 天` on `TodayPage` and a 30-day completion bar trend + on-time rate card on `AllTasksPage` Completed segment.
  - **Core Refactoring, `.editorconfig`, v2 RFC & Release Automation (`E-09` / `F-20` / `E-10`)**: Split large Core files (`TodoRepository` & `OfflineNaturalLanguageParser`) cleanly into logical `partial` files, added repo-root `.editorconfig`, drafted `spec/drafts/v2-model-extensions.md`, and automated `RELEASE_NOTES.md` extraction in `tools/release.ps1`.
  - **Full Audit Hardening & Stability Polish**: Closed all 52 audit findings (7 P0, 25 P1, 20 P2), including `AlarmRingDurationSeconds` silent-replace enforcement, deterministic cold-start Toast replay ordering before startup catch-up, async zero-crash graceful shutdown (`< 300ms`), `TaskbarIntegrationService` 24B x64 `PropVariant` & STA COM safety, WS replay case normalization, RFC 5545 ICS `STATUS:CONFIRMED` & `CalendarMode.Off` filtering, responsive `900px` split-pane / compact `TimerCard` / `FlowWrapPanel` Plan filters, QuickAdd NL carry-over & evening preset deduplication, `TrayMiniPanelWindow` parity, and removal of unreachable `DiagnosticsPage` dead code (296/296 unit tests, 0 M3 gate violations with zero exemptions).

## Build, Test & Run

From the repository root (`todo-assistant/`):

```powershell
# Unit & golden-vector tests (Core + Presentation) + Static Quality & Vector Completeness Gates
dotnet test windows/TodoAssistant.Tests/TodoAssistant.Tests.csproj -c Release
dotnet test windows/TodoAssistant.Presentation.Tests/TodoAssistant.Presentation.Tests.csproj -c Release
powershell -NoProfile -ExecutionPolicy Bypass -File .\windows\tools\ui-audit\check-m3-gates.ps1
powershell -NoProfile -ExecutionPolicy Bypass -File .\windows\tools\ui-audit\check-golden-vectors.ps1

# Build Release x64 & Publish self-contained x64 bundle
dotnet build windows/TodoAssistant.sln -c Release -p:Platform=x64
dotnet publish windows/TodoAssistant.App/TodoAssistant.App.csproj -c Release -p:Platform=x64 -o "$env:LOCALAPPDATA\Programs\TodoAssistant"

# Launch installed Release build (normal window / background tray / isolated test directory)
& "$env:LOCALAPPDATA\Programs\TodoAssistant\TodoAssistant.App.exe"
& "$env:LOCALAPPDATA\Programs\TodoAssistant\TodoAssistant.App.exe" --background
& "$env:LOCALAPPDATA\Programs\TodoAssistant\TodoAssistant.App.exe" --data-dir "$env:TEMP\todoassistant-test" --no-tray
```

## Windows Firewall Rule

The LAN sync server listens on TCP `52817` (HTTP/WS) and UDP `52818` (discovery fallback / online broadcast). Configure via **设置 → 配置 Windows 防火墙规则 (UAC)** or Administrator PowerShell:

```powershell
powershell -NoProfile -ExecutionPolicy Bypass -File .\windows\tools\add-firewall-rule.ps1
```

## Local Data Paths

- Settings & persistent `deviceId` (UUIDv7): `%LOCALAPPDATA%\TodoAssistant\settings.json`
- SQLite database (WAL mode, schema v5): `%LOCALAPPDATA%\TodoAssistant\todoassistant.db`
- Encrypted AI API keys (DPAPI CurrentUser, never synced): `%LOCALAPPDATA%\TodoAssistant\ai_secrets.json`
- Local-only AI conversation history (last 20 turns, never synced): `%LOCALAPPDATA%\TodoAssistant\ai_turns.json`
- Rolling application logs (5 MB × 5 files): `%LOCALAPPDATA%\TodoAssistant\logs\app-YYYYMMDD.log`
- Daily automatic SQLite snapshots (7-day retention), pre-migration backups & exported diagnostic bundles: `%LOCALAPPDATA%\TodoAssistant\backups\`
- Startup & crash diagnostics: `%LOCALAPPDATA%\TodoAssistant\startup-trace.log`, `*.log`
