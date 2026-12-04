using System.Collections.ObjectModel;
using CommunityToolkit.Mvvm.ComponentModel;
using CommunityToolkit.Mvvm.Input;
using Microsoft.UI.Xaml.Controls;
using TodoAssistant.App.Services;
using TodoAssistant.App.Views;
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
    public ObservableCollection<OccurrenceDisplayItem> InboxItems { get; } = [];
    public ObservableCollection<OccurrenceDisplayItem> TodayCompletedItems { get; } = [];

    [ObservableProperty]
    public partial string TodayDateHeader { get; set; }

    [ObservableProperty]
    public partial string DailyProgressText { get; set; }

    [ObservableProperty]
    public partial bool HasDailyProgress { get; set; }

    [ObservableProperty]
    public partial string QuickAddTitle { get; set; }

    [ObservableProperty]
    public partial bool CanQuickAdd { get; set; }

    [ObservableProperty]
    public partial int QuickAddPresetIndex { get; set; } // 0=1小时后, 1=今晚/明早, 2=明天09:00, 3=收件箱

    [ObservableProperty]
    public partial string TonightPresetLabel { get; set; }

    [ObservableProperty]
    public partial bool HasActiveTimers { get; set; }

    [ObservableProperty]
    public partial bool HasOverdue { get; set; }

    [ObservableProperty]
    public partial bool HasTodayActive { get; set; }

    [ObservableProperty]
    public partial bool HasInbox { get; set; }

    [ObservableProperty]
    public partial bool IsTodayEmpty { get; set; }

    [ObservableProperty]
    public partial bool HasCompleted { get; set; }

    [ObservableProperty]
    public partial string OverdueCountText { get; set; }

    [ObservableProperty]
    public partial string TodayActiveCountText { get; set; }

    [ObservableProperty]
    public partial string InboxCountText { get; set; }

    [ObservableProperty]
    public partial string CompletedHeaderText { get; set; }

    public TodayViewModel(
        TodoRepository repository,
        AppSettings settings,
        DiagnosticsState diagnostics)
    {
        _repository = repository;
        _settings = settings;
        _diagnostics = diagnostics;

        QuickAddTitle = string.Empty;
        DailyProgressText = string.Empty;
        TodayDateHeader = BuildDateSubtitle(DateTimeOffset.Now);
        TonightPresetLabel = ComputeTonightPresetLabel(DateTimeOffset.Now);
        OverdueCountText = "0";
        TodayActiveCountText = "0";
        InboxCountText = "0";
        CompletedHeaderText = "今日已完成";
    }

    partial void OnQuickAddTitleChanged(string value)
    {
        CanQuickAdd = !string.IsNullOrWhiteSpace(value);
    }

    public async Task LoadAsync()
    {
        DateTimeOffset nowLocal = DateTimeOffset.Now;
        TodayViewData data = await _repository.GetTodayViewAsync().ConfigureAwait(false);

        _diagnostics.RunOnUi(() =>
        {
            List<ActiveTimerDisplayItem> timers = data.ActiveTimers.Select(x => new ActiveTimerDisplayItem(x)).ToList();
            List<OccurrenceDisplayItem> overdue = data.Overdue.Select(x => new OccurrenceDisplayItem(x, isOverdue: true)).ToList();
            List<OccurrenceDisplayItem> active = data.TodayActive.Select(x => new OccurrenceDisplayItem(x, isOverdue: false)).ToList();
            List<OccurrenceDisplayItem> inbox = data.InboxPending.Select(x => new OccurrenceDisplayItem(x, isOverdue: false)).ToList();
            List<OccurrenceDisplayItem> completed = data.TodayCompleted.Select(x => new OccurrenceDisplayItem(x, isOverdue: false)).ToList();

            TodayDateHeader = BuildDateSubtitle(nowLocal);
            TonightPresetLabel = ComputeTonightPresetLabel(nowLocal);

            ReplaceCollection(ActiveTimers, timers);
            ReplaceCollection(OverdueItems, overdue);
            ReplaceCollection(TodayActiveItems, active);
            ReplaceCollection(InboxItems, inbox);
            ReplaceCollection(TodayCompletedItems, completed);

            HasActiveTimers = ActiveTimers.Count > 0;
            HasOverdue = OverdueItems.Count > 0;
            HasTodayActive = TodayActiveItems.Count > 0;
            HasInbox = InboxItems.Count > 0;
            IsTodayEmpty = !HasActiveTimers && !HasOverdue && !HasTodayActive && !HasInbox;
            HasCompleted = TodayCompletedItems.Count > 0;

            int doneCount = TodayCompletedItems.Count(x => x.IsDone);
            int totalToday = TodayActiveItems.Count + OverdueItems.Count + doneCount;
            HasDailyProgress = totalToday > 0;
            DailyProgressText = $"已完成 {doneCount} / {totalToday}";

            OverdueCountText = OverdueItems.Count.ToString();
            TodayActiveCountText = TodayActiveItems.Count.ToString();
            InboxCountText = InboxItems.Count.ToString();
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
        bool crossedOvertime = false;
        foreach (ActiveTimerDisplayItem timer in ActiveTimers)
        {
            bool wasOverdue = timer.IsOverdue;
            timer.UpdateTick(nowMs);
            if (!wasOverdue && timer.IsOverdue)
            {
                crossedOvertime = true;
            }
        }
        if (crossedOvertime)
        {
            _ = LoadAsync();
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
            case 0:
                dueMs = nowMs + 60 * 60_000L;
                break;
            case 1:
                dueMs = ReminderStateMachine.ComputeSnoozeTonightMs(nowMs, tzId);
                break;
            case 2:
                dueMs = TimeZoneHelper.LocalDateTimeToUtcMs(localToday.AddDays(1), 9 * 60, tz);
                break;
            default:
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
            CalendarMode = trigger == TriggerType.Inbox
                ? CalendarMode.Off
                : EnumWireExtensions.ParseCalendarMode(_settings.DefaultCalendarMode),
            NagPolicyJson = new NagPolicy(_settings.DefaultNagIntervalMinutes, _settings.DefaultNagMaxCount, 120).ToJson()
        };

        await _repository.CreateTaskAsync(task, nowMs: nowMs).ConfigureAwait(false);
        _diagnostics.RunOnUi(() => QuickAddTitle = string.Empty);

        MainWindow.ShowGlobalBanner(
            trigger == TriggerType.Inbox ? $"已添加到收件箱：{title}" : $"已创建待办：{title}",
            severity: InfoBarSeverity.Success);
        await LoadAsync().ConfigureAwait(false);
    }

    public async Task MarkDoneAsync(string occurrenceId, string title)
    {
        OccurrenceActionResult res = await _repository.MarkDoneAsync(occurrenceId).ConfigureAwait(false);
        string msg = res.NextIntervalOccurrence?.ScheduledAtMs is long nextMs
            ? $"已完成「{title}」，下次间隔提醒：{DateTimeOffset.FromUnixTimeMilliseconds(nextMs).ToLocalTime():M月d日 HH:mm}"
            : $"已完成「{title}」";

        MainWindow.ShowGlobalBanner(
            msg,
            severity: InfoBarSeverity.Success,
            actionLabel: "撤销",
            actionCallback: () => ReopenAsync(occurrenceId));

        await LoadAsync().ConfigureAwait(false);
    }

    public async Task MarkSkippedAsync(string occurrenceId, string title)
    {
        OccurrenceActionResult res = await _repository.MarkSkippedAsync(occurrenceId).ConfigureAwait(false);
        string msg = res.NextIntervalOccurrence?.ScheduledAtMs is long nextMs
            ? $"已跳过「{title}」，下次提醒：{DateTimeOffset.FromUnixTimeMilliseconds(nextMs).ToLocalTime():M月d日 HH:mm}"
            : $"已跳过「{title}」";

        MainWindow.ShowGlobalBanner(
            msg,
            severity: InfoBarSeverity.Informational,
            actionLabel: "撤销",
            actionCallback: () => ReopenAsync(occurrenceId));

        await LoadAsync().ConfigureAwait(false);
    }

    public async Task SnoozeMinutesAsync(string occurrenceId, int minutes)
    {
        long untilMs = DateTimeOffset.UtcNow.AddMinutes(minutes).ToUnixTimeMilliseconds();
        await _repository.SnoozeOccurrenceAsync(occurrenceId, untilMs, snoozeMinutes: minutes).ConfigureAwait(false);
        string label = minutes >= 60 && minutes % 60 == 0 ? $"{minutes / 60} 小时" : $"{minutes} 分钟";
        MainWindow.ShowGlobalBanner($"已推迟 {label}。");
        await LoadAsync().ConfigureAwait(false);
    }

    public async Task ExtendTimerTenMinutesAsync(string occurrenceId)
    {
        await _repository.ExtendOccurrenceMinutesAsync(occurrenceId, 10).ConfigureAwait(false);
        MainWindow.ShowGlobalBanner("倒计时已延长 10 分钟。");
        await LoadAsync().ConfigureAwait(false);
    }

    public async Task SnoozeTonightAsync(string occurrenceId)
    {
        long nowMs = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
        string tz = TimeZoneHelper.GetDefaultIanaTimeZoneId();
        long untilMs = ReminderStateMachine.ComputeSnoozeTonightMs(nowMs, tz);
        await _repository.SnoozeOccurrenceAsync(occurrenceId, untilMs).ConfigureAwait(false);
        DateTimeOffset local = DateTimeOffset.FromUnixTimeMilliseconds(untilMs).ToLocalTime();
        MainWindow.ShowGlobalBanner($"已推迟至 {local:M月d日 HH:mm}。");
        await LoadAsync().ConfigureAwait(false);
    }

    public async Task SnoozeTomorrowMorningAsync(string occurrenceId)
    {
        long nowMs = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
        string tzId = TimeZoneHelper.GetDefaultIanaTimeZoneId();
        TimeZoneInfo tz = TimeZoneHelper.ResolveTimeZone(tzId);
        DateOnly localToday = DateOnly.FromDateTime(TimeZoneHelper.UtcMsToZoned(nowMs, tz).DateTime);
        long untilMs = TimeZoneHelper.LocalDateTimeToUtcMs(localToday.AddDays(1), 9 * 60, tz);
        await _repository.SnoozeOccurrenceAsync(occurrenceId, untilMs).ConfigureAwait(false);
        MainWindow.ShowGlobalBanner("已推迟至明早 09:00。");
        await LoadAsync().ConfigureAwait(false);
    }

    public async Task ReopenAsync(string occurrenceId)
    {
        await _repository.ReopenOccurrenceAsync(occurrenceId).ConfigureAwait(false);
        MainWindow.ShowGlobalBanner("已恢复为待办状态。");
        await LoadAsync().ConfigureAwait(false);
    }

    public async Task DeleteTaskAsync(string taskId, string title)
    {
        await _repository.SoftDeleteTaskAsync(taskId).ConfigureAwait(false);
        MainWindow.ShowGlobalBanner($"已删除「{title}」。");
        await LoadAsync().ConfigureAwait(false);
    }

    public async Task ToggleSubtaskAsync(string taskId, string subtaskId)
    {
        await _repository.ToggleSubtaskAsync(taskId, subtaskId).ConfigureAwait(false);
        await LoadAsync().ConfigureAwait(false);
    }

    public static string ComputeTonightPresetLabel(DateTimeOffset nowLocal) =>
        nowLocal.TimeOfDay < new TimeSpan(19, 30, 0) ? "今晚 20:00" : "明早 09:00";

    private static string BuildDateSubtitle(DateTimeOffset nowLocal)
    {
        DateOnly today = DateOnly.FromDateTime(nowLocal.DateTime);
        string baseDate = $"{nowLocal:yyyy年M月d日} · {GetChineseDayOfWeek(nowLocal.DayOfWeek)}";
        string lunar = HolidayCalendar.Default.FormatLunarAndDayTag(today);
        return string.IsNullOrWhiteSpace(lunar) ? baseDate : $"{baseDate} · {lunar}";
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
