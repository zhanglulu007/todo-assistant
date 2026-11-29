# 待办助手 TodoAssistant

可靠提醒 + 确认机制 + 局域网无感双向同步 + 双端系统集成 + DeepSeek 自然语言与语音助手的原生待办应用。

| 目录 | 内容 |
|---|---|
| `docs/` | 产品与架构设计文档（[docs/design.md](docs/design.md)） |
| `spec/` | 两端共享协议规范（`protocol.md`、`data-model.md`、`recurrence.md`、`ai-assistant.md`）、中国法定节假日表（`holidays_cn.json`）与 7 份黄金测试向量（`spec/vectors/*.json`） |
| `android/` | Android 端：Kotlin + Jetpack Compose（Material 3，包名 `com.todoassistant`，`minSdk 34` / `compileSdk 37`，`0.5.0-m4`） |
| `windows/` | Windows 端：C# / .NET 10 + WinUI 3（Windows App SDK 1.8，免打包自包含）+ 内嵌 Kestrel 同步服务 |
| `tools/sync-fuzzer/` | 跨节点真实 Kestrel + SQLite WAL 随机并发同步一致性压测工具 |

当前已完成阶段：**M0（环境与技术验证）→ M1（单机核心）→ M2（局域网双向同步）→ M3（系统集成）→ M4（DeepSeek 文字/语音智能助手）**（见 `docs/design.md` §8）。

## 快速构建与测试

```powershell
# Windows 单测 + Debug/Release 构建
dotnet test windows/TodoAssistant.Tests/TodoAssistant.Tests.csproj
dotnet build windows/TodoAssistant.sln -c Debug
dotnet build windows/TodoAssistant.sln -c Release

# Android 单测 + Debug APK 构建
Push-Location android; .\gradlew.bat testDebugUnitTest assembleDebug; Pop-Location

# 跨节点随机并发同步一致性压测
dotnet run --project tools/sync-fuzzer/SyncFuzzer.csproj -c Release -- --seed 20261128 --rounds 250 --clients 2
```
