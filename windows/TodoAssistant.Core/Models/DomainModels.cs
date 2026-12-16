using System.Text.Json;
using System.Text.Json.Serialization;
using TodoAssistant.Core.Recurrence;

namespace TodoAssistant.Core.Models;

public sealed record NagPolicy(
    [property: JsonPropertyName("intervalMinutes")] int IntervalMinutes = 10,
    [property: JsonPropertyName("maxCount")] int MaxCount = 6,
    [property: JsonPropertyName("graceMinutes")] int GraceMinutes = 120)
{
    public static NagPolicy Default { get; } = new(10, 6, 120);

    public NagPolicy Normalized() => new(
        IntervalMinutes: Math.Max(1, IntervalMinutes),
        MaxCount: Math.Max(0, MaxCount),
        GraceMinutes: Math.Max(0, GraceMinutes));

    public string ToJson() => JsonSerializer.Serialize(Normalized(), DomainJsonContext.Default.NagPolicy);

    public static NagPolicy FromJson(string? json)
    {
        if (string.IsNullOrWhiteSpace(json))
        {
            return Default;
        }

        try
        {
            NagPolicy? parsed = JsonSerializer.Deserialize(json, DomainJsonContext.Default.NagPolicy);
            return parsed?.Normalized() ?? Default;
        }
        catch (JsonException)
        {
            return Default;
        }
    }
}

public sealed record SubtaskItem(
    [property: JsonPropertyName("id")] string Id,
    [property: JsonPropertyName("title")] string Title,
    [property: JsonPropertyName("done")] bool Done = false,
    [property: JsonPropertyName("sortOrder")] int SortOrder = 0);

public sealed class TaskItem
{
    public string Id { get; set; } = string.Empty;
    public string Title { get; set; } = string.Empty;
    public string Notes { get; set; } = string.Empty;
    public TriggerType TriggerType { get; set; } = TriggerType.Once;
    public string? RRule { get; set; }
    public int? IntervalDays { get; set; }
    public int? TimerMinutes { get; set; }
    public long? DueAtMs { get; set; }
    public int? TimeOfDayMinutes { get; set; }
    public string Timezone { get; set; } = TimeZoneHelper.GetDefaultIanaTimeZoneId();
    public string LeadRemindersJson { get; set; } = "[]";
    public int? LunarMonth { get; set; }
    public int? LunarDay { get; set; }
    public bool LunarIsLeap { get; set; }
    public AckMode AckMode { get; set; } = AckMode.Notify;
    public string NagPolicyJson { get; set; } = NagPolicy.Default.ToJson();
    public CalendarMode CalendarMode { get; set; } = CalendarMode.Display;
    public string SubtasksJson { get; set; } = "[]";
    public bool Archived { get; set; }
    public long CreatedAtMs { get; set; }
    public long UpdatedAtMs { get; set; }
    public string Hlc { get; set; } = string.Empty;
    public bool Deleted { get; set; }
    public long LocalSeq { get; set; }

    public NagPolicy GetNagPolicy() => NagPolicy.FromJson(NagPolicyJson);

    public void SetNagPolicy(NagPolicy policy) => NagPolicyJson = policy.ToJson();

    public IReadOnlyList<int> GetLeadReminders()
    {
        if (string.IsNullOrWhiteSpace(LeadRemindersJson))
        {
            return [];
        }

        try
        {
            List<int>? list = JsonSerializer.Deserialize(LeadRemindersJson, DomainJsonContext.Default.ListInt32);
            if (list is null || list.Count == 0)
            {
                return [];
            }

            return list.Where(m => m > 0).Distinct().OrderDescending().ToArray();
        }
        catch (JsonException)
        {
            return [];
        }
    }

    public void SetLeadReminders(IEnumerable<int> minutes)
    {
        var normalized = minutes.Where(m => m > 0).Distinct().OrderDescending().ToList();
        LeadRemindersJson = JsonSerializer.Serialize(normalized, DomainJsonContext.Default.ListInt32);
    }

    public IReadOnlyList<SubtaskItem> GetSubtasks()
    {
        if (string.IsNullOrWhiteSpace(SubtasksJson))
        {
            return [];
        }

        try
        {
            List<SubtaskItem>? list = JsonSerializer.Deserialize(SubtasksJson, DomainJsonContext.Default.ListSubtaskItem);
            return list is null ? [] : list.OrderBy(s => s.SortOrder).ToArray();
        }
        catch (JsonException)
        {
            return [];
        }
    }

    public void SetSubtasks(IEnumerable<SubtaskItem> subtasks)
    {
        var list = subtasks.Select((s, idx) => s with { SortOrder = idx }).ToList();
        SubtasksJson = JsonSerializer.Serialize(list, DomainJsonContext.Default.ListSubtaskItem);
    }

    public TaskItem Clone() => new()
    {
        Id = Id,
        Title = Title,
        Notes = Notes,
        TriggerType = TriggerType,
        RRule = RRule,
        IntervalDays = IntervalDays,
        TimerMinutes = TimerMinutes,
        DueAtMs = DueAtMs,
        TimeOfDayMinutes = TimeOfDayMinutes,
        Timezone = Timezone,
        LeadRemindersJson = LeadRemindersJson,
        LunarMonth = LunarMonth,
        LunarDay = LunarDay,
        LunarIsLeap = LunarIsLeap,
        AckMode = AckMode,
        NagPolicyJson = NagPolicyJson,
        CalendarMode = CalendarMode,
        SubtasksJson = SubtasksJson,
        Archived = Archived,
        CreatedAtMs = CreatedAtMs,
        UpdatedAtMs = UpdatedAtMs,
        Hlc = Hlc,
        Deleted = Deleted,
        LocalSeq = LocalSeq
    };
}

public sealed class Occurrence
{
    public string Id { get; set; } = string.Empty;
    public string TaskId { get; set; } = string.Empty;
    public long? ScheduledAtMs { get; set; }
    public OccurrenceState State { get; set; } = OccurrenceState.Pending;
    public long? SnoozeUntilMs { get; set; }
    public int NagCount { get; set; }
    public string FiredLeadIndicesJson { get; set; } = "[]";
    public long? NextFireAtMs { get; set; }
    public long? LastFiredAtMs { get; set; }
    public long? CompletedAtMs { get; set; }
    public long UpdatedAtMs { get; set; }
    public string Hlc { get; set; } = string.Empty;
    public bool Deleted { get; set; }
    public long LocalSeq { get; set; }

    public IReadOnlyList<int> GetFiredLeadIndices()
    {
        if (string.IsNullOrWhiteSpace(FiredLeadIndicesJson))
        {
            return [];
        }

        try
        {
            List<int>? list = JsonSerializer.Deserialize(FiredLeadIndicesJson, DomainJsonContext.Default.ListInt32);
            return list is null ? [] : list.Where(m => m > 0).Distinct().OrderDescending().ToArray();
        }
        catch (JsonException)
        {
            return [];
        }
    }

    public void SetFiredLeadIndices(IEnumerable<int> leadMinutes)
    {
        var list = leadMinutes.Where(m => m > 0).Distinct().OrderDescending().ToList();
        FiredLeadIndicesJson = JsonSerializer.Serialize(list, DomainJsonContext.Default.ListInt32);
    }

    public Occurrence Clone() => new()
    {
        Id = Id,
        TaskId = TaskId,
        ScheduledAtMs = ScheduledAtMs,
        State = State,
        SnoozeUntilMs = SnoozeUntilMs,
        NagCount = NagCount,
        FiredLeadIndicesJson = FiredLeadIndicesJson,
        NextFireAtMs = NextFireAtMs,
        LastFiredAtMs = LastFiredAtMs,
        CompletedAtMs = CompletedAtMs,
        UpdatedAtMs = UpdatedAtMs,
        Hlc = Hlc,
        Deleted = Deleted,
        LocalSeq = LocalSeq
    };
}

public sealed class ActionLog
{
    public string Id { get; set; } = string.Empty;
    public string OccurrenceId { get; set; } = string.Empty;
    public string TaskId { get; set; } = string.Empty;
    public ActionLogType Action { get; set; }
    public string DeviceId { get; set; } = string.Empty;
    public long AtMs { get; set; }
    public string? PayloadJson { get; set; }
    public long LocalSeq { get; set; }
}

public static class TagPalette
{
    public static readonly string[] Colors =
    [
        "#007AFF", // Blue
        "#5856D6", // Indigo
        "#34C759", // Green
        "#FF9500", // Orange
        "#FF3B30", // Red
        "#32ADE6", // Cyan (aligned with docs/ui-design-system.md §7.2)
        "#FF2D55", // Pink (aligned with docs/ui-design-system.md §7.2)
        "#8E8E93"  // Gray
    ];

    /// <summary>
    /// U-07 / N-16: Picks the least-used color from the unified 8-color iOS palette,
    /// preserving canonical order on ties.
    /// </summary>
    public static string PickLeastUsedColor(IEnumerable<string?> existingColors)
    {
        var counts = new Dictionary<string, int>(StringComparer.OrdinalIgnoreCase);
        foreach (string c in Colors)
        {
            counts[c] = 0;
        }

        foreach (string? hex in existingColors)
        {
            if (string.IsNullOrWhiteSpace(hex))
            {
                continue;
            }

            string normalized = hex.Trim();
            if (counts.ContainsKey(normalized))
            {
                counts[normalized]++;
            }
        }

        string best = Colors[0];
        int minCount = int.MaxValue;
        foreach (string c in Colors)
        {
            int count = counts[c];
            if (count < minCount)
            {
                minCount = count;
                best = c;
            }
        }

        return best;
    }
}

public sealed class TagItem
{
    public string Id { get; set; } = string.Empty;
    public string Name { get; set; } = string.Empty;
    public string ColorHex { get; set; } = TagPalette.Colors[0];
    public string Hlc { get; set; } = string.Empty;
    public bool Deleted { get; set; }
    public long LocalSeq { get; set; }

    public TagItem Clone() => new()
    {
        Id = Id,
        Name = Name,
        ColorHex = ColorHex,
        Hlc = Hlc,
        Deleted = Deleted,
        LocalSeq = LocalSeq
    };
}

public sealed class TaskTag
{
    public string TaskId { get; set; } = string.Empty;
    public string TagId { get; set; } = string.Empty;
    public string Hlc { get; set; } = string.Empty;
    public bool Deleted { get; set; }
    public long LocalSeq { get; set; }
}

public sealed record OccurrenceWithTask(
    Occurrence Occurrence,
    TaskItem Task,
    IReadOnlyList<TagItem> Tags);

public sealed record TaskWithTags(
    TaskItem Task,
    IReadOnlyList<TagItem> Tags,
    Occurrence? NextActiveOccurrence);

public enum PlanSortOrder
{
    NextReminder = 0,
    CreatedAt = 1,
    Title = 2,
    TriggerType = 3
}

public static class PlanSortOrderExtensions
{
    public static string ToWireString(this PlanSortOrder order) => order switch
    {
        PlanSortOrder.CreatedAt => "created",
        PlanSortOrder.Title => "title",
        PlanSortOrder.TriggerType => "type",
        _ => "next_reminder"
    };

    public static PlanSortOrder ParsePlanSortOrder(string? raw) => (raw?.Trim().ToLowerInvariant()) switch
    {
        "created" => PlanSortOrder.CreatedAt,
        "title" => PlanSortOrder.Title,
        "type" => PlanSortOrder.TriggerType,
        _ => PlanSortOrder.NextReminder
    };
}

public sealed record TagUsageSummary(
    TagItem Tag,
    int ActiveTaskCount);

public sealed record TimerTemplateMeta(
    string TaskId,
    string? Emoji,
    int SortOrder);

public sealed record TimerTemplateWithMeta(
    TaskWithTags Template,
    string EffectiveEmoji,
    string? ExplicitEmoji,
    int SortOrder);

public sealed record UpcomingViewData(
    IReadOnlyList<OccurrenceWithTask> Overdue,
    IReadOnlyList<OccurrenceWithTask> Upcoming);

public enum GlobalSearchCategory
{
    Today = 0,
    Upcoming = 1,
    Other = 2,
    Archived = 3
}

public sealed record GlobalSearchHit(
    TaskWithTags TaskWithTags,
    GlobalSearchCategory Category,
    string MatchedSnippet);

public sealed record BatchSnoozeSnapshot(
    string OccurrenceId,
    OccurrenceState PrevState,
    long? PrevSnoozeUntilMs,
    long? PrevNextFireAtMs,
    int PrevNagCount);

public sealed record BatchDeletedTaskSnapshot(
    string TaskId,
    IReadOnlyList<string> TagIds);

public sealed record DatabaseSnapshotInfo(
    string FilePath,
    string FileName,
    DateTimeOffset CreatedUtc,
    long SizeBytes);
