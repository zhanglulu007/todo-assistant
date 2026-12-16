using System.Collections.ObjectModel;
using CommunityToolkit.Mvvm.ComponentModel;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Media;
using TodoAssistant.App.Services;
using TodoAssistant.App.Views;
using TodoAssistant.Core.Data;
using TodoAssistant.Core.Models;
using TodoAssistant.Core.Recurrence;
using TodoAssistant.Presentation;

namespace TodoAssistant.App.ViewModels;

public sealed record TagFilterOption(string? TagId, string DisplayName, string? ColorHex = null)
{
    public bool HasColorDot => !string.IsNullOrEmpty(ColorHex);
    public SolidColorBrush DotBrush => new(TagBadgeItem.ParseColorOrDefault(ColorHex));
}

public sealed partial class AllTasksViewModel : ObservableObject
{
    private readonly TodoRepository _repository;
    private readonly DiagnosticsState _diagnostics;
    private readonly PlanFilterState _filterState;
    private CancellationTokenSource? _loadCts;
    private long _loadSequence;

    public ObservableCollection<TaskListDisplayItem> Tasks { get; } = [];
    public ObservableCollection<TagFilterOption> TagOptions { get; } = [];

    [ObservableProperty]
    public partial string SearchQuery { get; set; }

    [ObservableProperty]
    public partial TriggerType? SelectedTriggerType { get; set; }

    [ObservableProperty]
    public partial string? SelectedTagId { get; set; }

    [ObservableProperty]
    public partial bool ShowArchived { get; set; }

    [ObservableProperty]
    public partial bool IsEmpty { get; set; }

    [ObservableProperty]
    public partial bool HasActiveFilters { get; set; }

    [ObservableProperty]
    public partial int ArchivedCount { get; set; }

    [ObservableProperty]
    public partial string EmptyTitle { get; set; }

    [ObservableProperty]
    public partial string EmptySubtitle { get; set; }

    [ObservableProperty]
    public partial string EmptyPrimaryActionText { get; set; }

    [ObservableProperty]
    public partial string EmptySecondaryActionText { get; set; }

    [ObservableProperty]
    public partial string SummaryText { get; set; }

    public event EventHandler? TagOptionsRefreshed;

    public AllTasksViewModel(
        TodoRepository repository,
        DiagnosticsState diagnostics,
        PlanFilterState filterState)
    {
        _repository = repository;
        _diagnostics = diagnostics;
        _filterState = filterState;

        SearchQuery = _filterState.SearchQuery;
        SelectedTriggerType = _filterState.SelectedTriggerType;
        SelectedTagId = _filterState.SelectedTagId;
        ShowArchived = _filterState.ShowArchived;

        SummaryText = "加载中…";
        EmptyTitle = "暂无待办";
        EmptySubtitle = "支持一次性定时、固定周期、完成后间隔、截止日提前提醒、农历周期、工作日与倒计时。";
        EmptyPrimaryActionText = "新建待办";
        EmptySecondaryActionText = string.Empty;
    }

    partial void OnSearchQueryChanged(string value) => _filterState.SearchQuery = value ?? string.Empty;
    partial void OnSelectedTriggerTypeChanged(TriggerType? value) => _filterState.SelectedTriggerType = value;
    partial void OnSelectedTagIdChanged(string? value) => _filterState.SelectedTagId = value;
    partial void OnShowArchivedChanged(bool value) => _filterState.ShowArchived = value;

    public void PullFromFilterState()
    {
        SearchQuery = _filterState.SearchQuery;
        SelectedTriggerType = _filterState.SelectedTriggerType;
        SelectedTagId = _filterState.SelectedTagId;
        ShowArchived = _filterState.ShowArchived;
    }

    public async Task LoadDebouncedAsync(int delayMs = 250)
    {
        using CancellationTokenSource cts = ResetLoadCts();
        try
        {
            await Task.Delay(delayMs, cts.Token).ConfigureAwait(false);
            await LoadCoreAsync(cts.Token).ConfigureAwait(false);
        }
        catch (OperationCanceledException)
        {
            // Superseded by newer filter input.
        }
        finally
        {
            Interlocked.CompareExchange(ref _loadCts, null, cts);
        }
    }

    public async Task LoadAsync()
    {
        using CancellationTokenSource cts = ResetLoadCts();
        try
        {
            await LoadCoreAsync(cts.Token).ConfigureAwait(false);
        }
        catch (OperationCanceledException)
        {
            // Superseded by newer load.
        }
        finally
        {
            Interlocked.CompareExchange(ref _loadCts, null, cts);
        }
    }

    public void CancelPendingLoads()
    {
        CancellationTokenSource? prev = Interlocked.Exchange(ref _loadCts, null);
        if (prev is not null)
        {
            try { prev.Cancel(); } catch (ObjectDisposedException) { }
        }
    }

    private CancellationTokenSource ResetLoadCts()
    {
        var next = new CancellationTokenSource();
        CancellationTokenSource? prev = Interlocked.Exchange(ref _loadCts, next);
        if (prev is not null)
        {
            try { prev.Cancel(); } catch (ObjectDisposedException) { }
        }

        return next;
    }

    private async Task LoadCoreAsync(CancellationToken ct)
    {
        long mySeq = Interlocked.Increment(ref _loadSequence);

        TriggerType? triggerFilter = SelectedTriggerType;
        string? tagFilter = SelectedTagId;
        string searchFilter = SearchQuery;
        bool includeArchived = ShowArchived;

        IReadOnlyList<TagItem> tags = await _repository.GetTagsAsync(ct).ConfigureAwait(false);
        ct.ThrowIfCancellationRequested();

        IReadOnlyList<TaskWithTags> items = await _repository.GetTasksAsync(
            triggerType: triggerFilter,
            tagId: tagFilter,
            searchQuery: searchFilter,
            includeArchived: includeArchived,
            cancellationToken: ct).ConfigureAwait(false);
        ct.ThrowIfCancellationRequested();

        int archivedCount = await _repository.GetArchivedTaskCountAsync(ct).ConfigureAwait(false);
        ct.ThrowIfCancellationRequested();

        var tagOpts = new List<TagFilterOption> { new(null, "全部标签") };
        tagOpts.AddRange(tags.Select(t => new TagFilterOption(t.Id, t.Name, t.ColorHex)));

        // N-39: ShowArchived MUST be included in HasActiveFilters!
        bool hasFilters = !string.IsNullOrWhiteSpace(searchFilter) ||
                          triggerFilter.HasValue ||
                          !string.IsNullOrEmpty(tagFilter) ||
                          includeArchived;

        DateTimeOffset nowLocal = DateTimeOffset.Now;

        _diagnostics.RunOnUi(() =>
        {
            if (mySeq != Volatile.Read(ref _loadSequence) || ct.IsCancellationRequested)
            {
                return;
            }

            List<TaskListDisplayItem> display = items.Select(x => new TaskListDisplayItem(x, nowLocal: nowLocal)).ToList();

            bool tagsChanged = TagOptions.Count != tagOpts.Count ||
                               TagOptions.Zip(tagOpts).Any(p => p.First.TagId != p.Second.TagId ||
                                                                p.First.DisplayName != p.Second.DisplayName ||
                                                                p.First.ColorHex != p.Second.ColorHex);
            if (tagsChanged)
            {
                TagOptions.Clear();
                foreach (TagFilterOption opt in tagOpts)
                {
                    TagOptions.Add(opt);
                }

                if (SelectedTagId is not null && !tagOpts.Any(o => o.TagId == SelectedTagId))
                {
                    SelectedTagId = null;
                }

                TagOptionsRefreshed?.Invoke(this, EventArgs.Empty);
            }

            Tasks.Clear();
            foreach (TaskListDisplayItem item in display)
            {
                Tasks.Add(item);
            }

            ArchivedCount = archivedCount;
            HasActiveFilters = hasFilters;
            IsEmpty = Tasks.Count == 0;

            if (IsEmpty)
            {
                if (hasFilters)
                {
                    EmptyTitle = "无匹配结果";
                    EmptySubtitle = "没有找到符合当前搜索或筛选条件的任务，可清除筛选重试。";
                    EmptyPrimaryActionText = "清除筛选";
                    EmptySecondaryActionText = string.Empty;
                }
                else if (archivedCount > 0)
                {
                    EmptyTitle = "当前没有活跃计划";
                    EmptySubtitle = $"有 {archivedCount} 项已归档任务处于隐藏状态。";
                    EmptyPrimaryActionText = "新建待办";
                    EmptySecondaryActionText = $"显示 {archivedCount} 项已归档";
                }
                else
                {
                    EmptyTitle = "还没有计划";
                    EmptySubtitle = "支持一次性定时、固定周期、完成后间隔、截止日提前提醒、农历周期、工作日与倒计时。";
                    EmptyPrimaryActionText = "新建待办";
                    EmptySecondaryActionText = string.Empty;
                }
            }

            int shownArchived = display.Count(d => d.IsArchived);
            if (includeArchived && shownArchived > 0)
            {
                SummaryText = $"共 {Tasks.Count} 项（含 {shownArchived} 项已归档）";
            }
            else if (hasFilters)
            {
                SummaryText = $"筛选结果 {Tasks.Count} 项";
            }
            else
            {
                SummaryText = archivedCount > 0
                    ? $"共 {Tasks.Count} 项（另有 {archivedCount} 项已归档）"
                    : $"共 {Tasks.Count} 项";
            }
        });
    }

    public async Task ClearFiltersAsync()
    {
        _filterState.Clear();
        PullFromFilterState();
        await LoadAsync().ConfigureAwait(false);
    }

    public async Task CompleteOccurrenceAsync(string occurrenceId, string title)
    {
        OccurrenceActionResult res = await _repository.MarkDoneAsync(occurrenceId).ConfigureAwait(false);
        MainWindow.ShowUndoBanner(
            ActionCopyCatalog.FormatCompleted(title, res.NextIntervalOccurrence?.ScheduledAtMs),
            async () => await _repository.ReopenOccurrenceAsync(occurrenceId, isUndo: true).ConfigureAwait(false));
        await LoadAsync().ConfigureAwait(false);
    }

    public async Task SkipOccurrenceAsync(string occurrenceId, string title)
    {
        OccurrenceActionResult res = await _repository.MarkSkippedAsync(occurrenceId).ConfigureAwait(false);
        MainWindow.ShowUndoBanner(
            ActionCopyCatalog.FormatSkipped(title, res.NextIntervalOccurrence?.ScheduledAtMs),
            async () => await _repository.ReopenOccurrenceAsync(occurrenceId, isUndo: true).ConfigureAwait(false));
        await LoadAsync().ConfigureAwait(false);
    }

    public async Task SnoozeOccurrenceAsync(Occurrence occ, string presetKey, int? minutes = null)
    {
        long nowMs = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
        string tzId = TimeZoneHelper.GetDefaultIanaTimeZoneId();
        long targetMs = presetKey switch
        {
            "tonight" => ReminderStateMachine.ComputeSnoozeTonightMs(nowMs, tzId),
            "tomorrow" => ReminderStateMachine.ComputeSnoozeTomorrowMorningMs(nowMs, tzId),
            _ => nowMs + Math.Max(1, minutes ?? 10) * 60_000L
        };

        OccurrenceState prevState = occ.State;
        long? prevSnooze = occ.SnoozeUntilMs;
        long? prevNext = occ.NextFireAtMs;
        int prevNag = occ.NagCount;

        await _repository.SnoozeOccurrenceAsync(occ.Id, targetMs, nowMs, minutes).ConfigureAwait(false);
        MainWindow.ShowUndoBanner(
            ActionCopyCatalog.FormatSnoozedTo(targetMs),
            async () => await _repository.RestoreSnoozeStateAsync(occ.Id, prevState, prevSnooze, prevNext, prevNag).ConfigureAwait(false));
        await LoadAsync().ConfigureAwait(false);
    }

    public async Task ScheduleInboxAsync(string taskId, string title, long targetMs)
    {
        await _repository.ScheduleInboxTaskAsync(taskId, targetMs).ConfigureAwait(false);
        MainWindow.ShowUndoBanner(
            ActionCopyCatalog.FormatScheduledInbox(title, targetMs),
            async () => await _repository.RevertTaskToInboxAsync(taskId).ConfigureAwait(false));
        await LoadAsync().ConfigureAwait(false);
    }

    public async Task StartTimerAsync(string taskId, string title)
    {
        Occurrence occ = await _repository.StartTimerAsync(taskId).ConfigureAwait(false);
        MainWindow.ShowGlobalBanner(
            ActionCopyCatalog.FormatTimerStarted(title, occ.ScheduledAtMs ?? DateTimeOffset.UtcNow.ToUnixTimeMilliseconds()),
            severity: InfoBarSeverity.Success);
        await LoadAsync().ConfigureAwait(false);
    }

    public async Task ToggleArchiveAsync(string taskId, bool currentlyArchived, string title)
    {
        bool next = !currentlyArchived;
        await _repository.SetTaskArchivedAsync(taskId, next).ConfigureAwait(false);
        MainWindow.ShowUndoBanner(
            ActionCopyCatalog.FormatArchived(title, next),
            async () => await _repository.SetTaskArchivedAsync(taskId, currentlyArchived).ConfigureAwait(false));
        await LoadAsync().ConfigureAwait(false);
    }

    public async Task DeleteTaskAsync(string taskId, string title)
    {
        IReadOnlyList<TagItem> tags = await _repository.GetTagsForTaskAsync(taskId).ConfigureAwait(false);
        List<string> tagIds = tags.Select(t => t.Id).ToList();
        await _repository.SoftDeleteTaskAsync(taskId).ConfigureAwait(false);
        MainWindow.ShowUndoBanner(
            ActionCopyCatalog.FormatDeleted(title),
            async () => await _repository.RestoreDeletedTaskAsync(taskId, tagIds).ConfigureAwait(false));
        await LoadAsync().ConfigureAwait(false);
    }
}
