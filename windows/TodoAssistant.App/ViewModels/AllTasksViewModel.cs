using System.Collections.ObjectModel;
using CommunityToolkit.Mvvm.ComponentModel;
using TodoAssistant.App.Services;
using TodoAssistant.Core.Data;
using TodoAssistant.Core.Models;

namespace TodoAssistant.App.ViewModels;

public sealed record TagFilterOption(string? TagId, string DisplayName);

public sealed partial class AllTasksViewModel : ObservableObject
{
    private readonly TodoRepository _repository;
    private readonly DiagnosticsState _diagnostics;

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
    public partial string SummaryText { get; set; }

    [ObservableProperty]
    public partial string FeedbackMessage { get; set; }

    [ObservableProperty]
    public partial bool IsFeedbackOpen { get; set; }

    public AllTasksViewModel(TodoRepository repository, DiagnosticsState diagnostics)
    {
        _repository = repository;
        _diagnostics = diagnostics;
        SearchQuery = string.Empty;
        SummaryText = "加载中...";
        FeedbackMessage = string.Empty;
    }

    public async Task LoadAsync()
    {
        IReadOnlyList<TagItem> tags = await _repository.GetTagsAsync().ConfigureAwait(false);
        IReadOnlyList<TaskWithTags> items = await _repository.GetTasksAsync(
            triggerType: SelectedTriggerType,
            tagId: SelectedTagId,
            searchQuery: SearchQuery,
            includeArchived: ShowArchived).ConfigureAwait(false);

        var tagOpts = new List<TagFilterOption> { new(null, "全部标签") };
        tagOpts.AddRange(tags.Select(t => new TagFilterOption(t.Id, t.Name)));

        _diagnostics.RunOnUi(() =>
        {
            // Construct DisplayItems (which allocate WinUI SolidColorBrush for tag badges) strictly on the UI thread.
            List<TaskListDisplayItem> display = items.Select(x => new TaskListDisplayItem(x)).ToList();

            bool tagsChanged = TagOptions.Count != tagOpts.Count ||
                !TagOptions.SequenceEqual(tagOpts);
            if (tagsChanged)
            {
                TagOptions.Clear();
                foreach (TagFilterOption opt in tagOpts)
                {
                    TagOptions.Add(opt);
                }
            }

            Tasks.Clear();
            foreach (TaskListDisplayItem item in display)
            {
                Tasks.Add(item);
            }

            IsEmpty = Tasks.Count == 0;
            SummaryText = $"共 {Tasks.Count} 项任务";
        });
    }

    public async Task StartTimerAsync(string taskId, string title)
    {
        await _repository.StartTimerAsync(taskId).ConfigureAwait(false);
        ShowFeedback($"已开始计时：{title}");
        await LoadAsync().ConfigureAwait(false);
    }

    public async Task ToggleArchiveAsync(string taskId, bool archived)
    {
        await _repository.SetTaskArchivedAsync(taskId, !archived).ConfigureAwait(false);
        ShowFeedback(!archived ? "已归档任务。" : "已恢复任务。");
        await LoadAsync().ConfigureAwait(false);
    }

    public async Task DeleteTaskAsync(string taskId, string title)
    {
        await _repository.SoftDeleteTaskAsync(taskId).ConfigureAwait(false);
        ShowFeedback($"已删除：{title}");
        await LoadAsync().ConfigureAwait(false);
    }

    private void ShowFeedback(string message)
    {
        _diagnostics.RunOnUi(() =>
        {
            FeedbackMessage = message;
            IsFeedbackOpen = true;
        });
    }
}
