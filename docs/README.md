# 文档目录 (Documentation)

本目录存放 **待办助手 (TodoAssistant)** 的产品架构、界面设计规范及历史里程碑设计归档。

## 核心文档

| 文档 | 说明 |
|---|---|
| [design.md](design.md) | 整体产品定位、双原生技术架构、数据模型、局域网同步、系统集成与 AI 助手设计总览（`v1.6.0`） |
| [ui-design-system.md](ui-design-system.md) | 双端统一 iOS 风格界面设计系统（色彩、排版、组件、交互、动效、品牌图标与超级岛卡片视觉规范） |
| [hyperos4-widget-stack-and-island-plan.md](hyperos4-widget-stack-and-island-plan.md) | HyperOS 4 免 Root 原生小组件堆叠（`miuiWidget` 双轨架构）与国行超级岛白名单（Shizuku 路径 A）真机调研与 `v1.4.0` 实现验收 |
| [hyperos4-ai-key-design.md](hyperos4-ai-key-design.md) | HyperOS 4 物理 AI 键免 Root 接管（evdev 守护 + 瞬时自动点击）、X 轴硬件 Prebaked 震感与顶部语音悬浮卡片设计（`v1.5.0`） |
| [../CHANGELOG.md](../CHANGELOG.md) | `v1.0.0` – `v1.6.0` 完整版本更新日志 |

## 跨端协议规范与测试向量（`spec/`）

| 文档 | 说明 |
|---|---|
| [../spec/data-model.md](../spec/data-model.md) | 跨端实体字段、SQLite 表结构、HLC 与确定性实例 ID 规范 |
| [../spec/protocol.md](../spec/protocol.md) | 局域网同步协议 v1（配对 URI、AES-256-GCM / HMAC-SHA256、HTTP/WS 端点、mDNS/UDP 发现） |
| [../spec/recurrence.md](../spec/recurrence.md) | 8 种触发规则、催办状态机、夜间静默时段、统一「需要处理」口径与农历/节假日规则 |
| [../spec/ai-assistant.md](../spec/ai-assistant.md) | DeepSeek Function Calling 工具定义、ASR 语音转写与离线解析降级规范 |
| [../spec/vectors/](../spec/vectors/) | 9 份跨端共享黄金测试向量（Android 与 Windows 单元测试直接校验） |
| [../spec/drafts/v2-model-extensions.md](../spec/drafts/v2-model-extensions.md) | 面向 `v2.0` 的跨端模型演进 RFC 草案（优先级、置顶、无提醒截止日、子任务提醒与附件） |

## 客户端开发指南

| 文档 | 说明 |
|---|---|
| [../android/README.md](../android/README.md) | Android 端（Kotlin + Jetpack Compose）构建、测试、ADB 调试与里程碑清单 |
| [../windows/README.md](../windows/README.md) | Windows 端（.NET 10 + WinUI 3）构建、发布、防火墙规则与本地数据路径 |
| [../tools/sync-fuzzer/README.md](../tools/sync-fuzzer/README.md) | 跨节点随机并发同步一致性压测工具使用说明 |

## 历史版本设计归档（`archive/`）

以下目录保留 Android 端重大版本迭代的架构设计、HyperOS 4.0 真机调研结论、交互稿与验收记录（真机原始截图与设备 dump 已脱敏移除）：

| 目录 | 说明 |
|---|---|
| [archive/android-v1.1/](archive/android-v1.1/README.md) | Android `v1.1` 系统集成界面改造、交互易用性升级与 HyperOS 超级岛 Spike 调研 |
| [archive/android-v1.2/](archive/android-v1.2/README.md) | Android `v1.2` 系统勿扰分级策略、定制通知卡片、桌面小部件精确重构与真机验收报告 |
| [archive/windows-v1.5-v1.6/](archive/windows-v1.5-v1.6/README.md) | Windows 桌面端 `v1.5.1`–`v1.6.0`（M0–M5）全量稳定性、视觉、交互、功能与工程化升级规划归档 |
