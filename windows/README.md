# TodoAssistant — Windows Client & LAN Sync Server (M0)

Windows 11 native client and always-on LAN sync server for **待办助手 / TodoAssistant**, built with **.NET 10 + WinUI 3 (Windows App SDK 1.8, unpackaged self-contained)** and embedded **Kestrel**.

## Prerequisites

- **OS**: Windows 11 (22H2 / build 22621+ recommended for Mica) or Windows 10 19041+
- **SDK**: [.NET 10 SDK](https://dotnet.microsoft.com/) (`10.0.404` or newer)

## Solution Structure

```text
windows/
├─ TodoAssistant.sln
├─ TodoAssistant.Core/          # net10.0 class library (UUIDv7, settings, protocol DTOs, SQLite WAL, scheduler)
├─ TodoAssistant.App/           # WinUI 3 unpackaged desktop app + Kestrel LAN server + mDNS + Toast + Tray
├─ TodoAssistant.Tests/         # xUnit unit tests for TodoAssistant.Core
└─ tools/
   └─ add-firewall-rule.ps1     # Elevated helper script adding inbound TCP 52817 / UDP 52818 rules
```

## Build

From the repository root (`todo-assistant/`):

```powershell
dotnet build windows/TodoAssistant.sln -c Debug
```

For Release:

```powershell
dotnet build windows/TodoAssistant.sln -c Release
```

## Test

```powershell
dotnet test windows/TodoAssistant.Tests/TodoAssistant.Tests.csproj
```

## Run

Normal launch (opens main window + creates system tray icon):

```powershell
.\windows\TodoAssistant.App\bin\x64\Debug\net10.0-windows10.0.22621.0\win-x64\TodoAssistant.App.exe
```

Background launch (minimized to system tray):

```powershell
.\windows\TodoAssistant.App\bin\x64\Debug\net10.0-windows10.0.22621.0\win-x64\TodoAssistant.App.exe --background
```

## Windows Firewall Rule

The LAN sync server listens on `0.0.0.0:52817` (TCP) and reserves UDP `52818` for M2 discovery fallback.

You can configure the firewall either from the **诊断 / 设置** page (`添加防火墙规则 (UAC)`) or from an **Administrator PowerShell**:

```powershell
# Default: Private network profile (per spec/protocol.md)
powershell -NoProfile -ExecutionPolicy Bypass -File .\windows\tools\add-firewall-rule.ps1

# Optional: if your home Wi-Fi/Ethernet is currently set to the Public network profile
powershell -NoProfile -ExecutionPolicy Bypass -File .\windows\tools\add-firewall-rule.ps1 -Profile Private,Public
```

> **Note**: If your LAN adapter is marked as **Public (公用网络)** in Windows Settings → Network & internet, Windows Firewall will block inbound connections from your phone on rules scoped only to `Private`. Either switch your home network to **Private (专用网络)** or pass `-Profile Private,Public`.

## Self-Contained Publish

Publish an unpackaged, self-contained Windows x64 build (bundles both .NET 10 runtime and Windows App SDK runtime):

```powershell
dotnet publish windows/TodoAssistant.App/TodoAssistant.App.csproj `
  -c Release `
  -r win-x64 `
  --self-contained true `
  -o windows/publish
```

Then run:

```powershell
.\windows\publish\TodoAssistant.App.exe
```

## Local Data Paths

- Settings & persistent `deviceId` (UUIDv7): `%LOCALAPPDATA%\TodoAssistant\settings.json`
- SQLite database (WAL mode): `%LOCALAPPDATA%\TodoAssistant\todoassistant.db`

## M0 Quick Verification

1. **Ping endpoint**:
   ```powershell
   curl.exe --noproxy "*" http://localhost:52817/api/v1/ping
   ```
   Expected JSON shape (`spec/protocol.md`):
   ```json
   {"app":"todoassistant","protocol":1,"deviceId":"...","deviceName":"...","platform":"windows","serverTime":1764316800000}
   ```
2. **mDNS discovery**: App advertises `_todoassist._tcp.local.` with TXT `id=<deviceId>`, `v=1`, `name=<deviceName>` via native Win32 `DnsServiceRegister` (falling back automatically to `Makaretu.Dns.Multicast.New` if needed).
3. **Native Toast (Spike A)**: Uses WinRT `ToastNotificationManager` with explicit short AUMID (`TodoAssistant.App`) and in-process COM `INotificationActivationCallback` (`HKCU\Software\Classes\AppUserModelId\TodoAssistant.App` + `CLSID\LocalServer32`) so notifications work cleanly on both standard and elevated / `EnableLUA=0` Windows sessions. Open the **诊断** page and test `立即发送测试提醒` and `10 秒后提醒`; verify `完成` / `10分钟后` callbacks both while running and after closing/exiting the app.
