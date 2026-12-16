using TodoAssistant.Core.Models;

namespace TodoAssistant.Presentation;

/// <summary>
/// I-23 / N-38: Singleton filter state for the Plan / All Tasks view so switching pages preserves active filters.
/// </summary>
public sealed class PlanFilterState
{
    public string SearchQuery { get; set; } = string.Empty;
    public TriggerType? SelectedTriggerType { get; set; }
    public string? SelectedTagId { get; set; }
    public bool ShowArchived { get; set; }

    public bool HasActiveFilters =>
        !string.IsNullOrWhiteSpace(SearchQuery) ||
        SelectedTriggerType.HasValue ||
        !string.IsNullOrEmpty(SelectedTagId) ||
        ShowArchived;

    public void Clear()
    {
        SearchQuery = string.Empty;
        SelectedTriggerType = null;
        SelectedTagId = null;
        ShowArchived = false;
    }
}
