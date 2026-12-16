using System.Globalization;
using TodoAssistant.Core.Models;
using TodoAssistant.Core.Recurrence;

namespace TodoAssistant.Core.Presentation;

/// <summary>
/// Pure .NET single source of truth for presenting any occurrence across
/// Today, Plan, Tray Mini-Panel, Detail Pane, and Notifications.
/// Mirrors Android's <c>ReminderPresentation.kt</c> and satisfies all 42 golden
/// cases in <c>spec/vectors/presentation_vectors.json</c> (E-02a).
/// </summary>
public static class ReminderPresentation
{
    public static PresentationModel Of(
        Occurrence occurrence,
        TaskItem task,
        long nowMs,
        TimeZoneInfo? tz = null,
        bool isLeadReminder = false,
        int? firedLeadMinutes = null,
        long? timerStartedAtMs = null,
        string? timezoneId = null)
    {
        ArgumentNullException.ThrowIfNull(occurrence);
        ArgumentNullException.ThrowIfNull(task);

        TimeZoneInfo resolvedTz = tz ?? (string.IsNullOrWhiteSpace(timezoneId)
            ? TimeZoneInfo.Local
            : TimeZoneHelper.ResolveTimeZone(timezoneId));
        string tzIdForLabels = !string.IsNullOrWhiteSpace(timezoneId)
            ? timezoneId
            : resolvedTz.Id;

        DateOnly today = DateOnly.FromDateTime(TimeZoneHelper.UtcMsToZoned(nowMs, resolvedTz).DateTime);
        (long startOfTodayMs, _) = TimeZoneHelper.GetLocalDayBoundsMs(today, resolvedTz);
        long? effectiveMs = occurrence.SnoozeUntilMs ?? occurrence.ScheduledAtMs;
        string tonightLabel = ReminderStateMachine.GetSnoozeTonightLabel(nowMs, tzIdForLabels);

        // 1. TIMER_OVERTIME (P2-10: exclude Timer + Notify + Fired so it aligns with AttentionRules.Notified -> DELIVERED)
        if (task.TriggerType == TriggerType.Timer &&
            !(task.AckMode == AckMode.Notify && occurrence.State == OccurrenceState.Fired) &&
            (
                occurrence.State == OccurrenceState.Fired ||
                occurrence.State == OccurrenceState.Missed ||
                ((occurrence.State == OccurrenceState.Pending || occurrence.State == OccurrenceState.Snoozed) &&
                    effectiveMs.HasValue && effectiveMs.Value <= nowMs)))
        {
            long due = effectiveMs ?? nowMs;
            long overtimeMs = Math.Max(0L, nowMs - due);
            return new PresentationModel(
                Kind: PresentationKind.TimerOvertime,
                Title: $"{task.Title} · 已到点",
                Subtitle: $"超时 {FormatClockDuration(overtimeMs)}",
                Accent: PresentationAccent.Danger,
                IndicatorAccent: PresentationAccent.Danger,
                Icon: PresentationIcon.Alarm,
                Chronometer: new ChronoSpec(BaseEpochMs: due, CountDown: false),
                Progress: 1f,
                Actions:
                [
                    new PresentationAction(PresentationActionKind.Done, "完成", IsPrimary: true),
                    new PresentationAction(PresentationActionKind.Extend5m, "+5 分钟"),
                    new PresentationAction(PresentationActionKind.Extend10m, "+10 分钟")
                ],
                NeedsAttention: true);
        }

        // 2. TIMER_RUNNING
        if (task.TriggerType == TriggerType.Timer &&
            (occurrence.State == OccurrenceState.Pending || occurrence.State == OccurrenceState.Snoozed) &&
            effectiveMs.HasValue &&
            effectiveMs.Value > nowMs)
        {
            long remainingMs = Math.Max(0L, effectiveMs.Value - nowMs);
            long totalMs = ComputeTimerTotalMs(
                dueMs: effectiveMs.Value,
                timerMinutes: task.TimerMinutes,
                timerStartedAtMs: timerStartedAtMs,
                remainingMs: remainingMs);
            float progress = Math.Clamp(1f - (float)remainingMs / (float)totalMs, 0f, 1f);
            return new PresentationModel(
                Kind: PresentationKind.TimerRunning,
                Title: task.Title,
                Subtitle: $"剩 {FormatClockDuration(remainingMs)} · 至 {FormatTime(effectiveMs.Value, resolvedTz)}",
                Accent: PresentationAccent.Warning,
                IndicatorAccent: PresentationAccent.Warning,
                Icon: PresentationIcon.Timer,
                Chronometer: new ChronoSpec(BaseEpochMs: effectiveMs.Value, CountDown: true),
                Progress: progress,
                Actions:
                [
                    new PresentationAction(PresentationActionKind.Extend10m, "+10 分钟"),
                    new PresentationAction(PresentationActionKind.Done, "完成", IsPrimary: true)
                ],
                NeedsAttention: false);
        }

        // 3. ALARM_RINGING
        if (task.AckMode == AckMode.Alarm &&
            occurrence.State == OccurrenceState.Fired &&
            !isLeadReminder)
        {
            var parts = new List<string>(2);
            if (occurrence.ScheduledAtMs.HasValue)
            {
                parts.Add($"计划 {FormatTime(occurrence.ScheduledAtMs.Value, resolvedTz)}");
            }

            parts.Add(FormatNagCountSummary(occurrence, task));
            return new PresentationModel(
                Kind: PresentationKind.AlarmRinging,
                Title: $"强提醒：{task.Title}",
                Subtitle: string.Join(" · ", parts),
                Accent: PresentationAccent.Danger,
                IndicatorAccent: PresentationAccent.Danger,
                Icon: PresentationIcon.Alarm,
                Actions:
                [
                    new PresentationAction(PresentationActionKind.Done, "完成", IsPrimary: true),
                    new PresentationAction(PresentationActionKind.Snooze10m, "10 分钟后"),
                    new PresentationAction(PresentationActionKind.SnoozeTonight, tonightLabel)
                ],
                NeedsAttention: true);
        }

        // 4. NAGGING
        if (task.AckMode == AckMode.Confirm && occurrence.State == OccurrenceState.Fired)
        {
            NagPolicy policy = task.GetNagPolicy();
            int max = policy.MaxCount;
            bool isFinal = max > 0 && occurrence.NagCount >= max;
            var parts = new List<string>(2) { FormatNagCountSummary(occurrence, task) };
            if (isFinal)
            {
                parts.Add("最后一次提醒");
            }
            else if (occurrence.NextFireAtMs.HasValue)
            {
                parts.Add($"下次 {FormatTime(occurrence.NextFireAtMs.Value, resolvedTz)}");
            }

            return new PresentationModel(
                Kind: PresentationKind.Nagging,
                Title: task.Title,
                Subtitle: string.Join(" · ", parts),
                Accent: PresentationAccent.Accent,
                IndicatorAccent: PresentationAccent.Warning,
                Icon: PresentationIcon.Confirm,
                Actions:
                [
                    new PresentationAction(PresentationActionKind.Done, "完成", IsPrimary: true),
                    new PresentationAction(PresentationActionKind.Snooze10m, "10 分钟后"),
                    new PresentationAction(PresentationActionKind.SnoozeTonight, tonightLabel)
                ],
                NeedsAttention: true);
        }

        // 5. DELIVERED (NOTIFY + FIRED; Decision D2: prior-day NOTIFY+FIRED does NOT count as overdue/attention)
        if (task.AckMode == AckMode.Notify && occurrence.State == OccurrenceState.Fired)
        {
            long refMs = occurrence.ScheduledAtMs ?? occurrence.LastFiredAtMs ?? nowMs;
            bool isPriorDay = occurrence.ScheduledAtMs.HasValue && occurrence.ScheduledAtMs.Value < startOfTodayMs;
            string timeText = isPriorDay
                ? FormatRelativeDateTime(refMs, nowMs, resolvedTz)
                : FormatTime(refMs, resolvedTz);

            return new PresentationModel(
                Kind: PresentationKind.Delivered,
                Title: task.Title,
                Subtitle: $"已提醒 · {timeText}",
                Accent: PresentationAccent.Accent,
                IndicatorAccent: PresentationAccent.Neutral,
                Icon: PresentationIcon.Reminder,
                Actions:
                [
                    new PresentationAction(PresentationActionKind.Done, "完成", IsPrimary: true),
                    new PresentationAction(PresentationActionKind.Snooze1h, "1 小时后")
                ],
                IsPriorDayDelivered: isPriorDay,
                NeedsAttention: false);
        }

        // 6. LEAD_WARNING
        if (task.TriggerType == TriggerType.Deadline && isLeadReminder)
        {
            long? due = occurrence.ScheduledAtMs;
            int? leadMins = firedLeadMinutes ?? (due.HasValue ? Math.Max(1, (int)((due.Value - nowMs) / 60_000L)) : null);
            string leadText = leadMins.HasValue ? $"还有 {FormatLeadDuration(leadMins.Value)}截止" : "截止预警";
            string? dueText = due.HasValue ? FormatMonthDayTime(due.Value, resolvedTz) : null;
            string subtitle = dueText is not null ? $"{leadText} · {dueText}" : leadText;

            return new PresentationModel(
                Kind: PresentationKind.LeadWarning,
                Title: task.Title,
                Subtitle: subtitle,
                Accent: PresentationAccent.Ai,
                IndicatorAccent: task.AckMode == AckMode.Alarm ? PresentationAccent.Danger : PresentationAccent.Ai,
                Icon: PresentationIcon.Deadline,
                Actions:
                [
                    new PresentationAction(PresentationActionKind.Acknowledge, "知道了"),
                    new PresentationAction(PresentationActionKind.Done, "已完成", IsPrimary: true),
                    new PresentationAction(PresentationActionKind.Open, "打开")
                ],
                NeedsAttention: false);
        }

        // 7. SNOOZED (non-TIMER; today or future snooze target)
        if (occurrence.State == OccurrenceState.Snoozed &&
            task.TriggerType != TriggerType.Timer &&
            (!effectiveMs.HasValue || effectiveMs.Value >= startOfTodayMs))
        {
            string targetText = effectiveMs.HasValue
                ? FormatRelativeDateTime(effectiveMs.Value, nowMs, resolvedTz)
                : "稍后";
            bool isAlreadyDue = effectiveMs.HasValue && effectiveMs.Value <= nowMs;
            IReadOnlyList<PresentationAction> actions = isAlreadyDue
                ? [
                    new PresentationAction(PresentationActionKind.Done, "完成", IsPrimary: true),
                    new PresentationAction(PresentationActionKind.Snooze10m, "10 分钟后"),
                    new PresentationAction(PresentationActionKind.SnoozeTonight, tonightLabel)
                ]
                : [
                    new PresentationAction(PresentationActionKind.Done, "完成", IsPrimary: true),
                    new PresentationAction(PresentationActionKind.Reschedule, "改时间")
                ];

            return new PresentationModel(
                Kind: PresentationKind.Snoozed,
                Title: task.Title,
                Subtitle: $"推迟至 {targetText}",
                Accent: PresentationAccent.Warning,
                IndicatorAccent: task.AckMode == AckMode.Alarm && isAlreadyDue
                    ? PresentationAccent.Danger
                    : PresentationAccent.Warning,
                Icon: PresentationIcon.Snooze,
                Actions: actions,
                NeedsAttention: isAlreadyDue && task.AckMode != AckMode.Notify);
        }

        // 8. OVERDUE (non-terminal, effective < startOfToday, excluding NOTIFY+FIRED per D2)
        if (!IsTerminal(occurrence.State) &&
            effectiveMs.HasValue &&
            effectiveMs.Value < startOfTodayMs)
        {
            long origMs = occurrence.ScheduledAtMs ?? effectiveMs.Value;
            return new PresentationModel(
                Kind: PresentationKind.Overdue,
                Title: task.Title,
                Subtitle: $"逾期 · 原定{FormatRelativeDateTime(origMs, nowMs, resolvedTz)}",
                Accent: PresentationAccent.Danger,
                IndicatorAccent: task.AckMode == AckMode.Notify
                    ? PresentationAccent.Neutral
                    : PresentationAccent.Danger,
                Icon: PresentationIcon.Alert,
                Actions:
                [
                    new PresentationAction(PresentationActionKind.Done, "完成", IsPrimary: true),
                    new PresentationAction(PresentationActionKind.Snooze10m, "10 分钟后"),
                    new PresentationAction(PresentationActionKind.SnoozeTonight, tonightLabel)
                ],
                NeedsAttention: task.AckMode != AckMode.Notify);
        }

        // 9. PAST_DUE_TODAY (PENDING, today, effective < now)
        if (occurrence.State == OccurrenceState.Pending &&
            effectiveMs.HasValue &&
            effectiveMs.Value >= startOfTodayMs &&
            effectiveMs.Value < nowMs)
        {
            return new PresentationModel(
                Kind: PresentationKind.PastDueToday,
                Title: task.Title,
                Subtitle: $"已过 {FormatElapsedPast(nowMs - effectiveMs.Value)}",
                Accent: PresentationAccent.Danger,
                IndicatorAccent: task.AckMode == AckMode.Notify
                    ? PresentationAccent.Accent
                    : PresentationAccent.Danger,
                Icon: PresentationIcon.None,
                Actions:
                [
                    new PresentationAction(PresentationActionKind.Done, "完成", IsPrimary: true),
                    new PresentationAction(PresentationActionKind.Snooze10m, "10 分钟后"),
                    new PresentationAction(PresentationActionKind.SnoozeTonight, tonightLabel)
                ],
                NeedsAttention: false);
        }

        // 10. MISSED (non-TIMER)
        if (occurrence.State == OccurrenceState.Missed)
        {
            string? origText = occurrence.ScheduledAtMs.HasValue
                ? FormatRelativeOrShortTime(occurrence.ScheduledAtMs.Value, nowMs, resolvedTz)
                : null;
            string subtitle = origText is not null ? $"已错过 · 原定 {origText}" : "已错过";
            return new PresentationModel(
                Kind: PresentationKind.Missed,
                Title: task.Title,
                Subtitle: subtitle,
                Accent: PresentationAccent.Danger,
                IndicatorAccent: PresentationAccent.Danger,
                Icon: PresentationIcon.Alert,
                Actions:
                [
                    new PresentationAction(PresentationActionKind.Done, "完成", IsPrimary: true),
                    new PresentationAction(PresentationActionKind.SnoozeTonight, tonightLabel)
                ],
                NeedsAttention: true);
        }

        // 11. DONE / SKIPPED
        if (occurrence.State is OccurrenceState.Done or OccurrenceState.Skipped)
        {
            string? timePart = occurrence.CompletedAtMs.HasValue
                ? FormatTime(occurrence.CompletedAtMs.Value, resolvedTz)
                : null;
            string prefix = occurrence.State == OccurrenceState.Done ? "已完成" : "已跳过";
            string subtitle = timePart is not null ? $"{prefix} {timePart}" : prefix;
            PresentationAccent doneAccent = occurrence.State == OccurrenceState.Done
                ? PresentationAccent.Success
                : PresentationAccent.Neutral;

            return new PresentationModel(
                Kind: PresentationKind.Done,
                Title: task.Title,
                Subtitle: subtitle,
                Accent: doneAccent,
                IndicatorAccent: doneAccent,
                Icon: PresentationIcon.Done,
                Actions:
                [
                    new PresentationAction(PresentationActionKind.Reopen, "重新打开")
                ],
                NeedsAttention: false);
        }

        // 12. UPCOMING (PENDING & effective >= now, or INBOX)
        string upcomingSubtitle;
        if (!effectiveMs.HasValue)
        {
            upcomingSubtitle = "收件箱";
        }
        else
        {
            string timePart = FormatRelativeOrShortTime(effectiveMs.Value, nowMs, resolvedTz);
            string? ackPart = task.AckMode switch
            {
                AckMode.Confirm => "需确认",
                AckMode.Alarm => "强提醒",
                _ => null
            };
            upcomingSubtitle = ackPart is not null ? $"{timePart} · {ackPart}" : timePart;
        }

        return new PresentationModel(
            Kind: PresentationKind.Upcoming,
            Title: task.Title,
            Subtitle: upcomingSubtitle,
            Accent: task.AckMode is AckMode.Confirm or AckMode.Alarm
                ? PresentationAccent.Accent
                : PresentationAccent.Neutral,
            IndicatorAccent: task.AckMode == AckMode.Alarm
                ? PresentationAccent.Danger
                : PresentationAccent.Accent,
            Icon: PresentationIcon.None,
            Actions:
            [
                new PresentationAction(PresentationActionKind.Done, "完成", IsPrimary: true),
                new PresentationAction(PresentationActionKind.Reschedule, "改时间")
            ],
            NeedsAttention: false);
    }

    public static bool IsPriorDayNotifyDelivered(Occurrence occurrence, TaskItem task, long startOfTodayMs) =>
        task.AckMode == AckMode.Notify &&
        occurrence.State == OccurrenceState.Fired &&
        occurrence.ScheduledAtMs.HasValue &&
        occurrence.ScheduledAtMs.Value < startOfTodayMs;

    public static long ComputeTimerTotalMs(
        long dueMs,
        int? timerMinutes,
        long? timerStartedAtMs,
        long remainingMs)
    {
        if (timerStartedAtMs.HasValue && dueMs > timerStartedAtMs.Value)
        {
            return Math.Max(1_000L, dueMs - timerStartedAtMs.Value);
        }

        long baseMs = Math.Max(1_000L, (timerMinutes ?? 1) * 60_000L);
        return Math.Max(1_000L, Math.Max(baseMs, remainingMs));
    }

    public static string FormatClockDuration(long durationMs)
    {
        long totalSeconds = Math.Abs(durationMs) / 1_000L;
        long hours = totalSeconds / 3600L;
        long minutes = (totalSeconds % 3600L) / 60L;
        long seconds = totalSeconds % 60L;
        return hours > 0L
            ? string.Format(CultureInfo.InvariantCulture, "{0}:{1:D2}:{2:D2}", hours, minutes, seconds)
            : string.Format(CultureInfo.InvariantCulture, "{0:D2}:{1:D2}", minutes, seconds);
    }

    public static string FormatElapsedPast(long elapsedMs)
    {
        long totalMinutes = Math.Max(1L, elapsedMs / 60_000L);
        long hours = totalMinutes / 60L;
        long mins = totalMinutes % 60L;
        return (hours, mins) switch
        {
            (> 0L, > 0L) => $"{hours} 小时 {mins} 分钟",
            (> 0L, _) => $"{hours} 小时",
            _ => $"{totalMinutes} 分钟"
        };
    }

    public static string FormatLeadDuration(int minutes) => minutes switch
    {
        >= 1440 when minutes % 1440 == 0 => $"{minutes / 1440} 天",
        >= 60 when minutes % 60 == 0 => $"{minutes / 60} 小时",
        _ => $"{minutes} 分钟"
    };

    public static string FormatNagCountSummary(Occurrence occurrence, TaskItem task)
    {
        int max = task.GetNagPolicy().MaxCount;
        int count = Math.Max(1, occurrence.NagCount);
        return max > 0 ? $"第 {count}/{max} 次" : $"第 {count} 次";
    }

    public static string FormatTime(long epochMs, TimeZoneInfo tz)
    {
        DateTimeOffset zdt = TimeZoneHelper.UtcMsToZoned(epochMs, tz);
        return zdt.ToString("HH:mm", CultureInfo.InvariantCulture);
    }

    public static string FormatMonthDayTime(long epochMs, TimeZoneInfo tz)
    {
        DateTimeOffset zdt = TimeZoneHelper.UtcMsToZoned(epochMs, tz);
        return $"{zdt.Month}月{zdt.Day}日 {zdt.ToString("HH:mm", CultureInfo.InvariantCulture)}";
    }

    public static string FormatRelativeDateTime(long epochMs, long nowMs, TimeZoneInfo tz)
    {
        DateTimeOffset zdt = TimeZoneHelper.UtcMsToZoned(epochMs, tz);
        DateOnly date = DateOnly.FromDateTime(zdt.DateTime);
        DateOnly today = DateOnly.FromDateTime(TimeZoneHelper.UtcMsToZoned(nowMs, tz).DateTime);
        string clock = zdt.ToString("HH:mm", CultureInfo.InvariantCulture);

        if (date == today) return $"今天 {clock}";
        if (date == today.AddDays(1)) return $"明天 {clock}";
        if (date == today.AddDays(-1)) return $"昨天 {clock}";
        return $"{date.Month}月{date.Day}日 {clock}";
    }

    public static string FormatRelativeOrShortTime(long epochMs, long nowMs, TimeZoneInfo tz)
    {
        DateTimeOffset zdt = TimeZoneHelper.UtcMsToZoned(epochMs, tz);
        DateOnly date = DateOnly.FromDateTime(zdt.DateTime);
        DateOnly today = DateOnly.FromDateTime(TimeZoneHelper.UtcMsToZoned(nowMs, tz).DateTime);
        string clock = zdt.ToString("HH:mm", CultureInfo.InvariantCulture);

        if (date == today) return clock;
        if (date == today.AddDays(1)) return $"明天 {clock}";
        if (date == today.AddDays(-1)) return $"昨天 {clock}";
        return $"{date.Month}月{date.Day}日 {clock}";
    }

    private static bool IsTerminal(OccurrenceState state) =>
        state is OccurrenceState.Done or OccurrenceState.Skipped or OccurrenceState.Missed;
}
