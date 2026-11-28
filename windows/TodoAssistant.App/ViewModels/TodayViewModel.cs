using System.Collections.ObjectModel;
using CommunityToolkit.Mvvm.ComponentModel;
using CommunityToolkit.Mvvm.Input;
using TodoAssistant.App.Services;
using TodoAssistant.Core.Data;
using TodoAssistant.Core.Models;
using TodoAssistant.Core.Recurrence;
using TodoAssistant.Core.Settings;

namespace TodoAssistant.App.ViewModels;

public sealed partial class TodayViewModel : ObservableObject
{
    private readonly TodoRepository _repository;
    private readonly AppSettings _settings;
    private readonly DiagnosticsState _diagnostics;

    public ObservableCollection<ActiveTimerDisplayItem> ActiveTimers { get; } = [];
    public ObservableCollection<OccurrenceDisplayItem> OverdueItems { get; } = [];
    public ObservableCollection<OccurrenceDisplayItem> TodayActiveItems { get; } = [];
    public ObservableCollection<OccurrenceDisplayItem> TodayCompletedItems { get; } = [];

    [ObservableProperty]
    public partial string TodayDateHeader { get; set; }

    [ObservableProperty]
    public partial string QuickAddTitle { get; set; }

    [ObservableProperty]
    public partial int QuickAddPresetIndex { get; set; } // 0=1小时后, 1=今晚/明早, 2=明天09:00, 3=收件箱

    [ObservableProperty]
    public partial bool HasActiveTimers { get; set; }

    [ObservableProperty]
    public partial bool HasOverdue { get; set; }

    [ObservableProperty]
    public partial bool HasTodayActive { get; set; }

    [ObservableProperty]
    public partial bool IsTodayEmpty { get; set; }

    [ObservableProperty]
    public partial bool HasCompleted { get; set; }

    [ObservableProperty]
    public partial string OverdueHeaderText { get; set; }

    [ObservableProperty]
    public partial string TodayActiveHeaderText { get; set; }

    [ObservableProperty]
    public partial string CompletedHeaderText { get; set; }

    [ObservableProperty]
    public partial string FeedbackMessage { get; set; }

    [ObservableProperty]
    public partial bool IsFeedbackOpen { get; set; }

    public TodayViewModel(
        TodoRepository repository,
        AppSettings settings,
        DiagnosticsState diagnostics)
    {
        _repository = repository;
        _settings = settings;
        _diagnostics = diagnostics;

        DateTimeOffset nowLocal = DateTimeOffset.Now;
        TodayDateHeader = $"{nowLocal:yyyy年M月d日} · {GetChineseDayOfWeek(nowLocal.DayOfWeek)}";
        QuickAddTitle = string.Empty;
        OverdueHeaderText = "已过期 / 错过";
        TodayActiveHeaderText = "今日待办";
        CompletedHeaderText = "今日已完成";
        FeedbackMessage = string.Empty;
    }

    public async Task LoadAsync()
    {
        DateTimeOffset nowLocal = DateTimeOffset.Now;
        TodayViewData data = await _repository.GetTodayViewAsync().ConfigureAwait(false);

        _diagnostics.RunOnUi(() =>
        {
            // Construct DisplayItems (which allocate WinUI SolidColorBrush for tag badges) strictly on the UI thread.
            List<ActiveTimerDisplayItem> timers = data.ActiveTimers.Select(x => new ActiveTimerDisplayItem(x)).ToList();
            List<OccurrenceDisplayItem> overdue = data.Overdue.Select(x => new OccurrenceDisplayItem(x)).ToList();
            List<OccurrenceDisplayItem> active = data.TodayActive.Select(x => new OccurrenceDisplayItem(x)).ToList();
            List<OccurrenceDisplayItem> completed = data.TodayCompleted.Select(x => new OccurrenceDisplayItem(x)).ToList();

            TodayDateHeader = $"{nowLocal:yyyy年M月d日} · {GetChineseDayOfWeek(nowLocal.DayOfWeek)}";

            ReplaceCollection(ActiveTimers, timers);
            ReplaceCollection(OverdueItems, overdue);
            ReplaceCollection(TodayActiveItems, active);
            ReplaceCollection(TodayCompletedItems, completed);

            HasActiveTimers = ActiveTimers.Count > 0;
            HasOverdue = OverdueItems.Count > 0;
            HasTodayActive = TodayActiveItems.Count > 0;
            IsTodayEmpty = !HasActiveTimers && !HasOverdue && !HasTodayActive;
            HasCompleted = TodayCompletedItems.Count > 0;

            OverdueHeaderText = $"已过期 / 错过 ({OverdueItems.Count})";
            TodayActiveHeaderText = $"今日待办 ({TodayActiveItems.Count})";
            CompletedHeaderText = $"今日已完成 ({TodayCompletedItems.Count})";
        });
    }

    public void TickTimers()
    {
        if (ActiveTimers.Count == 0)
        {
            return;
        }

        long nowMs = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
        foreach (ActiveTimerDisplayItem timer in ActiveTimers)
        {
            timer.UpdateTick(nowMs);
        }
    }

    [RelayCommand]
    public async Task QuickAddAsync()
    {
        string title = QuickAddTitle?.Trim() ?? string.Empty;
        if (string.IsNullOrEmpty(title))
        {
            return;
        }

        string tzId = TimeZoneHelper.GetDefaultIanaTimeZoneId();
        long nowMs = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
        TimeZoneInfo tz = TimeZoneHelper.ResolveTimeZone(tzId);
        DateOnly localToday = DateOnly.FromDateTime(TimeZoneHelper.UtcMsToZoned(nowMs, tz).DateTime);

        TriggerType trigger = TriggerType.Once;
        long? dueMs = null;
        switch (QuickAddPresetIndex)
        {
            case 0: // 1小时后
                dueMs = nowMs + 60 * 60_000L;
                break;
            case 1: // 今晚20:00 (or 明天09:00 after 19:30)
                dueMs = ReminderStateMachine.ComputeSnoozeTonightMs(nowMs, tzId);
                break;
            case 2: // 明天09:00
                dueMs = TimeZoneHelper.LocalDateTimeToUtcMs(localToday.AddDays(1), 9 * 60, tz);
                break;
            default: // 收件箱
                trigger = TriggerType.Inbox;
                break;
        }

        var task = new TaskItem
        {
            Title = title,
            TriggerType = trigger,
            DueAtMs = dueMs,
            Timezone = tzId,
            AckMode = EnumWireExtensions.ParseAckMode(_settings.DefaultAckMode),
            CalendarMode = EnumWireExtensions.ParseCalendarMode(_settings.DefaultCalendarMode),
            NagPolicyJson = new NagPolicy(_settings.DefaultNagIntervalMinutes, _settings.DefaultNagMaxCount, 120).ToJson()
        };

        await _repository.CreateTaskAsync(task, nowMs: nowMs).ConfigureAwait(false);
        _diagnostics.RunOnUi(() =>
        {
            QuickAddTitle = string.Empty;
            FeedbackMessage = trigger == TriggerType.Inbox
                ? $"已添加到收件箱：{title}"
                : $"已创建待办：{title}";
            IsFeedbackOpen = true;
        });
        await LoadAsync().ConfigureAwait(false);
    }

    public async Task MarkDoneAsync(string occurrenceId)
    {
        OccurrenceActionResult res = await _repository.MarkDoneAsync(occurrenceId).ConfigureAwait(false);
        if (res.NextIntervalOccurrence?.ScheduledAtMs is long nextMs)
        {
            DateTimeOffset nextLocal = DateTimeOffset.FromUnixTimeMilliseconds(nextMs).ToLocalTime();
            ShowFeedback($"已完成，已自动安排下次间隔提醒：{nextLocal:yyyy-MM-dd HH:mm}");
        }

        await LoadAsync().ConfigureAwait(false);
    }

    public async Task MarkSkippedAsync(string occurrenceId)
    {
        OccurrenceActionResult res = await _repository.MarkSkippedAsync(occurrenceId).ConfigureAwait(false);
        if (res.NextIntervalOccurrence?.ScheduledAtMs is long nextMs)
        {
            DateTimeOffset nextLocal = DateTimeOffset.FromUnixTimeMilliseconds(nextMs).ToLocalTime();
            ShowFeedback($"已跳过，已自动安排下次间隔提醒：{nextLocal:yyyy-MM-dd HH:mm}");
        }

        await LoadAsync().ConfigureAwait(false);
    }

    public async Task SnoozeMinutesAsync(string occurrenceId, int minutes)
    {
        long untilMs = DateTimeOffset.UtcNow.AddMinutes(minutes).ToUnixTimeMilliseconds();
        await _repository.SnoozeOccurrenceAsync(occurrenceId, untilMs, snoozeMinutes: minutes).ConfigureAwait(false);
        ShowFeedback($"已推迟 {minutes} 分钟。");
        await LoadAsync().ConfigureAwait(false);
    }

    public async Task SnoozeTonightAsync(string occurrenceId)
    {
        long nowMs = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
        string tz = TimeZoneHelper.GetDefaultIanaTimeZoneId();
        long untilMs = ReminderStateMachine.ComputeSnoozeTonightMs(nowMs, tz);
        await _repository.SnoozeOccurrenceAsync(occurrenceId, untilMs).ConfigureAwait(false);
        DateTimeOffset local = DateTimeOffset.FromUnixTimeMilliseconds(untilMs).ToLocalTime();
        ShowFeedback($"已推迟至 {local:MM-dd HH:mm}。");
        await LoadAsync().ConfigureAwait(false);
    }

    public async Task ReopenAsync(string occurrenceId)
    {
        await _repository.ReopenOccurrenceAsync(occurrenceId).ConfigureAwait(false);
        ShowFeedback("已撤销完成状态，恢复为待办。");
        await LoadAsync().ConfigureAwait(false);
    }

    public async Task ToggleSubtaskAsync(string taskId, string subtaskId)
    {
        await _repository.ToggleSubtaskAsync(taskId, subtaskId).ConfigureAwait(false);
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

    private static void ReplaceCollection<T>(ObservableCollection<T> target, IList<T> items)
    {
        target.Clear();
        foreach (T item in items)
        {
            target.Add(item);
        }
    }

    private static string GetChineseDayOfWeek(DayOfWeek dow) => dow switch
    {
        DayOfWeek.Sunday => "星期日",
        DayOfWeek.Monday => "星期一",
        DayOfWeek.Tuesday => "星期二",
        DayOfWeek.Wednesday => "星期三",
        DayOfWeek.Thursday => "星期四",
        DayOfWeek.Friday => "星期五",
        DayOfWeek.Saturday => "星期六",
        _ => string.Empty
    };
}
