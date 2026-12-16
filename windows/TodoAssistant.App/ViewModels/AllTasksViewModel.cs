using System.Collections.ObjectModel;
using CommunityToolkit.Mvvm.ComponentModel;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Media;
using TodoAssistant.App.Services;
using TodoAssistant.App.Views;
using TodoAssistant.Core.Data;
using TodoAssistant.Core.Models;
using TodoAssistant.Core.Recurrence;
using TodoAssistant.Core.Settings;
using TodoAssistant.Presentation;

namespace TodoAssistant.App.ViewModels;

public sealed record TagFilterOption(
    string? TagId,
    string DisplayName,
    string? ColorHex = null,
    bool IsManageAction = false)
{
    public bool HasColorDot => !string.IsNullOrEmpty(ColorHex) && !IsManageAction;
    public SolidColorBrush DotBrush => new(TagBadgeItem.ParseColorOrDefault(ColorHex));
}

public sealed class UpcomingDayGroup
{
    public DateOnly Date { get; }
    public string HeaderTitle { get; }
    public string CountText => Items.Count.ToString();
    public ObservableCollection<OccurrenceDisplayItem> Items { get; } = [];

    public UpcomingDayGroup(DateOnly date, string headerTitle, IEnumerable<OccurrenceDisplayItem> items)
    {
        Date = date;
        HeaderTitle = headerTitle;
        foreach (OccurrenceDisplayItem i in items) Items.Add(i);
    }
}

public sealed partial class AllTasksViewModel : ObservableObject
{
    private const int CompletedPageSize = 50;

    private readonly TodoRepository _repository;
    private readonly AppSettings _settings;
    private readonly SettingsStore _settingsStore;
    private readonly DiagnosticsState _diagnostics;
    private readonly PlanFilterState _filterState;
    private CancellationTokenSource? _loadCts;
    private long _loadSequence;
    private int _completedLoadedCount;

    public ObservableCollection<TaskListDisplayItem> Tasks { get; } = [];
    public ObservableCollection<TaskListDisplayItem> InboxTasks { get; } = [];
    public ObservableCollection<OccurrenceDisplayItem> UpcomingOverdue { get; } = [];
    public ObservableCollection<UpcomingDayGroup> UpcomingDayGroups { get; } = [];
    public ObservableCollection<OccurrenceDisplayItem> CompletedItems { get; } = [];
    public ObservableCollection<TagFilterOption> TagOptions { get; } = [];
    public IReadOnlyList<TagItem> AllTagsSnapshot { get; private set; } = [];

    [ObservableProperty]
    public partial PlanSegment ActiveSegment { get; set; }

    [ObservableProperty]
    public partial string SearchQuery { get; set; }

    [ObservableProperty]
    public partial TriggerType? SelectedTriggerType { get; set; }

    [ObservableProperty]
    public partial string? SelectedTagId { get; set; }

    [ObservableProperty]
    public partial bool ArchivedOnly { get; set; }

    [ObservableProperty]
    public partial int SortOrderIndex { get; set; }

    [ObservableProperty]
    public partial bool IsEmpty { get; set; }

    [ObservableProperty]
    public partial bool HasActiveFilters { get; set; }

    [ObservableProperty]
    public partial bool HasUpcomingOverdue { get; set; }

    [ObservableProperty]
    public partial string UpcomingOverdueCountText { get; set; }

    [ObservableProperty]
    public partial bool CanLoadMoreCompleted { get; set; }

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

    public bool IsUpcomingSegment => ActiveSegment == PlanSegment.Upcoming;
    public bool IsInboxSegment => ActiveSegment == PlanSegment.Inbox;
    public bool IsAllSegment => ActiveSegment == PlanSegment.All;
    public bool IsCompletedSegment => ActiveSegment == PlanSegment.Completed;

    public event EventHandler? TagOptionsRefreshed;

    public AllTasksViewModel(
        TodoRepository repository,
        AppSettings settings,
        SettingsStore settingsStore,
        DiagnosticsState diagnostics,
        PlanFilterState filterState)
    {
        _repository = repository;
        _settings = settings;
        _settingsStore = settingsStore;
        _diagnostics = diagnostics;
        _filterState = filterState;

        _filterState.SortOrder = PlanSortOrderExtensions.ParsePlanSortOrder(_settings.PlanSortOrder);
        ActiveSegment = _filterState.ActiveSegment;
        SearchQuery = _filterState.SearchQuery;
        SelectedTriggerType = _filterState.SelectedTriggerType;
        SelectedTagId = _filterState.SelectedTagId;
        ArchivedOnly = _filterState.ArchivedOnly;
        SortOrderIndex = (int)_filterState.SortOrder;

        SummaryText = "加载中…";
        UpcomingOverdueCountText = "0";
        EmptyTitle = "还没有计划";
        EmptySubtitle = "支持一次性定时、固定周期、完成后间隔、截止日提前提醒、农历周期、工作日与倒计时。";
        EmptyPrimaryActionText = "新建待办";
        EmptySecondaryActionText = string.Empty;
    }

    partial void OnActiveSegmentChanged(PlanSegment value)
    {
        _filterState.ActiveSegment = value;
        OnPropertyChanged(nameof(IsUpcomingSegment));
        OnPropertyChanged(nameof(IsInboxSegment));
        OnPropertyChanged(nameof(IsAllSegment));
        OnPropertyChanged(nameof(IsCompletedSegment));
    }

    partial void OnSearchQueryChanged(string value) => _filterState.SearchQuery = value ?? string.Empty;
    partial void OnSelectedTriggerTypeChanged(TriggerType? value) => _filterState.SelectedTriggerType = value;
    partial void OnSelectedTagIdChanged(string? value) => _filterState.SelectedTagId = value;
    partial void OnArchivedOnlyChanged(bool value) => _filterState.ArchivedOnly = value;

    partial void OnSortOrderIndexChanged(int value)
    {
        PlanSortOrder order = (PlanSortOrder)Math.Clamp(value, 0, 3);
        _filterState.SortOrder = order;
        string wire = order.ToWireString();
        if (!string.Equals(_settings.PlanSortOrder, wire, StringComparison.Ordinal))
        {
            _settings.PlanSortOrder = wire;
            try { _settingsStore.Save(_settings); } catch { }
        }
    }

    public void PullFromFilterState()
    {
        ActiveSegment = _filterState.ActiveSegment;
        SearchQuery = _filterState.SearchQuery;
        SelectedTriggerType = _filterState.SelectedTriggerType;
        SelectedTagId = _filterState.SelectedTagId;
        ArchivedOnly = _filterState.ArchivedOnly;
        SortOrderIndex = (int)_filterState.SortOrder;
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
            // Superseded by newer input.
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

    public async Task LoadMoreCompletedAsync()
    {
        long sinceMs = DateTimeOffset.UtcNow.AddDays(-30).ToUnixTimeMilliseconds();
        IReadOnlyList<OccurrenceWithTask> more = await _repository
            .GetCompletedOccurrencesAsync(sinceMs, limit: CompletedPageSize, offset: _completedLoadedCount)
            .ConfigureAwait(false);

        DateTimeOffset nowLocal = DateTimeOffset.Now;
        _diagnostics.RunOnUi(() =>
        {
            foreach (OccurrenceWithTask item in more)
            {
                CompletedItems.Add(new OccurrenceDisplayItem(item, nowLocal: nowLocal));
            }

            _completedLoadedCount += more.Count;
            CanLoadMoreCompleted = more.Count >= CompletedPageSize;
            SummaryText = $"近 30 天已完成 {CompletedItems.Count} 项";
        });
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
        PlanSegment segment = ActiveSegment;
        DateTimeOffset nowLocal = DateTimeOffset.Now;
        long nowMs = nowLocal.ToUnixTimeMilliseconds();

        IReadOnlyList<TagItem> tags = await _repository.GetTagsAsync(ct).ConfigureAwait(false);
        ct.ThrowIfCancellationRequested();

        var tagOpts = new List<TagFilterOption> { new(null, "全部标签") };
        tagOpts.AddRange(tags.Select(t => new TagFilterOption(t.Id, t.Name, t.ColorHex)));
        tagOpts.Add(new TagFilterOption("__manage__", "管理标签…", IsManageAction: true));

        switch (segment)
        {
            case PlanSegment.Upcoming:
            {
                UpcomingViewData data = await _repository.GetUpcomingOccurrencesAsync(nowMs, daysAhead: 14, cancellationToken: ct).ConfigureAwait(false);
                ct.ThrowIfCancellationRequested();

                string query = SearchQuery?.Trim() ?? string.Empty;
                List<OccurrenceWithTask> overdueFiltered = FilterOccurrences(data.Overdue, query);
                List<OccurrenceWithTask> upcomingFiltered = FilterOccurrences(data.Upcoming, query);

                DateOnly today = DateOnly.FromDateTime(nowLocal.DateTime);
                TimeZoneInfo localTz = TimeZoneInfo.Local;
                var grouped = upcomingFiltered
                    .GroupBy(x =>
                    {
                        long ms = x.Occurrence.SnoozeUntilMs ?? x.Occurrence.ScheduledAtMs ?? nowMs;
                        return DateOnly.FromDateTime(TimeZoneHelper.UtcMsToZoned(ms, localTz).DateTime);
                    })
                    .OrderBy(g => g.Key)
                    .Select(g => new UpcomingDayGroup(
                        g.Key,
                        RelativeTimeFormatter.FormatRelativeDate(g.Key, today),
                        g.Select(item => new OccurrenceDisplayItem(item, isOverdue: false, nowLocal: nowLocal))))
                    .ToList();

                _diagnostics.RunOnUi(() =>
                {
                    if (mySeq != Volatile.Read(ref _loadSequence) || ct.IsCancellationRequested) return;
                    ApplyTagOptions(tags, tagOpts);

                    UpcomingOverdue.Clear();
                    foreach (OccurrenceWithTask o in overdueFiltered)
                    {
                        UpcomingOverdue.Add(new OccurrenceDisplayItem(o, isOverdue: true, nowLocal: nowLocal));
                    }

                    UpcomingDayGroups.Clear();
                    foreach (UpcomingDayGroup grp in grouped)
                    {
                        UpcomingDayGroups.Add(grp);
                    }

                    HasUpcomingOverdue = UpcomingOverdue.Count > 0;
                    UpcomingOverdueCountText = UpcomingOverdue.Count.ToString();
                    HasActiveFilters = !string.IsNullOrWhiteSpace(query);
                    int totalCount = overdueFiltered.Count + upcomingFiltered.Count;
                    IsEmpty = totalCount == 0;
                    if (IsEmpty)
                    {
                        EmptyTitle = HasActiveFilters ? "无匹配日程" : "未来 14 天没有待办日程";
                        EmptySubtitle = HasActiveFilters ? "请调整搜索关键词或清除筛选。" : "点击右上角「新建」或按 Ctrl+K 快速安排计划。";
                        EmptyPrimaryActionText = HasActiveFilters ? "清除筛选" : "新建待办";
                        EmptySecondaryActionText = string.Empty;
                    }

                    SummaryText = overdueFiltered.Count > 0
                        ? $"需要处理 {overdueFiltered.Count} 项 · 未来 14 天 {upcomingFiltered.Count} 项"
                        : $"未来 14 天共 {upcomingFiltered.Count} 项日程";
                });
                break;
            }

            case PlanSegment.Inbox:
            {
                IReadOnlyList<TaskWithTags> inbox = await _repository.GetTasksAsync(
                    triggerType: TriggerType.Inbox,
                    tagId: SelectedTagId,
                    searchQuery: SearchQuery,
                    includeArchived: false,
                    sortOrder: PlanSortOrder.CreatedAt,
                    cancellationToken: ct).ConfigureAwait(false);
                ct.ThrowIfCancellationRequested();

                _diagnostics.RunOnUi(() =>
                {
                    if (mySeq != Volatile.Read(ref _loadSequence) || ct.IsCancellationRequested) return;
                    ApplyTagOptions(tags, tagOpts);

                    InboxTasks.Clear();
                    foreach (TaskWithTags item in inbox)
                    {
                        InboxTasks.Add(new TaskListDisplayItem(item, nowLocal: nowLocal));
                    }

                    HasActiveFilters = !string.IsNullOrWhiteSpace(SearchQuery) || !string.IsNullOrEmpty(SelectedTagId);
                    IsEmpty = InboxTasks.Count == 0;
                    if (IsEmpty)
                    {
                        EmptyTitle = HasActiveFilters ? "无匹配收件箱任务" : "收件箱已清空";
                        EmptySubtitle = HasActiveFilters ? "请清除筛选条件重试。" : "随时记下暂未排期的灵感，稍后再点击「安排…」设定提醒时间。";
                        EmptyPrimaryActionText = HasActiveFilters ? "清除筛选" : "新建收件箱任务";
                        EmptySecondaryActionText = string.Empty;
                    }

                    SummaryText = $"收件箱共 {InboxTasks.Count} 项未排期待办";
                });
                break;
            }

            case PlanSegment.Completed:
            {
                long sinceMs = DateTimeOffset.UtcNow.AddDays(-30).ToUnixTimeMilliseconds();
                IReadOnlyList<OccurrenceWithTask> completed = await _repository
                    .GetCompletedOccurrencesAsync(sinceMs, limit: CompletedPageSize, offset: 0, cancellationToken: ct)
                    .ConfigureAwait(false);
                ct.ThrowIfCancellationRequested();

                string query = SearchQuery?.Trim() ?? string.Empty;
                List<OccurrenceWithTask> filtered = FilterOccurrences(completed, query);

                _diagnostics.RunOnUi(() =>
                {
                    if (mySeq != Volatile.Read(ref _loadSequence) || ct.IsCancellationRequested) return;
                    ApplyTagOptions(tags, tagOpts);

                    CompletedItems.Clear();
                    foreach (OccurrenceWithTask item in filtered)
                    {
                        CompletedItems.Add(new OccurrenceDisplayItem(item, nowLocal: nowLocal));
                    }

                    _completedLoadedCount = completed.Count;
                    CanLoadMoreCompleted = completed.Count >= CompletedPageSize && string.IsNullOrEmpty(query);
                    HasActiveFilters = !string.IsNullOrWhiteSpace(query);
                    IsEmpty = CompletedItems.Count == 0;
                    if (IsEmpty)
                    {
                        EmptyTitle = HasActiveFilters ? "无匹配完成记录" : "近 30 天暂无已完成记录";
                        EmptySubtitle = HasActiveFilters ? "请调整搜索关键词重试。" : "完成或跳过的提醒会自动归集在这里，可随时一键恢复。";
                        EmptyPrimaryActionText = HasActiveFilters ? "清除筛选" : string.Empty;
                        EmptySecondaryActionText = string.Empty;
                    }

                    SummaryText = $"近 30 天已完成/已跳过 {CompletedItems.Count} 项";
                });
                break;
            }

            default:
            {
                TriggerType? triggerFilter = SelectedTriggerType;
                string? tagFilter = SelectedTagId;
                string searchFilter = SearchQuery;
                bool archivedOnly = ArchivedOnly;
                PlanSortOrder sortOrder = (PlanSortOrder)Math.Clamp(SortOrderIndex, 0, 3);

                IReadOnlyList<TaskWithTags> items = await _repository.GetTasksAsync(
                    triggerType: triggerFilter,
                    tagId: tagFilter,
                    searchQuery: searchFilter,
                    includeArchived: archivedOnly,
                    sortOrder: sortOrder,
                    archivedOnly: archivedOnly,
                    cancellationToken: ct).ConfigureAwait(false);
                ct.ThrowIfCancellationRequested();

                int archivedCount = await _repository.GetArchivedTaskCountAsync(ct).ConfigureAwait(false);
                ct.ThrowIfCancellationRequested();

                bool hasFilters = !string.IsNullOrWhiteSpace(searchFilter) ||
                                  triggerFilter.HasValue ||
                                  !string.IsNullOrEmpty(tagFilter);

                _diagnostics.RunOnUi(() =>
                {
                    if (mySeq != Volatile.Read(ref _loadSequence) || ct.IsCancellationRequested) return;
                    ApplyTagOptions(tags, tagOpts);

                    Tasks.Clear();
                    foreach (TaskWithTags item in items)
                    {
                        Tasks.Add(new TaskListDisplayItem(item, nowLocal: nowLocal, highlightQuery: searchFilter));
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
                        else if (archivedOnly)
                        {
                            EmptyTitle = "暂无已归档任务";
                            EmptySubtitle = "归档后的历史待办与停用规则会收纳在这里。";
                            EmptyPrimaryActionText = "查看进行中";
                            EmptySecondaryActionText = string.Empty;
                        }
                        else if (archivedCount > 0)
                        {
                            EmptyTitle = "当前没有活跃计划";
                            EmptySubtitle = $"有 {archivedCount} 项已归档任务处于归档视图。";
                            EmptyPrimaryActionText = "新建待办";
                            EmptySecondaryActionText = $"查看 {archivedCount} 项已归档";
                        }
                        else
                        {
                            EmptyTitle = "还没有计划";
                            EmptySubtitle = "支持一次性定时、固定周期、完成后间隔、截止日提前提醒、农历周期、工作日与倒计时。";
                            EmptyPrimaryActionText = "新建待办";
                            EmptySecondaryActionText = string.Empty;
                        }
                    }

                    SummaryText = archivedOnly
                        ? $"已归档共 {Tasks.Count} 项"
                        : hasFilters
                            ? $"筛选结果 {Tasks.Count} 项"
                            : archivedCount > 0
                                ? $"进行中共 {Tasks.Count} 项（另有 {archivedCount} 项已归档）"
                                : $"进行中共 {Tasks.Count} 项";
                });
                break;
            }
        }
    }

    private void ApplyTagOptions(IReadOnlyList<TagItem> tags, List<TagFilterOption> tagOpts)
    {
        AllTagsSnapshot = tags;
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
    }

    private static List<OccurrenceWithTask> FilterOccurrences(IReadOnlyList<OccurrenceWithTask> source, string query)
    {
        if (string.IsNullOrWhiteSpace(query))
        {
            return source.ToList();
        }

        return source.Where(x =>
            x.Task.Title.Contains(query, StringComparison.OrdinalIgnoreCase) ||
            x.Task.Notes.Contains(query, StringComparison.OrdinalIgnoreCase) ||
            x.Tags.Any(t => t.Name.Contains(query, StringComparison.OrdinalIgnoreCase)) ||
            x.Task.GetSubtasks().Any(s => s.Title.Contains(query, StringComparison.OrdinalIgnoreCase)))
            .ToList();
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

    public async Task ReopenOccurrenceAsync(string occurrenceId, string title)
    {
        await _repository.ReopenOccurrenceAsync(occurrenceId, isUndo: false).ConfigureAwait(false);
        MainWindow.ShowUndoBanner(
            ActionCopyCatalog.FormatReopened(title),
            async () => await _repository.MarkDoneAsync(occurrenceId).ConfigureAwait(false));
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

    public async Task RescheduleOccurrenceAsync(TaskItem task, Occurrence occ, long targetMs, bool alsoUpdateTaskDueTime)
    {
        OccurrenceState prevState = occ.State;
        long? prevSnooze = occ.SnoozeUntilMs;
        long? prevNext = occ.NextFireAtMs;
        int prevNag = occ.NagCount;
        long? prevDue = task.DueAtMs;

        await _repository.RescheduleOccurrenceAsync(occ.Id, targetMs, alsoUpdateTaskDueTime).ConfigureAwait(false);
        MainWindow.ShowUndoBanner(
            ActionCopyCatalog.FormatSnoozedTo(targetMs),
            async () =>
            {
                if (alsoUpdateTaskDueTime && prevDue.HasValue)
                {
                    TaskItem? cur = await _repository.GetTaskByIdAsync(task.Id).ConfigureAwait(false);
                    if (cur is not null)
                    {
                        cur.DueAtMs = prevDue;
                        await _repository.UpdateTaskAsync(cur, tagIds: null).ConfigureAwait(false);
                    }
                }
                else
                {
                    await _repository.RestoreSnoozeStateAsync(occ.Id, prevState, prevSnooze, prevNext, prevNag).ConfigureAwait(false);
                }
            });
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

    // =========================================================================
    // F-04: Batch Operations with Single-Transaction Repository API & Atomic Undo
    // =========================================================================

    public async Task BatchCompleteAsync(IReadOnlyList<string> taskIds)
    {
        IReadOnlyList<string> completedOccIds = await _repository.BatchCompleteTasksAsync(taskIds).ConfigureAwait(false);
        if (completedOccIds.Count == 0)
        {
            MainWindow.ShowGlobalBanner("所选任务中没有可立即完成的待办实例", severity: InfoBarSeverity.Informational);
            return;
        }

        MainWindow.ShowUndoBanner(
            ActionCopyCatalog.FormatBatchCompleted(completedOccIds.Count),
            async () =>
            {
                foreach (string occId in completedOccIds)
                {
                    await _repository.ReopenOccurrenceAsync(occId, isUndo: true).ConfigureAwait(false);
                }
            });
        await LoadAsync().ConfigureAwait(false);
    }

    public async Task BatchSnoozeAsync(IReadOnlyList<string> taskIds, long targetMs, int? minutes = null)
    {
        IReadOnlyList<BatchSnoozeSnapshot> snaps = await _repository.BatchSnoozeTasksAsync(taskIds, targetMs, minutes).ConfigureAwait(false);
        if (snaps.Count == 0)
        {
            MainWindow.ShowGlobalBanner("所选任务中没有可推迟的定时提醒", severity: InfoBarSeverity.Informational);
            return;
        }

        MainWindow.ShowUndoBanner(
            ActionCopyCatalog.FormatSnoozedBatch(snaps.Count, targetMs),
            async () => await _repository.BatchRestoreSnoozeAsync(snaps).ConfigureAwait(false));
        await LoadAsync().ConfigureAwait(false);
    }

    public async Task BatchAssignTagAsync(IReadOnlyList<string> taskIds, TagItem tag)
    {
        IReadOnlyList<string> changed = await _repository.BatchAssignTagAsync(taskIds, tag.Id, add: true).ConfigureAwait(false);
        if (changed.Count == 0)
        {
            MainWindow.ShowGlobalBanner($"所选任务均已包含标签「{tag.Name}」", severity: InfoBarSeverity.Informational);
            return;
        }

        MainWindow.ShowUndoBanner(
            $"已为 {changed.Count} 项任务添加标签「{tag.Name}」",
            async () => await _repository.BatchAssignTagAsync(changed, tag.Id, add: false).ConfigureAwait(false));
        await LoadAsync().ConfigureAwait(false);
    }

    public async Task BatchSetArchivedAsync(IReadOnlyList<string> taskIds, bool archived)
    {
        IReadOnlyList<(string TaskId, bool PrevArchived)> changed = await _repository.BatchSetArchivedAsync(taskIds, archived).ConfigureAwait(false);
        if (changed.Count == 0) return;

        string action = archived ? "归档" : "恢复";
        MainWindow.ShowUndoBanner(
            $"已{action} {changed.Count} 项任务",
            async () => await _repository.BatchSetArchivedAsync(changed.Select(c => c.TaskId).ToList(), !archived).ConfigureAwait(false));
        await LoadAsync().ConfigureAwait(false);
    }

    public async Task BatchDeleteAsync(IReadOnlyList<string> taskIds)
    {
        IReadOnlyList<BatchDeletedTaskSnapshot> deleted = await _repository.BatchSoftDeleteTasksAsync(taskIds).ConfigureAwait(false);
        if (deleted.Count == 0) return;

        MainWindow.ShowUndoBanner(
            $"已删除 {deleted.Count} 项任务",
            async () => await _repository.BatchRestoreDeletedTasksAsync(deleted).ConfigureAwait(false));
        await LoadAsync().ConfigureAwait(false);
    }
}
