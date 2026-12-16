# RFC 草案：跨端数据模型与同步协议 v2 扩展候选（F-20）

> 状态：**Draft（仅供双端评审，尚未合入协议 v1）**
> 基准协议：`spec/data-model.md`（v1）、`spec/protocol.md`（v1）、`spec/recurrence.md`（v1）
> 目标：为后续 `v2.0` 周期评估 5 项需要变更跨端同步表的增强需求，明确模型变更、提醒口径影响、摘要兼容性及双端同步上线流程。

---

## 1. 背景与上线门槛

当前 `v1.x` 系列（含 `v1.6.0`）保持 `protocol_version = 1` 零破坏兼容：所有纯平台本地增强均通过独立本地表（如 `adhoc_timer_tasks`、`timer_template_meta`、`dnd_silenced_log`）实现，不影响 5 张同步表（`tasks` / `occurrences` / `tags` / `task_tags` / `action_logs`）及规范化 SHA-256 摘要。

下述 5 项候选能力涉及任务语义或跨端同步字段，**必须按以下四步流程推进，禁止单端先行写入**：

1. **规范评审**：在本文档定稿字段定义、边界语义与冲突解决规则；
2. **黄金向量**：在 `spec/vectors/` 新增或扩展对应向量，双端同时通过；
3. **协议协商**：在 `/api/v1/ping` 与 `/api/v1/pair` 暴露 `protocolMin` / `protocolMax`（或升级至 `/api/v2/`），避免新旧客户端互连产生字段静默丢失；
4. **双端同发迁移**：Android Room 迁移与 Windows `AppDatabase` 迁移（E-03）在同一发布版本同步上线。

---

## 2. 候选一：优先级 / 星标（`tasks.priority`）

### 2.1 拟定模型变更
- `tasks` 表新增列 `priority INTEGER NOT NULL DEFAULT 0`：
  - `0` = 普通（默认）
  - `1` = 低（可选，或仅提供二态星标 / 三档 `0=普通, 1=重要, 2=紧急`）
  - **推荐方案**：采用 **4 档整型 `0=无, 1=低, 2=中, 3=高`**（UI 可简化展示为「无 / 重要 / 紧急」三态，底层保留可扩展空间）。

### 2.2 与排序、注意口径（D11）的联动
- **注意口径（`AttentionRules`）**：`priority` **不改变** `AttentionClass` 分类。理由：提醒可靠性由 `ackMode`（`notify` / `confirm` / `alarm`）控制，避免出现「高优先级但 `notify` 任务意外触发强提醒或红点污染」的语义冲突。
- **排序联动**：
  - 计划页「全部」新增排序选项 `priority_desc`（优先级降序 → 下次提醒升序 → 标题）；
  - 默认排序 `next_reminder` 保持以时间为第一键，`priority` 仅作为同一时刻的次级排序键（tie-breaker）。
- **视觉规范**：仅当 `priority >= 2` 时在标题右侧显示克制旗标/星标徽章，避免满屏彩色噪音。

---

## 3. 候选二：置顶（`tasks.pinned_at_ms`）

### 3.1 拟定模型变更
- `tasks` 表新增列 `pinned_at_ms INTEGER NULL`（UTC epoch 毫秒；`NULL` 表示未置顶）。
- 使用时间戳而非布尔值的好处：多个置顶任务之间天然具备确定性排序（`pinned_at_ms DESC`，最近置顶靠前），无需额外排序列。

### 3.2 与排序、今天页的关系
- **今天页**：
  - **不突破分块边界**：「进行中的计时」与「需要处理」始终优先于普通今日待办；
  - 仅在「今天待办」与「收件箱」各自区块内，置顶项排在非置顶项之前（上限建议 UI 提示 ≤ 5 项，防止整个列表全部置顶失去意义）。
- **计划页「全部 / 收件箱」**：在任何排序模式下，未归档的置顶任务均排在同分区顶部（已归档任务仍恒置底，归档时可保留 `pinned_at_ms` 但不置顶）。

---

## 4. 候选三：无提醒截止日（Soft Deadline）

### 4.1 语义动机
部分长期目标（如「下月底前读完某本书」）需要记录截止日期供视图参考，但不希望弹出系统通知或进入每日错过汇总。

### 4.2 拟定模型变更（两种方案对比）
| 方案 | 定义 | 优点 | 缺点 |
|---|---|---|---|
| **方案 A（推荐）**：`tasks.reminder_enabled`（`bool`，默认 `true`） | 保持 `trigger_type = deadline` / `once`，当 `reminder_enabled = false` 时不生成 `next_fire_at_ms` | 不新增 `trigger_type` 枚举，兼容现有 `once` 与 `deadline` 两种场景 | 需同步更新 `ReminderStateMachine` 与 `AttentionRules` |
| **方案 B**：新增 `trigger_type = due_only` | 独立触发类型 | 枚举显式隔离 | 与 `deadline` 高度重叠，编辑器 5 意图心智变复杂 |

### 4.3 与注意口径和汇总的联动（按方案 A）
- `next_fire_at_ms` 恒为 `NULL`，OS 调度器零唤醒；
- 到期日当天进入「今天待办」视图提示「今日截止（不提醒）」；
- **是否进入 `needs_attention` / 错过汇总**：
  - 跨日未完成时，建议**不进入**闹钟/催办级每日错过汇总（避免打扰），但在「计划 › 即将到来」顶部以柔和中性样式显示「已过目标日」供用户自主处理。

---

## 5. 候选四：子任务独立提醒（`subtasks_json` 扩展）

### 5.1 拟定结构扩展
`tasks.subtasks_json` 元素由：
```json
{"id":"<uuidv7>","title":"...","done":false,"sortOrder":0}
```
扩展为：
```json
{"id":"<uuidv7>","title":"...","done":false,"sortOrder":0,"dueAtMs":1796086800000,"firedAtMs":null}
```

### 5.2 是否生成独立 `Occurrence`？
- **结论：不生成独立 `occurrences` 行。**
- 理由：
  1. `occurrences` 的确定性主键模型为 `{taskId}@{scheduledAtMs}`，混入子任务会破坏主任务周期展开、批量完成与历史时间线语义；
  2. 子任务提醒定位于「主任务内部的轻量里程碑检查点」，在调度层可按 `subtask:{taskId}:{subtaskId}` 注册独立本地闹钟，仅支持一次性通知（`notify`），不支持独立周期或复杂催办；
  3. 冲突合并仍随父 `Task` 整条记录按 HLC LWW 收敛（后续如需更细粒度协作，再评估拆分独立 `subtasks` 表）。

---

## 6. 候选五：附件与外部链接（`task_attachments` 新表）

### 6.1 拟定表结构与限制
- 新增同步表 `task_attachments`：
  - `id` (UUIDv7 PK)、`task_id` (FK)、`kind` (`link` | `file`)、`label`、`uri_or_rel_path`、`mime_type`、`size_bytes`、`sha256`、`hlc`、`deleted`、`local_seq`。
- **同步体积与传输策略**：
  - **`link` 类型（优先落地）**：纯元数据（URL + 标题），体积可忽略，直接并入增量同步 JSON；
  - **`file` 类型（审慎评估）**：**禁止**内联 Base64 进 `/sync/pull` / `/sync/push` 变更集！必须采用「元数据走同步协议 + 内容按需分块二进制接口 `/api/v2/blobs/{sha256}`（同样 AES-256-GCM 加密）」，单文件硬上限 `10 MB`、总配额 `200 MB`，并允许移动端设置「仅 Wi-Fi 自动拉取附件」。

---

## 7. 摘要兼容与版本升级策略

1. **规范化摘要升级（Digest v2）**：
   - 变更同步表字段本身不需要修改 `tasks` 的 `T|{id}|{hlc}|{deleted}` 摘要格式（因为任意字段变更都会推进 `hlc`）；
   - 新增同步表（如 `task_attachments`）则必须将协议升级为 `protocol_version = 2`，并在摘要末尾追加 `F|{id}|{hlc}|{deleted}\n` 段。
2. **向后兼容防降级**：
   - v2 服务端拒绝 v1 客户端连接并返回 `426 Upgrade Required` + `{"error":"protocol_version_mismatch","required":2}`，界面明确提示用户同步升级另一端，杜绝旧版客户端写回时丢失新字段。
3. **建议落地优先级**：
   - **第一批（v2.0）**：`priority` + `pinned_at_ms` + `reminder_enabled`（均仅扩展 `tasks` 表，协议改动最小、用户价值最高）；
   - **第二批（v2.1）**：子任务轻量提醒 + `link` 链接列表；
   - **第三批（按需）**：二进制文件附件与按需 Blob 同步。
