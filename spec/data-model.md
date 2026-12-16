# TodoAssistant Shared Data Model & HLC Specification (v1)

Both Android (`android/`, Room SQLite) and Windows (`windows/`, SQLite) MUST implement this exact domain model so that M1 single-device logic and M2 LAN sync operate on identical semantics.

---

## 1. Hybrid Logical Clock (HLC)

Every mutable synced entity carries an `hlc` string used for Last-Write-Wins (LWW) conflict resolution in M2. M1 MUST stamp every create/update/delete with a valid HLC so records created in M1 are immediately sync-ready.

### Canonical String Format

```text
<physicalMs:15 digits zero-padded>-<counter:4 uppercase hex digits>-<deviceId>
```

Example:
```text
001764316800000-0000-0192f0c4-6f1e-7c3a-9b2d-4a5e6f708192
```

- `physicalMs`: Unix epoch milliseconds (`int64 >= 0`), formatted as 15 decimal digits with leading zeros (`D15`).
- `counter`: 16-bit unsigned logical counter (`0x0000`–`0xFFFF`), formatted as 4 uppercase hex digits (`X4`).
- `deviceId`: UUIDv7 lowercase string (`36` chars).
- **Ordering**: Standard ASCII/UTF-8 ordinal lexicographical string comparison (`CompareOrdinal`) strictly orders `(physicalMs, counter, deviceId)`.

### HLC State Transitions

State held in memory (and persisted/seeded from `max(hlc)` in DB on startup): `(lastMs, lastCounter)`.

1. **Local event (`tick(nowMs, deviceId)`)**:
   - If `nowMs > lastMs`: `lastMs = nowMs`, `lastCounter = 0`.
   - Else (`nowMs <= lastMs`, same ms or backward clock drift): `lastCounter += 1` (if `lastCounter > 0xFFFF`, increment `lastMs += 1` and reset `lastCounter = 0`).
   - Emit `format(lastMs, lastCounter, deviceId)`.
2. **Remote event (`receive(remoteHlc, nowMs, deviceId)`)**:
   - Parse `(remoteMs, remoteCounter)` from `remoteHlc`.
   - `nextMs = max(nowMs, lastMs, remoteMs)`.
   - If `nextMs == lastMs && nextMs == remoteMs`: `nextCounter = max(lastCounter, remoteCounter) + 1`.
   - Else if `nextMs == lastMs`: `nextCounter = lastCounter + 1`.
   - Else if `nextMs == remoteMs`: `nextCounter = remoteCounter + 1`.
   - Else (`nextMs == nowMs`, strictly ahead of both): `nextCounter = 0`.
   - On counter overflow (`> 0xFFFF`): `nextMs += 1`, `nextCounter = 0`.
   - Store `(lastMs = nextMs, lastCounter = nextCounter)` and emit `format(lastMs, lastCounter, deviceId)`.

---

## 2. Local Sequence (`localSeq`)

Each local SQLite database maintains a single monotonically increasing 64-bit integer (`meta` table key `local_seq`). Every local write (create, update, delete, or sync merge) increments `local_seq` by 1 and stores it on the affected row. `local_seq` is strictly local and never sent as an authoritative timestamp; in M2 it is the cursor for incremental pull.

---

## 3. Entities

All timestamps are Unix epoch **milliseconds** (`int64`, UTC). Enum wire/DB values are **lowercase snake_case strings**.

### 3.1 `Task` (table: `tasks`)

| Field | Type | Default / Rules |
|---|---|---|
| `id` | `string` (UUIDv7) | Primary key |
| `title` | `string` | Non-empty trimmed title |
| `notes` | `string` | Default `""` |
| `triggerType` | `enum` | `once` \| `rrule` \| `interval` \| `timer` \| `deadline` \| `lunar` \| `workday` \| `inbox` |
| `rrule` | `string?` | RFC 5545 rule without `RRULE:` prefix (e.g. `FREQ=WEEKLY;BYDAY=MO,WE,FR`). Used when `triggerType == rrule`. |
| `intervalDays` | `int?` | Positive integer (`>= 1`). Used when `triggerType == interval`. |
| `timerMinutes` | `int?` | Positive integer (`>= 1`). Used when `triggerType == timer`. |
| `dueAtMs` | `int64?` | Anchor timestamp (UTC epoch ms): target time for `once`/`deadline`, DTSTART for `rrule`, initial target for `interval`. |
| `timeOfDayMinutes` | `int?` | Wall-clock minutes since midnight `0..1439` in `timezone` (e.g. `09:00` = `540`). Used by `interval`, `lunar`, `workday` (and optional display default). |
| `timezone` | `string` | IANA TZ ID (e.g. `Asia/Shanghai`). Defaults to device local IANA timezone. |
| `leadRemindersJson` | `string` | JSON array of non-negative ints (minutes before `dueAtMs`), sorted descending, e.g. `[4320,1440,120]`. Used when `triggerType == deadline`; default `"[]"`. |
| `lunarMonth` | `int?` | `1..12`. Used when `triggerType == lunar`. |
| `lunarDay` | `int?` | `1..30`. Used when `triggerType == lunar`. |
| `lunarIsLeap` | `bool` | Default `false`. Used when `triggerType == lunar`. |
| `ackMode` | `enum` | `notify` \| `confirm` \| `alarm`. Default `confirm` for `timer`, `notify` or user choice otherwise. |
| `nagPolicyJson` | `string` | JSON object `{"intervalMinutes":10,"maxCount":6,"graceMinutes":120}` (see `recurrence.md`). |
| `calendarMode` | `enum` | `off` \| `display` \| `remind`. Default `display` (M3 uses this for Android `CalendarContract`). |
| `subtasksJson` | `string` | JSON array of `{"id":"<uuidv7>","title":"...","done":false,"sortOrder":0}`. Default `"[]"`. |
| `archived` | `bool` | Default `false` (hides completed one-off/retired templates from active lists without deleting). |
| `createdAtMs` | `int64` | Creation epoch ms |
| `updatedAtMs` | `int64` | Last local/remote modification epoch ms |
| `hlc` | `string` | Canonical HLC |
| `deleted` | `bool` | Tombstone flag (never hard-deleted) |
| `localSeq` | `int64` | Local monotonic sequence |

### 3.2 `Occurrence` (table: `occurrences`)

Represents a concrete scheduled instance of a `Task`.

| Field | Type | Default / Rules |
|---|---|---|
| `id` | `string` | **Deterministic ID**: `"{taskId}@{scheduledAtMs}"`, or `"{taskId}@inbox"` for `inbox` tasks. |
| `taskId` | `string` | Foreign key to `tasks.id` |
| `scheduledAtMs` | `int64?` | Scheduled due timestamp (UTC epoch ms); `null` only for `inbox` occurrences. |
| `state` | `enum` | `pending` \| `fired` \| `snoozed` \| `done` \| `skipped` \| `missed` |
| `snoozeUntilMs` | `int64?` | Target timestamp when `state == snoozed`. |
| `nagCount` | `int` | Number of main/nag notifications fired (`0` before first due fire). |
| `firedLeadIndicesJson` | `string` | JSON array of already-fired `leadReminders` minute offsets (for `deadline` tasks, e.g. `[4320,1440]`). Default `"[]"`. |
| `nextFireAtMs` | `int64?` | Next timestamp at which local OS scheduler MUST fire a notification/alarm (`null` when terminal `done`/`skipped`/`missed` or `inbox`). |
| `lastFiredAtMs` | `int64?` | Last actual fire epoch ms. |
| `completedAtMs` | `int64?` | Completion/skip epoch ms (used by `interval` trigger to compute next occurrence). |
| `updatedAtMs` | `int64` | Last modification epoch ms |
| `hlc` | `string` | Canonical HLC |
| `deleted` | `bool` | Tombstone flag |
| `localSeq` | `int64` | Local monotonic sequence |

### 3.3 `ActionLog` (table: `action_logs`)

Append-only, immutable audit & analytics log.

| Field | Type | Rules |
|---|---|---|
| `id` | `string` (UUIDv7) | Primary key |
| `occurrenceId` | `string` | Occurrence ID |
| `taskId` | `string` | Task ID |
| `action` | `enum` | `done` \| `skip` \| `snooze` \| `start_timer` \| `fire` \| `miss` \| `reopen` |
| `deviceId` | `string` | Originating device UUIDv7 |
| `atMs` | `int64` | Event epoch ms |
| `payloadJson` | `string?` | Optional JSON metadata (e.g. `{"snoozeMinutes":10}`, `{"nagCount":2}`) |
| `localSeq` | `int64` | Local monotonic sequence |

### 3.4 `Tag` (table: `tags`) & `TaskTag` (table: `task_tags`)

`tags`:
- `id` (UUIDv7), `name` (unique non-empty trimmed), `colorHex` (`"#RRGGBB"`), `hlc`, `deleted`, `localSeq`.

`task_tags`:
- Composite PK `(taskId, tagId)`, `hlc`, `deleted`, `localSeq`.

---

## 4. Occurrence State Machine

```text
pending  --(fire: notify)--> fired
pending  --(fire: confirm/alarm, nagCount=1)--> fired
pending  --(done)--> done
pending  --(skip)--> skipped
fired    --(nag repeat, nagCount < maxCount)--> fired (nagCount += 1)
fired    --(nag limit reached / grace expired)--> missed
fired    --(snooze)--> snoozed
fired    --(done)--> done
fired    --(skip)--> skipped
snoozed  --(fire at snoozeUntilMs)--> fired
snoozed  --(done)--> done
snoozed  --(skip)--> skipped
missed   --(done)--> done
missed   --(skip)--> skipped
missed   --(snooze)--> snoozed
done     --(reopen)--> pending
*        --(undo/restore)--> 任意先前状态（整条 Occurrence LWW 覆盖，同时追加 `reopen` 动作日志，payload 为 `{"undo":true,"from":"<prev_state>"}`；同步合并逻辑不变）
```

For `deadline` tasks with `leadReminders`: firing a lead reminder BEFORE `scheduledAtMs` posts a notification and adds that lead offset to `firedLeadIndicesJson`, while keeping `state = pending` and advancing `nextFireAtMs` to the next lead reminder (or `scheduledAtMs` once all lead reminders have fired).

---

## 5. Local-Only Tables & Schema Versioning (v1.5.2 / E-03)

Tables that store purely device-local state — `meta`, `sync_peers`, `spike_event_log`, `adhoc_timer_tasks`, and `timer_template_meta` — are **NOT** included in sync changesets or digest calculations.

- Each platform's local SQLite schema version (`meta.schema_version` on Windows, Room DB version on Android) evolves **independently** of the LAN sync protocol version (`protocol_version = 1`).
- Migrations adding local-only tables or columns (such as `sync_peers.shared_secret_enc`, `adhoc_timer_tasks`, or `timer_template_meta`) MUST NOT alter the canonical digest of synced entities (`tasks`, `occurrences`, `tags`, `task_tags`).
