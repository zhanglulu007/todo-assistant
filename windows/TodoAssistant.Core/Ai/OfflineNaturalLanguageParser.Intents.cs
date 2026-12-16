using System.Globalization;
using System.Text.Json;
using System.Text.RegularExpressions;
using TodoAssistant.Core.Models;
using TodoAssistant.Core.Recurrence;

namespace TodoAssistant.Core.Ai;

public static partial class OfflineNaturalLanguageParser
{
    // =========================================================================
    // Single-Clause Intent Dispatch (spec §4.3 Priority)
    // =========================================================================

    private static AiOperation? ParseClause(
        string clause,
        long nowMs,
        TimeZoneInfo tz,
        IReadOnlyList<string> existingTimerTitles,
        AckMode defaultAckMode,
        CalendarMode defaultCalendarMode)
    {
        string text = clause.Trim().TrimEnd('。', '！', '!', '？', '?');
        if (string.IsNullOrWhiteSpace(text))
        {
            return null;
        }

        // 1. Query
        if (IsQueryIntent(text))
        {
            return ParseQuery(text);
        }

        // 2. Delete (always destructive)
        if (IsDeleteIntent(text))
        {
            return ParseDelete(text);
        }

        // 3. Complete / Skip
        if (IsCompleteOrSkipIntent(text))
        {
            return ParseCompleteOrSkip(text);
        }

        // 4. Snooze / Postpone
        if (IsSnoozeIntent(text))
        {
            return ParseSnooze(text, nowMs, tz);
        }

        // 5. Start Timer
        if (IsStartTimerIntent(text, existingTimerTitles))
        {
            return ParseStartTimer(text, existingTimerTitles);
        }

        // 6. Create Task (default)
        return ParseCreateTask(text, nowMs, tz, defaultAckMode, defaultCalendarMode);
    }

    // --- 1. Query ---

    private static bool IsQueryIntent(string text) =>
        QueryIntentRegex().IsMatch(text);

    private static AiOperation ParseQuery(string text)
    {
        string scope;
        string? keyword = null;
        int? daysAhead = null;

        Match searchMatch = SearchQueryRegex().Match(text);
        if (searchMatch.Success)
        {
            scope = "search";
            keyword = CleanTargetHint(searchMatch.Groups["kw"].Value);
            if (string.IsNullOrWhiteSpace(keyword))
            {
                scope = "all";
                keyword = null;
            }
        }
        else if (text.Contains("逾期", StringComparison.Ordinal) || text.Contains("错过", StringComparison.Ordinal))
        {
            scope = "overdue";
        }
        else if (text.Contains("计时", StringComparison.Ordinal))
        {
            scope = "timers";
        }
        else if (text.Contains("今天", StringComparison.Ordinal) || text.Contains("今日", StringComparison.Ordinal))
        {
            scope = "today";
        }
        else if (text.Contains("本周", StringComparison.Ordinal) ||
                 text.Contains("未来", StringComparison.Ordinal) ||
                 text.Contains("接下来", StringComparison.Ordinal))
        {
            scope = "upcoming";
            daysAhead = 7;
        }
        else
        {
            scope = "all";
        }

        var op = new AiOperation(
            Kind: AiOperationKind.QueryTasks,
            Risk: AiActionRisk.Read,
            Summary: string.Empty,
            Scope: scope,
            Keyword: keyword,
            DaysAhead: daysAhead);
        return op with { Summary = BuildSummary(op) };
    }

    // --- 2. Delete ---

    private static bool IsDeleteIntent(string text) =>
        DeleteIntentRegex().IsMatch(text);

    private static AiOperation? ParseDelete(string text)
    {
        Match m = DeleteIntentRegex().Match(text);
        string rawTarget = m.Success ? text[m.Length..] : text;
        string hint = CleanActionObjectPrefix(rawTarget, stripTrailingFiller: false);
        if (string.IsNullOrWhiteSpace(hint))
        {
            return null;
        }

        var op = new AiOperation(
            Kind: AiOperationKind.DeleteTask,
            Risk: AiActionRisk.Destructive,
            Summary: string.Empty,
            TaskTitleHint: hint,
            Reason: "用户指令删除");
        return op with { Summary = BuildSummary(op) };
    }

    // --- 3. Complete / Skip ---

    private static bool IsCompleteOrSkipIntent(string text) =>
        !IntervalRegex().IsMatch(text) && CompleteSkipIntentRegex().IsMatch(text);

    private static AiOperation? ParseCompleteOrSkip(string text)
    {
        Match m = CompleteSkipIntentRegex().Match(text);
        string verb = m.Groups["verb"].Value;
        string action = verb.StartsWith("跳过", StringComparison.Ordinal) ? "skip" : "done";
        string rawTarget = text[m.Length..];
        string hint = CleanActionObjectPrefix(rawTarget, stripTrailingFiller: true);
        if (string.IsNullOrWhiteSpace(hint))
        {
            return null;
        }

        var op = new AiOperation(
            Kind: AiOperationKind.CompleteOccurrence,
            Risk: AiActionRisk.Normal,
            Summary: string.Empty,
            TaskTitleHint: hint,
            Action: action);
        return op with { Summary = BuildSummary(op) };
    }

    // --- 4. Snooze / Postpone ---

    private static bool IsSnoozeIntent(string text) =>
        SnoozeKeywordRegex().IsMatch(text);

    private static AiOperation? ParseSnooze(string text, long nowMs, TimeZoneInfo tz)
    {
        Match m = SnoozeKeywordRegex().Match(text);
        if (!m.Success)
        {
            return null;
        }

        string before = text[..m.Index].Trim();
        string after = text[(m.Index + m.Length)..].Trim();

        string hint = CleanSnoozeTitleHint(before);
        if (string.IsNullOrWhiteSpace(hint))
        {
            return null;
        }

        int? snoozeMinutes = null;
        string? preset = null;
        string? snoozeUntilIso = null;

        // Check relative duration first (e.g., 30分钟, 1小时, 半小时)
        if (TryExtractDurationMinutes(after, out int mins, out _))
        {
            snoozeMinutes = mins;
        }
        else
        {
            DateTimeOffset localNow = TimeZoneHelper.UtcMsToZoned(nowMs, tz);
            DateOnly localToday = DateOnly.FromDateTime(localNow.DateTime);

            bool hasClock = TryExtractClockTime(after, out int clockMinutes, out bool hasExplicitPeriod, out string? periodWord, out _);
            if (hasClock)
            {
                // Explicit clock time given -> compute exact snoozeUntilIso
                DateOnly targetDate = localToday;
                if (after.Contains("大后天", StringComparison.Ordinal))
                {
                    targetDate = localToday.AddDays(3);
                }
                else if (after.Contains("后天", StringComparison.Ordinal))
                {
                    targetDate = localToday.AddDays(2);
                }
                else if (after.Contains("明天", StringComparison.Ordinal) || after.Contains("明早", StringComparison.Ordinal) || after.Contains("明晚", StringComparison.Ordinal))
                {
                    targetDate = localToday.AddDays(1);
                }
                else if (TryExtractExplicitDate(after, localToday, out DateOnly expDate, out _))
                {
                    targetDate = expDate;
                }
                else if (TryExtractRelativeWeekday(after, localToday, out DateOnly wdDate, out _))
                {
                    targetDate = wdDate;
                }

                if (!hasExplicitPeriod &&
                    (after.Contains("今晚", StringComparison.Ordinal) ||
                     after.Contains("明晚", StringComparison.Ordinal) ||
                     after.Contains("明天晚上", StringComparison.Ordinal)) &&
                    clockMinutes < 12 * 60 && clockMinutes >= 60)
                {
                    clockMinutes += 12 * 60;
                }

                _ = periodWord;
                long targetMs = TimeZoneHelper.LocalDateTimeToUtcMs(targetDate, clockMinutes, tz);
                snoozeUntilIso = FormatIso(targetMs, tz);
            }
            else if (after.Contains("明晚", StringComparison.Ordinal) || after.Contains("明天晚上", StringComparison.Ordinal))
            {
                long targetMs = TimeZoneHelper.LocalDateTimeToUtcMs(localToday.AddDays(1), 20 * 60, tz);
                snoozeUntilIso = FormatIso(targetMs, tz);
            }
            else if (after.Contains("明天下午", StringComparison.Ordinal))
            {
                long targetMs = TimeZoneHelper.LocalDateTimeToUtcMs(localToday.AddDays(1), 15 * 60, tz);
                snoozeUntilIso = FormatIso(targetMs, tz);
            }
            else if (after.Contains("明天中午", StringComparison.Ordinal))
            {
                long targetMs = TimeZoneHelper.LocalDateTimeToUtcMs(localToday.AddDays(1), 12 * 60, tz);
                snoozeUntilIso = FormatIso(targetMs, tz);
            }
            else if (after.Contains("今晚", StringComparison.Ordinal))
            {
                preset = "tonight";
            }
            else if (after.Contains("明天", StringComparison.Ordinal) || after.Contains("明早", StringComparison.Ordinal))
            {
                preset = "tomorrow_morning";
            }
            else if (after.Contains("大后天", StringComparison.Ordinal))
            {
                int tod = InferPeriodDefaultMinutes(after);
                long targetMs = TimeZoneHelper.LocalDateTimeToUtcMs(localToday.AddDays(3), tod, tz);
                snoozeUntilIso = FormatIso(targetMs, tz);
            }
            else if (after.Contains("后天", StringComparison.Ordinal))
            {
                int tod = InferPeriodDefaultMinutes(after);
                long targetMs = TimeZoneHelper.LocalDateTimeToUtcMs(localToday.AddDays(2), tod, tz);
                snoozeUntilIso = FormatIso(targetMs, tz);
            }
            else if (TryExtractExplicitDate(after, localToday, out DateOnly expDateOnly, out _))
            {
                int tod = InferPeriodDefaultMinutes(after);
                long targetMs = TimeZoneHelper.LocalDateTimeToUtcMs(expDateOnly, tod, tz);
                snoozeUntilIso = FormatIso(targetMs, tz);
            }
            else if (TryExtractRelativeWeekday(after, localToday, out DateOnly wdDateOnly, out _))
            {
                int tod = InferPeriodDefaultMinutes(after);
                long targetMs = TimeZoneHelper.LocalDateTimeToUtcMs(wdDateOnly, tod, tz);
                snoozeUntilIso = FormatIso(targetMs, tz);
            }
            else
            {
                preset = "10m";
            }
        }

        var op = new AiOperation(
            Kind: AiOperationKind.SnoozeOccurrence,
            Risk: AiActionRisk.Normal,
            Summary: string.Empty,
            TaskTitleHint: hint,
            SnoozeUntilIso: snoozeUntilIso,
            SnoozeMinutes: snoozeMinutes,
            Preset: preset);
        return op with { Summary = BuildSummary(op) };
    }

    private static int InferPeriodDefaultMinutes(string text)
    {
        if (text.Contains("晚上", StringComparison.Ordinal) ||
            text.Contains("傍晚", StringComparison.Ordinal) ||
            text.Contains("晚间", StringComparison.Ordinal))
        {
            return 20 * 60;
        }

        if (text.Contains("下午", StringComparison.Ordinal))
        {
            return 15 * 60;
        }

        if (text.Contains("中午", StringComparison.Ordinal))
        {
            return 12 * 60;
        }

        return DefaultTimeOfDayMinutes;
    }

    // --- 5. Start Timer ---

    private static bool IsStartTimerIntent(string text, IReadOnlyList<string> existingTimerTitles)
    {
        if (StartTimerExplicitRegex().IsMatch(text))
        {
            return true;
        }

        if (text.Contains("计时", StringComparison.Ordinal) && TryExtractDurationMinutes(text, out _, out _))
        {
            return true;
        }

        if ((text.Contains("计时", StringComparison.Ordinal) || text.Contains("定时", StringComparison.Ordinal)) &&
            existingTimerTitles.Any(t => !string.IsNullOrWhiteSpace(t) && text.Contains(t, StringComparison.OrdinalIgnoreCase)))
        {
            return true;
        }

        return false;
    }

    private static AiOperation ParseStartTimer(string text, IReadOnlyList<string> existingTimerTitles)
    {
        int? timerMinutes = null;
        string working = text;

        if (TryExtractDurationMinutes(working, out int mins, out Match? durMatch) && durMatch is not null)
        {
            timerMinutes = mins;
            working = RemoveSpan(working, durMatch.Index, durMatch.Length);
        }

        // Check existing timer titles first
        string? matchedExisting = existingTimerTitles
            .Where(t => !string.IsNullOrWhiteSpace(t) && text.Contains(t, StringComparison.OrdinalIgnoreCase))
            .OrderByDescending(t => t.Length)
            .FirstOrDefault();

        string hint;
        if (matchedExisting is not null)
        {
            hint = matchedExisting;
        }
        else
        {
            working = TimerKeywordStripRegex().Replace(working, string.Empty);
            hint = CleanupTitle(working);
            if (string.IsNullOrWhiteSpace(hint))
            {
                hint = timerMinutes.HasValue ? $"{timerMinutes.Value}分钟倒计时" : "倒计时";
            }
        }

        var op = new AiOperation(
            Kind: AiOperationKind.StartTimer,
            Risk: AiActionRisk.Normal,
            Summary: string.Empty,
            TaskTitleHint: hint,
            TimerMinutes: timerMinutes);
        return op with { Summary = BuildSummary(op) };
    }

    // --- 6. Create Task ---

    private static AiOperation? ParseCreateTask(
        string text,
        long nowMs,
        TimeZoneInfo tz,
        AckMode defaultAckMode,
        CalendarMode defaultCalendarMode)
    {
        string working = text;
        DateTimeOffset localNow = TimeZoneHelper.UtcMsToZoned(nowMs, tz);
        DateOnly localToday = DateOnly.FromDateTime(localNow.DateTime);

        // 6.1 Extract AckMode
        AckMode ackMode = defaultAckMode;
        if (AlarmAckRegex().IsMatch(working))
        {
            ackMode = AckMode.Alarm;
            working = AlarmAckRegex().Replace(working, " ");
        }
        else if (ConfirmAckRegex().IsMatch(working))
        {
            ackMode = AckMode.Confirm;
            working = ConfirmAckRegex().Replace(working, " ");
        }
        else if (NotifyAckRegex().IsMatch(working))
        {
            ackMode = AckMode.Notify;
            working = NotifyAckRegex().Replace(working, " ");
        }

        // 6.2 Extract Lead Reminders ("提前3天和2小时提醒")
        List<int>? leadReminders = null;
        Match leadPhraseMatch = LeadReminderPhraseRegex().Match(working);
        if (leadPhraseMatch.Success)
        {
            leadReminders = ExtractAllDurationMinutes(leadPhraseMatch.Groups["body"].Value);
            working = RemoveSpan(working, leadPhraseMatch.Index, leadPhraseMatch.Length);
        }

        // 6.3 Check Trigger Types in spec §4.3.6 priority order:
        // workday -> lunar -> interval -> rrule -> deadline -> once -> inbox

        // A. Workday
        Match workdayMatch = WorkdayRegex().Match(working);
        if (workdayMatch.Success)
        {
            working = RemoveSpan(working, workdayMatch.Index, workdayMatch.Length);
            int tod = ExtractClockTimeAndStrip(ref working, DefaultTimeOfDayMinutes, out _);
            string title = CleanupTitle(working);
            if (string.IsNullOrEmpty(title)) return null;

            var op = new AiOperation(
                Kind: AiOperationKind.CreateTask,
                Risk: AiActionRisk.Normal,
                Summary: string.Empty,
                Title: title,
                TriggerType: TriggerType.Workday,
                TimeOfDayMinutes: tod,
                AckMode: ackMode,
                CalendarMode: defaultCalendarMode);
            return op with { Summary = BuildSummary(op) };
        }

        // B. Lunar
        Match lunarMatch = LunarRegex().Match(working);
        if (lunarMatch.Success)
        {
            bool isLeap = lunarMatch.Groups["leap"].Success;
            int? lunarMonth = ParseLunarMonth(lunarMatch.Groups["month"].Value);
            int? lunarDay = ParseLunarDay(lunarMatch.Groups["day"].Value);
            if (lunarMonth.HasValue && lunarDay.HasValue)
            {
                working = RemoveSpan(working, lunarMatch.Index, lunarMatch.Length);
                int tod = ExtractClockTimeAndStrip(ref working, DefaultTimeOfDayMinutes, out _);
                string title = CleanupTitle(working);
                if (string.IsNullOrEmpty(title)) return null;

                var op = new AiOperation(
                    Kind: AiOperationKind.CreateTask,
                    Risk: AiActionRisk.Normal,
                    Summary: string.Empty,
                    Title: title,
                    TriggerType: TriggerType.Lunar,
                    TimeOfDayMinutes: tod,
                    LunarMonth: lunarMonth.Value,
                    LunarDay: lunarDay.Value,
                    LunarIsLeap: isLeap,
                    AckMode: ackMode,
                    CalendarMode: defaultCalendarMode);
                return op with { Summary = BuildSummary(op) };
            }
        }

        // C. Interval ("完成后每隔7天换床单")
        Match intervalMatch = IntervalRegex().Match(working);
        if (intervalMatch.Success)
        {
            int days = ParseChineseOrArabicInt(intervalMatch.Groups["days"].Value) ?? 1;
            days = Math.Max(1, days);
            working = RemoveSpan(working, intervalMatch.Index, intervalMatch.Length);
            int tod = ExtractClockTimeAndStrip(ref working, DefaultTimeOfDayMinutes, out _);
            string title = CleanupTitle(working);
            if (string.IsNullOrEmpty(title)) return null;

            var op = new AiOperation(
                Kind: AiOperationKind.CreateTask,
                Risk: AiActionRisk.Normal,
                Summary: string.Empty,
                Title: title,
                TriggerType: TriggerType.Interval,
                IntervalDays: days,
                TimeOfDayMinutes: tod,
                AckMode: ackMode,
                CalendarMode: defaultCalendarMode);
            return op with { Summary = BuildSummary(op) };
        }

        // D. RRule (daily / weekly / monthly last day / monthly day / yearly)
        if (TryParseRRuleClause(ref working, nowMs, localToday, tz, out string rrule, out string anchorIso, out int rruleTod))
        {
            string title = CleanupTitle(working);
            if (string.IsNullOrEmpty(title)) return null;

            var op = new AiOperation(
                Kind: AiOperationKind.CreateTask,
                Risk: AiActionRisk.Normal,
                Summary: string.Empty,
                Title: title,
                TriggerType: TriggerType.RRule,
                DueAtIso: anchorIso,
                RRule: rrule,
                TimeOfDayMinutes: rruleTod,
                AckMode: ackMode,
                CalendarMode: defaultCalendarMode);
            return op with { Summary = BuildSummary(op) };
        }

        // E & F. Deadline vs Once
        bool hasDeadlineKeyword = DeadlineKeywordRegex().IsMatch(working);
        if (hasDeadlineKeyword)
        {
            working = DeadlineKeywordRegex().Replace(working, " ");
        }

        bool isDeadline = hasDeadlineKeyword || (leadReminders is not null && leadReminders.Count > 0);
        if (isDeadline && (leadReminders is null || leadReminders.Count == 0))
        {
            leadReminders = [1440, 120];
        }

        long? dueMs = TryExtractOneShotDateTime(ref working, nowMs, localNow, localToday, tz);

        if (isDeadline)
        {
            long effectiveDueMs = dueMs ?? TimeZoneHelper.LocalDateTimeToUtcMs(localToday.AddDays(1), 18 * 60, tz);
            string title = CleanupTitle(working);
            if (string.IsNullOrEmpty(title)) return null;

            var op = new AiOperation(
                Kind: AiOperationKind.CreateTask,
                Risk: AiActionRisk.Normal,
                Summary: string.Empty,
                Title: title,
                TriggerType: TriggerType.Deadline,
                DueAtIso: FormatIso(effectiveDueMs, tz),
                LeadReminders: leadReminders,
                AckMode: ackMode,
                CalendarMode: defaultCalendarMode);
            return op with { Summary = BuildSummary(op) };
        }

        if (dueMs.HasValue)
        {
            string title = CleanupTitle(working);
            if (string.IsNullOrEmpty(title)) return null;

            var op = new AiOperation(
                Kind: AiOperationKind.CreateTask,
                Risk: AiActionRisk.Normal,
                Summary: string.Empty,
                Title: title,
                TriggerType: TriggerType.Once,
                DueAtIso: FormatIso(dueMs.Value, tz),
                AckMode: ackMode,
                CalendarMode: defaultCalendarMode);
            return op with { Summary = BuildSummary(op) };
        }

        // G. Inbox (no time expression matched)
        string inboxTitle = CleanupTitle(working);
        if (string.IsNullOrEmpty(inboxTitle))
        {
            return null;
        }

        var inboxOp = new AiOperation(
            Kind: AiOperationKind.CreateTask,
            Risk: AiActionRisk.Normal,
            Summary: string.Empty,
            Title: inboxTitle,
            TriggerType: TriggerType.Inbox,
            AckMode: ackMode,
            CalendarMode: defaultCalendarMode);
        return inboxOp with { Summary = BuildSummary(inboxOp) };
    }

}
