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
    private long _loadSequence;
    private int _localMutationDepth;

    public bool ShouldSuppressExternalReload => Volatile.Read(ref _localMutationDepth) > 0;
    public event EventHandler? LoadedStateChanged;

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

    public bool IsTemplateRunning(string taskId) =>
        ActiveTimers.Any(a => string.Equals(a.TaskId, taskId, StringComparison.Ordinal));

    public async Task LoadAsync()
    {
        long mySeq = Interlocked.Increment(ref _loadSequence);
        IReadOnlyList<OccurrenceWithTask> active = await _repository.GetActiveTimersAsync().ConfigureAwait(false);
        IReadOnlyList<TaskWithTags> templates = await _repository.GetTimerTemplatesAsync().ConfigureAwait(false);
        var runningTaskIds = active.Select(a => a.Task.Id).ToHashSet(StringComparer.Ordinal);

        _diagnostics.RunOnUi(() =>
        {
            if (mySeq != Volatile.Read(ref _loadSequence))
            {
                return;
            }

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

            LoadedStateChanged?.Invoke(this, EventArgs.Empty);
        });
    }

    public void TickTimers()
    {
        if (ActiveTimers.Count == 0)
        {
            return;
        }

        long nowMs = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
        bool crossedOvertime = false;
        foreach (ActiveTimerDisplayItem item in ActiveTimers)
        {
            bool wasOverdue = item.IsOverdue;
            item.UpdateTick(nowMs);
            if (!wasOverdue && item.IsOverdue)
            {
                crossedOvertime = true;
            }
        }

        if (crossedOvertime)
        {
            _ = LoadAsync();
        }
    }

    public async Task StartTimerAsync(string taskId, string title)
    {
        Interlocked.Increment(ref _localMutationDepth);
        try
        {
            Occurrence occ = await _repository.StartTimerAsync(taskId).ConfigureAwait(false);
            DateTimeOffset dueLocal = DateTimeOffset.FromUnixTimeMilliseconds(occ.ScheduledAtMs!.Value).ToLocalTime();
            MainWindow.ShowGlobalBanner($"已开始「{title}」，将于 {dueLocal:HH:mm:ss} 提醒。", severity: InfoBarSeverity.Success);
            await LoadAsync().ConfigureAwait(false);
        }
        finally
        {
            Interlocked.Decrement(ref _localMutationDepth);
        }
    }

    /// <summary>
    /// F-23 / N-28: Starts a one-off ad-hoc countdown backed by local-only <c>adhoc_timer_tasks</c>.
    /// Never creates permanent templates and never pollutes All Tasks or synced mobile devices.
    /// </summary>
    public async Task QuickStartAdHocTimerAsync(int minutes, string? customTitle = null)
    {
        int clamped = Math.Clamp(minutes, 1, 1440);
        Interlocked.Increment(ref _localMutationDepth);
        try
        {
            var nagPolicy = new NagPolicy(_settings.DefaultNagIntervalMinutes, _settings.DefaultNagMaxCount, 120);
            var (task, occ) = await _repository.StartAdhocTimerAsync(
                minutes: clamped,
                title: customTitle,
                ackMode: AckMode.Confirm,
                nagPolicy: nagPolicy,
                timezone: TimeZoneHelper.GetDefaultIanaTimeZoneId()).ConfigureAwait(false);

            DateTimeOffset dueLocal = DateTimeOffset.FromUnixTimeMilliseconds(occ.ScheduledAtMs!.Value).ToLocalTime();
            MainWindow.ShowGlobalBanner(
                $"已启动临时计时「{task.Title}」（{clamped} 分钟），预计 {dueLocal:HH:mm:ss} 结束。",
                severity: InfoBarSeverity.Success);
            await LoadAsync().ConfigureAwait(false);
        }
        finally
        {
            Interlocked.Decrement(ref _localMutationDepth);
        }
    }

    public async Task CompleteTimerAsync(string occurrenceId, string title)
    {
        Interlocked.Increment(ref _localMutationDepth);
        try
        {
            await _repository.MarkDoneAsync(occurrenceId).ConfigureAwait(false);
            MainWindow.ShowGlobalBanner(
                $"计时「{title}」已完成。",
                severity: InfoBarSeverity.Success,
                actionLabel: "撤销",
                actionCallback: async () =>
                {
                    await _repository.ReopenOccurrenceAsync(occurrenceId).ConfigureAwait(false);
                    await LoadAsync().ConfigureAwait(false);
                });
            await LoadAsync().ConfigureAwait(false);
        }
        finally
        {
            Interlocked.Decrement(ref _localMutationDepth);
        }
    }

    public async Task ExtendTenMinutesAsync(string occurrenceId)
    {
        Interlocked.Increment(ref _localMutationDepth);
        try
        {
            await _repository.ExtendOccurrenceMinutesAsync(occurrenceId, 10).ConfigureAwait(false);
            MainWindow.ShowGlobalBanner("倒计时已延长 10 分钟。");
            await LoadAsync().ConfigureAwait(false);
        }
        finally
        {
            Interlocked.Decrement(ref _localMutationDepth);
        }
    }

    public async Task CancelTimerAsync(string occurrenceId, string title)
    {
        Interlocked.Increment(ref _localMutationDepth);
        try
        {
            await _repository.MarkSkippedAsync(occurrenceId).ConfigureAwait(false);
            MainWindow.ShowGlobalBanner($"已取消计时「{title}」。");
            await LoadAsync().ConfigureAwait(false);
        }
        finally
        {
            Interlocked.Decrement(ref _localMutationDepth);
        }
    }

    public async Task DeleteTemplateAsync(string taskId, string title)
    {
        Interlocked.Increment(ref _localMutationDepth);
        try
        {
            await _repository.SoftDeleteTaskAsync(taskId).ConfigureAwait(false);
            MainWindow.ShowGlobalBanner($"已删除计时模板「{title}」。");
            await LoadAsync().ConfigureAwait(false);
        }
        finally
        {
            Interlocked.Decrement(ref _localMutationDepth);
        }
    }

    public async Task CreateStarterTemplateAsync(string title, int minutes)
    {
        Interlocked.Increment(ref _localMutationDepth);
        try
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
        finally
        {
            Interlocked.Decrement(ref _localMutationDepth);
        }
    }
}
