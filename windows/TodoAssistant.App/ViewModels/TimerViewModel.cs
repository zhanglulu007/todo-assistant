using System.Collections.ObjectModel;
using CommunityToolkit.Mvvm.ComponentModel;
using Microsoft.UI.Xaml.Controls;
using TodoAssistant.App.Services;
using TodoAssistant.App.Views;
using TodoAssistant.Core.Data;
using TodoAssistant.Core.Models;
using TodoAssistant.Core.Recurrence;
using TodoAssistant.Core.Settings;
using TodoAssistant.Core.Undo;
using TodoAssistant.Presentation;

namespace TodoAssistant.App.ViewModels;

public sealed record StarterTemplateSpec(string Title, int Minutes, string DisplayLabel);

public sealed partial class TimerViewModel : ObservableObject
{
    private static readonly StarterTemplateSpec[] AllStarters =
    [
        new("番茄专注", 25, "番茄专注 · 25 分钟"),
        new("午间小憩", 15, "午间小憩 · 15 分钟"),
        new("泡茶", 5, "泡茶 · 5 分钟"),
        new("敷面膜", 20, "敷面膜 · 20 分钟"),
        new("拉伸放松", 10, "拉伸放松 · 10 分钟")
    ];

    private readonly TodoRepository _repository;
    private readonly AppSettings _settings;
    private readonly DiagnosticsState _diagnostics;
    private long _loadSequence;
    private int _localMutationDepth;

    public bool ShouldSuppressExternalReload => Volatile.Read(ref _localMutationDepth) > 0;
    public event EventHandler? LoadedStateChanged;

    public ObservableCollection<ActiveTimerDisplayItem> ActiveTimers { get; } = [];
    public ObservableCollection<TaskListDisplayItem> Templates { get; } = [];
    public ObservableCollection<StarterTemplateSpec> AvailableStarters { get; } = [];

    [ObservableProperty]
    public partial bool HasActiveTimers { get; set; }

    [ObservableProperty]
    public partial bool HasTemplates { get; set; }

    [ObservableProperty]
    public partial bool HasNoTemplates { get; set; }

    [ObservableProperty]
    public partial bool HasAvailableStarters { get; set; }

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
        IReadOnlyList<TimerTemplateWithMeta> templates = await _repository.GetTimerTemplatesWithMetaAsync().ConfigureAwait(false);

        _diagnostics.RunOnUi(() =>
        {
            if (mySeq != Volatile.Read(ref _loadSequence))
            {
                return;
            }

            List<ActiveTimerDisplayItem> activeItems = active.Select(x => new ActiveTimerDisplayItem(x)).ToList();
            var runningByTask = activeItems
                .GroupBy(a => a.TaskId, StringComparer.Ordinal)
                .ToDictionary(g => g.Key, g => g.First().RemainingText, StringComparer.Ordinal);

            List<TaskListDisplayItem> templateItems = templates
                .Select(m =>
                {
                    bool running = runningByTask.TryGetValue(m.Template.Task.Id, out string? rem);
                    return new TaskListDisplayItem(
                        m.Template,
                        isRunningTimer: running,
                        runningRemainingText: rem,
                        emoji: m.EffectiveEmoji,
                        explicitEmoji: m.ExplicitEmoji,
                        sortOrder: m.SortOrder);
                })
                .ToList();

            // N-27: Automatically hide starter template chips whose title already exists in Templates.
            var existingTitles = templates
                .Select(t => t.Template.Task.Title.Trim())
                .ToHashSet(StringComparer.OrdinalIgnoreCase);
            List<StarterTemplateSpec> remainingStarters = AllStarters
                .Where(s => !existingTitles.Contains(s.Title))
                .ToList();

            ActiveTimers.Clear();
            foreach (ActiveTimerDisplayItem a in activeItems) ActiveTimers.Add(a);

            Templates.Clear();
            foreach (TaskListDisplayItem t in templateItems) Templates.Add(t);

            AvailableStarters.Clear();
            foreach (StarterTemplateSpec s in remainingStarters) AvailableStarters.Add(s);

            HasActiveTimers = ActiveTimers.Count > 0;
            HasTemplates = Templates.Count > 0;
            HasNoTemplates = Templates.Count == 0;
            HasAvailableStarters = AvailableStarters.Count > 0;
            ActiveTimersCountText = ActiveTimers.Count.ToString();
            TemplatesCountText = Templates.Count.ToString();

            LoadedStateChanged?.Invoke(this, EventArgs.Empty);
        });
    }

    public void TickTimers()
    {
        if (ActiveTimers.Count == 0) return;

        long nowMs = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
        bool crossedOvertime = false;
        var remainingByTask = new Dictionary<string, string>(StringComparer.Ordinal);
        foreach (ActiveTimerDisplayItem item in ActiveTimers)
        {
            bool wasOverdue = item.IsOverdue;
            item.UpdateTick(nowMs);
            remainingByTask.TryAdd(item.TaskId, item.RemainingText);
            if (!wasOverdue && item.IsOverdue)
            {
                crossedOvertime = true;
            }
        }

        foreach (TaskListDisplayItem tpl in Templates)
        {
            if (remainingByTask.TryGetValue(tpl.TaskId, out string? rem))
            {
                tpl.UpdateRunningRemaining(true, rem);
            }
            else if (tpl.IsRunningTimer)
            {
                tpl.UpdateRunningRemaining(false, null);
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
            long dueMs = occ.ScheduledAtMs ?? DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
            MainWindow.ShowGlobalBanner(
                ActionCopyCatalog.FormatTimerStarted(title, dueMs),
                severity: InfoBarSeverity.Success);
            await LoadAsync().ConfigureAwait(false);
        }
        finally
        {
            Interlocked.Decrement(ref _localMutationDepth);
        }
    }

    /// <summary>
    /// F-23 / F-30: Starts an ad-hoc countdown backed by local-only adhoc_timer_tasks using TimerDefaultAckMode.
    /// </summary>
    public async Task QuickStartAdHocTimerAsync(int minutes, string? customTitle = null)
    {
        int clamped = Math.Clamp(minutes, 1, 1440);
        Interlocked.Increment(ref _localMutationDepth);
        try
        {
            AckMode timerAck = EnumWireExtensions.ParseAckMode(_settings.TimerDefaultAckMode);
            var nagPolicy = new NagPolicy(_settings.DefaultNagIntervalMinutes, _settings.DefaultNagMaxCount, 120);
            var (task, occ) = await _repository.StartAdhocTimerAsync(
                minutes: clamped,
                title: string.IsNullOrWhiteSpace(customTitle) ? null : customTitle.Trim(),
                ackMode: timerAck,
                nagPolicy: nagPolicy,
                timezone: TimeZoneHelper.GetDefaultIanaTimeZoneId()).ConfigureAwait(false);

            long dueMs = occ.ScheduledAtMs ?? DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
            MainWindow.ShowGlobalBanner(
                ActionCopyCatalog.FormatTimerStarted(task.Title, dueMs),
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
            OccurrenceActionResult res = await _repository.MarkDoneAsync(occurrenceId).ConfigureAwait(false);
            MainWindow.ShowUndoBanner(ActionCopyCatalog.FormatCompleted(title), res.UndoToken);
            await LoadAsync().ConfigureAwait(false);
        }
        finally
        {
            Interlocked.Decrement(ref _localMutationDepth);
        }
    }

    public async Task ExtendMinutesAsync(string occurrenceId, int minutes)
    {
        Interlocked.Increment(ref _localMutationDepth);
        try
        {
            (_, OccurrenceUndoToken? undoToken) = await _repository.ExtendOccurrenceMinutesWithUndoAsync(occurrenceId, minutes).ConfigureAwait(false);
            MainWindow.ShowUndoBanner(ActionCopyCatalog.FormatExtendedTimer(minutes), undoToken);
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
            OccurrenceActionResult res = await _repository.MarkSkippedAsync(occurrenceId).ConfigureAwait(false);
            MainWindow.ShowUndoBanner(ActionCopyCatalog.FormatTimerCancelled(title), res.UndoToken);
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
            TaskDeleteUndoToken? undoToken = await _repository.SoftDeleteTaskWithUndoAsync(taskId).ConfigureAwait(false);
            MainWindow.ShowUndoBanner(ActionCopyCatalog.FormatDeleted(title), undoToken);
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
            AckMode timerAck = EnumWireExtensions.ParseAckMode(_settings.TimerDefaultAckMode);
            var task = new TaskItem
            {
                Title = title,
                TriggerType = TriggerType.Timer,
                TimerMinutes = minutes,
                Timezone = TimeZoneHelper.GetDefaultIanaTimeZoneId(),
                AckMode = timerAck,
                NagPolicyJson = new NagPolicy(_settings.DefaultNagIntervalMinutes, _settings.DefaultNagMaxCount, 120).ToJson(),
                CalendarMode = CalendarMode.Off
            };

            await _repository.CreateTaskAsync(task).ConfigureAwait(false);
            MainWindow.ShowGlobalBanner(
                ActionCopyCatalog.FormatSaved(title, TriggerType.Timer, isEdit: false),
                severity: InfoBarSeverity.Success);
            await LoadAsync().ConfigureAwait(false);
        }
        finally
        {
            Interlocked.Decrement(ref _localMutationDepth);
        }
    }

    public async Task SetTemplateEmojiAsync(string taskId, string? emoji)
    {
        await _repository.SetTimerTemplateMetaAsync(taskId, emoji).ConfigureAwait(false);
        await LoadAsync().ConfigureAwait(false);
    }

    public async Task DuplicateTemplateAsync(string sourceTaskId)
    {
        Interlocked.Increment(ref _localMutationDepth);
        try
        {
            TaskItem? created = await _repository.DuplicateTimerTemplateAsync(sourceTaskId).ConfigureAwait(false);
            if (created is not null)
            {
                MainWindow.ShowGlobalBanner($"已复制模板「{created.Title}」", severity: InfoBarSeverity.Success);
            }

            await LoadAsync().ConfigureAwait(false);
        }
        finally
        {
            Interlocked.Decrement(ref _localMutationDepth);
        }
    }

    public async Task MoveTemplateAsync(string taskId, int delta)
    {
        List<string> ids = Templates.Select(t => t.TaskId).ToList();
        int idx = ids.IndexOf(taskId);
        int targetIdx = idx + delta;
        if (idx < 0 || targetIdx < 0 || targetIdx >= ids.Count) return;

        (ids[idx], ids[targetIdx]) = (ids[targetIdx], ids[idx]);
        await _repository.ReorderTimerTemplatesAsync(ids).ConfigureAwait(false);
        await LoadAsync().ConfigureAwait(false);
    }

    public async Task AddAllRemainingStartersAsync()
    {
        List<StarterTemplateSpec> toAdd = AvailableStarters.ToList();
        if (toAdd.Count == 0) return;

        Interlocked.Increment(ref _localMutationDepth);
        try
        {
            AckMode timerAck = EnumWireExtensions.ParseAckMode(_settings.TimerDefaultAckMode);
            string tzId = TimeZoneHelper.GetDefaultIanaTimeZoneId();
            string nagJson = new NagPolicy(_settings.DefaultNagIntervalMinutes, _settings.DefaultNagMaxCount, 120).ToJson();

            foreach (StarterTemplateSpec spec in toAdd)
            {
                await _repository.CreateTaskAsync(new TaskItem
                {
                    Title = spec.Title,
                    TriggerType = TriggerType.Timer,
                    TimerMinutes = spec.Minutes,
                    Timezone = tzId,
                    AckMode = timerAck,
                    NagPolicyJson = nagJson,
                    CalendarMode = CalendarMode.Off
                }).ConfigureAwait(false);
            }

            MainWindow.ShowGlobalBanner($"已添加 {toAdd.Count} 个常用计时模板", severity: InfoBarSeverity.Success);
            await LoadAsync().ConfigureAwait(false);
        }
        finally
        {
            Interlocked.Decrement(ref _localMutationDepth);
        }
    }
}
