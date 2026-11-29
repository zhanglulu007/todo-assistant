# TodoAssistant AI Natural Language & Voice Specification (v1 — M4)

Both Android (`android/`) and Windows (`windows/`) MUST follow this specification and pass ALL golden test vectors in `spec/vectors/nl_parser_vectors.json`.

---

## 1. Architecture Overview

```text
[Voice Input: 16kHz 16-bit Mono PCM WAV]
        │
        ▼  ASR (DeepSeek /v1/tools/asr  OR  OpenAI-compatible /v1/audio/transcriptions)
[Transcript Text]  ◀──  [Direct Text Input]
        │
        ▼
┌────────────────────────────────────────────────────────┐
│ 1. Online LLM (DeepSeek / OpenAI-compatible Tools API) │
│    POST {llmBaseUrl}/v1/chat/completions               │
│    Default model: deepseek-flash (DeepSeek-V4.1-Flash) │
│    Also supports: deepseek-v4-pro / deepseek-chat /... │
│                                                        │
│ 2. Offline Deterministic Rule Parser (Fallback)        │
│    Used when API key is missing, network fails,        │
│    timeout occurs, or user selects offline mode.       │
└────────────────────────────────────────────────────────┘
        │
        ▼
[AiPlanResult: assistantReply + List<AiOperation>]
        │
        ▼
[Preview Confirmation UI]  (User reviews, toggles, double-confirms deletes)
        │
        ▼
[AiOperationExecutor -> TodoRepository -> M2 LAN Sync + M3 Integrations]
```

---

## 2. DeepSeek & OpenAI-Compatible Endpoints

### 2.1 Configuration Defaults (Per-Device, NEVER Synced)

| Setting | Default | Notes |
|---|---|---|
| `llmBaseUrl` | `https://api.deepseek.com` | Trailing slash stripped; accepts `https://api.deepseek.com` or `.../v1` |
| `llmModel` | `deepseek-flash` | DeepSeek-V4.1-Flash (`deepseek-v4-pro` / `deepseek-chat` / custom supported) |
| `llmApiKey` | `""` (encrypted at rest) | Android: `AndroidKeyStore` AES-GCM (`SecretStorage`); Windows: DPAPI (`CryptProtectData` CurrentUser). **NEVER plaintext, NEVER logged, NEVER synced.** |
| `asrProvider` | `deepseek` | `deepseek` \| `openai_compatible` \| `system` |
| `asrBaseUrl` | `""` (inherits `llmBaseUrl` when `deepseek`) | Custom OpenAI-compatible endpoint if `openai_compatible` |
| `asrModel` | `""` (unused for `deepseek`, e.g. `FunAudioLLM/SenseVoiceSmall` for `openai_compatible`) | |
| `asrApiKey` | `""` (inherits `llmApiKey` when `deepseek`) | Encrypted at rest if separate key set |
| `preferOfflineParser` | `false` | When `true`, skips online LLM and uses deterministic offline parser directly |

### 2.2 Speech-to-Text (ASR) Wire Protocol

1. **DeepSeek Native ASR (`asrProvider == "deepseek"`)**:
   - Endpoint: `POST {baseUrl}/v1/tools/asr` (where `{baseUrl}` strips trailing `/` and trailing `/v1` before appending `/v1/tools/asr`).
   - Auth: `Authorization: Bearer <apiKey>`.
   - Body: `multipart/form-data` with part `file` (`filename="speech.wav"`, `Content-Type: audio/wav`).
   - Audio recording format: **16-bit signed little-endian PCM WAV, 16,000 Hz, mono** (120s max duration, 8 MiB max size).
   - Response `200 application/json`:
     ```json
     {
       "request_id": "...",
       "text": "每周三晚上八点倒垃圾，需要确认",
       "duration_ms": 3200
     }
     ```
2. **OpenAI-Compatible ASR (`asrProvider == "openai_compatible"`)**:
   - Endpoint: `POST {asrBaseUrl}/v1/audio/transcriptions`.
   - Body: `multipart/form-data` with parts `file` (`speech.wav`) and `model` (`asrModel`).
   - Response `200 application/json`: `{"text": "..."}`.
3. **System Fallback (`asrProvider == "system"` or offline fallback)**:
   - Android: `RecognizerIntent.ACTION_RECOGNIZE_SPEECH` (Chinese `zh-CN`).
   - Windows: User can invoke Win+H dictation or type directly; cloud ASR preferred for microphone button.

### 2.3 LLM Function Calling Wire Protocol

- Endpoint: `POST {llmBaseUrl}/v1/chat/completions` (if `llmBaseUrl` already ends with `/v1`, append `/chat/completions`; otherwise append `/v1/chat/completions`).
- Auth: `Authorization: Bearer <llmApiKey>`.
- Request includes `model`, `messages` (`system` + `user`), `tools` (the 7 standardized function tools below), `tool_choice: "auto"`, `temperature: 0.1`.
- System prompt MUST inject:
  - Current local ISO-8601 date-time with offset, weekday (Chinese), IANA timezone, current lunar date, upcoming 14-day Chinese holidays/makeup workdays from `holidays_cn.json`.
  - Compact summary of active tasks (id, title, triggerType, timerMinutes, next due time, ackMode) and active/overdue/today occurrences (occurrenceId, taskId, title, state, scheduledAt).
  - Strict rules: prefer calling one or more tools for every concrete user intent; never invent UUIDs (omit `taskId`/`occurrenceId` and provide `taskTitleHint` if uncertain); emit RFC 5545 `rrule` without `RRULE:` prefix; use `Asia/Shanghai` (or device local TZ) ISO-8601 offsets for `dueAtIso`/`snoozeUntilIso`.

---

## 3. Standardized AI Operations (7 Tools)

Every `AiOperation` has a `kind`, `risk` (`read` | `normal` | `destructive`), human-readable `summary`, and structured fields:

| Tool Name (`kind`) | Risk | Key Parameters | Semantics |
|---|---|---|---|
| `create_task` | `normal` | `title` (req), `notes`, `triggerType`, `dueAtIso`, `rrule`, `intervalDays`, `timerMinutes`, `timeOfDayMinutes`, `leadReminders`, `lunarMonth`, `lunarDay`, `lunarIsLeap`, `ackMode`, `calendarMode`, `tags`, `subtasks` | Creates a `Task` (and initial/expanded occurrences) via `TodoRepository`. |
| `update_task` | `normal` | `taskId`, `taskTitleHint`, `newTitle`, `notes`, `dueAtIso`, `rrule`, `intervalDays`, `timerMinutes`, `timeOfDayMinutes`, `ackMode`, `calendarMode`, `archived` | Updates matching active `Task`. |
| `complete_occurrence` | `normal` | `occurrenceId`, `taskId`, `taskTitleHint`, `action` (`done` \| `skip`, default `done`) | Marks target occurrence done or skipped (advances `interval` tasks automatically). |
| `snooze_occurrence` | `normal` | `occurrenceId`, `taskId`, `taskTitleHint`, `snoozeUntilIso`, `snoozeMinutes`, `preset` (`10m` \| `1h` \| `tonight` \| `tomorrow_morning`) | Snoozes target occurrence (uses `extendMinutes` if active future timer and `snoozeMinutes` provided, else explicit target timestamp). |
| `start_timer` | `normal` | `taskId`, `taskTitleHint`, `timerMinutes` | Starts matching `TriggerType.TIMER` template; if no matching template exists and `timerMinutes >= 1`, creates a timer template (default `ackMode = confirm`, `calendarMode = off`) and starts it immediately. |
| `delete_task` | **`destructive`** | `taskId`, `taskTitleHint`, `reason` | Soft-deletes matching `Task` (tombstone). **MUST require explicit secondary confirmation in UI before execution!** |
| `query_tasks` | `read` | `scope` (`today` \| `overdue` \| `upcoming` \| `timers` \| `all` \| `search`), `keyword`, `daysAhead` | Read-only local query; immediately displays matching tasks without mutating DB. |

### Safety & Preview Contract
1. **No silent writes**: Neither LLM tool calls nor offline rule parses may modify the database without the user clicking **确认执行** in the preview UI.
2. **Per-operation toggle**: Users can uncheck individual operations in a multi-operation plan before executing.
3. **Destructive guard**: Any selected `delete_task` operation MUST require an explicit secondary confirmation (e.g., dedicated confirmation checkbox or confirmation dialog listing exact task titles to be deleted).
4. **Target resolution**: When executing `update_task`, `complete_occurrence`, `snooze_occurrence`, `start_timer`, or `delete_task`:
   - Prefer exact `occurrenceId` / `taskId` if present and active.
   - Otherwise match `taskTitleHint` case-insensitively: exact match > prefix/contains match (favoring active/today occurrences over completed ones).
   - If unresolved, surface a clear non-crashing error for that operation.

---

## 4. Offline Deterministic Rule Parser Rules (`OfflineNaturalLanguageParser`)

Signature:
```text
parse(inputText, nowMs, timezone, existingTimerTitles, defaultAckMode = "notify", defaultCalendarMode = "display") -> AiPlanResult
```

Both Android and Windows MUST produce identical outputs for all vectors in `spec/vectors/nl_parser_vectors.json`:

1. **Normalization**:
   - Trim input, collapse redundant whitespace. Empty input returns empty operation list.
2. **Clause Splitting**:
   - Split compound instructions into candidate clauses on `,` / `，` / `;` / `；` / `然后` / `顺便` / `并且` / `还有` **ONLY** when the following segment starts a new action/timer/task intent (NOT when the following segment is a modifier for the previous clause such as `要确认`, `需确认`, `需要确认`, `强提醒`, `闹钟提醒`, `仅通知`, `提前...提醒`).
   - Modifiers following a clause attach to the immediately preceding `create_task` operation.
3. **Intent Priority per Clause**:
   1. **Query** (`query_tasks`): matches `今天有什么`, `今日待办`, `有哪些待办`, `查看.*(待办|任务|提醒|逾期|错过|计时)`, `搜索.*`, `找一下.*`.
      - `逾期`/`错过` → `scope = overdue`; `计时` → `scope = timers`; `今天`/`今日` → `scope = today`; `本周`/`未来`/`接下来` → `scope = upcoming`; `搜索 <kw>`/`找一下 <kw>` → `scope = search, keyword = <kw>`; otherwise `all`.
   2. **Delete** (`delete_task`, `risk = destructive`): starts with `删除`/`删掉`/`移除` (strips optional `待办`/`任务`/`提醒` prefix to extract `taskTitleHint`).
   3. **Complete / Skip** (`complete_occurrence`): starts with `完成`/`做完(了)?`/`搞定(了)?`/`已(经)?完成` (`action = done`) or `跳过` (`action = skip`).
   4. **Snooze / Postpone** (`snooze_occurrence`): contains `推迟`/`推到`/`延后`/`顺延`/`改到` (e.g. `把<X>推迟30分钟`, `把<X>推到明天`, `把<X>推到今晚`, `<X>推迟1小时`).
      - Extracts `taskTitleHint` (stripping leading `把` and time modifiers like `今晚`/`今天`/`明天`).
      - Parses target: relative `N分钟`/`N小时`/`半小时` → `snoozeMinutes`; `今晚` → `preset = tonight`; `明天`/`明早` → `preset = tomorrow_morning` (or explicit `snoozeUntilIso` if explicit clock time like `明天下午3点` is given!).
   5. **Start Timer** (`start_timer`): contains `开始计时`/`倒计时`/`开始.*计时` OR (`计时` + duration like `计时25分钟`) OR matches an `existingTimerTitle` + `计时`/`定时`.
      - Extracts optional `timerMinutes` (e.g. `45分钟`, `半小时` = 30, `1小时` = 60).
      - Extracts `taskTitleHint` (matching `existingTimerTitles` if contained, else cleaned title like `番茄钟`/`洗衣服`).
   6. **Create Task** (`create_task`, default):
      - **AckMode**: `强提醒`/`闹钟`/`全屏`/`响铃` → `alarm`; `要确认`/`需确认`/`需要确认`/`必须确认`/`重复提醒`/`一直提醒`/`确认型` → `confirm`; `只通知`/`仅通知`/`通知一次` → `notify`; otherwise `defaultAckMode` (or `confirm` if `triggerType == timer`).
      - **Lead reminders** (when `提前...提醒` present): extracts all `(N)(天|小时|分钟)` offsets (e.g. `提前3天和1天提醒` → `[4320, 1440]`, sorted descending distinct).
      - **TriggerType**:
        - `workday`: contains `(每个?|法定)工作日` → `timeOfDayMinutes` (default `540` = 09:00).
        - `lunar`: contains `农历(闰)?(正|冬|腊|一|二|三|四|五|六|七|八|九|十|十一|十二|\d{1,2})月(初[一二三四五六七八九十]|十[一二三四五六七八九]?|二十|廿[一二三四五六七八九]|三十|\d{1,2})` → `lunarMonth`, `lunarDay`, `lunarIsLeap`, `timeOfDayMinutes` (default `540`).
        - `interval`: contains `完成后.*每?隔?(\d+|[一二两三四五六七八九十]+)天` → `intervalDays`, `timeOfDayMinutes` (default `540`).
        - `rrule`:
          - `每天`/`每日` → `FREQ=DAILY`
          - `每(周|星期|礼拜)([一二三四五六日天、,，和与]+)` → `FREQ=WEEKLY;BYDAY=...` (sorted in `MO,TU,WE,TH,FR,SA,SU` order)
          - `每月最后一天` → `FREQ=MONTHLY;BYMONTHDAY=-1`
          - `每月(\d{1,2})[号日]?` → `FREQ=MONTHLY;BYMONTHDAY=<d>`
          - `每年(\d{1,2})月(\d{1,2})[号日]?` → `FREQ=YEARLY;BYMONTH=<m>;BYMONTHDAY=<d>`
          - Computes anchor `dueAtIso` as the first matching date >= local today (or tomorrow if today's time already passed for `FREQ=DAILY`) at the parsed `timeOfDayMinutes` (default `540`).
        - `deadline`: contains `截止` OR (`leadReminders` non-empty) → `dueAtIso`, `leadReminders` (default `[1440, 120]` if `截止` given without explicit lead reminders).
        - `once`: relative `(\d+|半)(分钟|小时|个小时|天)后`, or day (`今天`/`今晚`/`明早`/`明天`/`后天`/`大后天`), or weekday (`(这|本|下)?(周|星期|礼拜)[一二三四五六日天]`), or explicit date (`(\d{4}年)?(\d{1,2})月(\d{1,2})[号日]`), or clock time (`HH:mm` / `下午3点` / `晚上8点半`).
        - `inbox`: none of the above time expressions matched.
      - **Title Cleanup**: remove matched time/recurrence/ack/lead phrases, leading fillers (`提醒我`, `帮我`, `记得`, `请`, `添加待办`, `新建待办`, `加个待办`, `建一个待办`), and surrounding Chinese/ASCII punctuation.
