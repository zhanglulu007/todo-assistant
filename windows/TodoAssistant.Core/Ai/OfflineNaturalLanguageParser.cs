using System.Globalization;
using System.Text;
using System.Text.Json;
using System.Text.RegularExpressions;
using TodoAssistant.Core.Models;
using TodoAssistant.Core.Recurrence;

namespace TodoAssistant.Core.Ai;

/// <summary>
/// Deterministic offline Chinese natural-language parser and LLM tool-call normalizer
/// implementing spec/ai-assistant.md §3-§4 and passing 100% of spec/vectors/nl_parser_vectors.json.
/// </summary>
public static partial class OfflineNaturalLanguageParser
{
    private const int DefaultTimeOfDayMinutes = 540; // 09:00

    private static readonly string[] OrderedRRuleDays = ["MO", "TU", "WE", "TH", "FR", "SA", "SU"];

    public static AiPlanResult Parse(
        string? inputText,
        long nowMs,
        string? timezone = null,
        IReadOnlyList<string>? existingTimerTitles = null,
        AckMode defaultAckMode = AckMode.Notify,
        CalendarMode defaultCalendarMode = CalendarMode.Display,
        bool usedOfflineFallback = false,
        string? fallbackReason = null)
    {
        string normalized = NormalizeWhitespace(inputText);
        if (string.IsNullOrEmpty(normalized))
        {
            return new AiPlanResult(
                AssistantReply: "请输入待办指令，或点击麦克风开始语音输入。",
                Operations: [],
                UsedOfflineFallback: usedOfflineFallback,
                FallbackReason: fallbackReason,
                ModelUsed: "offline-rules");
        }

        string tzId = string.IsNullOrWhiteSpace(timezone) ? TimeZoneHelper.GetDefaultIanaTimeZoneId() : timezone.Trim();
        TimeZoneInfo tz = TimeZoneHelper.ResolveTimeZone(tzId);
        IReadOnlyList<string> timers = existingTimerTitles ?? [];

        List<string> clauses = SplitClauses(normalized, timers);
        var operations = new List<AiOperation>(clauses.Count);

        foreach (string clause in clauses)
        {
            AiOperation? op = ParseClause(clause, nowMs, tz, timers, defaultAckMode, defaultCalendarMode);
            if (op is not null)
            {
                operations.Add(op);
            }
        }

        string reply = operations.Count switch
        {
            0 => "未能识别到具体操作，请尝试更清晰地描述任务内容或时间。",
            1 => $"已通过离线规则解析：{operations[0].Summary}",
            _ => $"已通过离线规则解析出 {operations.Count} 项操作，请确认后执行。"
        };

        return new AiPlanResult(
            AssistantReply: reply,
            Operations: operations,
            UsedOfflineFallback: usedOfflineFallback,
            FallbackReason: fallbackReason,
            ModelUsed: "offline-rules");
    }

    /// <summary>
    /// F-03: Parses a natural-language reschedule / schedule expression (e.g. "明天下午3点", "下周一上午", "2小时后")
    /// into a concrete UTC epoch millisecond timestamp using the unified offline NL rules.
    /// </summary>
    public static long? ParseRescheduleTargetMs(
        string? inputText,
        long nowMs,
        string? timezone = null)
    {
        string trimmed = NormalizeWhitespace(inputText);
        if (string.IsNullOrEmpty(trimmed))
        {
            return null;
        }

        string tzId = string.IsNullOrWhiteSpace(timezone) ? TimeZoneHelper.GetDefaultIanaTimeZoneId() : timezone.Trim();

        // Try direct snooze syntax first ("把任务推到<inputText>") for preset expressions like "今晚", "明天", "30分钟后".
        AiPlanResult snoozeTry = Parse($"把占位任务推到{trimmed}", nowMs, tzId);
        AiOperation? snoozeOp = snoozeTry.Operations.FirstOrDefault(o => o.Kind == AiOperationKind.SnoozeOccurrence);
        if (snoozeOp is not null)
        {
            if (!string.IsNullOrWhiteSpace(snoozeOp.SnoozeUntilIso) &&
                DateTimeOffset.TryParse(snoozeOp.SnoozeUntilIso, CultureInfo.InvariantCulture, DateTimeStyles.RoundtripKind, out DateTimeOffset dto))
            {
                return dto.ToUnixTimeMilliseconds();
            }

            if (snoozeOp.SnoozeMinutes is > 0)
            {
                return nowMs + snoozeOp.SnoozeMinutes.Value * 60_000L;
            }

            if (!string.IsNullOrWhiteSpace(snoozeOp.Preset))
            {
                return snoozeOp.Preset switch
                {
                    "10m" => nowMs + 10 * 60_000L,
                    "1h" => nowMs + 60 * 60_000L,
                    "tonight" => ReminderStateMachine.ComputeSnoozeTonightMs(nowMs, tzId),
                    "tomorrow_morning" => ReminderStateMachine.ComputeSnoozeTomorrowMorningMs(nowMs, tzId),
                    _ => null
                };
            }
        }

        // Fall back to create_task time extraction ("<inputText> 占位任务").
        AiPlanResult createTry = Parse($"{trimmed} 占位任务", nowMs, tzId);
        AiOperation? createOp = createTry.Operations.FirstOrDefault(o =>
            o.Kind == AiOperationKind.CreateTask && !string.IsNullOrWhiteSpace(o.DueAtIso));
        if (createOp is not null &&
            DateTimeOffset.TryParse(createOp.DueAtIso, CultureInfo.InvariantCulture, DateTimeStyles.RoundtripKind, out DateTimeOffset createDto))
        {
            return createDto.ToUnixTimeMilliseconds();
        }

        return null;
    }

    public static AiOperation? NormalizeToolCall(
        string toolName,
        string argumentsJson,
        AckMode defaultAckMode = AckMode.Notify,
        CalendarMode defaultCalendarMode = CalendarMode.Display)
    {
        if (!AiEnumExtensions.TryParseOperationKind(toolName, out AiOperationKind kind))
        {
            return null;
        }

        JsonDocument doc;
        try
        {
            doc = JsonDocument.Parse(string.IsNullOrWhiteSpace(argumentsJson) ? "{}" : argumentsJson);
        }
        catch (JsonException)
        {
            return null;
        }

        using (doc)
        {
            if (doc.RootElement.ValueKind != JsonValueKind.Object)
            {
                return null;
            }

            JsonElement root = doc.RootElement;

            switch (kind)
            {
                case AiOperationKind.CreateTask:
                {
                    string? title = GetString(root, "title");
                    if (string.IsNullOrWhiteSpace(title))
                    {
                        return null;
                    }

                    string? dueAtIso = GetString(root, "dueAtIso");
                    string? rawRRule = GetString(root, "rrule");
                    string? rrule = StripRRulePrefix(rawRRule);
                    int? intervalDays = GetPositiveInt(root, "intervalDays");
                    int? timerMinutes = GetPositiveInt(root, "timerMinutes");
                    int? timeOfDayMinutes = GetClampedTimeOfDay(root, "timeOfDayMinutes");
                    IReadOnlyList<int>? leadReminders = GetLeadReminders(root, "leadReminders");
                    int? lunarMonth = GetClampedInt(root, "lunarMonth", 1, 12);
                    int? lunarDay = GetClampedInt(root, "lunarDay", 1, 30);
                    bool? lunarIsLeap = GetBool(root, "lunarIsLeap");
                    string? notes = GetString(root, "notes");
                    IReadOnlyList<string>? tags = GetStringList(root, "tags");
                    IReadOnlyList<string>? subtasks = GetStringList(root, "subtasks");

                    TriggerType triggerType = ParseTriggerTypeOrInfer(
                        GetString(root, "triggerType"),
                        dueAtIso,
                        rrule,
                        intervalDays,
                        timerMinutes,
                        lunarMonth,
                        leadReminders);

                    if (triggerType == TriggerType.Deadline && (leadReminders is null || leadReminders.Count == 0))
                    {
                        leadReminders = [1440, 120];
                    }

                    AckMode ackFallback = triggerType == TriggerType.Timer ? AckMode.Confirm : defaultAckMode;
                    AckMode ackMode = ParseAckModeSafe(GetString(root, "ackMode"), ackFallback);

                    CalendarMode calFallback = triggerType == TriggerType.Timer ? CalendarMode.Off : defaultCalendarMode;
                    CalendarMode calendarMode = ParseCalendarModeSafe(GetString(root, "calendarMode"), calFallback);

                    var op = new AiOperation(
                        Kind: AiOperationKind.CreateTask,
                        Risk: AiActionRisk.Normal,
                        Summary: string.Empty,
                        Title: title.Trim(),
                        Notes: notes,
                        TriggerType: triggerType,
                        DueAtIso: dueAtIso,
                        RRule: rrule,
                        IntervalDays: intervalDays,
                        TimerMinutes: timerMinutes,
                        TimeOfDayMinutes: timeOfDayMinutes,
                        LeadReminders: leadReminders,
                        LunarMonth: lunarMonth,
                        LunarDay: lunarDay,
                        LunarIsLeap: lunarIsLeap,
                        AckMode: ackMode,
                        CalendarMode: calendarMode,
                        Tags: tags,
                        Subtasks: subtasks);
                    return op with { Summary = BuildSummary(op) };
                }

                case AiOperationKind.UpdateTask:
                {
                    string? taskId = GetString(root, "taskId");
                    string? hint = GetString(root, "taskTitleHint");
                    string? newTitle = GetString(root, "newTitle");
                    if (string.IsNullOrWhiteSpace(taskId) && string.IsNullOrWhiteSpace(hint))
                    {
                        return null;
                    }

                    string? rrule = StripRRulePrefix(GetString(root, "rrule"));
                    AckMode? ackMode = TryParseAckModeNullable(GetString(root, "ackMode"));
                    CalendarMode? calendarMode = TryParseCalendarModeNullable(GetString(root, "calendarMode"));

                    var op = new AiOperation(
                        Kind: AiOperationKind.UpdateTask,
                        Risk: AiActionRisk.Normal,
                        Summary: string.Empty,
                        TaskId: taskId,
                        TaskTitleHint: hint,
                        NewTitle: newTitle,
                        Notes: GetString(root, "notes"),
                        DueAtIso: GetString(root, "dueAtIso"),
                        RRule: rrule,
                        IntervalDays: GetPositiveInt(root, "intervalDays"),
                        TimerMinutes: GetPositiveInt(root, "timerMinutes"),
                        TimeOfDayMinutes: GetClampedTimeOfDay(root, "timeOfDayMinutes"),
                        AckMode: ackMode,
                        CalendarMode: calendarMode,
                        Archived: GetBool(root, "archived"));
                    return op with { Summary = BuildSummary(op) };
                }

                case AiOperationKind.CompleteOccurrence:
                {
                    string? occId = GetString(root, "occurrenceId");
                    string? taskId = GetString(root, "taskId");
                    string? hint = GetString(root, "taskTitleHint");
                    if (string.IsNullOrWhiteSpace(occId) && string.IsNullOrWhiteSpace(taskId) && string.IsNullOrWhiteSpace(hint))
                    {
                        return null;
                    }

                    string rawAction = GetString(root, "action")?.ToLowerInvariant() ?? "done";
                    string action = rawAction == "skip" ? "skip" : "done";

                    var op = new AiOperation(
                        Kind: AiOperationKind.CompleteOccurrence,
                        Risk: AiActionRisk.Normal,
                        Summary: string.Empty,
                        TaskId: taskId,
                        OccurrenceId: occId,
                        TaskTitleHint: hint,
                        Action: action);
                    return op with { Summary = BuildSummary(op) };
                }

                case AiOperationKind.SnoozeOccurrence:
                {
                    string? occId = GetString(root, "occurrenceId");
                    string? taskId = GetString(root, "taskId");
                    string? hint = GetString(root, "taskTitleHint");
                    if (string.IsNullOrWhiteSpace(occId) && string.IsNullOrWhiteSpace(taskId) && string.IsNullOrWhiteSpace(hint))
                    {
                        return null;
                    }

                    string? snoozeUntilIso = GetString(root, "snoozeUntilIso");
                    int? snoozeMinutes = GetPositiveInt(root, "snoozeMinutes");
                    string? preset = NormalizeSnoozePreset(GetString(root, "preset"));
                    if (string.IsNullOrWhiteSpace(snoozeUntilIso) && !snoozeMinutes.HasValue && string.IsNullOrWhiteSpace(preset))
                    {
                        preset = "10m";
                    }

                    var op = new AiOperation(
                        Kind: AiOperationKind.SnoozeOccurrence,
                        Risk: AiActionRisk.Normal,
                        Summary: string.Empty,
                        TaskId: taskId,
                        OccurrenceId: occId,
                        TaskTitleHint: hint,
                        SnoozeUntilIso: snoozeUntilIso,
                        SnoozeMinutes: snoozeMinutes,
                        Preset: preset);
                    return op with { Summary = BuildSummary(op) };
                }

                case AiOperationKind.StartTimer:
                {
                    string? taskId = GetString(root, "taskId");
                    string? hint = GetString(root, "taskTitleHint");
                    int? timerMinutes = GetPositiveInt(root, "timerMinutes");
                    if (string.IsNullOrWhiteSpace(taskId) && string.IsNullOrWhiteSpace(hint) && !timerMinutes.HasValue)
                    {
                        return null;
                    }

                    var op = new AiOperation(
                        Kind: AiOperationKind.StartTimer,
                        Risk: AiActionRisk.Normal,
                        Summary: string.Empty,
                        TaskId: taskId,
                        TaskTitleHint: hint ?? (timerMinutes.HasValue ? $"{timerMinutes.Value}分钟倒计时" : null),
                        TimerMinutes: timerMinutes);
                    return op with { Summary = BuildSummary(op) };
                }

                case AiOperationKind.DeleteTask:
                {
                    string? taskId = GetString(root, "taskId");
                    string? hint = GetString(root, "taskTitleHint");
                    if (string.IsNullOrWhiteSpace(taskId) && string.IsNullOrWhiteSpace(hint))
                    {
                        return null;
                    }

                    var op = new AiOperation(
                        Kind: AiOperationKind.DeleteTask,
                        Risk: AiActionRisk.Destructive, // ALWAYS destructive per spec §3
                        Summary: string.Empty,
                        TaskId: taskId,
                        TaskTitleHint: hint,
                        Reason: GetString(root, "reason"));
                    return op with { Summary = BuildSummary(op) };
                }

                case AiOperationKind.QueryTasks:
                {
                    string scope = NormalizeQueryScope(GetString(root, "scope"));
                    string? keyword = GetString(root, "keyword");
                    int? daysAhead = GetPositiveInt(root, "daysAhead");

                    var op = new AiOperation(
                        Kind: AiOperationKind.QueryTasks,
                        Risk: AiActionRisk.Read, // ALWAYS read per spec §3
                        Summary: string.Empty,
                        Scope: scope,
                        Keyword: keyword,
                        DaysAhead: daysAhead);
                    return op with { Summary = BuildSummary(op) };
                }

                default:
                    return null;
            }
        }
    }

    // =========================================================================
    // Clause Splitting
    // =========================================================================

    private static List<string> SplitClauses(string input, IReadOnlyList<string> existingTimerTitles)
    {
        // Split on punctuation and conjunctions, keeping the separator kind so we know whether to re-merge.
        MatchCollection matches = ClauseSeparatorRegex().Matches(input);
        if (matches.Count == 0)
        {
            return [input];
        }

        var rawSegments = new List<(string Text, string Separator)>();
        int lastIndex = 0;
        foreach (Match m in matches)
        {
            string seg = input[lastIndex..m.Index].Trim();
            rawSegments.Add((seg, m.Value));
            lastIndex = m.Index + m.Length;
        }

        string tail = input[lastIndex..].Trim();
        rawSegments.Add((tail, string.Empty));

        var clauses = new List<string>();
        string pendingSep = string.Empty;

        foreach ((string segment, string nextSep) in rawSegments)
        {
            if (string.IsNullOrWhiteSpace(segment))
            {
                pendingSep = string.IsNullOrEmpty(pendingSep) ? nextSep : pendingSep + nextSep;
                continue;
            }

            if (clauses.Count == 0)
            {
                clauses.Add(segment);
                pendingSep = nextSep;
                continue;
            }

            bool isPureModifier = IsPureModifierSegment(segment);
            bool isStrongSplit = ContainsStrongClauseJoiner(pendingSep);
            bool startsNewIntent = !isPureModifier && (isStrongSplit || StartsNewActionOrScheduleIntent(segment, existingTimerTitles));

            if (startsNewIntent)
            {
                clauses.Add(segment);
            }
            else
            {
                string joiner = pendingSep.Contains('，') ? "，" : pendingSep.Contains(',') ? "," : "，";
                clauses[^1] = clauses[^1] + joiner + segment;
            }

            pendingSep = nextSep;
        }

        return clauses;
    }

    private static bool ContainsStrongClauseJoiner(string sep) =>
        sep.Contains(';') ||
        sep.Contains('；') ||
        sep.Contains("然后", StringComparison.Ordinal) ||
        sep.Contains("顺便", StringComparison.Ordinal) ||
        sep.Contains("并且", StringComparison.Ordinal) ||
        sep.Contains("还有", StringComparison.Ordinal);

    private static bool IsPureModifierSegment(string segment)
    {
        string s = segment.Trim().Trim('。', '！', '!', '.', '，', ',');
        if (string.IsNullOrEmpty(s))
        {
            return true;
        }

        // Remove ack-mode modifiers and lead-reminder phrases; if nothing substantive remains, it's a pure modifier.
        string stripped = AckModifierRegex().Replace(s, string.Empty);
        stripped = LeadReminderPhraseRegex().Replace(stripped, string.Empty);
        stripped = ModifierConnectorTrimRegex().Replace(stripped, string.Empty);
        return string.IsNullOrWhiteSpace(stripped);
    }

    private static bool StartsNewActionOrScheduleIntent(string segment, IReadOnlyList<string> existingTimerTitles)
    {
        if (IsQueryIntent(segment) ||
            IsDeleteIntent(segment) ||
            IsCompleteOrSkipIntent(segment) ||
            IsSnoozeIntent(segment) ||
            IsStartTimerIntent(segment, existingTimerTitles))
        {
            return true;
        }

        // New independent scheduled task clause
        if (WorkdayRegex().IsMatch(segment) ||
            LunarRegex().IsMatch(segment) ||
            IntervalRegex().IsMatch(segment) ||
            DailyRegex().IsMatch(segment) ||
            WeeklyRegex().IsMatch(segment) ||
            MonthlyLastDayRegex().IsMatch(segment) ||
            MonthlyDayRegex().IsMatch(segment) ||
            YearlyDateRegex().IsMatch(segment) ||
            RelativeOffsetRegex().IsMatch(segment) ||
            ExplicitDateRegex().IsMatch(segment) ||
            RelativeDayRegex().IsMatch(segment) ||
            RelativeWeekdayRegex().IsMatch(segment))
        {
            return true;
        }

        return false;
    }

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
            else if (after.Contains("今晚", StringComparison.Ordinal))
            {
                preset = "tonight";
            }
            else if (after.Contains("明天", StringComparison.Ordinal) || after.Contains("明早", StringComparison.Ordinal))
            {
                preset = "tomorrow_morning";
            }
            else if (after.Contains("后天", StringComparison.Ordinal))
            {
                long targetMs = TimeZoneHelper.LocalDateTimeToUtcMs(localToday.AddDays(2), DefaultTimeOfDayMinutes, tz);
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

    // =========================================================================
    // RRule Parsing & Anchor Date Computation
    // =========================================================================

    private static bool TryParseRRuleClause(
        ref string working,
        long nowMs,
        DateOnly localToday,
        TimeZoneInfo tz,
        out string rrule,
        out string anchorIso,
        out int timeOfDayMinutes)
    {
        // 1. Weekly: 每(周|星期|礼拜)([一二三四五六日天、,，和与]+)
        Match weekly = WeeklyRegex().Match(working);
        if (weekly.Success)
        {
            List<string> byDays = ParseWeekdayList(weekly.Groups["days"].Value);
            if (byDays.Count > 0)
            {
                working = RemoveSpan(working, weekly.Index, weekly.Length);
                timeOfDayMinutes = ExtractClockTimeAndStrip(ref working, DefaultTimeOfDayMinutes, out _);
                rrule = $"FREQ=WEEKLY;BYDAY={string.Join(',', byDays)}";

                // Find first date >= localToday whose weekday is in byDays and datetime >= nowMs
                var targetDowSet = new HashSet<DayOfWeek>(byDays.Select(MapRRuleDayToDayOfWeek));
                DateOnly candidate = localToday;
                long chosenMs = TimeZoneHelper.LocalDateTimeToUtcMs(localToday, timeOfDayMinutes, tz);
                for (int offset = 0; offset <= 14; offset++)
                {
                    DateOnly d = localToday.AddDays(offset);
                    if (!targetDowSet.Contains(d.DayOfWeek))
                    {
                        continue;
                    }

                    long ms = TimeZoneHelper.LocalDateTimeToUtcMs(d, timeOfDayMinutes, tz);
                    if (ms >= nowMs)
                    {
                        candidate = d;
                        chosenMs = ms;
                        break;
                    }
                }

                _ = candidate;
                anchorIso = FormatIso(chosenMs, tz);
                return true;
            }
        }

        // 2. Daily: 每天 / 每日
        Match daily = DailyRegex().Match(working);
        if (daily.Success)
        {
            working = RemoveSpan(working, daily.Index, daily.Length);
            timeOfDayMinutes = ExtractClockTimeAndStrip(ref working, DefaultTimeOfDayMinutes, out _);
            rrule = "FREQ=DAILY";

            long todayMs = TimeZoneHelper.LocalDateTimeToUtcMs(localToday, timeOfDayMinutes, tz);
            long chosenMs = todayMs >= nowMs
                ? todayMs
                : TimeZoneHelper.LocalDateTimeToUtcMs(localToday.AddDays(1), timeOfDayMinutes, tz);
            anchorIso = FormatIso(chosenMs, tz);
            return true;
        }

        // 3. Monthly last day: 每月最后一天
        Match monthlyLast = MonthlyLastDayRegex().Match(working);
        if (monthlyLast.Success)
        {
            working = RemoveSpan(working, monthlyLast.Index, monthlyLast.Length);
            timeOfDayMinutes = ExtractClockTimeAndStrip(ref working, DefaultTimeOfDayMinutes, out _);
            rrule = "FREQ=MONTHLY;BYMONTHDAY=-1";

            int lastDayThisMonth = DateTime.DaysInMonth(localToday.Year, localToday.Month);
            var thisMonthLast = new DateOnly(localToday.Year, localToday.Month, lastDayThisMonth);
            long thisMs = TimeZoneHelper.LocalDateTimeToUtcMs(thisMonthLast, timeOfDayMinutes, tz);
            long chosenMs;
            if (thisMs >= nowMs)
            {
                chosenMs = thisMs;
            }
            else
            {
                DateOnly nextMonth = new DateOnly(localToday.Year, localToday.Month, 1).AddMonths(1);
                var nextMonthLast = new DateOnly(nextMonth.Year, nextMonth.Month, DateTime.DaysInMonth(nextMonth.Year, nextMonth.Month));
                chosenMs = TimeZoneHelper.LocalDateTimeToUtcMs(nextMonthLast, timeOfDayMinutes, tz);
            }

            anchorIso = FormatIso(chosenMs, tz);
            return true;
        }

        // 4. Monthly day: 每月(\d{1,2})[号日]?
        Match monthlyDay = MonthlyDayRegex().Match(working);
        if (monthlyDay.Success)
        {
            int day = Math.Clamp(int.Parse(monthlyDay.Groups["day"].Value, CultureInfo.InvariantCulture), 1, 31);
            working = RemoveSpan(working, monthlyDay.Index, monthlyDay.Length);
            timeOfDayMinutes = ExtractClockTimeAndStrip(ref working, DefaultTimeOfDayMinutes, out _);
            rrule = $"FREQ=MONTHLY;BYMONTHDAY={day}";

            long chosenMs = FindFirstMonthlyDayAnchor(localToday, day, timeOfDayMinutes, nowMs, tz);
            anchorIso = FormatIso(chosenMs, tz);
            return true;
        }

        // 5. Yearly: 每年(\d{1,2})月(\d{1,2})[号日]?
        Match yearly = YearlyDateRegex().Match(working);
        if (yearly.Success)
        {
            int month = Math.Clamp(int.Parse(yearly.Groups["month"].Value, CultureInfo.InvariantCulture), 1, 12);
            int day = Math.Clamp(int.Parse(yearly.Groups["day"].Value, CultureInfo.InvariantCulture), 1, 31);
            working = RemoveSpan(working, yearly.Index, yearly.Length);
            timeOfDayMinutes = ExtractClockTimeAndStrip(ref working, DefaultTimeOfDayMinutes, out _);
            rrule = $"FREQ=YEARLY;BYMONTH={month};BYMONTHDAY={day}";

            int clampedDayThisYear = Math.Min(day, DateTime.DaysInMonth(localToday.Year, month));
            var thisYearDate = new DateOnly(localToday.Year, month, clampedDayThisYear);
            long thisYearMs = TimeZoneHelper.LocalDateTimeToUtcMs(thisYearDate, timeOfDayMinutes, tz);
            long chosenMs;
            if (thisYearMs >= nowMs)
            {
                chosenMs = thisYearMs;
            }
            else
            {
                int nextYear = localToday.Year + 1;
                int clampedDayNextYear = Math.Min(day, DateTime.DaysInMonth(nextYear, month));
                chosenMs = TimeZoneHelper.LocalDateTimeToUtcMs(new DateOnly(nextYear, month, clampedDayNextYear), timeOfDayMinutes, tz);
            }

            anchorIso = FormatIso(chosenMs, tz);
            return true;
        }

        rrule = string.Empty;
        anchorIso = string.Empty;
        timeOfDayMinutes = DefaultTimeOfDayMinutes;
        return false;
    }

    private static long FindFirstMonthlyDayAnchor(DateOnly localToday, int day, int timeOfDayMinutes, long nowMs, TimeZoneInfo tz)
    {
        for (int addMonths = 0; addMonths <= 12; addMonths++)
        {
            DateOnly monthStart = new DateOnly(localToday.Year, localToday.Month, 1).AddMonths(addMonths);
            int maxDay = DateTime.DaysInMonth(monthStart.Year, monthStart.Month);
            if (day > maxDay)
            {
                continue;
            }

            var candidate = new DateOnly(monthStart.Year, monthStart.Month, day);
            long ms = TimeZoneHelper.LocalDateTimeToUtcMs(candidate, timeOfDayMinutes, tz);
            if (ms >= nowMs)
            {
                return ms;
            }
        }

        return TimeZoneHelper.LocalDateTimeToUtcMs(localToday.AddMonths(1), timeOfDayMinutes, tz);
    }

    // =========================================================================
    // One-shot Date & Time Extraction
    // =========================================================================

    private static long? TryExtractOneShotDateTime(
        ref string working,
        long nowMs,
        DateTimeOffset localNow,
        DateOnly localToday,
        TimeZoneInfo tz)
    {
        // 1. Relative offset: "10分钟后", "半小时后", "2小时后", "3天后"
        Match relMatch = RelativeOffsetRegex().Match(working);
        if (relMatch.Success)
        {
            string qtyStr = relMatch.Groups["qty"].Value;
            string unit = relMatch.Groups["unit"].Value;
            long deltaMs = 0;

            if (qtyStr == "半")
            {
                deltaMs = unit switch
                {
                    "小时" or "个小时" => 30 * 60_000L,
                    "天" => 12 * 3_600_000L,
                    _ => 30_000L
                };
            }
            else if (ParseChineseOrArabicInt(qtyStr) is int qty && qty > 0)
            {
                deltaMs = unit switch
                {
                    "分钟" or "分" => qty * 60_000L,
                    "小时" or "个小时" => qty * 3_600_000L,
                    "天" => qty * 86_400_000L,
                    _ => 0
                };
            }

            if (deltaMs > 0)
            {
                working = RemoveSpan(working, relMatch.Index, relMatch.Length);
                return nowMs + deltaMs;
            }
        }

        // 2. Date component (explicit date / relative day / relative weekday)
        DateOnly? parsedDate = null;
        string? impliedPeriod = null; // e.g., "今晚" -> evening, "明早" -> morning

        if (TryExtractExplicitDate(working, localToday, out DateOnly expDate, out Match? expDateMatch) && expDateMatch is not null)
        {
            parsedDate = expDate;
            working = RemoveSpan(working, expDateMatch.Index, expDateMatch.Length);
        }
        else if (TryExtractRelativeDay(working, localToday, out DateOnly relDate, out string? relPeriod, out Match? relDayMatch) && relDayMatch is not null)
        {
            parsedDate = relDate;
            impliedPeriod = relPeriod;
            working = RemoveSpan(working, relDayMatch.Index, relDayMatch.Length);
        }
        else if (TryExtractRelativeWeekday(working, localToday, out DateOnly wdDate, out Match? wdMatch) && wdMatch is not null)
        {
            parsedDate = wdDate;
            working = RemoveSpan(working, wdMatch.Index, wdMatch.Length);
        }

        // 3. Clock time component
        bool hasClock = TryExtractClockTime(working, out int clockMinutes, out bool hasExplicitPeriod, out _, out Match? clockMatch);
        if (hasClock && clockMatch is not null)
        {
            if (!hasExplicitPeriod && impliedPeriod == "evening" && clockMinutes is >= 60 and < 12 * 60)
            {
                clockMinutes += 12 * 60;
            }

            working = RemoveSpan(working, clockMatch.Index, clockMatch.Length);
        }

        if (!parsedDate.HasValue && !hasClock)
        {
            return null;
        }

        int finalTod;
        if (hasClock)
        {
            finalTod = clockMinutes;
        }
        else
        {
            finalTod = impliedPeriod switch
            {
                "evening" => 20 * 60,
                "afternoon" => 15 * 60,
                _ => DefaultTimeOfDayMinutes
            };
        }

        DateOnly finalDate;
        if (parsedDate.HasValue)
        {
            finalDate = parsedDate.Value;
        }
        else
        {
            long todayCandidateMs = TimeZoneHelper.LocalDateTimeToUtcMs(localToday, finalTod, tz);
            finalDate = todayCandidateMs >= nowMs ? localToday : localToday.AddDays(1);
        }

        _ = localNow;
        return TimeZoneHelper.LocalDateTimeToUtcMs(finalDate, finalTod, tz);
    }

    private static bool TryExtractExplicitDate(string text, DateOnly localToday, out DateOnly date, out Match? match)
    {
        Match m = ExplicitDateRegex().Match(text);
        if (!m.Success)
        {
            date = default;
            match = null;
            return false;
        }

        int month = int.Parse(m.Groups["month"].Value, CultureInfo.InvariantCulture);
        int day = int.Parse(m.Groups["day"].Value, CultureInfo.InvariantCulture);
        if (month is < 1 or > 12 || day is < 1 or > 31)
        {
            date = default;
            match = null;
            return false;
        }

        int year;
        if (m.Groups["year"].Success)
        {
            year = int.Parse(m.Groups["year"].Value, CultureInfo.InvariantCulture);
        }
        else
        {
            year = localToday.Year;
            int clamped = Math.Min(day, DateTime.DaysInMonth(year, month));
            var candidate = new DateOnly(year, month, clamped);
            if (candidate < localToday)
            {
                year++;
            }
        }

        int validDay = Math.Min(day, DateTime.DaysInMonth(year, month));
        date = new DateOnly(year, month, validDay);
        match = m;
        return true;
    }

    private static bool TryExtractRelativeDay(
        string text,
        DateOnly localToday,
        out DateOnly date,
        out string? impliedPeriod,
        out Match? match)
    {
        Match m = RelativeDayRegex().Match(text);
        if (!m.Success)
        {
            date = default;
            impliedPeriod = null;
            match = null;
            return false;
        }

        string word = m.Value;
        (date, impliedPeriod) = word switch
        {
            "大后天" => (localToday.AddDays(3), null),
            "后天" => (localToday.AddDays(2), null),
            "明早" or "明天早上" => (localToday.AddDays(1), "morning"),
            "明晚" or "明天晚上" => (localToday.AddDays(1), "evening"),
            "明天" => (localToday.AddDays(1), null),
            "今晚" or "今天晚上" => (localToday, "evening"),
            "今天" or "今日" => (localToday, null),
            _ => (localToday, null)
        };

        match = m;
        return true;
    }

    private static bool TryExtractRelativeWeekday(string text, DateOnly localToday, out DateOnly date, out Match? match)
    {
        Match m = RelativeWeekdayRegex().Match(text);
        if (!m.Success)
        {
            date = default;
            match = null;
            return false;
        }

        string prefix = m.Groups["prefix"].Value;
        char dayChar = m.Groups["day"].Value[0];
        int targetIsoDow = ChineseWeekdayToIsoDow(dayChar); // Mon=1..Sun=7
        if (targetIsoDow == 0)
        {
            date = default;
            match = null;
            return false;
        }

        int todayIsoDow = localToday.DayOfWeek == DayOfWeek.Sunday ? 7 : (int)localToday.DayOfWeek;
        DateOnly mondayOfThisWeek = localToday.AddDays(-(todayIsoDow - 1));

        if (prefix == "下")
        {
            date = mondayOfThisWeek.AddDays(7 + (targetIsoDow - 1));
        }
        else if (prefix is "这" or "本")
        {
            date = mondayOfThisWeek.AddDays(targetIsoDow - 1);
        }
        else
        {
            int delta = (targetIsoDow - todayIsoDow + 7) % 7;
            date = localToday.AddDays(delta);
        }

        match = m;
        return true;
    }

    private static int ExtractClockTimeAndStrip(ref string working, int defaultMinutes, out bool found)
    {
        if (TryExtractClockTime(working, out int minutes, out _, out _, out Match? m) && m is not null)
        {
            working = RemoveSpan(working, m.Index, m.Length);
            found = true;
            return minutes;
        }

        found = false;
        return defaultMinutes;
    }

    private static bool TryExtractClockTime(
        string text,
        out int timeOfDayMinutes,
        out bool hasExplicitPeriod,
        out string? periodWord,
        out Match? match)
    {
        // Format 1: [period] HH:mm
        Match colon = ColonTimeRegex().Match(text);
        if (colon.Success)
        {
            string period = colon.Groups["period"].Value;
            int hour = int.Parse(colon.Groups["hour"].Value, CultureInfo.InvariantCulture);
            int minute = int.Parse(colon.Groups["min"].Value, CultureInfo.InvariantCulture);
            if (hour is >= 0 and <= 23 && minute is >= 0 and <= 59)
            {
                hour = AdjustHourForPeriod(hour, period);
                timeOfDayMinutes = hour * 60 + minute;
                hasExplicitPeriod = !string.IsNullOrEmpty(period);
                periodWord = hasExplicitPeriod ? period : null;
                match = colon;
                return true;
            }
        }

        // Format 2: [period] X点(半|一刻|三刻|Y分?)?
        Match zh = ChineseClockTimeRegex().Match(text);
        if (zh.Success)
        {
            string period = zh.Groups["period"].Value;
            int? parsedHour = ParseChineseOrArabicInt(zh.Groups["hour"].Value);
            if (parsedHour.HasValue && parsedHour.Value is >= 0 and <= 23)
            {
                int hour = AdjustHourForPeriod(parsedHour.Value, period);
                int minute = 0;

                if (zh.Groups["half"].Success)
                {
                    minute = 30;
                }
                else if (zh.Groups["quarter"].Success)
                {
                    minute = zh.Groups["quarter"].Value == "三刻" ? 45 : 15;
                }
                else if (zh.Groups["min"].Success)
                {
                    minute = Math.Clamp(ParseChineseOrArabicInt(zh.Groups["min"].Value) ?? 0, 0, 59);
                }

                timeOfDayMinutes = hour * 60 + minute;
                hasExplicitPeriod = !string.IsNullOrEmpty(period);
                periodWord = hasExplicitPeriod ? period : null;
                match = zh;
                return true;
            }
        }

        timeOfDayMinutes = DefaultTimeOfDayMinutes;
        hasExplicitPeriod = false;
        periodWord = null;
        match = null;
        return false;
    }

    private static int AdjustHourForPeriod(int hour, string period)
    {
        if (string.IsNullOrEmpty(period))
        {
            return hour;
        }

        return period switch
        {
            "下午" or "午后" or "晚上" or "傍晚" or "夜里" or "夜间" or "晚间" =>
                hour is >= 1 and <= 11 ? hour + 12 : hour,
            "中午" =>
                hour is >= 1 and <= 4 ? hour + 12 : hour,
            "凌晨" or "半夜" =>
                hour == 12 ? 0 : hour,
            _ => hour
        };
    }

    // =========================================================================
    // Duration, Lunar, Weekday & Number Helpers
    // =========================================================================

    private static bool TryExtractDurationMinutes(string text, out int minutes, out Match? match)
    {
        Match m = DurationRegex().Match(text);
        if (!m.Success)
        {
            minutes = 0;
            match = null;
            return false;
        }

        string qtyStr = m.Groups["qty"].Value;
        string unit = m.Groups["unit"].Value;
        int total;

        if (qtyStr == "半")
        {
            total = unit switch
            {
                "天" => 720,
                "小时" or "个小时" => 30,
                _ => 1
            };
        }
        else
        {
            int? qty = ParseChineseOrArabicInt(qtyStr);
            if (!qty.HasValue || qty.Value <= 0)
            {
                minutes = 0;
                match = null;
                return false;
            }

            total = unit switch
            {
                "天" => qty.Value * 1440,
                "小时" or "个小时" => qty.Value * 60,
                _ => qty.Value
            };
        }

        minutes = Math.Max(1, total);
        match = m;
        return true;
    }

    private static List<int> ExtractAllDurationMinutes(string text)
    {
        var list = new List<int>();
        foreach (Match m in DurationRegex().Matches(text))
        {
            string qtyStr = m.Groups["qty"].Value;
            string unit = m.Groups["unit"].Value;
            int mins;
            if (qtyStr == "半")
            {
                mins = unit switch
                {
                    "天" => 720,
                    "小时" or "个小时" => 30,
                    _ => 0
                };
            }
            else
            {
                int? qty = ParseChineseOrArabicInt(qtyStr);
                if (!qty.HasValue || qty.Value <= 0)
                {
                    continue;
                }

                mins = unit switch
                {
                    "天" => qty.Value * 1440,
                    "小时" or "个小时" => qty.Value * 60,
                    _ => qty.Value
                };
            }

            if (mins > 0)
            {
                list.Add(mins);
            }
        }

        return list.Distinct().OrderDescending().ToList();
    }

    private static List<string> ParseWeekdayList(string rawDays)
    {
        var seen = new HashSet<string>(StringComparer.Ordinal);
        foreach (char ch in rawDays)
        {
            string? code = ch switch
            {
                '一' or '1' => "MO",
                '二' or '2' => "TU",
                '三' or '3' => "WE",
                '四' or '4' => "TH",
                '五' or '5' => "FR",
                '六' or '6' => "SA",
                '日' or '天' or '7' => "SU",
                _ => null
            };
            if (code is not null)
            {
                seen.Add(code);
            }
        }

        return OrderedRRuleDays.Where(seen.Contains).ToList();
    }

    private static DayOfWeek MapRRuleDayToDayOfWeek(string code) => code switch
    {
        "MO" => DayOfWeek.Monday,
        "TU" => DayOfWeek.Tuesday,
        "WE" => DayOfWeek.Wednesday,
        "TH" => DayOfWeek.Thursday,
        "FR" => DayOfWeek.Friday,
        "SA" => DayOfWeek.Saturday,
        "SU" => DayOfWeek.Sunday,
        _ => DayOfWeek.Monday
    };

    private static int ChineseWeekdayToIsoDow(char ch) => ch switch
    {
        '一' => 1,
        '二' => 2,
        '三' => 3,
        '四' => 4,
        '五' => 5,
        '六' => 6,
        '日' or '天' => 7,
        _ => 0
    };

    private static int? ParseLunarMonth(string token) => token switch
    {
        "正" => 1,
        "冬" => 11,
        "腊" => 12,
        _ => ParseChineseOrArabicInt(token) is int m and >= 1 and <= 12 ? m : null
    };

    private static int? ParseLunarDay(string token)
    {
        if (string.IsNullOrWhiteSpace(token))
        {
            return null;
        }

        string s = token.Trim();
        if (s.StartsWith('初'))
        {
            s = s[1..];
        }
        else if (s.StartsWith('廿'))
        {
            if (s.Length == 1)
            {
                return 20;
            }

            int? units = ParseChineseDigit(s[1]);
            return units.HasValue ? 20 + units.Value : null;
        }

        int? val = ParseChineseOrArabicInt(s);
        return val is >= 1 and <= 30 ? val : null;
    }

    private static int? ParseChineseOrArabicInt(string token)
    {
        if (string.IsNullOrWhiteSpace(token))
        {
            return null;
        }

        string s = token.Trim();
        while (s.Length > 1 && (s[0] == '零' || s[0] == '〇'))
        {
            s = s[1..];
        }

        if (int.TryParse(s, NumberStyles.Integer, CultureInfo.InvariantCulture, out int arabic))
        {
            return arabic;
        }

        if (s == "十")
        {
            return 10;
        }

        if (s.Length == 1)
        {
            return ParseChineseDigit(s[0]);
        }

        int tenIdx = s.IndexOf('十');
        if (tenIdx >= 0)
        {
            int tens = tenIdx == 0 ? 1 : (ParseChineseDigit(s[0]) ?? 0);
            int ones = tenIdx + 1 < s.Length ? (ParseChineseDigit(s[tenIdx + 1]) ?? 0) : 0;
            return tens * 10 + ones;
        }

        // Plain digit sequence like "一五"
        int acc = 0;
        foreach (char c in s)
        {
            int? d = ParseChineseDigit(c);
            if (!d.HasValue)
            {
                return null;
            }

            acc = acc * 10 + d.Value;
        }

        return acc;
    }

    private static int? ParseChineseDigit(char c) => c switch
    {
        '零' or '〇' => 0,
        '一' => 1,
        '二' or '两' or '俩' => 2,
        '三' => 3,
        '四' => 4,
        '五' => 5,
        '六' => 6,
        '七' => 7,
        '八' => 8,
        '九' => 9,
        _ => null
    };

    // =========================================================================
    // Text Cleanup & Summary Formatting
    // =========================================================================

    private static string NormalizeWhitespace(string? input)
    {
        if (string.IsNullOrWhiteSpace(input))
        {
            return string.Empty;
        }

        return MultiWhitespaceRegex().Replace(input.Trim(), " ");
    }

    private static string RemoveSpan(string text, int index, int length)
    {
        if (index < 0 || length <= 0 || index + length > text.Length)
        {
            return text;
        }

        return string.Concat(text.AsSpan(0, index), " ", text.AsSpan(index + length));
    }

    private static string CleanupTitle(string raw)
    {
        string s = raw.Trim();
        s = TrimEdgePunctuation(s);

        // Iteratively remove leading filler words per spec §4.3.6
        for (int i = 0; i < 4; i++)
        {
            Match m = LeadingTitleFillerRegex().Match(s);
            if (!m.Success)
            {
                break;
            }

            string candidate = TrimEdgePunctuation(s[m.Length..]);
            if (string.IsNullOrEmpty(candidate))
            {
                break;
            }

            s = candidate;
        }

        s = MultiWhitespaceRegex().Replace(s, " ").Trim();
        return TrimEdgePunctuation(s);
    }

    private static string CleanSnoozeTitleHint(string raw)
    {
        string s = TrimEdgePunctuation(raw);
        s = LeadingBaRegex().Replace(s, string.Empty).Trim();
        s = SnoozeLeadingTimeModifierRegex().Replace(s, string.Empty).Trim();
        s = s.TrimEnd('的').Trim();
        s = CleanActionObjectPrefix(s, stripTrailingFiller: false);
        return TrimEdgePunctuation(s);
    }

    private static string CleanActionObjectPrefix(string raw, bool stripTrailingFiller)
    {
        string s = TrimEdgePunctuation(raw);
        s = LeadingObjectPrefixRegex().Replace(s, string.Empty);
        if (stripTrailingFiller)
        {
            s = s.TrimEnd('了', '吧');
        }

        return TrimEdgePunctuation(s);
    }

    private static string CleanTargetHint(string raw)
    {
        string s = TrimEdgePunctuation(raw);
        s = SearchSuffixStripRegex().Replace(s, string.Empty);
        return TrimEdgePunctuation(s);
    }

    private static string TrimEdgePunctuation(string s)
    {
        return s.Trim(' ', '\t', '\r', '\n', ',', '，', '.', '。', ';', '；', ':', '：', '!', '！', '?', '？', '、', '"', '\'', '“', '”', '「', '」', '《', '》');
    }

    private static string FormatIso(long utcMs, TimeZoneInfo tz) =>
        TimeZoneHelper.UtcMsToZoned(utcMs, tz).ToString("yyyy-MM-ddTHH:mm:sszzz", CultureInfo.InvariantCulture);

    public static string BuildSummary(AiOperation op)
    {
        return op.Kind switch
        {
            AiOperationKind.CreateTask => BuildCreateSummary(op),
            AiOperationKind.UpdateTask =>
                $"修改待办「{op.TaskTitleHint ?? op.TaskId}」" +
                (!string.IsNullOrWhiteSpace(op.NewTitle) ? $" → 「{op.NewTitle}」" : string.Empty),
            AiOperationKind.CompleteOccurrence =>
                $"{(op.Action == "skip" ? "跳过" : "完成")}待办「{op.TaskTitleHint ?? op.OccurrenceId ?? op.TaskId}」",
            AiOperationKind.SnoozeOccurrence => BuildSnoozeSummary(op),
            AiOperationKind.StartTimer =>
                op.TimerMinutes.HasValue
                    ? $"启动计时「{op.TaskTitleHint ?? op.TaskId}」（{op.TimerMinutes.Value} 分钟）"
                    : $"启动计时「{op.TaskTitleHint ?? op.TaskId}」",
            AiOperationKind.DeleteTask =>
                $"删除待办「{op.TaskTitleHint ?? op.TaskId}」",
            AiOperationKind.QueryTasks => BuildQuerySummary(op),
            _ => op.Kind.ToDisplayBadge()
        };
    }

    private static string BuildCreateSummary(AiOperation op)
    {
        var sb = new StringBuilder();
        sb.Append($"新建待办「{op.Title}」");
        var parts = new List<string>();
        if (op.TriggerType.HasValue)
        {
            parts.Add(op.TriggerType.Value.ToDisplayName());
        }
        if (!string.IsNullOrWhiteSpace(op.DueAtIso) &&
            DateTimeOffset.TryParse(op.DueAtIso, CultureInfo.InvariantCulture, DateTimeStyles.None, out DateTimeOffset due))
        {
            parts.Add(due.ToString("MM-dd HH:mm", CultureInfo.InvariantCulture));
        }
        else if (op.TriggerType == TriggerType.Interval && op.IntervalDays.HasValue)
        {
            parts.Add($"间隔 {op.IntervalDays.Value} 天");
        }
        else if (op.TriggerType == TriggerType.Lunar && op.LunarMonth.HasValue && op.LunarDay.HasValue)
        {
            parts.Add($"农历{(op.LunarIsLeap == true ? "闰" : string.Empty)}{op.LunarMonth}月{op.LunarDay}日");
        }
        else if (op.TriggerType == TriggerType.Timer && op.TimerMinutes.HasValue)
        {
            parts.Add($"{op.TimerMinutes.Value} 分钟");
        }

        if (op.AckMode.HasValue && op.AckMode.Value != AckMode.Notify)
        {
            parts.Add(op.AckMode.Value.ToDisplayName());
        }

        if (parts.Count > 0)
        {
            sb.Append($"（{string.Join(" · ", parts)}）");
        }

        return sb.ToString();
    }

    private static string BuildSnoozeSummary(AiOperation op)
    {
        string target = op.TaskTitleHint ?? op.OccurrenceId ?? op.TaskId ?? "待办";
        string delay = op.SnoozeMinutes.HasValue
            ? $"{op.SnoozeMinutes.Value} 分钟"
            : op.Preset switch
            {
                "10m" => "10 分钟",
                "1h" => "1 小时",
                "tonight" => "今晚",
                "tomorrow_morning" => "明天早上",
                _ => op.SnoozeUntilIso ?? "稍后"
            };
        return $"推迟「{target}」至 {delay}";
    }

    private static string BuildQuerySummary(AiOperation op) => op.Scope switch
    {
        "today" => "查询今天的待办",
        "overdue" => "查询已逾期/错过的待办",
        "upcoming" => $"查询未来 {op.DaysAhead ?? 7} 天的待办",
        "timers" => "查询计时模板与进行中的倒计时",
        "search" => $"搜索包含「{op.Keyword}」的待办",
        _ => "查询全部活跃待办"
    };

    // =========================================================================
    // JSON Helpers for NormalizeToolCall
    // =========================================================================

    private static string? GetString(JsonElement obj, string name)
    {
        if (!obj.TryGetProperty(name, out JsonElement prop) || prop.ValueKind != JsonValueKind.String)
        {
            return null;
        }

        string? val = prop.GetString()?.Trim();
        return string.IsNullOrEmpty(val) ? null : val;
    }

    private static int? GetPositiveInt(JsonElement obj, string name)
    {
        if (!obj.TryGetProperty(name, out JsonElement prop))
        {
            return null;
        }

        if (prop.ValueKind == JsonValueKind.Number && prop.TryGetInt32(out int v) && v > 0)
        {
            return v;
        }

        if (prop.ValueKind == JsonValueKind.String &&
            int.TryParse(prop.GetString(), NumberStyles.Integer, CultureInfo.InvariantCulture, out int sv) &&
            sv > 0)
        {
            return sv;
        }

        return null;
    }

    private static int? GetClampedInt(JsonElement obj, string name, int min, int max)
    {
        int? val = GetPositiveInt(obj, name);
        return val.HasValue ? Math.Clamp(val.Value, min, max) : null;
    }

    private static int? GetClampedTimeOfDay(JsonElement obj, string name)
    {
        if (!obj.TryGetProperty(name, out JsonElement prop))
        {
            return null;
        }

        if (prop.ValueKind == JsonValueKind.Number && prop.TryGetInt32(out int v))
        {
            return Math.Clamp(v, 0, 1439);
        }

        return null;
    }

    private static bool? GetBool(JsonElement obj, string name)
    {
        if (!obj.TryGetProperty(name, out JsonElement prop))
        {
            return null;
        }

        return prop.ValueKind switch
        {
            JsonValueKind.True => true,
            JsonValueKind.False => false,
            _ => null
        };
    }

    private static IReadOnlyList<int>? GetLeadReminders(JsonElement obj, string name)
    {
        if (!obj.TryGetProperty(name, out JsonElement prop) || prop.ValueKind != JsonValueKind.Array)
        {
            return null;
        }

        var list = new List<int>();
        foreach (JsonElement item in prop.EnumerateArray())
        {
            if (item.ValueKind == JsonValueKind.Number && item.TryGetInt32(out int v) && v > 0)
            {
                list.Add(v);
            }
        }

        return list.Count == 0 ? null : list.Distinct().OrderDescending().ToArray();
    }

    private static IReadOnlyList<string>? GetStringList(JsonElement obj, string name)
    {
        if (!obj.TryGetProperty(name, out JsonElement prop) || prop.ValueKind != JsonValueKind.Array)
        {
            return null;
        }

        var list = new List<string>();
        foreach (JsonElement item in prop.EnumerateArray())
        {
            if (item.ValueKind == JsonValueKind.String)
            {
                string? s = item.GetString()?.Trim();
                if (!string.IsNullOrEmpty(s))
                {
                    list.Add(s);
                }
            }
        }

        return list.Count == 0 ? null : list.Distinct(StringComparer.Ordinal).ToArray();
    }

    private static string? StripRRulePrefix(string? raw)
    {
        if (string.IsNullOrWhiteSpace(raw))
        {
            return null;
        }

        string trimmed = raw.Trim();
        if (trimmed.StartsWith("RRULE:", StringComparison.OrdinalIgnoreCase))
        {
            trimmed = trimmed["RRULE:".Length..].Trim();
        }

        return string.IsNullOrEmpty(trimmed) ? null : trimmed;
    }

    private static TriggerType ParseTriggerTypeOrInfer(
        string? wire,
        string? dueAtIso,
        string? rrule,
        int? intervalDays,
        int? timerMinutes,
        int? lunarMonth,
        IReadOnlyList<int>? leadReminders)
    {
        if (!string.IsNullOrWhiteSpace(wire))
        {
            switch (wire.Trim().ToLowerInvariant())
            {
                case "once": return TriggerType.Once;
                case "rrule": return TriggerType.RRule;
                case "interval": return TriggerType.Interval;
                case "timer": return TriggerType.Timer;
                case "deadline": return TriggerType.Deadline;
                case "lunar": return TriggerType.Lunar;
                case "workday": return TriggerType.Workday;
                case "inbox": return TriggerType.Inbox;
            }
        }

        if (!string.IsNullOrWhiteSpace(rrule)) return TriggerType.RRule;
        if (lunarMonth.HasValue) return TriggerType.Lunar;
        if (intervalDays.HasValue) return TriggerType.Interval;
        if (timerMinutes.HasValue) return TriggerType.Timer;
        if (leadReminders is not null && leadReminders.Count > 0) return TriggerType.Deadline;
        if (!string.IsNullOrWhiteSpace(dueAtIso)) return TriggerType.Once;
        return TriggerType.Inbox;
    }

    private static AckMode ParseAckModeSafe(string? wire, AckMode fallback) =>
        EnumWireExtensions.TryParseAckMode(wire, out AckMode mode) ? mode : fallback;

    private static AckMode? TryParseAckModeNullable(string? wire) =>
        EnumWireExtensions.TryParseAckMode(wire, out AckMode mode) ? mode : null;

    private static CalendarMode ParseCalendarModeSafe(string? wire, CalendarMode fallback) =>
        EnumWireExtensions.TryParseCalendarMode(wire, out CalendarMode mode) ? mode : fallback;

    private static CalendarMode? TryParseCalendarModeNullable(string? wire) =>
        EnumWireExtensions.TryParseCalendarMode(wire, out CalendarMode mode) ? mode : null;

    private static string? NormalizeSnoozePreset(string? preset) => preset?.Trim().ToLowerInvariant() switch
    {
        "10m" => "10m",
        "1h" => "1h",
        "tonight" => "tonight",
        "tomorrow_morning" => "tomorrow_morning",
        _ => null
    };

    private static string NormalizeQueryScope(string? scope) => scope?.Trim().ToLowerInvariant() switch
    {
        "today" => "today",
        "overdue" => "overdue",
        "upcoming" => "upcoming",
        "timers" => "timers",
        "search" => "search",
        "all" => "all",
        _ => "all"
    };

    // =========================================================================
    // Compiled Source-Generated Regexes
    // =========================================================================

    [GeneratedRegex(@"\s+")]
    private static partial Regex MultiWhitespaceRegex();

    [GeneratedRegex(@"(?:[，,;；]\s*(?:然后|顺便|并且|还有)?|(?:\s*(?:然后|顺便|并且|还有)\s*))")]
    private static partial Regex ClauseSeparatorRegex();

    [GeneratedRegex(@"(?:强提醒|闹钟提醒|闹钟|全屏提醒|全屏|响铃提醒|响铃|需要确认|必须确认|要确认|需确认|重复提醒|一直提醒|确认型|只通知|仅通知|通知一次)")]
    private static partial Regex AckModifierRegex();

    [GeneratedRegex(@"(?:强提醒|闹钟提醒|闹钟|全屏提醒|全屏|响铃提醒|响铃)")]
    private static partial Regex AlarmAckRegex();

    [GeneratedRegex(@"(?:需要确认|必须确认|要确认|需确认|重复提醒|一直提醒|确认型)")]
    private static partial Regex ConfirmAckRegex();

    [GeneratedRegex(@"(?:只通知|仅通知|通知一次)")]
    private static partial Regex NotifyAckRegex();

    [GeneratedRegex(@"提前(?<body>[^，,;；。！!？?]+?)提醒")]
    private static partial Regex LeadReminderPhraseRegex();

    [GeneratedRegex(@"^[\s，,;；、和与并要需的]+$")]
    private static partial Regex ModifierConnectorTrimRegex();

    [GeneratedRegex(@"(?:今天有什么|今日待办|有哪些待办|有什么待办|查看.*(?:待办|任务|提醒|逾期|错过|计时)|^(?:帮我|请)?(?:搜索|找一下|查一下)\s*.+)")]
    private static partial Regex QueryIntentRegex();

    [GeneratedRegex(@"^(?:帮我|请)?(?:搜索|找一下|查一下)\s*(?<kw>.+)$")]
    private static partial Regex SearchQueryRegex();

    [GeneratedRegex(@"^(?:请|帮我)?(?:删除|删掉|移除)\s*")]
    private static partial Regex DeleteIntentRegex();

    [GeneratedRegex(@"^(?:请|帮我)?(?<verb>已经完成(?!后)|已完成(?!后)|完成了|完成(?!后)|做完了|做完|搞定了|搞定|跳过)\s*")]
    private static partial Regex CompleteSkipIntentRegex();

    [GeneratedRegex(@"(?:推迟到|推迟|推到|延后到|延后|顺延到|顺延|改到)")]
    private static partial Regex SnoozeKeywordRegex();

    [GeneratedRegex(@"(?:开始计时|倒计时|开始.+?计时)")]
    private static partial Regex StartTimerExplicitRegex();

    [GeneratedRegex(@"(?:帮我|请)?(?:开始|启动)?(?:倒计时|计时|定时)")]
    private static partial Regex TimerKeywordStripRegex();

    [GeneratedRegex(@"(?:每个?|法定)工作日")]
    private static partial Regex WorkdayRegex();

    [GeneratedRegex(@"农历(?<leap>闰)?(?<month>正|冬|腊|十一|十二|[一二三四五六七八九十]|\d{1,2})月(?<day>初[一二三四五六七八九十]|十[一二三四五六七八九]?|二十[一二三四五六七八九]?|廿[一二三四五六七八九]|三十|\d{1,2})[号日]?")]
    private static partial Regex LunarRegex();

    [GeneratedRegex(@"完成后\s*每?隔?\s*(?<days>\d+|[一二两三四五六七八九十]+)\s*天")]
    private static partial Regex IntervalRegex();

    [GeneratedRegex(@"每(?:周|星期|礼拜)(?<days>[一二三四五六日天、,，和与]+)")]
    private static partial Regex WeeklyRegex();

    [GeneratedRegex(@"每[天日]")]
    private static partial Regex DailyRegex();

    [GeneratedRegex(@"每月最后一天")]
    private static partial Regex MonthlyLastDayRegex();

    [GeneratedRegex(@"每月(?<day>\d{1,2})[号日]?")]
    private static partial Regex MonthlyDayRegex();

    [GeneratedRegex(@"每年(?<month>\d{1,2})月(?<day>\d{1,2})[号日]?")]
    private static partial Regex YearlyDateRegex();

    [GeneratedRegex(@"截止(?:日期|时间)?")]
    private static partial Regex DeadlineKeywordRegex();

    [GeneratedRegex(@"(?<qty>\d+|半|[一二两三四五六七八九十]+)\s*(?<unit>分钟|分|个小时|小时|天)后")]
    private static partial Regex RelativeOffsetRegex();

    [GeneratedRegex(@"(?<qty>\d+|半|[一二两三四五六七八九十]+)\s*(?<unit>分钟|分|个小时|小时|天)")]
    private static partial Regex DurationRegex();

    [GeneratedRegex(@"(?:(?<year>\d{4})年)?(?<month>\d{1,2})月(?<day>\d{1,2})[号日]")]
    private static partial Regex ExplicitDateRegex();

    [GeneratedRegex(@"(?:大后天|后天|明天早上|明天晚上|明早|明晚|明天|今天晚上|今晚|今天|今日)")]
    private static partial Regex RelativeDayRegex();

    [GeneratedRegex(@"(?<prefix>[这本下])?(?:周|星期|礼拜)(?<day>[一二三四五六日天])")]
    private static partial Regex RelativeWeekdayRegex();

    [GeneratedRegex(@"(?<period>凌晨|半夜|清晨|早晨|早上|上午|中午|下午|午后|傍晚|晚上|晚间|夜里|夜间)?\s*(?<hour>\d{1,2})[:：](?<min>\d{2})")]
    private static partial Regex ColonTimeRegex();

    [GeneratedRegex(@"(?<period>凌晨|半夜|清晨|早晨|早上|上午|中午|下午|午后|傍晚|晚上|晚间|夜里|夜间)?\s*(?<hour>\d{1,2}|[一二两三四五六七八九十]{1,3})[点时](?:(?<half>半)|(?<quarter>一刻|三刻)|(?:(?<min>[零〇]?\d{1,2}|[零〇一二三四五六七八九十]{1,3})分?))?")]
    private static partial Regex ChineseClockTimeRegex();

    [GeneratedRegex(@"^(?:提醒我|帮我|记得|请|添加待办|新建待办|加个待办|建一个待办|提醒|的)")]
    private static partial Regex LeadingTitleFillerRegex();

    [GeneratedRegex(@"^(?:请|帮我)?[把将]")]
    private static partial Regex LeadingBaRegex();

    [GeneratedRegex(@"^(?:今天晚上|今晚|今天|今日|明天早上|明早|明天晚上|明晚|明天|后天|刚才|这个|那个)\s*")]
    private static partial Regex SnoozeLeadingTimeModifierRegex();

    [GeneratedRegex(@"^(?:这个|那个|一条|待办|任务|提醒)\s*")]
    private static partial Regex LeadingObjectPrefixRegex();

    [GeneratedRegex(@"(?:的?(?:待办|任务|提醒))$")]
    private static partial Regex SearchSuffixStripRegex();
}
