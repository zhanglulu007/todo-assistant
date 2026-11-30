# 待办助手 TodoAssistant

可靠提醒 + 确认机制 + 局域网无感双向同步 + 双端系统集成 + DeepSeek 自然语言与语音助手的原生待办应用。

| 目录 | 内容 |
|---|---|
| `docs/` | 产品与架构设计文档（[docs/design.md](docs/design.md)） |
| `spec/` | 两端共享协议规范（`protocol.md`、`data-model.md`、`recurrence.md`、`ai-assistant.md`）、中国法定节假日表（`holidays_cn.json`）与 7 份黄金测试向量（`spec/vectors/*.json`） |
| `android/` | Android 端：Kotlin + Jetpack Compose（Material 3，包名 `com.todoassistant`，`minSdk 34` / `targetSdk 36` / `compileSdk 37`，**`v1.0.0`**） |
| `windows/` | Windows 端：C# / .NET 10 + WinUI 3（Windows App SDK 1.8，免打包自包含，**`v1.0.0`**）+ 内嵌 Kestrel 同步服务 |
| `tools/sync-fuzzer/` | 跨节点真实 Kestrel + SQLite WAL 随机并发同步一致性压测工具 |
| `tools/release.ps1` | 双端一键测试、构建、打包与 Windows 部署发版脚本 |

当前版本：**`v1.0.0` 正式版**（见 [CHANGELOG.md](CHANGELOG.md)）。已完成 **M0（环境与技术验证）→ M1（单机核心）→ M2（局域网双向同步）→ M3（系统集成）→ M4（DeepSeek 文字/语音智能助手）→ 双端统一 iOS 风格 UI/UX 重构**（架构设计见 [docs/design.md](docs/design.md) 与 [docs/ui-design-system.md](docs/ui-design-system.md)）。

## 快速构建、测试与发版

```powershell
# Windows 单测 + Debug/Release 构建
dotnet test windows/TodoAssistant.Tests/TodoAssistant.Tests.csproj -c Release
dotnet build windows/TodoAssistant.sln -c Release

# Android 单测 + Lint + Release APK 构建
Push-Location android; .\gradlew.bat testDebugUnitTest lintDebug assembleRelease --no-configuration-cache; Pop-Location

# 跨节点随机并发同步一致性压测
dotnet run --project tools/sync-fuzzer/SyncFuzzer.csproj -c Release -- --seed 20261128 --rounds 250 --clients 2

# 一键打包正式版（输出至 releases/v1.0.0/，加 -DeployWindows 可同时部署并切换 Windows 正式版）
powershell -NoProfile -ExecutionPolicy Bypass -File .\tools\release.ps1 -Version 1.0.0
```
