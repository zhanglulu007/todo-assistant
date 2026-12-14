# HyperOS 4 物理 AI 键免 Root 接管与顶部语音悬浮卡片设计（v1.5.0）

本文档记录 **待办助手 (TodoAssistant) `v1.5.0`** 针对小米 18（HyperOS 4.0 / Android 17，支持独立实体 AI 键）实现的免 Root 物理 AI 键深度集成架构、X 轴马达硬件预置震感方案及顶部通知栏样式语音悬浮卡片设计。

---

## 1. 系统硬件与框架调研结论（小米 18 / HyperOS 4.0）

- **硬件事件通道**：AI 实体键上报在 `gpio-keys` 设备节点（动态探测，实机为 `/dev/input/event5`）的 `EV_KEY` 扫描码 `0x02b1`（十进制 `689`，Android 映射 `KEYCODE_690`），与音量加键（`0x0073`）共享同一输入设备，但与电源键（`pmic_pwrkey_resin_bark`）物理隔离。
- **HyperOS 4 原生规则**：`MiAiKeyRuleV2` 仅消费 `Settings.System` 中的 `double_click_mi_ai_key`（双击）与 `long_press_mi_ai_key`（长按），**原生未占用单击**；将对应键值设为 `none` 即可零冲突静音系统动作，删除或回写原值即可 100% 恢复出厂行为。
- **权限边界与零冲突原则**：
  - 守护进程运行在 Shizuku UserService（UID 2000 `shell`，`daemon = true`，独立进程 `com.todoassistant:ai_key_daemon`）；
  - 只读阻塞监听 `struct input_event`（24 字节 arm64 帧，空载 0% CPU），**严禁调用 `EVIOCGRAB`**，保证同设备上的 `VOLUME_UP` 完全不受影响；
  - 从 UID 2000 直接拉起目标应用 / 小程序 / 悬浮卡片，不受 Android 17 后台启动限制（BAL），即使 `com.todoassistant` 已被划掉后台仍可即时响应。

---

## 2. 架构设计

```mermaid
flowchart TB
    HW["/dev/input/eventX (0x02b1)"] -->|"只读阻塞 24B 帧"| Daemon["AiKeyDaemonService (UID 2000 · Shizuku daemon)"]
    Daemon --> Detector["AiKeyGestureDetector<br/>单击 / 双击 / 长按 + 松手时长"]
    Detector -->|"双击 / 单击 / 长按"| Haptic["X 轴硬件 Prebaked 震感<br/>cmd vibrator_manager -u 50 prebaked"]
    Detector -->|"双击默认"| App["打开目标应用 / 桌面小程序<br/>（如支付宝「胖乖生活」+ 瞬时 UiAutomation 自动点「扫一扫」）"]
    Detector -->|"长按默认"| Overlay["AiVoiceOverlayActivity<br/>顶部透明通知卡片式语音助手"]
    Detector -->|"按住说话 > 1.2s 松手"| OverlayStop["onNewIntent(stop)<br/>立即停录并转写规划"]
    AppUI["SettingsAiKeyScreen / AiKeyController"] <-->|"AIDL (IAiKeyDaemon)"| Daemon
```

### 2.1 零冲突手势检测与桌面小程序自动点击
- **`AiKeyGestureDetector`**：纯 JVM 状态机，支持单击、双击、长按三槽位独立绑定（默认双击超时 `300ms`、长按阈值 `480ms` 可调 `450/480/550ms`），当单击绑定为空时双击在第二次按下瞬间零延迟直出，避免与系统默认长按/双击产生冲突；支持「息屏防误触」默认保护（经 `IPowerManager.isInteractive()` 判定）。
- **桌面固定快捷方式发现（`PinnedShortcutParser`）**：解析 `dumpsys shortcut` 中带 `[Pin...]` 标记的桌面固定快捷方式（自动还原支付宝小程序 `alipays://platformapi/startapp?appId=...`），并在目标小程序配置 `autoTapText`（如「胖乖生活 · 扫一扫」）时，使用**瞬时进程内 `UiAutomation`**（携带 `FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES`、`FLAG_INCLUDE_NOT_IMPORTANT_VIEWS` 与 `FLAG_RETRIEVE_INTERACTIVE_WINDOWS`）仅在目标容器页（`XRiverActivity`）前台匹配节点并注入点击，确认进入目标页（`ToolsCaptureActivity`）后立即断开，不常驻无障碍服务。
- **配置持久化与一键安全恢复**：配置自动同步缓存至 `/data/local/tmp/todoassistant_ai_key_config.json`，开启前自动备份 `double_click_mi_ai_key` / `long_press_mi_ai_key` 原值；关闭接管或点击「关闭接管并恢复系统默认 AI 键」即完整还原系统设置并销毁守护进程。

### 2.2 X 轴线性马达硬件预置震感（Prebaked）
- 摒弃高通开环 `oneshot` 拖尾方波，改为调用 `cmd vibrator_manager synced -B -f -u 50 prebaked -b <effectId>`（`VibrationAttributes.USAGE_HARDWARE_FEEDBACK = 50`，非阻塞 `-B`，勿扰生效 `-f`）。
- 内置 5 套 `AiKeyHapticStyle` 震感预设（`清脆机械` / `快门弹跳` / `轻柔刻度` / `清脆双点` / `沉稳低频`），区分点击、长按确认与按住松手收尾三段触感，并经 `IAiKeyDaemon.previewHaptic(effectId)` 在设置页提供点选即时试震与「试震长按」。

### 2.3 顶部通知栏样式语音悬浮卡片（`AiVoiceOverlayActivity`）
- 沿用 `IslandOverlayActivity` 的透明无转场浮层方案（`Theme.TodoAssistant.Translucent`、`launchMode="singleTask"`、`taskAffinity=""`、`excludeFromRecents="true"`），**无需额外授权悬浮窗权限**即可在状态栏正下方以 `28dp` 圆角通知卡片弹簧滑出，完整保留用户当前前台应用上下文。
- 卡片内闭环支持：
  1. **正在聆听**：实时 15 柱声波动画 + 等宽计时胶囊，支持按住 AI 键 > 1.2s 松手停录、说完停顿 1.5s VAD 自动停录、手动「停止并识别」或「改用系统语音」；
  2. **转写与智能规划**：平滑展示识别文案与进度条；
  3. **待确认操作 / 查询结果**：卡片内直接勾选变更项并一键「确认执行」（删除操作保留二次确认弹窗），或直接浏览查询到的待办并点击跳转编辑；
  4. **执行成功与失败态**：执行完成支持一键 **「撤销」**（`TodoRepository.restore` + 小部件/超级岛同步）并在 3 秒无操作后自动收起；识别失败保留本地音频支持一键 **「重试识别」** / **「重新录音」** / **「改用系统语音」**，且全程支持上滑收起或点击空白关闭。
