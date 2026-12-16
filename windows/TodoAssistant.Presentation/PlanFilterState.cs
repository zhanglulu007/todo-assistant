using TodoAssistant.Core.Models;

namespace TodoAssistant.Presentation;

public enum PlanSegment
{
    Upcoming = 0,
    Inbox = 1,
    All = 2,
    Completed = 3
}

/// <summary>
/// I-23 / N-38 / F-01 / F-07: Singleton filter &amp; segment state for the Plan view so switching pages preserves active filters.
/// </summary>
public sealed class PlanFilterState
{
    public PlanSegment ActiveSegment { get; set; } = PlanSegment.Upcoming;
    public string SearchQuery { get; set; } = string.Empty;
    public TriggerType? SelectedTriggerType { get; set; }
    public string? SelectedTagId { get; set; }
    public bool ShowArchived { get; set; }
    public bool ArchivedOnly { get; set; }
    public PlanSortOrder SortOrder { get; set; } = PlanSortOrder.NextReminder;

    public bool HasActiveFilters =>
        !string.IsNullOrWhiteSpace(SearchQuery) ||
        SelectedTriggerType.HasValue ||
        !string.IsNullOrEmpty(SelectedTagId) ||
        ShowArchived ||
        ArchivedOnly;

    public void Clear()
    {
        SearchQuery = string.Empty;
        SelectedTriggerType = null;
        SelectedTagId = null;
        ShowArchived = false;
        ArchivedOnly = false;
    }
}
