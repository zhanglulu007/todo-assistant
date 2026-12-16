using System.Collections.ObjectModel;
using CommunityToolkit.Mvvm.ComponentModel;
using Microsoft.UI.Xaml.Controls;
using TodoAssistant.App.Services;
using TodoAssistant.App.Views;
using TodoAssistant.Core.Data;
using TodoAssistant.Core.Models;

namespace TodoAssistant.App.ViewModels;

public sealed record TagFilterOption(string? TagId, string DisplayName);

public sealed partial class AllTasksViewModel : ObservableObject
{
    private readonly TodoRepository _repository;
    private readonly DiagnosticsState _diagnostics;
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
    public partial string EmptyTitle { get; set; }

    [ObservableProperty]
    public partial string EmptySubtitle { get; set; }

    [ObservableProperty]
    public partial string SummaryText { get; set; }

    public event EventHandler? TagOptionsRefreshed;

    public AllTasksViewModel(TodoRepository repository, DiagnosticsState diagnostics)
    {
        _repository = repository;
        _diagnostics = diagnostics;
        SearchQuery = string.Empty;
        SummaryText = "加载中...";
        EmptyTitle = "暂无待办";
        EmptySubtitle = "支持一次性定时、固定周期、完成后间隔、截止日提前提醒、农历周期、工作日与倒计时。";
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
            // Superseded by newer search/filter input.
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
        // S-10: Cancel only; never dispose an in-flight CTS while LoadCoreAsync still reads its Token!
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

        // Snapshot current filter state atomically for this query.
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

        var tagOpts = new List<TagFilterOption> { new(null, "全部标签") };
        tagOpts.AddRange(tags.Select(t => new TagFilterOption(t.Id, t.Name)));

        bool hasFilters = !string.IsNullOrWhiteSpace(searchFilter) ||
                          triggerFilter.HasValue ||
                          !string.IsNullOrEmpty(tagFilter);

        _diagnostics.RunOnUi(() =>
        {
            // Drop stale responses if a newer query has already been issued.
            if (mySeq != Volatile.Read(ref _loadSequence) || ct.IsCancellationRequested)
            {
                return;
            }

            List<TaskListDisplayItem> display = items.Select(x => new TaskListDisplayItem(x)).ToList();

            bool tagsChanged = TagOptions.Count != tagOpts.Count || !TagOptions.SequenceEqual(tagOpts);
            if (tagsChanged)
            {
                TagOptions.Clear();
                foreach (TagFilterOption opt in tagOpts)
                {
                    TagOptions.Add(opt);
                }

                // Clear SelectedTagId only if the tag was deleted.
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

            HasActiveFilters = hasFilters;
            IsEmpty = Tasks.Count == 0;
            if (IsEmpty)
            {
                if (hasFilters)
                {
                    EmptyTitle = "无匹配结果";
                    EmptySubtitle = "没有找到符合当前搜索或筛选条件的待办，可尝试清除筛选条件。";
                }
                else
                {
                    EmptyTitle = "暂无待办";
                    EmptySubtitle = "支持一次性定时、固定周期、完成后间隔、截止日提前提醒、农历周期、工作日与倒计时。";
                }
            }

            SummaryText = hasFilters
                ? $"筛选结果 {Tasks.Count} 项任务"
                : $"共 {Tasks.Count} 项任务";
        });
    }

    public async Task ClearFiltersAsync()
    {
        SearchQuery = string.Empty;
        SelectedTriggerType = null;
        SelectedTagId = null;
        ShowArchived = false;
        await LoadAsync().ConfigureAwait(false);
    }

    public async Task StartTimerAsync(string taskId, string title)
    {
        await _repository.StartTimerAsync(taskId).ConfigureAwait(false);
        MainWindow.ShowGlobalBanner($"已开始计时「{title}」。", severity: InfoBarSeverity.Success);
        await LoadAsync().ConfigureAwait(false);
    }

    public async Task ToggleArchiveAsync(string taskId, bool archived, string title)
    {
        await _repository.SetTaskArchivedAsync(taskId, !archived).ConfigureAwait(false);
        MainWindow.ShowGlobalBanner(!archived ? $"已归档「{title}」。" : $"已恢复「{title}」。");
        await LoadAsync().ConfigureAwait(false);
    }

    public async Task DeleteTaskAsync(string taskId, string title)
    {
        await _repository.SoftDeleteTaskAsync(taskId).ConfigureAwait(false);
        MainWindow.ShowGlobalBanner($"已删除「{title}」。");
        await LoadAsync().ConfigureAwait(false);
    }
}
