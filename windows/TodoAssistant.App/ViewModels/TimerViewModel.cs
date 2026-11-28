using System.Collections.ObjectModel;
using CommunityToolkit.Mvvm.ComponentModel;
using TodoAssistant.App.Services;
using TodoAssistant.Core.Data;
using TodoAssistant.Core.Models;
using TodoAssistant.Core.Recurrence;
using TodoAssistant.Core.Settings;

namespace TodoAssistant.App.ViewModels;

public sealed partial class TimerViewModel : ObservableObject
{
    private readonly TodoRepository _repository;
    private readonly AppSettings _settings;
    private readonly DiagnosticsState _diagnostics;

    public ObservableCollection<ActiveTimerDisplayItem> ActiveTimers { get; } = [];
    public ObservableCollection<TaskListDisplayItem> Templates { get; } = [];

    [ObservableProperty]
    public partial bool HasActiveTimers { get; set; }

    [ObservableProperty]
    public partial bool HasTemplates { get; set; }

    [ObservableProperty]
    public partial bool ShowStarterSuggestions { get; set; }

    [ObservableProperty]
    public partial string FeedbackMessage { get; set; }

    [ObservableProperty]
    public partial bool IsFeedbackOpen { get; set; }

    public TimerViewModel(
        TodoRepository repository,
        AppSettings settings,
        DiagnosticsState diagnostics)
    {
        _repository = repository;
        _settings = settings;
        _diagnostics = diagnostics;
        FeedbackMessage = string.Empty;
    }

    public async Task LoadAsync()
    {
        IReadOnlyList<OccurrenceWithTask> active = await _repository.GetActiveTimersAsync().ConfigureAwait(false);
        IReadOnlyList<TaskWithTags> templates = await _repository.GetTimerTemplatesAsync().ConfigureAwait(false);

        _diagnostics.RunOnUi(() =>
        {
            // Construct DisplayItems (which allocate WinUI SolidColorBrush for tag badges) strictly on the UI thread.
            List<ActiveTimerDisplayItem> activeItems = active.Select(x => new ActiveTimerDisplayItem(x)).ToList();
            List<TaskListDisplayItem> templateItems = templates.Select(x => new TaskListDisplayItem(x)).ToList();

            ActiveTimers.Clear();
            foreach (ActiveTimerDisplayItem a in activeItems)
            {
                ActiveTimers.Add(a);
            }

            Templates.Clear();
            foreach (TaskListDisplayItem t in templateItems)
            {
                Templates.Add(t);
            }

            HasActiveTimers = ActiveTimers.Count > 0;
            HasTemplates = Templates.Count > 0;
            ShowStarterSuggestions = Templates.Count == 0;
        });
    }

    public void TickTimers()
    {
        if (ActiveTimers.Count == 0)
        {
            return;
        }

        long nowMs = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
        foreach (ActiveTimerDisplayItem item in ActiveTimers)
        {
            item.UpdateTick(nowMs);
        }
    }

    public async Task StartTimerAsync(string taskId, string title)
    {
        Occurrence occ = await _repository.StartTimerAsync(taskId).ConfigureAwait(false);
        DateTimeOffset dueLocal = DateTimeOffset.FromUnixTimeMilliseconds(occ.ScheduledAtMs!.Value).ToLocalTime();
        ShowFeedback($"已开始「{title}」，将于 {dueLocal:HH:mm:ss} 提醒。");
        await LoadAsync().ConfigureAwait(false);
    }

    public async Task CompleteTimerAsync(string occurrenceId)
    {
        await _repository.MarkDoneAsync(occurrenceId).ConfigureAwait(false);
        ShowFeedback("计时已完成。");
        await LoadAsync().ConfigureAwait(false);
    }

    public async Task SnoozeTenMinutesAsync(string occurrenceId)
    {
        long untilMs = DateTimeOffset.UtcNow.AddMinutes(10).ToUnixTimeMilliseconds();
        await _repository.SnoozeOccurrenceAsync(occurrenceId, untilMs, snoozeMinutes: 10).ConfigureAwait(false);
        ShowFeedback("已延长 10 分钟。");
        await LoadAsync().ConfigureAwait(false);
    }

    public async Task CancelTimerAsync(string occurrenceId)
    {
        await _repository.MarkSkippedAsync(occurrenceId).ConfigureAwait(false);
        ShowFeedback("已取消该计时。");
        await LoadAsync().ConfigureAwait(false);
    }

    public async Task DeleteTemplateAsync(string taskId, string title)
    {
        await _repository.SoftDeleteTaskAsync(taskId).ConfigureAwait(false);
        ShowFeedback($"已删除计时模板：{title}");
        await LoadAsync().ConfigureAwait(false);
    }

    public async Task CreateStarterTemplateAsync(string title, int minutes)
    {
        var task = new TaskItem
        {
            Title = title,
            TriggerType = TriggerType.Timer,
            TimerMinutes = minutes,
            Timezone = TimeZoneHelper.GetDefaultIanaTimeZoneId(),
            AckMode = AckMode.Confirm,
            NagPolicyJson = new NagPolicy(_settings.DefaultNagIntervalMinutes, _settings.DefaultNagMaxCount, 120).ToJson(),
            CalendarMode = CalendarMode.Off
        };

        await _repository.CreateTaskAsync(task).ConfigureAwait(false);
        ShowFeedback($"已添加模板：{title}（{minutes} 分钟）");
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
