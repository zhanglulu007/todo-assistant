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
    private long _loadSequence;
    private int _localMutationDepth;
    private bool _isAdding;

    public bool ShouldSuppressExternalReload => Volatile.Read(ref _localMutationDepth) > 0;

    public event EventHandler? LoadedStateChanged;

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
    public partial string TomorrowPresetLabel { get; set; }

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
        TomorrowPresetLabel = ComputeTomorrowPresetLabel(DateTimeOffset.Now);
        OverdueCountText = "0";
        TodayActiveCountText = "0";
        InboxCountText = "0";
        CompletedHeaderText = "今日已完成";
    }

    partial void OnQuickAddTitleChanged(string value)
    {
        CanQuickAdd = !_isAdding && !string.IsNullOrWhiteSpace(value);
    }

    public async Task LoadAsync()
    {
        long mySeq = Interlocked.Increment(ref _loadSequence);
        DateTimeOffset nowLocal = DateTimeOffset.Now;
        TodayViewData data = await _repository.GetTodayViewAsync().ConfigureAwait(false);

        _diagnostics.RunOnUi(() =>
        {
            if (mySeq != Volatile.Read(ref _loadSequence))
            {
                return;
            }

            List<ActiveTimerDisplayItem> timers = data.ActiveTimers.Select(x => new ActiveTimerDisplayItem(x)).ToList();
            List<OccurrenceDisplayItem> overdue = data.Overdue.Select(x => new OccurrenceDisplayItem(x, isOverdue: true)).ToList();
            List<OccurrenceDisplayItem> active = data.TodayActive.Select(x => new OccurrenceDisplayItem(x, isOverdue: false)).ToList();
            List<OccurrenceDisplayItem> inbox = data.InboxPending.Select(x => new OccurrenceDisplayItem(x, isOverdue: false)).ToList();
            List<OccurrenceDisplayItem> completed = data.TodayCompleted.Select(x => new OccurrenceDisplayItem(x, isOverdue: false)).ToList();

            TodayDateHeader = BuildDateSubtitle(nowLocal);
            TonightPresetLabel = ComputeTonightPresetLabel(nowLocal);
            TomorrowPresetLabel = ComputeTomorrowPresetLabel(nowLocal);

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

            LoadedStateChanged?.Invoke(this, EventArgs.Empty);
        });
    }

    public void RefreshTimeLabels()
    {
        DateTimeOffset nowLocal = DateTimeOffset.Now;
        _diagnostics.RunOnUi(() =>
        {
            TodayDateHeader = BuildDateSubtitle(nowLocal);
            TonightPresetLabel = ComputeTonightPresetLabel(nowLocal);
            TomorrowPresetLabel = ComputeTomorrowPresetLabel(nowLocal);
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
        // N-25: Guard against rapid double-Enter creating duplicate tasks; clear input before DB write and restore on error.
        if (_isAdding)
        {
            return;
        }

        string title = QuickAddTitle?.Trim() ?? string.Empty;
        if (string.IsNullOrEmpty(title))
        {
            return;
        }

        _isAdding = true;
        _diagnostics.RunOnUi(() =>
        {
            QuickAddTitle = string.Empty;
            CanQuickAdd = false;
        });

        Interlocked.Increment(ref _localMutationDepth);
        try
        {
            string tzId = TimeZoneHelper.GetDefaultIanaTimeZoneId();
            long nowMs = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();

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
                    // N-21: Before 05:00 resolves to today 09:00; >= 05:00 resolves to tomorrow 09:00.
                    dueMs = ReminderStateMachine.ComputeSnoozeTomorrowMorningMs(nowMs, tzId);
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

            MainWindow.ShowGlobalBanner(
                trigger == TriggerType.Inbox ? $"已添加到收件箱：{title}" : $"已创建待办：{title}",
                severity: InfoBarSeverity.Success);
            await LoadAsync().ConfigureAwait(false);
        }
        catch (Exception ex)
        {
            App.WriteCrashLog("TodayViewModel.QuickAdd", ex);
            _diagnostics.RunOnUi(() =>
            {
                if (string.IsNullOrWhiteSpace(QuickAddTitle))
                {
                    QuickAddTitle = title;
                }
            });
            MainWindow.ShowGlobalBanner("创建待办失败，请稍后重试。", severity: InfoBarSeverity.Error);
        }
        finally
        {
            Interlocked.Decrement(ref _localMutationDepth);
            _isAdding = false;
            _diagnostics.RunOnUi(() => CanQuickAdd = !string.IsNullOrWhiteSpace(QuickAddTitle));
        }
    }

    public async Task MarkDoneAsync(string occurrenceId, string title)
    {
        Interlocked.Increment(ref _localMutationDepth);
        try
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
        finally
        {
            Interlocked.Decrement(ref _localMutationDepth);
        }
    }

    public async Task MarkSkippedAsync(string occurrenceId, string title)
    {
        Interlocked.Increment(ref _localMutationDepth);
        try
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
        finally
        {
            Interlocked.Decrement(ref _localMutationDepth);
        }
    }

    public async Task SnoozeMinutesAsync(string occurrenceId, int minutes)
    {
        Interlocked.Increment(ref _localMutationDepth);
        try
        {
            long untilMs = DateTimeOffset.UtcNow.AddMinutes(minutes).ToUnixTimeMilliseconds();
            await _repository.SnoozeOccurrenceAsync(occurrenceId, untilMs, snoozeMinutes: minutes).ConfigureAwait(false);
            string label = minutes >= 60 && minutes % 60 == 0 ? $"{minutes / 60} 小时" : $"{minutes} 分钟";
            MainWindow.ShowGlobalBanner($"已推迟 {label}。");
            await LoadAsync().ConfigureAwait(false);
        }
        finally
        {
            Interlocked.Decrement(ref _localMutationDepth);
        }
    }

    public async Task ExtendTimerTenMinutesAsync(string occurrenceId)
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

    public async Task SnoozeTonightAsync(string occurrenceId)
    {
        Interlocked.Increment(ref _localMutationDepth);
        try
        {
            long nowMs = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
            string tz = TimeZoneHelper.GetDefaultIanaTimeZoneId();
            long untilMs = ReminderStateMachine.ComputeSnoozeTonightMs(nowMs, tz);
            await _repository.SnoozeOccurrenceAsync(occurrenceId, untilMs).ConfigureAwait(false);
            DateTimeOffset local = DateTimeOffset.FromUnixTimeMilliseconds(untilMs).ToLocalTime();
            MainWindow.ShowGlobalBanner($"已推迟至 {local:M月d日 HH:mm}。");
            await LoadAsync().ConfigureAwait(false);
        }
        finally
        {
            Interlocked.Decrement(ref _localMutationDepth);
        }
    }

    public async Task SnoozeTomorrowMorningAsync(string occurrenceId)
    {
        Interlocked.Increment(ref _localMutationDepth);
        try
        {
            long nowMs = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
            string tzId = TimeZoneHelper.GetDefaultIanaTimeZoneId();
            // N-21: Before 05:00 resolves to today 09:00; >= 05:00 resolves to tomorrow 09:00.
            long untilMs = ReminderStateMachine.ComputeSnoozeTomorrowMorningMs(nowMs, tzId);
            string label = ReminderStateMachine.GetTomorrowMorningLabel(nowMs, tzId);
            await _repository.SnoozeOccurrenceAsync(occurrenceId, untilMs).ConfigureAwait(false);
            MainWindow.ShowGlobalBanner($"已推迟至 {label}。");
            await LoadAsync().ConfigureAwait(false);
        }
        finally
        {
            Interlocked.Decrement(ref _localMutationDepth);
        }
    }

    public async Task ReopenAsync(string occurrenceId)
    {
        Interlocked.Increment(ref _localMutationDepth);
        try
        {
            await _repository.ReopenOccurrenceAsync(occurrenceId).ConfigureAwait(false);
            MainWindow.ShowGlobalBanner("已恢复为待办状态。");
            await LoadAsync().ConfigureAwait(false);
        }
        finally
        {
            Interlocked.Decrement(ref _localMutationDepth);
        }
    }

    public async Task DeleteTaskAsync(string taskId, string title)
    {
        Interlocked.Increment(ref _localMutationDepth);
        try
        {
            await _repository.SoftDeleteTaskAsync(taskId).ConfigureAwait(false);
            MainWindow.ShowGlobalBanner($"已删除「{title}」。");
            await LoadAsync().ConfigureAwait(false);
        }
        finally
        {
            Interlocked.Decrement(ref _localMutationDepth);
        }
    }

    public async Task ToggleSubtaskAsync(string taskId, string subtaskId)
    {
        Interlocked.Increment(ref _localMutationDepth);
        try
        {
            await _repository.ToggleSubtaskAsync(taskId, subtaskId).ConfigureAwait(false);
            await LoadAsync().ConfigureAwait(false);
        }
        finally
        {
            Interlocked.Decrement(ref _localMutationDepth);
        }
    }

    public static string ComputeTonightPresetLabel(DateTimeOffset nowLocal)
    {
        TimeSpan tod = nowLocal.TimeOfDay;
        if (tod < new TimeSpan(5, 0, 0))
        {
            return "今天 20:00";
        }

        return tod < new TimeSpan(19, 30, 0) ? "今晚 20:00" : "明早 09:00";
    }

    public static string ComputeTomorrowPresetLabel(DateTimeOffset nowLocal) =>
        nowLocal.TimeOfDay < new TimeSpan(5, 0, 0) ? "今天 09:00" : "明天 09:00";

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
