using TodoAssistant.Core.Models;
using TodoAssistant.Core.Undo;
using TodoAssistant.Core.Settings;

namespace TodoAssistant.Core.Ai;

public enum AiOperationKind
{
    CreateTask,
    UpdateTask,
    CompleteOccurrence,
    SnoozeOccurrence,
    StartTimer,
    DeleteTask,
    QueryTasks
}

public enum AiActionRisk
{
    Read,
    Normal,
    Destructive
}

public enum AsrProvider
{
    DeepSeek,
    OpenAiCompatible,
    None
}

public static class AiEnumExtensions
{
    public static string ToWireString(this AiOperationKind kind) => kind switch
    {
        AiOperationKind.CreateTask => "create_task",
        AiOperationKind.UpdateTask => "update_task",
        AiOperationKind.CompleteOccurrence => "complete_occurrence",
        AiOperationKind.SnoozeOccurrence => "snooze_occurrence",
        AiOperationKind.StartTimer => "start_timer",
        AiOperationKind.DeleteTask => "delete_task",
        AiOperationKind.QueryTasks => "query_tasks",
        _ => throw new ArgumentOutOfRangeException(nameof(kind), kind, null)
    };

    public static bool TryParseOperationKind(string? wire, out AiOperationKind kind)
    {
        switch (wire?.Trim().ToLowerInvariant())
        {
            case "create_task": kind = AiOperationKind.CreateTask; return true;
            case "update_task": kind = AiOperationKind.UpdateTask; return true;
            case "complete_occurrence": kind = AiOperationKind.CompleteOccurrence; return true;
            case "snooze_occurrence": kind = AiOperationKind.SnoozeOccurrence; return true;
            case "start_timer": kind = AiOperationKind.StartTimer; return true;
            case "delete_task": kind = AiOperationKind.DeleteTask; return true;
            case "query_tasks": kind = AiOperationKind.QueryTasks; return true;
            default: kind = AiOperationKind.CreateTask; return false;
        }
    }

    public static string ToDisplayBadge(this AiOperationKind kind) => kind switch
    {
        AiOperationKind.CreateTask => "新建",
        AiOperationKind.UpdateTask => "修改",
        AiOperationKind.CompleteOccurrence => "完成",
        AiOperationKind.SnoozeOccurrence => "推迟",
        AiOperationKind.StartTimer => "计时",
        AiOperationKind.DeleteTask => "删除",
        AiOperationKind.QueryTasks => "查询",
        _ => kind.ToString()
    };

    public static string ToWireString(this AiActionRisk risk) => risk switch
    {
        AiActionRisk.Read => "read",
        AiActionRisk.Normal => "normal",
        AiActionRisk.Destructive => "destructive",
        _ => throw new ArgumentOutOfRangeException(nameof(risk), risk, null)
    };

    public static AiActionRisk DefaultRisk(this AiOperationKind kind) => kind switch
    {
        AiOperationKind.QueryTasks => AiActionRisk.Read,
        AiOperationKind.DeleteTask => AiActionRisk.Destructive,
        _ => AiActionRisk.Normal
    };

    public static string ToWireString(this AsrProvider provider) => provider switch
    {
        AsrProvider.DeepSeek => "deepseek",
        AsrProvider.OpenAiCompatible => "openai_compatible",
        AsrProvider.None => "none",
        _ => "deepseek"
    };

    public static AsrProvider ParseAsrProvider(string? wire) => wire?.Trim().ToLowerInvariant() switch
    {
        "deepseek" => AsrProvider.DeepSeek,
        "openai_compatible" => AsrProvider.OpenAiCompatible,
        "none" or "system" or "disabled" => AsrProvider.None,
        _ => AsrProvider.DeepSeek
    };
}

public sealed record AiOperation(
    AiOperationKind Kind,
    AiActionRisk Risk,
    string Summary,
    string? TaskId = null,
    string? OccurrenceId = null,
    string? TaskTitleHint = null,
    string? Title = null,
    string? NewTitle = null,
    string? Notes = null,
    TriggerType? TriggerType = null,
    string? DueAtIso = null,
    string? RRule = null,
    int? IntervalDays = null,
    int? TimerMinutes = null,
    int? TimeOfDayMinutes = null,
    IReadOnlyList<int>? LeadReminders = null,
    int? LunarMonth = null,
    int? LunarDay = null,
    bool? LunarIsLeap = null,
    AckMode? AckMode = null,
    CalendarMode? CalendarMode = null,
    IReadOnlyList<string>? Tags = null,
    IReadOnlyList<string>? Subtasks = null,
    bool? Archived = null,
    string? Action = null,
    string? SnoozeUntilIso = null,
    int? SnoozeMinutes = null,
    string? Preset = null,
    string? Reason = null,
    string? Scope = null,
    string? Keyword = null,
    int? DaysAhead = null)
{
    public bool IsWriteOperation => Kind != AiOperationKind.QueryTasks;
    public bool IsDestructive => Kind == AiOperationKind.DeleteTask || Risk == AiActionRisk.Destructive;
}

public sealed record AiPlanResult(
    string AssistantReply,
    IReadOnlyList<AiOperation> Operations,
    bool UsedOfflineFallback = false,
    string? FallbackReason = null,
    string? ModelUsed = null);

public sealed record AiQueryMatch(
    string TaskId,
    string? OccurrenceId,
    string Title,
    TriggerType TriggerType,
    OccurrenceState? State,
    long? ScheduledAtMs,
    AckMode AckMode,
    string ScheduleSummary,
    IReadOnlyList<string> Tags);

public sealed record AiExecutionItemResult(
    AiOperation Operation,
    bool Success,
    string Message,
    string? AffectedTaskId = null,
    string? AffectedOccurrenceId = null,
    IReadOnlyList<AiQueryMatch>? QueryMatches = null,
    UndoToken? UndoToken = null);

public sealed record AiExecutionSummary(
    IReadOnlyList<AiExecutionItemResult> Items)
{
    public int SuccessCount => Items.Count(i => i.Success);
    public int FailureCount => Items.Count(i => !i.Success);
    public bool AllSucceeded => FailureCount == 0;
    public IReadOnlyList<AiQueryMatch> AllQueryMatches =>
        Items.Where(i => i.QueryMatches is not null).SelectMany(i => i.QueryMatches!).ToArray();
}

public sealed record AiRuntimeConfig(
    string LlmBaseUrl = "https://api.deepseek.com",
    string LlmModel = "deepseek-flash",
    AsrProvider AsrProvider = AsrProvider.DeepSeek,
    string AsrBaseUrl = "",
    string AsrModel = "",
    bool PreferOfflineAiParser = false,
    AckMode DefaultAckMode = AckMode.Notify,
    CalendarMode DefaultCalendarMode = CalendarMode.Display,
    int DefaultNagIntervalMinutes = 10,
    int DefaultNagMaxCount = 6)
{
    public static AiRuntimeConfig FromSettings(AppSettings settings)
    {
        ArgumentNullException.ThrowIfNull(settings);
        return new AiRuntimeConfig(
            LlmBaseUrl: string.IsNullOrWhiteSpace(settings.LlmBaseUrl) ? "https://api.deepseek.com" : settings.LlmBaseUrl.Trim(),
            LlmModel: string.IsNullOrWhiteSpace(settings.LlmModel) ? "deepseek-flash" : settings.LlmModel.Trim(),
            AsrProvider: AiEnumExtensions.ParseAsrProvider(settings.AsrProvider),
            AsrBaseUrl: settings.AsrBaseUrl?.Trim() ?? string.Empty,
            AsrModel: settings.AsrModel?.Trim() ?? string.Empty,
            PreferOfflineAiParser: settings.PreferOfflineAiParser,
            DefaultAckMode: EnumWireExtensions.ParseAckMode(settings.DefaultAckMode),
            DefaultCalendarMode: EnumWireExtensions.ParseCalendarMode(settings.DefaultCalendarMode),
            DefaultNagIntervalMinutes: Math.Clamp(settings.DefaultNagIntervalMinutes, 1, 240),
            DefaultNagMaxCount: Math.Clamp(settings.DefaultNagMaxCount, 0, 100));
    }
}

public sealed record AiTaskSummary(
    string Id,
    string Title,
    TriggerType TriggerType,
    int? TimerMinutes,
    long? NextDueMs,
    AckMode AckMode);

public sealed record AiOccurrenceSummary(
    string OccurrenceId,
    string TaskId,
    string Title,
    OccurrenceState State,
    long? ScheduledAtMs,
    long? SnoozeUntilMs);

public sealed record AiContextSnapshot(
    long NowMs,
    string Timezone,
    IReadOnlyList<AiTaskSummary> ActiveTasks,
    IReadOnlyList<AiOccurrenceSummary> ActiveOccurrences,
    IReadOnlyList<string> ExistingTimerTitles);

public sealed record AsrTranscriptionResult(
    string Text,
    long? DurationMs = null,
    string? RequestId = null);

public sealed record LlmConnectionTestResult(
    bool Success,
    string Message,
    IReadOnlyList<string>? AvailableModels = null);
