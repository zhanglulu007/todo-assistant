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
                // P1-7: Do not accept ParseSnooze's bare default "10m" fallback for unrecognized expressions;
                // fall through to create_task extraction or return null for invalid text.
                long? presetTarget = snoozeOp.Preset switch
                {
                    "1h" => nowMs + 60 * 60_000L,
                    "tonight" => ReminderStateMachine.ComputeSnoozeTonightMs(nowMs, tzId),
                    "tomorrow_morning" => ReminderStateMachine.ComputeSnoozeTomorrowMorningMs(nowMs, tzId),
                    _ => null
                };
                if (presetTarget.HasValue)
                {
                    return presetTarget.Value;
                }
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

}
