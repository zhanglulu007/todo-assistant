using System.Collections.ObjectModel;
using CommunityToolkit.Mvvm.ComponentModel;
using Microsoft.UI.Xaml.Controls;
using TodoAssistant.App.Services;
using TodoAssistant.App.Views;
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
    public partial bool HasNoTemplates { get; set; }

    [ObservableProperty]
    public partial string ActiveTimersCountText { get; set; }

    [ObservableProperty]
    public partial string TemplatesCountText { get; set; }

    public TimerViewModel(
        TodoRepository repository,
        AppSettings settings,
        DiagnosticsState diagnostics)
    {
        _repository = repository;
        _settings = settings;
        _diagnostics = diagnostics;
        ActiveTimersCountText = "0";
        TemplatesCountText = "0";
        HasNoTemplates = true;
    }

    public async Task LoadAsync()
    {
        IReadOnlyList<OccurrenceWithTask> active = await _repository.GetActiveTimersAsync().ConfigureAwait(false);
        IReadOnlyList<TaskWithTags> templates = await _repository.GetTimerTemplatesAsync().ConfigureAwait(false);
        var runningTaskIds = active.Select(a => a.Task.Id).ToHashSet(StringComparer.Ordinal);

        _diagnostics.RunOnUi(() =>
        {
            List<ActiveTimerDisplayItem> activeItems = active.Select(x => new ActiveTimerDisplayItem(x)).ToList();
            List<TaskListDisplayItem> templateItems = templates
                .Select(x => new TaskListDisplayItem(x, isRunningTimer: runningTaskIds.Contains(x.Task.Id)))
                .ToList();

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
            HasNoTemplates = Templates.Count == 0;
            ActiveTimersCountText = ActiveTimers.Count.ToString();
            TemplatesCountText = Templates.Count.ToString();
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
        MainWindow.ShowGlobalBanner($"已开始「{title}」，将于 {dueLocal:HH:mm:ss} 提醒。", severity: InfoBarSeverity.Success);
        await LoadAsync().ConfigureAwait(false);
    }

    public async Task QuickStartAdHocTimerAsync(int minutes)
    {
        int clamped = Math.Clamp(minutes, 1, 1440);
        string title = $"{clamped} 分钟快速倒计时";

        // Reuse existing ad-hoc timer template with the same title if present to avoid cluttering template list.
        IReadOnlyList<TaskWithTags> existingTemplates = await _repository.GetTimerTemplatesAsync().ConfigureAwait(false);
        TaskItem? existing = existingTemplates
            .Select(t => t.Task)
            .FirstOrDefault(t => string.Equals(t.Title, title, StringComparison.Ordinal) && t.TimerMinutes == clamped);

        string taskId;
        if (existing is not null)
        {
            taskId = existing.Id;
        }
        else
        {
            var task = new TaskItem
            {
                Title = title,
                TriggerType = TriggerType.Timer,
                TimerMinutes = clamped,
                Timezone = TimeZoneHelper.GetDefaultIanaTimeZoneId(),
                AckMode = AckMode.Confirm,
                NagPolicyJson = new NagPolicy(_settings.DefaultNagIntervalMinutes, _settings.DefaultNagMaxCount, 120).ToJson(),
                CalendarMode = CalendarMode.Off
            };
            TaskItem created = await _repository.CreateTaskAsync(task).ConfigureAwait(false);
            taskId = created.Id;
        }

        Occurrence occ = await _repository.StartTimerAsync(taskId).ConfigureAwait(false);
        DateTimeOffset dueLocal = DateTimeOffset.FromUnixTimeMilliseconds(occ.ScheduledAtMs!.Value).ToLocalTime();
        MainWindow.ShowGlobalBanner($"已启动 {clamped} 分钟倒计时，预计 {dueLocal:HH:mm:ss} 结束。", severity: InfoBarSeverity.Success);
        await LoadAsync().ConfigureAwait(false);
    }

    public async Task CompleteTimerAsync(string occurrenceId, string title)
    {
        await _repository.MarkDoneAsync(occurrenceId).ConfigureAwait(false);
        MainWindow.ShowGlobalBanner($"计时「{title}」已完成。", severity: InfoBarSeverity.Success);
        await LoadAsync().ConfigureAwait(false);
    }

    public async Task ExtendTenMinutesAsync(string occurrenceId)
    {
        await _repository.ExtendOccurrenceMinutesAsync(occurrenceId, 10).ConfigureAwait(false);
        MainWindow.ShowGlobalBanner("倒计时已延长 10 分钟。");
        await LoadAsync().ConfigureAwait(false);
    }

    public async Task CancelTimerAsync(string occurrenceId, string title)
    {
        await _repository.MarkSkippedAsync(occurrenceId).ConfigureAwait(false);
        MainWindow.ShowGlobalBanner($"已取消计时「{title}」。");
        await LoadAsync().ConfigureAwait(false);
    }

    public async Task DeleteTemplateAsync(string taskId, string title)
    {
        await _repository.SoftDeleteTaskAsync(taskId).ConfigureAwait(false);
        MainWindow.ShowGlobalBanner($"已删除计时模板「{title}」。");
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
        MainWindow.ShowGlobalBanner($"已添加模板：{title}（{minutes} 分钟）", severity: InfoBarSeverity.Success);
        await LoadAsync().ConfigureAwait(false);
    }
}
