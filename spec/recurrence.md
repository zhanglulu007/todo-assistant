# TodoAssistant Recurrence & Reminder Policy Specification (v1)

Both Android (`android/`) and Windows (`windows/`) MUST pass all golden test vectors in `spec/vectors/` using these exact rules.

---

## 1. Deterministic Occurrence ID

```text
if triggerType == "inbox":
    id = "{taskId}@inbox"
else:
    id = "{taskId}@{scheduledAtMs}"
```

Expanding a recurring task over a rolling window MUST upsert by `id`: if an `Occurrence` with that `id` already exists (even if `done`, `skipped`, `snoozed`, `missed`, or `deleted`), rolling expansion MUST NOT overwrite or duplicate it.

**Task-Edit Tombstone Resurrection Rule (v1.5.1 / S-03)**:
- When a user explicitly edits a task's schedule (e.g. changing `dueAtMs` `A -> B -> A`, changing `rrule`/`lunar`/`workday`, or changing `triggerType`), reconciliation MUST evaluate the target occurrence IDs required by the updated task definition:
  - Obsolete active occurrences (`pending`, `fired`, `snoozed` for `once`/`deadline`; future obsolete active occurrences for recurring tasks) MUST be retired (soft-deleted or marked skipped with `nextFireAtMs = null`) so stale reminders cannot keep firing.
  - If a required target occurrence `id` already exists in local storage **as a soft-deleted tombstone (`deleted = true`)**, reconciliation MUST resurrect it in-place (`deleted = false`, `state = pending`, `snoozeUntilMs = null`, `nagCount = 0`, `firedLeadIndicesJson = "[]"`, `completedAtMs = null`, freshly computed `nextFireAtMs`, fresh monotonic `hlc` and `localSeq`). Because the new `hlc` strictly exceeds the old tombstone `hlc`, LWW sync converges deterministically across all peers to the user's latest edit intent.
  - Non-deleted `done`, `skipped`, or `missed` occurrences are never overwritten by reconciliation.
  - Non-schedule edits (title, notes, tags, subtasks only) MUST NOT reset `nextFireAtMs` or discard an active future `snoozeUntilMs > nowMs`.

---

## 2. Recurrence Expansion Rules

Function signature conceptually:
```text
expand(task, windowStartMs, windowEndMs, holidays) -> List<int64 scheduledAtMs>
```

All returned timestamps MUST satisfy `windowStartMs <= scheduledAtMs <= windowEndMs`, sorted ascending with no duplicates. Timezone conversions use `task.timezone` (IANA ID, e.g. `Asia/Shanghai`; Windows maps IANA IDs via `TimeZoneInfo.FindSystemTimeZoneById` which supports IANA natively on .NET 10).

### 2.0 DST Resolution Policy (v1.6.0 / E-02c)
When resolving a wall-clock local date-time in an IANA timezone with Daylight Saving Time transitions (e.g. `America/New_York`), BOTH Android (`java.time.ZonedDateTime.of`) and Windows (`TimeZoneHelper.LocalDateTimeToUtcMs`) MUST apply identical JSR-310 rules:
- **Spring-forward gap** (non-existent local wall time, e.g. `2026-03-08 02:30` in `America/New_York` where clocks jump `02:00 -> 03:00`): shift forward by the **full transition gap duration** (`+1h` → `2026-03-08T03:30:00-04:00`), never clamping to gap-start or arbitrary fixed steps.
- **Fall-back overlap** (ambiguous local wall time, e.g. `2026-11-01 01:30` in `America/New_York` occurring twice in EDT `-04:00` and EST `-05:00`): select the **earlier UTC instant** (larger UTC offset, i.e. `2026-11-01T01:30:00-04:00`).
- Verified cross-platform by the `dst_new_york_*` golden vectors in `spec/vectors/recurrence_vectors.json`.

### 2.1 `once`
- If `dueAtMs != null` and `windowStartMs <= dueAtMs <= windowEndMs`: return `[dueAtMs]`.
- Otherwise `[]`.

### 2.2 `rrule`
- Requires `dueAtMs != null` and non-empty `rrule` (RFC 5545 rule without leading `RRULE:`, e.g. `FREQ=WEEKLY;BYDAY=MO,WE,FR`).
- Convert `dueAtMs` to local zoned date-time in `task.timezone` as `DTSTART`.
- Evaluate the RFC 5545 recurrence set in `task.timezone` (Android: `org.dmfs:lib-recur`, Windows: `Ical.Net` or deterministic RFC 5545 evaluator).
- Include all generated instances `t` where `windowStartMs <= t <= windowEndMs`.
- Supported parts required for M1: `FREQ` (`DAILY`, `WEEKLY`, `MONTHLY`, `YEARLY`), `INTERVAL`, `BYDAY` (including ordinals like `1MO`, `-1FR`), `BYMONTHDAY` (including `-1` = last day of month), `BYMONTH`, `COUNT`, `UNTIL`, `WKST` (default `MO`).

### 2.3 `interval` (完成后间隔)
- Does NOT blindly generate future occurrences in advance; at most **one** active future occurrence exists at a time.
- Initial creation: if `dueAtMs != null`, create occurrence at `dueAtMs`. Otherwise compute from `createdAtMs` using the formula below.
- On completion (`nextAfterCompletion(task, completedAtMs)`):
  1. Convert `completedAtMs` to local date `d` in `task.timezone`.
  2. `nextDate = d.plusDays(task.intervalDays)` (`intervalDays >= 1`).
  3. Wall-clock time = `task.timeOfDayMinutes` if set, else wall-clock hour:minute of `task.dueAtMs` in `task.timezone`, else `09:00` (`540`).
  4. Combine `(nextDate, wallClockTime, task.timezone)` -> UTC epoch ms (`nextScheduledAtMs`).
  5. Create new `Occurrence` with `id = "{taskId}@{nextScheduledAtMs}"`.

### 2.4 `timer` (计时模板)
- `expand(...)` always returns `[]` (templates do not auto-fire).
- When the user triggers "开始计时" at `startedAtMs`:
  - `scheduledAtMs = startedAtMs + task.timerMinutes * 60_000L` (truncate sub-second ms or keep exact ms — standardize on `startedAtMs - (startedAtMs % 1000) + timerMinutes * 60_000L` so timers align cleanly to whole seconds).
  - Create `Occurrence(id = "{taskId}@{scheduledAtMs}", scheduledAtMs = scheduledAtMs, state = pending, nextFireAtMs = scheduledAtMs)`.
  - Append `ActionLog(action = start_timer, atMs = startedAtMs)`.

### 2.5 `deadline` (截止日 + 提前提醒)
- Single occurrence at `dueAtMs` (if in window, `expand` returns `[dueAtMs]`).
- `leadReminders`: sorted descending list of distinct positive integers (minutes before `dueAtMs`), e.g. `[4320, 1440, 120]`.
- Notification fire timeline for a `pending` deadline occurrence:
  - Lead points: `dueAtMs - leadMinutes * 60_000L` for each `leadMinutes` not yet in `firedLeadIndices`.
  - Final due point: `dueAtMs`.
- `computeInitialNextFireAt(task, scheduledAtMs, nowMs)`:
  - Pick the earliest lead point `> nowMs` (or if none in future, the most recent un-fired lead point `<= nowMs` ONLY if within 5 minutes, else the next future lead point or `scheduledAtMs`).
  - Simpler deterministic rule used for golden vectors (`computeDeadlineFireTimes(dueAtMs, leadReminders)`):
    - Returns ascending list: `[dueAtMs - m * 60_000 for m in sortDesc(distinctPositive(leadReminders))] + [dueAtMs]`.
  - When a fire occurs at `nowMs < scheduledAtMs`: mark all lead offsets whose fire time `<= nowMs` as fired, keep `state = pending`, and set `nextFireAtMs` to the next unfired fire time in the timeline (ultimately `scheduledAtMs`).
  - When a fire occurs at `nowMs >= scheduledAtMs`: transition to `fired` and apply `ackMode` / `nagPolicy` as normal.

### 2.6 `lunar` (农历年度周期)
- Requires `lunarMonth` (`1..12`), `lunarDay` (`1..30`), `lunarIsLeap` (`bool`), `timeOfDayMinutes` (`0..1439`, default `540` = `09:00`).
- Uses 6tail's lunar algorithm (`cn.6tail:lunar` on Android, `lunar-csharp` on Windows).
- For each lunar year `y` whose solar span overlaps `[windowStartMs, windowEndMs]` (checking `startYear - 1` through `endYear + 1` is sufficient and safe):
  1. Determine target month:
     - Check whether lunar year `y` has a leap month equal to `lunarMonth` (6tail: `LunarYear.fromYear(y).leapMonth == lunarMonth`).
     - If `lunarIsLeap == true` AND year `y` has that leap month: use negative month `-lunarMonth` (6tail convention for leap month).
     - Otherwise (either `lunarIsLeap == false`, or target year does not have that leap month): use regular month `+lunarMonth`.
  2. Determine day count of that lunar month in year `y` (`LunarMonth.fromYm(y, targetMonth).dayCount`, either `29` or `30`).
  3. Clamp day: `actualDay = min(lunarDay, dayCount)`.
  4. Convert `Lunar.fromYmd(y, targetMonth, actualDay).solar` to `(solarYear, solarMonth, solarDay)`.
  5. Combine `(solarDate, timeOfDayMinutes, task.timezone)` -> UTC epoch ms.
  6. Keep if `windowStartMs <= ms <= windowEndMs`.

### 2.7 `workday` (中国法定工作日，含节假日与调休补班)
- Requires `timeOfDayMinutes` (`0..1439`, default `540` = `09:00`), evaluated in `task.timezone` (typically `Asia/Shanghai`).
- For each local calendar date `d` (`yyyy-MM-dd`) covering `[windowStartMs, windowEndMs]`:
  - `isWorkday(d)` lookup priority:
    1. Look up `d` in bundled `spec/holidays_cn.json`:
       - If in `rest` -> `false` (statutory holiday, skip).
       - If in `work` -> `true` (compensatory makeup workday 调休补班, include even on Sat/Sun!).
    2. Else if `d.year` is NOT covered in `holidays_cn.json`'s `years` list, optionally check 6tail `HolidayUtil.getHoliday(yyyy-MM-dd)`:
       - If non-null: return `holiday.isWork()`.
    3. Default rule: Monday–Friday -> `true`; Saturday–Sunday -> `false`.
  - If `isWorkday(d)` is `true`, combine `(d, timeOfDayMinutes, task.timezone)` -> UTC epoch ms, and keep if within `[windowStartMs, windowEndMs]`.

### 2.8 `inbox`
- Single undated occurrence `id = "{taskId}@inbox"`, `scheduledAtMs = null`, `nextFireAtMs = null`.

---

## 3. Nag Policy & Reminder State Transitions

`NagPolicy` defaults:
```json
{
  "intervalMinutes": 10,
  "maxCount": 6,
  "graceMinutes": 120
}
```
- `intervalMinutes`: repeat interval (`>= 1`, default `10`). Both Android and Windows UI editors clamp interactive input to `1..180` minutes; synced out-of-range values `>= 1` remain honored verbatim by the state machine.
- `maxCount`: total reminder deliveries including the initial due fire (`>= 1`; `0` = unlimited until `graceMinutes` or manual action).
- `graceMinutes`: if `maxCount == 0`, time after `scheduledAtMs` before auto-marking `missed` (default `120`; `0` = never auto-miss).

### On Due/Nag Fire (`onFire(occurrence, task, firedAtMs)`)

1. If `occurrence.state` is `done`, `skipped`, or `missed`: no-op.
2. If `task.triggerType == deadline` and `firedAtMs < occurrence.scheduledAtMs`:
   - Mark lead reminders with fire time `<= firedAtMs` as fired.
   - Keep `state = pending`, set `lastFiredAtMs = firedAtMs`, set `nextFireAtMs` = next unfired lead time or `occurrence.scheduledAtMs`.
   - Emit notification (no nagging yet). Done.
3. Otherwise (main due fire, snooze fire, or nag repeat):
   - `newNagCount = occurrence.nagCount + 1`
   - `lastFiredAtMs = firedAtMs`
   - If `task.ackMode == notify`:
     - If `task.triggerType == timer`: auto-complete on due (`state = done`, `completedAtMs = firedAtMs`, `nagCount = newNagCount`, `snoozeUntilMs = null`, `nextFireAtMs = null`, `shouldNotify = true`, log `done` with payload `{"auto":true}`). (v1.1 Decision D3)
     - Otherwise: `state = fired`, `nagCount = newNagCount`, `nextFireAtMs = null` (single notification, no repeat).
   - Else (`ackMode` is `confirm` or `alarm`):
     - Check if limit reached:
       - If `nagPolicy.maxCount > 0 && newNagCount >= nagPolicy.maxCount`:
         - This fire is the final reminder! Still show notification, set `state = fired`, `nagCount = newNagCount`, and schedule a miss-transition check OR immediately set `nextFireAtMs = null` after final reminder and let a catch-up sweep mark `missed` once `firedAtMs + intervalMinutes` passes without confirmation.
         - **Standardized deterministic rule**:
           - If `nagPolicy.maxCount > 0 && newNagCount > nagPolicy.maxCount`: transition to `state = missed`, `nextFireAtMs = null`, do NOT post another nag notification (log `miss`).
           - If `nagPolicy.maxCount > 0 && newNagCount == nagPolicy.maxCount`: post the final reminder, `state = fired`, `nagCount = newNagCount`, `nextFireAtMs = firedAtMs + nagPolicy.intervalMinutes * 60_000L` (the miss-check deadline; when fired at that time with `nagCount == maxCount`, it enters the `>` branch above and transitions to `missed`!).
           - If `nagPolicy.maxCount == 0`: if `nagPolicy.graceMinutes > 0 && firedAtMs >= scheduledAtMs + nagPolicy.graceMinutes * 60_000L`, transition to `missed`, `nextFireAtMs = null`; else post reminder, `state = fired`, `nagCount = newNagCount`, `nextFireAtMs = firedAtMs + nagPolicy.intervalMinutes * 60_000L`.
           - Otherwise (`newNagCount < nagPolicy.maxCount`): post reminder, `state = fired`, `nagCount = newNagCount`, `nextFireAtMs = firedAtMs + nagPolicy.intervalMinutes * 60_000L`.

### On Snooze (`onSnooze(occurrence, task, snoozeUntilMs, atMs)`)
- **Terminal Guard (v1.1 R-02)**: If `occurrence.state` is `done` or `skipped`, no-op (repository returns `null` without mutating HLC/logs).
- **Deadline Pre-Due Snooze (v1.1 R-01)**: If `task.triggerType == deadline`, `occurrence.scheduledAtMs != null`, `snoozeUntilMs < occurrence.scheduledAtMs`, and `occurrence.state == pending`:
  - Keep `state = pending` (do NOT enter `snoozed`, so remaining lead reminders and the main deadline fire are preserved).
  - Set `snoozeUntilMs = snoozeUntilMs`.
  - Set `nextFireAtMs = min(snoozeUntilMs, nextUnfiredLeadFireTime, occurrence.scheduledAtMs)`.
  - When `onFire` runs at `snoozeUntilMs` (`firedAtMs < scheduledAtMs`) and no new lead offset is due, clear `snoozeUntilMs`, keep `state = pending`, advance `nextFireAtMs` to the next unfired lead time or `scheduledAtMs`, and emit a lead reminder notification (`isLeadReminder = true`).
- **Standard Snooze**:
  - `state = snoozed`
  - `snoozeUntilMs = snoozeUntilMs`
  - `nextFireAtMs = snoozeUntilMs`
  - `nagCount = 0` (fresh nag cycle after the snooze expires, so user gets full confirmation support after postponing).

**Preset Snooze Targets** (computed in local timezone, updated v1.5.2 / N-21):
- `10分钟后`: `nowMs + 10 * 60_000L`
- `1小时后`: `nowMs + 60 * 60_000L`
- `今晚`: today `20:00` local time if `now < today 19:30`; otherwise tomorrow `09:00` local time. During early morning (`00:00 <= localTime < 05:00`), UI labels MUST display `"今天 20:00"` instead of `"今晚 20:00"`.
- `明早 / 明天 09:00` (`computeSnoozeTomorrowMorningMs`): if `localTime < 05:00` (`00:00–04:59`), resolves to **today `09:00`** local time (so late-night users aren't pushed ~32 hours ahead); otherwise (`>= 05:00`), resolves to **tomorrow `09:00`** local time.

### On Done (`onDone(occurrence, task, completedAtMs)`)
- `state = done`, `completedAtMs = completedAtMs`, `nextFireAtMs = null`, `snoozeUntilMs = null`.
- Cancel any pending OS alarms/notifications for this `occurrence.id`.
- If `task.triggerType == interval` and `!task.deleted` and `!task.archived`: immediately schedule next occurrence via §2.3.

### On Skip (`onSkip(occurrence, task, skippedAtMs)`)
- `state = skipped`, `completedAtMs = skippedAtMs`, `nextFireAtMs = null`, `snoozeUntilMs = null`.
- Cancel any pending OS alarms/notifications for this `occurrence.id`.
- If `task.triggerType == interval` and `!task.deleted` and `!task.archived`: schedule next occurrence via §2.3 using `skippedAtMs`.

---

## 4. Platform Scheduling Strategy (M1)

- **Android (`AlarmManager.setAlarmClock`)**:
  - For every active occurrence with `nextFireAtMs != null` within the next 7 days, schedule a primary `setAlarmClock` at `nextFireAtMs`.
  - For `confirm` / `alarm` occurrences that are currently `fired` or upcoming, ALSO schedule **one pre-armed backup alarm** at `nextFireAtMs + nagPolicy.intervalMinutes * 60_000L` (distinct request code) as insurance against HyperOS killing the receiver before relay; when `onDone`/`onSkip`/`onSnooze` runs, cancel BOTH primary and backup alarms.
- **Windows (`InAppReminderScheduler` + WinRT Toast)**:
  - Keep all upcoming `nextFireAtMs` loaded in `InAppReminderScheduler`.
  - On wake from sleep (`WM_POWERBROADCAST`), run a catch-up sweep: if multiple reminders were missed while asleep, summarize overdue items in a catch-up Toast (and fire any single freshly-due item normally).
  - Global hotkey (`Alt+Shift+Space`, configurable) opens a lightweight Fluent Quick-Add window / focuses Quick-Add input.

---

## 5. Quiet Hours (夜间静默时段) & Missed Summary Digest (错过汇总, M3 / v1.2 D18)

> v1.2 决策 D18：为避免与系统「勿扰模式（DND）」混淆，应用内定时推迟催办窗口在用户界面统一称为 **「夜间静默时段」**；底层 JSON/偏好键名（`quietHours*`）保持不变以确保跨端协议零变更。

Both Android and Windows MUST implement identical Quiet Hours and Daily Missed Summary semantics and pass `spec/vectors/dnd_summary_vectors.json`.

### 5.1 `QuietHoursPolicy`

```json
{
  "enabled": false,
  "startMinutes": 1380,
  "endMinutes": 420,
  "allowAlarmBypass": true
}
```
- `startMinutes`, `endMinutes`: wall-clock minutes since midnight `0..1439` in the device local timezone (defaults: `23:00` = `1380` to `07:00` = `420`).
- `allowAlarmBypass`: when `true`, main fires of `ackMode == "alarm"` tasks bypass Quiet Hours and still ring normally; deadline lead reminders do NOT bypass.

#### Evaluation Rules
1. `isInQuietHours(nowMs, timezone, policy)`:
   - If `!policy.enabled` or `startMinutes == endMinutes`: return `false`.
   - Convert `nowMs` to local `minuteOfDay = hour * 60 + minute` (`0..1439`) in `timezone`.
   - If `startMinutes < endMinutes` (same-day window): `minuteOfDay >= startMinutes && minuteOfDay < endMinutes`.
   - If `startMinutes > endMinutes` (overnight window): `minuteOfDay >= startMinutes || minuteOfDay < endMinutes`.
2. `shouldSuppressNotification(nowMs, timezone, ackMode, isLeadReminder, policy)`:
   - If `!isInQuietHours(nowMs, timezone, policy)`: return `false`.
   - If `ackMode == "alarm" && !isLeadReminder && policy.allowAlarmBypass`: return `false`.
   - Otherwise: return `true`.
   - **Behavior when suppressed (v1.1 D5)**:
     - Still execute `ReminderStateMachine.onFire(...)` and persist the updated occurrence + `ActionLog`.
     - Deliver a silent, non-heads-up, non-ongoing notification (Android channel `quiet_v2`) so the user sees it on wake.
     - If the occurrence has a subsequent nag `nextFireAtMs != null` (i.e. `confirm` or non-bypassed `alarm`), defer `nextFireAtMs` to `max(nextFireAtMs, computeQuietHoursEndMs(firedAtMs, timezone, policy))` so the device is not woken repeatedly during Quiet Hours; nagging resumes cleanly at the end of Quiet Hours.
     - Suppressed unconfirmed items are also surfaced in the Daily Missed Summary Digest (whose own schedule is deferred to `computeQuietHoursEndMs` if its fire time falls inside Quiet Hours).
3. `computeQuietHoursEndMs(nowMs, timezone, policy)`:
   - If `!isInQuietHours(nowMs, timezone, policy)`: return `nowMs`.
   - Let `(localDate, minuteOfDay)` be the local date & minute at `nowMs` in `timezone`.
   - If `startMinutes < endMinutes`: return `combine(localDate, endMinutes, timezone)`.
   - If `startMinutes > endMinutes`:
     - If `minuteOfDay >= startMinutes`: return `combine(localDate + 1 day, endMinutes, timezone)`.
     - Else: return `combine(localDate, endMinutes, timezone)`.

### 5.2 `MissedSummaryPolicy`

```json
{
  "enabled": true,
  "summaryTimeMinutes": 510
}
```
- `summaryTimeMinutes`: wall-clock minutes since midnight `0..1439` (default `08:30` = `510`).
- `lastDigestDateIso`: local date string `"yyyy-MM-dd"` persisted per device to avoid duplicate digests on the same day.
- `isDigestDueNow(nowMs, timezone, summaryTimeMinutes, lastDigestDateIso)`:
  - Let `localDate` be the local calendar date at `nowMs` in `timezone`, and `todayTargetMs = combine(localDate, summaryTimeMinutes, timezone)`.
  - Return `lastDigestDateIso != localDate.toString() && nowMs >= todayTargetMs`.
- `computeNextDigestFireMs(nowMs, timezone, summaryTimeMinutes, lastDigestDateIso)`:
  - Let `localDate` and `todayTargetMs = combine(localDate, summaryTimeMinutes, timezone)`.
  - If `lastDigestDateIso != localDate.toString() && nowMs < todayTargetMs`: return `todayTargetMs`.
  - Otherwise: return `combine(localDate + 1 day, summaryTimeMinutes, timezone)`.
- **Eligible items**: non-deleted, non-archived occurrences whose unified `AttentionRules.classify(...) == needs_attention` (see §6). If count > 0, emit ONE summary notification listing top titles and persist `lastDigestDateIso = localDate`.

---

## 6. Unified Attention Classification (v1.2 Decision D11)

Both Android (`AttentionRules.kt`) and Windows (`AttentionRules.cs`) MUST classify every non-deleted, non-archived occurrence using the same pure function `classify(occurrence, task, nowMs, timezone) -> AttentionClass` and pass ALL golden vectors in `spec/vectors/attention_vectors.json`.

`AttentionClass` values:
- `needs_attention`: items requiring user confirmation or overdue action (counts toward Today "Needs Attention", badges, Daily Missed Summary, and Plan overdue indicators).
- `timer_running`: active countdown timers whose effective due time `> nowMs`.
- `today_pending`: non-terminal timed tasks due today (excluding `needs_attention` and `notified`).
- `notified`: `ackMode == notify` occurrences that have already fired or whose effective time is prior to today `00:00` — **NEVER counted as overdue, badge, or missed digest**.
- `done`: terminal `done` or `skipped` occurrences.
- `upcoming`: future occurrences (`>= endOfTodayMs`) and active undated `inbox` occurrences.

Classification order (using `localDate` of `nowMs` in `timezone`, `startOfTodayMs`, `endOfTodayMs`, and `effectiveMs = snoozeUntilMs ?: scheduledAtMs`):
1. `state in {done, skipped}` → `done`.
2. `triggerType == timer`:
   - If `ackMode == notify && state == fired` → `notified`.
   - If `state in {fired, missed}` or `(effectiveMs != null && effectiveMs <= nowMs)` → `needs_attention` (overtime timer).
   - Otherwise → `timer_running`.
3. `triggerType == inbox` → `upcoming`.
4. `state == missed` → `needs_attention`.
5. `ackMode == notify`:
   - If `state == fired` → `notified`.
   - If `effectiveMs != null && effectiveMs < startOfTodayMs` → `notified`.
   - If `effectiveMs != null && effectiveMs < endOfTodayMs` → `today_pending`.
   - Otherwise → `upcoming`.
6. `ackMode in {confirm, alarm}`:
   - If `state == fired` → `needs_attention`.
   - If `state == snoozed && effectiveMs != null && effectiveMs <= nowMs` → `needs_attention`.
   - If `effectiveMs != null && effectiveMs < startOfTodayMs` → `needs_attention`.
   - If `effectiveMs != null && effectiveMs < endOfTodayMs` → `today_pending`.
   - Otherwise → `upcoming`.
