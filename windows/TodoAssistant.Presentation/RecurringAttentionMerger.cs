using TodoAssistant.Core.Models;

namespace TodoAssistant.Presentation;

public sealed record MergedAttentionEntry(
    OccurrenceWithTask Primary,
    IReadOnlyList<string> AllOccurrenceIds,
    int MergedCount)
{
    public bool IsMerged => MergedCount > 1;
    public string? MergedBadgeText => IsMerged ? $"已错过 {MergedCount} 次" : null;
}

/// <summary>
/// F-13 / U-08: Mirrors Android TodayViewModel.mergeRecurringAttentionItems.
/// Collapses multiple overdue/missed instances of the same recurring task into a single row showing "已错过 N 次",
/// while preserving all occurrence IDs so completing/snoozing operates on all merged instances atomically.
/// </summary>
public static class RecurringAttentionMerger
{
    public static IReadOnlyList<MergedAttentionEntry> Merge(IReadOnlyList<OccurrenceWithTask> overdueItems)
    {
        if (overdueItems.Count == 0)
        {
            return [];
        }

        var result = new List<MergedAttentionEntry>(overdueItems.Count);
        var recurringGroups = new Dictionary<string, List<OccurrenceWithTask>>(StringComparer.Ordinal);
        var insertionOrder = new List<(string? RecurringTaskId, OccurrenceWithTask? Single)>();

        foreach (OccurrenceWithTask item in overdueItems)
        {
            bool isRecurring = item.Task.TriggerType is TriggerType.RRule or TriggerType.Workday or TriggerType.Lunar;
            if (!isRecurring)
            {
                insertionOrder.Add((null, item));
                continue;
            }

            if (!recurringGroups.TryGetValue(item.Task.Id, out List<OccurrenceWithTask>? group))
            {
                group = [];
                recurringGroups[item.Task.Id] = group;
                insertionOrder.Add((item.Task.Id, null));
            }

            group.Add(item);
        }

        foreach (var (recurringTaskId, single) in insertionOrder)
        {
            if (single is not null)
            {
                result.Add(new MergedAttentionEntry(single, [single.Occurrence.Id], 1));
            }
            else if (recurringTaskId is not null && recurringGroups.TryGetValue(recurringTaskId, out List<OccurrenceWithTask>? group))
            {
                // Latest overdue occurrence serves as the primary representative (matching Android).
                OccurrenceWithTask primary = group
                    .OrderByDescending(x => x.Occurrence.SnoozeUntilMs ?? x.Occurrence.ScheduledAtMs ?? 0)
                    .First();
                List<string> ids = group.Select(x => x.Occurrence.Id).ToList();
                result.Add(new MergedAttentionEntry(primary, ids, group.Count));
            }
        }

        return result;
    }
}
