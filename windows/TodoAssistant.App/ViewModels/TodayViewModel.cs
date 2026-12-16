using System.Collections.ObjectModel;
using CommunityToolkit.Mvvm.ComponentModel;
using CommunityToolkit.Mvvm.Input;
using Microsoft.UI.Xaml.Controls;
using TodoAssistant.App.Services;
using TodoAssistant.App.Views;
using TodoAssistant.Core.Ai;
using TodoAssistant.Core.Data;
using TodoAssistant.Core.Models;
using TodoAssistant.Core.Recurrence;
using TodoAssistant.Core.Settings;
using TodoAssistant.Core.Undo;
using TodoAssistant.Presentation;

namespace TodoAssistant.App.ViewModels;

public sealed record DateStripDayItem(
    DateOnly Date,
    string WeekdayLabel,
    string DayNumberText,
    bool IsToday,
    bool IsSelected,
    bool HasTasks);

public sealed partial class TodayViewModel : ObservableObject
{
    private const int CollapsedOverdueLimit = 3;
    private const int InboxPreviewLimit = 3;

    private readonly TodoRepository _repository;
    private readonly AppSettings _settings;
    private readonly DiagnosticsState _diagnostics;
    private long _loadSequence;
    private int _localMutationDepth;
    private bool _isAdding;

    private List<OccurrenceDisplayItem> _allOverdueMerged = [];

    public bool ShouldSuppressExternalReload => Volatile.Read(ref _localMutationDepth) > 0;

    public event EventHandler? LoadedStateChanged;

    public ObservableCollection<DateStripDayItem> DateStripDays { get; } = [];
    public ObservableCollection<ActiveTimerDisplayItem> ActiveTimers { get; } = [];
    public ObservableCollection<OccurrenceDisplayItem> VisibleOverdueItems { get; } = [];
    public ObservableCollection<OccurrenceDisplayItem> TodayActiveItems { get; } = [];
    public ObservableCollection<OccurrenceDisplayItem> InboxPreviewItems { get; } = [];
    public ObservableCollection<OccurrenceDisplayItem> UpcomingPreviewItems { get; } = [];
    public ObservableCollection<OccurrenceDisplayItem> TodayCompletedItems { get; } = [];

    [ObservableProperty]
    public partial DateOnly SelectedDate { get; set; }

    [ObservableProperty]
    public partial bool IsViewingToday { get; set; }

    [ObservableProperty]
    public partial string PageHeadingTitle { get; set; }

    [ObservableProperty]
    public partial string TodayDateHeader { get; set; }

    [ObservableProperty]
    public partial string WeeklyStatsText { get; set; }

    [ObservableProperty]
    public partial bool HasWeeklyStats { get; set; }

    [ObservableProperty]
    public partial string DailyProgressText { get; set; }

    [ObservableProperty]
    public partial double DailyProgressPercent { get; set; }

    [ObservableProperty]
    public partial bool HasDailyProgress { get; set; }

    [ObservableProperty]
    public partial string QuickAddTitle { get; set; }

    [ObservableProperty]
    public partial bool CanQuickAdd { get; set; }

    [ObservableProperty]
    public partial string QuickAddPresetKey { get; set; }

    [ObservableProperty]
    public partial string OneHourPresetLabel { get; set; }

    [ObservableProperty]
    public partial string TonightPresetLabel { get; set; }

    [ObservableProperty]
    public partial string TomorrowPresetLabel { get; set; }

    [ObservableProperty]
    public partial string WeekendPresetLabel { get; set; }

    [ObservableProperty]
    public partial bool ShowTonightPreset { get; set; }

    [ObservableProperty]
    public partial bool ShowTomorrowPreset { get; set; }

    [ObservableProperty]
    public partial bool HasActiveTimers { get; set; }

    [ObservableProperty]
    public partial bool HasOverdue { get; set; }

    [ObservableProperty]
    public partial bool IsOverdueExpanded { get; set; }

    [ObservableProperty]
    public partial bool HasCollapsedOverdue { get; set; }

    [ObservableProperty]
    public partial string OverdueToggleText { get; set; }

    [ObservableProperty]
    public partial bool HasTodayActive { get; set; }

    [ObservableProperty]
    public partial bool HasInbox { get; set; }

    [ObservableProperty]
    public partial bool HasUpcoming { get; set; }

    [ObservableProperty]
    public partial bool IsTodayEmpty { get; set; }

    [ObservableProperty]
    public partial string EmptyHighlightText { get; set; }

    [ObservableProperty]
    public partial bool HasCompleted { get; set; }

    [ObservableProperty]
    public partial string OverdueCountText { get; set; }

    [ObservableProperty]
    public partial string TodayActiveCountText { get; set; }

    [ObservableProperty]
    public partial string InboxCountText { get; set; }

    [ObservableProperty]
    public partial string UpcomingCountText { get; set; }

    [ObservableProperty]
    public partial string CompletedCountText { get; set; }

    public TodayViewModel(
        TodoRepository repository,
        AppSettings settings,
        DiagnosticsState diagnostics)
    {
        _repository = repository;
        _settings = settings;
        _diagnostics = diagnostics;

        DateOnly today = DateOnly.FromDateTime(DateTimeOffset.Now.DateTime);
        SelectedDate = today;
        IsViewingToday = true;
        PageHeadingTitle = "今天";
        QuickAddTitle = string.Empty;
        QuickAddPresetKey = NormalizePresetKey(_settings.QuickAddDefaultPreset);
        DailyProgressText = string.Empty;
        EmptyHighlightText = string.Empty;
        TodayDateHeader = BuildDateSubtitle(today);
        WeeklyStatsText = string.Empty;
        OneHourPresetLabel = "1 小时后";
        TonightPresetLabel = "今晚 20:00";
        TomorrowPresetLabel = "明天 09:00";
        WeekendPresetLabel = "周末 09:00";
        ShowTomorrowPreset = true;
        OverdueToggleText = string.Empty;
        OverdueCountText = "0";
        TodayActiveCountText = "0";
        InboxCountText = "0";
        UpcomingCountText = "0";
        CompletedCountText = "0";
        RefreshPresetLabels(DateTimeOffset.Now);
    }

    partial void OnQuickAddTitleChanged(string value)
    {
        CanQuickAdd = !_isAdding && !string.IsNullOrWhiteSpace(value);
    }

    public async Task SelectDateAsync(DateOnly date)
    {
        SelectedDate = date;
        await LoadAsync().ConfigureAwait(false);
    }

    public async Task StepDateAsync(int deltaDays)
    {
        SelectedDate = SelectedDate.AddDays(deltaDays);
        await LoadAsync().ConfigureAwait(false);
    }

    public async Task JumpToTodayAsync()
    {
        SelectedDate = DateOnly.FromDateTime(DateTimeOffset.Now.DateTime);
        await LoadAsync().ConfigureAwait(false);
    }

    public void ToggleOverdueExpanded()
    {
        IsOverdueExpanded = !IsOverdueExpanded;
        ApplyVisibleOverdueSlice();
    }

    public async Task LoadAsync()
    {
        long mySeq = Interlocked.Increment(ref _loadSequence);
        DateTimeOffset nowLocal = DateTimeOffset.Now;
        long nowMs = nowLocal.ToUnixTimeMilliseconds();
        DateOnly realToday = DateOnly.FromDateTime(nowLocal.DateTime);
        DateOnly targetDate = SelectedDate;
        bool viewingToday = targetDate == realToday;

        // Strip range: yesterday (-1) through +5 days relative to real today (or centered if user stepped outside).
        DateOnly stripStart = targetDate < realToday.AddDays(-1) || targetDate > realToday.AddDays(5)
            ? targetDate.AddDays(-1)
            : realToday.AddDays(-1);
        HashSet<DateOnly> busyDates = await _repository.GetDatesWithActiveTasksAsync(stripStart, 7).ConfigureAwait(false);

        TodayViewData? todayData = null;
        CompletionStatsSummary? statsData = null;
        IReadOnlyList<OccurrenceWithTask> upcomingData = [];
        IReadOnlyList<OccurrenceWithTask> customDateActive = [];
        IReadOnlyList<OccurrenceWithTask> customDateCompleted = [];

        if (viewingToday)
        {
            todayData = await _repository.GetTodayViewAsync(nowMs).ConfigureAwait(false);
            statsData = await _repository.GetCompletionStatsAsync(days: 30, nowMs: nowMs).ConfigureAwait(false);
            (_, long todayEndMs) = TimeZoneHelper.GetLocalDayBoundsMs(realToday, TimeZoneInfo.Local);
            (_, long threeDaysEndMs) = TimeZoneHelper.GetLocalDayBoundsMs(realToday.AddDays(3), TimeZoneInfo.Local);
            upcomingData = await _repository.GetUpcomingPreviewAsync(todayEndMs, threeDaysEndMs, limit: 5).ConfigureAwait(false);
        }
        else
        {
            (customDateActive, customDateCompleted) = await _repository.GetOccurrencesForDateAsync(targetDate).ConfigureAwait(false);
        }

        _diagnostics.RunOnUi(() =>
        {
            if (mySeq != Volatile.Read(ref _loadSequence))
            {
                return;
            }

            IsViewingToday = viewingToday;
            PageHeadingTitle = viewingToday
                ? "今天"
                : targetDate == realToday.AddDays(1)
                    ? "明天"
                    : targetDate == realToday.AddDays(-1)
                        ? "昨天"
                        : $"{targetDate.Month}月{targetDate.Day}日";
            TodayDateHeader = BuildDateSubtitle(targetDate);
            RefreshPresetLabels(nowLocal);

            // Build 7-day strip
            DateStripDays.Clear();
            for (int i = 0; i < 7; i++)
            {
                DateOnly d = stripStart.AddDays(i);
                DateStripDays.Add(new DateStripDayItem(
                    Date: d,
                    WeekdayLabel: GetShortChineseWeekday(d.DayOfWeek),
                    DayNumberText: d.Day.ToString(),
                    IsToday: d == realToday,
                    IsSelected: d == targetDate,
                    HasTasks: busyDates.Contains(d)));
            }

            if (viewingToday && todayData is not null)
            {
                List<ActiveTimerDisplayItem> timers = todayData.ActiveTimers.Select(x => new ActiveTimerDisplayItem(x)).ToList();

                // F-13: Merge repeated overdue instances of the same recurring task into a single row.
                IReadOnlyList<MergedAttentionEntry> mergedOverdue = RecurringAttentionMerger.Merge(todayData.Overdue);
                _allOverdueMerged = mergedOverdue
                    .Select(e => new OccurrenceDisplayItem(e.Primary, isOverdue: true, mergedOccurrenceIds: e.AllOccurrenceIds, nowLocal: nowLocal))
                    .ToList();

                List<OccurrenceDisplayItem> active = todayData.TodayActive
                    .Select(x => new OccurrenceDisplayItem(x, isOverdue: false, nowLocal: nowLocal))
                    .ToList();
                List<OccurrenceDisplayItem> inboxPreview = todayData.InboxPending
                    .Take(InboxPreviewLimit)
                    .Select(x => new OccurrenceDisplayItem(x, isOverdue: false, nowLocal: nowLocal))
                    .ToList();
                List<OccurrenceDisplayItem> upcoming = upcomingData
                    .Select(x => new OccurrenceDisplayItem(x, isOverdue: false, nowLocal: nowLocal))
                    .ToList();
                List<OccurrenceDisplayItem> completed = todayData.TodayCompleted
                    .Select(x => new OccurrenceDisplayItem(x, isOverdue: false, nowLocal: nowLocal))
                    .ToList();

                ReplaceCollection(ActiveTimers, timers);
                ApplyVisibleOverdueSlice();
                ReplaceCollection(TodayActiveItems, active);
                ReplaceCollection(InboxPreviewItems, inboxPreview);
                ReplaceCollection(UpcomingPreviewItems, upcoming);
                ReplaceCollection(TodayCompletedItems, completed);

                HasActiveTimers = ActiveTimers.Count > 0;
                HasOverdue = _allOverdueMerged.Count > 0;
                HasTodayActive = TodayActiveItems.Count > 0;
                HasInbox = todayData.InboxPending.Count > 0;
                HasUpcoming = UpcomingPreviewItems.Count > 0;
                HasCompleted = TodayCompletedItems.Count > 0;
                IsTodayEmpty = !HasActiveTimers && !HasOverdue && !HasTodayActive && !HasInbox;

                // N-40: Unified completion count across header progress ring and Completed section.
                int doneCount = TodayCompletedItems.Count(x => x.IsDone);
                int totalToday = TodayActiveItems.Count + _allOverdueMerged.Count + doneCount;
                HasDailyProgress = totalToday > 0;
                DailyProgressText = $"{doneCount}/{totalToday}";
                DailyProgressPercent = totalToday > 0 ? Math.Clamp(doneCount * 100.0 / totalToday, 0, 100) : 0;

                OverdueCountText = _allOverdueMerged.Count.ToString();
                TodayActiveCountText = TodayActiveItems.Count.ToString();
                InboxCountText = todayData.InboxPending.Count.ToString();
                UpcomingCountText = UpcomingPreviewItems.Count.ToString();
                CompletedCountText = TodayCompletedItems.Count.ToString();

                // F-19: Subtle weekly completion + consecutive streak summary in Today header
                if (statsData is not null && (statsData.WeekCompletedCount > 0 || statsData.CurrentStreakDays > 0))
                {
                    HasWeeklyStats = true;
                    WeeklyStatsText = statsData.CurrentStreakDays > 0
                        ? $"本周完成 {statsData.WeekCompletedCount} · 连续 {statsData.CurrentStreakDays} 天"
                        : $"本周完成 {statsData.WeekCompletedCount}";
                }
                else
                {
                    HasWeeklyStats = false;
                    WeeklyStatsText = string.Empty;
                }

                if (IsTodayEmpty && upcoming.Count > 0)
                {
                    OccurrenceDisplayItem first = upcoming[0];
                    EmptyHighlightText = $"接下来第一项：{first.Title} · {first.TimeSummaryText}";
                }
                else
                {
                    EmptyHighlightText = string.Empty;
                }
            }
            else
            {
                _allOverdueMerged = [];
                ReplaceCollection(ActiveTimers, []);
                ApplyVisibleOverdueSlice();
                ReplaceCollection(TodayActiveItems, customDateActive.Select(x => new OccurrenceDisplayItem(x, isOverdue: false, nowLocal: nowLocal)).ToList());
                ReplaceCollection(InboxPreviewItems, []);
                ReplaceCollection(UpcomingPreviewItems, []);
                ReplaceCollection(TodayCompletedItems, customDateCompleted.Select(x => new OccurrenceDisplayItem(x, isOverdue: false, nowLocal: nowLocal)).ToList());

                HasActiveTimers = false;
                HasOverdue = false;
                HasTodayActive = TodayActiveItems.Count > 0;
                HasInbox = false;
                HasUpcoming = false;
                HasCompleted = TodayCompletedItems.Count > 0;
                IsTodayEmpty = !HasTodayActive && !HasCompleted;

                int doneCount = TodayCompletedItems.Count(x => x.IsDone);
                int totalDay = TodayActiveItems.Count + doneCount;
                HasDailyProgress = totalDay > 0;
                DailyProgressText = $"{doneCount}/{totalDay}";
                DailyProgressPercent = totalDay > 0 ? Math.Clamp(doneCount * 100.0 / totalDay, 0, 100) : 0;

                OverdueCountText = "0";
                TodayActiveCountText = TodayActiveItems.Count.ToString();
                InboxCountText = "0";
                UpcomingCountText = "0";
                CompletedCountText = TodayCompletedItems.Count.ToString();
                EmptyHighlightText = string.Empty;
            }

            LoadedStateChanged?.Invoke(this, EventArgs.Empty);
        });
    }

    private void ApplyVisibleOverdueSlice()
    {
        IEnumerable<OccurrenceDisplayItem> slice = IsOverdueExpanded
            ? _allOverdueMerged
            : _allOverdueMerged.Take(CollapsedOverdueLimit);
        ReplaceCollection(VisibleOverdueItems, slice.ToList());

        int hiddenCount = Math.Max(0, _allOverdueMerged.Count - CollapsedOverdueLimit);
        HasCollapsedOverdue = _allOverdueMerged.Count > CollapsedOverdueLimit;
        OverdueToggleText = IsOverdueExpanded ? "收起 ▴" : $"还有 {hiddenCount} 项 ▾";
    }

    public void RefreshTimeLabels()
    {
        DateTimeOffset nowLocal = DateTimeOffset.Now;
        _diagnostics.RunOnUi(() =>
        {
            TodayDateHeader = BuildDateSubtitle(SelectedDate);
            RefreshPresetLabels(nowLocal);
        });
    }

    private void RefreshPresetLabels(DateTimeOffset nowLocal)
    {
        long nowMs = nowLocal.ToUnixTimeMilliseconds();
        string tzId = TimeZoneHelper.GetDefaultIanaTimeZoneId();
        QuietHoursPolicy qh = _settings.GetQuietHoursPolicy();

        var (_, oneHourDueMs, oneHourLabel) = DefaultScheduleCalculator.ComputeQuickAddPreset(DefaultScheduleCalculator.PresetOneHour, nowMs, tzId, qh);
        var (_, tonightDueMs, tonightLabel) = DefaultScheduleCalculator.ComputeQuickAddPreset(DefaultScheduleCalculator.PresetTonight, nowMs, tzId, qh);
        var (_, tomorrowDueMs, tomorrowLabel) = DefaultScheduleCalculator.ComputeQuickAddPreset(DefaultScheduleCalculator.PresetTomorrow, nowMs, tzId, qh);
        var (_, _, weekendLabel) = DefaultScheduleCalculator.ComputeQuickAddPreset(DefaultScheduleCalculator.PresetWeekend, nowMs, tzId, qh);

        OneHourPresetLabel = oneHourLabel;
        TonightPresetLabel = tonightLabel;
        TomorrowPresetLabel = tomorrowLabel;
        WeekendPresetLabel = weekendLabel;
        // Eliminate duplicate "明早 09:00" when late-evening 1h/tonight/tomorrow roll onto the same morning slot.
        bool hideTonight = oneHourDueMs.HasValue && tonightDueMs.HasValue && oneHourDueMs.Value == tonightDueMs.Value;
        ShowTonightPreset = !hideTonight;
        ShowTomorrowPreset = !tonightLabel.StartsWith("明早", StringComparison.Ordinal) &&
            !(tomorrowDueMs.HasValue &&
              ((oneHourDueMs.HasValue && tomorrowDueMs.Value == oneHourDueMs.Value) ||
               (tonightDueMs.HasValue && tomorrowDueMs.Value == tonightDueMs.Value)));
        if (hideTonight && QuickAddPresetKey == DefaultScheduleCalculator.PresetTonight)
        {
            QuickAddPresetKey = DefaultScheduleCalculator.PresetOneHour;
        }
        else if (!ShowTomorrowPreset && QuickAddPresetKey == DefaultScheduleCalculator.PresetTomorrow)
        {
            QuickAddPresetKey = hideTonight ? DefaultScheduleCalculator.PresetOneHour : DefaultScheduleCalculator.PresetTonight;
        }
    }

    public void TickTimers()
    {
        if (ActiveTimers.Count == 0) return;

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

    /// <summary>
    /// Inline QuickAdd supporting F-18 live NL preview override or preset chips.
    /// </summary>
    public async Task QuickAddAsync(InlineQuickAddPreview? activePreview = null)
    {
        if (_isAdding) return;

        string rawTitle = QuickAddTitle?.Trim() ?? string.Empty;
        if (string.IsNullOrEmpty(rawTitle)) return;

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
            AckMode defaultAck = EnumWireExtensions.ParseAckMode(_settings.DefaultAckMode);
            CalendarMode defaultCal = EnumWireExtensions.ParseCalendarMode(_settings.DefaultCalendarMode);
            string nagJson = new NagPolicy(_settings.DefaultNagIntervalMinutes, _settings.DefaultNagMaxCount, 120).ToJson();

            TaskItem task;
            if (activePreview is not null && (activePreview.HasScheduleSignal || activePreview.HasAckSignal))
            {
                TriggerType trigger = activePreview.HasScheduleSignal ? activePreview.TriggerType : TriggerType.Once;
                long? dueMs = activePreview.DueAtMs;
                if (!activePreview.HasScheduleSignal)
                {
                    var (presetTrigger, presetDue, _) = DefaultScheduleCalculator.ComputeQuickAddPreset(
                        QuickAddPresetKey, nowMs, tzId, _settings.GetQuietHoursPolicy());
                    trigger = presetTrigger;
                    dueMs = presetDue;
                }

                AckMode ack = activePreview.DetectedAckMode
                    ?? (trigger == TriggerType.Timer
                        ? EnumWireExtensions.ParseAckMode(_settings.TimerDefaultAckMode)
                        : trigger == TriggerType.Inbox ? AckMode.Notify : defaultAck);

                task = new TaskItem
                {
                    Title = activePreview.CleanedTitle,
                    TriggerType = trigger,
                    DueAtMs = dueMs,
                    RRule = activePreview.RRule,
                    IntervalDays = activePreview.IntervalDays,
                    TimerMinutes = activePreview.TimerMinutes,
                    TimeOfDayMinutes = activePreview.TimeOfDayMinutes,
                    LunarMonth = activePreview.LunarMonth,
                    LunarDay = activePreview.LunarDay,
                    LunarIsLeap = activePreview.LunarIsLeap,
                    Timezone = tzId,
                    AckMode = ack,
                    CalendarMode = trigger is TriggerType.Inbox or TriggerType.Timer ? CalendarMode.Off : defaultCal,
                    NagPolicyJson = nagJson
                };
                if (activePreview.LeadReminders.Count > 0)
                {
                    task.SetLeadReminders(activePreview.LeadReminders);
                }
            }
            else
            {
                var (trigger, dueMs, _) = DefaultScheduleCalculator.ComputeQuickAddPreset(
                    QuickAddPresetKey, nowMs, tzId, _settings.GetQuietHoursPolicy());

                // If viewing a future/past date strip day and preset isn't Inbox, default to that day 09:00.
                if (!IsViewingToday && trigger != TriggerType.Inbox)
                {
                    dueMs = TimeZoneHelper.LocalDateTimeToUtcMs(SelectedDate, 9 * 60, TimeZoneInfo.Local);
                }

                task = new TaskItem
                {
                    Title = rawTitle,
                    TriggerType = trigger,
                    DueAtMs = dueMs,
                    Timezone = tzId,
                    AckMode = trigger == TriggerType.Inbox ? AckMode.Notify : defaultAck,
                    CalendarMode = trigger == TriggerType.Inbox ? CalendarMode.Off : defaultCal,
                    NagPolicyJson = nagJson
                };
            }

            TaskItem created = await _repository.CreateTaskAsync(task, nowMs: nowMs).ConfigureAwait(false);
            MainWindow.ShowUndoBanner(
                ActionCopyCatalog.FormatSaved(created.Title, created.TriggerType, isEdit: false),
                new TaskCreateUndoToken(created.Id));
            await LoadAsync().ConfigureAwait(false);
        }
        catch (Exception ex)
        {
            App.WriteCrashLog("TodayViewModel.QuickAdd", ex);
            _diagnostics.RunOnUi(() =>
            {
                if (string.IsNullOrWhiteSpace(QuickAddTitle))
                {
                    QuickAddTitle = rawTitle;
                }
            });
            UserFacingErrorInfo err = UserFacingError.From(ex, "创建待办");
            MainWindow.ShowErrorBanner(err.FriendlyMessage, technicalDetails: err.TechnicalDetails);
        }
        finally
        {
            Interlocked.Decrement(ref _localMutationDepth);
            _isAdding = false;
            _diagnostics.RunOnUi(() => CanQuickAdd = !string.IsNullOrWhiteSpace(QuickAddTitle));
        }
    }

    public async Task MarkDoneAsync(IReadOnlyList<string> occurrenceIds, string title)
    {
        if (occurrenceIds.Count == 0) return;
        Interlocked.Increment(ref _localMutationDepth);
        try
        {
            if (occurrenceIds.Count == 1)
            {
                string id = occurrenceIds[0];
                OccurrenceActionResult res = await _repository.MarkDoneAsync(id).ConfigureAwait(false);
                MainWindow.ShowUndoBanner(
                    ActionCopyCatalog.FormatCompleted(title, res.NextIntervalOccurrence?.ScheduledAtMs),
                    res.UndoToken);
            }
            else
            {
                (int completedCount, BatchUndoToken? undoToken) = await _repository.MarkMultipleDoneWithUndoAsync(occurrenceIds).ConfigureAwait(false);
                if (completedCount > 0)
                {
                    MainWindow.ShowUndoBanner(
                        ActionCopyCatalog.FormatCompleted($"{title}（共 {completedCount} 次）"),
                        undoToken);
                }
            }

            await LoadAsync().ConfigureAwait(false);
        }
        finally
        {
            Interlocked.Decrement(ref _localMutationDepth);
        }
    }

    public async Task MarkSkippedAsync(IReadOnlyList<string> occurrenceIds, string title)
    {
        if (occurrenceIds.Count == 0) return;
        Interlocked.Increment(ref _localMutationDepth);
        try
        {
            if (occurrenceIds.Count == 1)
            {
                OccurrenceActionResult res = await _repository.MarkSkippedAsync(occurrenceIds[0]).ConfigureAwait(false);
                MainWindow.ShowUndoBanner(
                    ActionCopyCatalog.FormatSkipped(title, res.NextIntervalOccurrence?.ScheduledAtMs),
                    res.UndoToken);
            }
            else
            {
                (OccurrenceActionResult? primary, int skippedCount, BatchUndoToken? undoToken) =
                    await _repository.MarkMultipleSkippedWithUndoAsync(occurrenceIds).ConfigureAwait(false);
                if (skippedCount > 0)
                {
                    MainWindow.ShowUndoBanner(
                        ActionCopyCatalog.FormatSkipped(title, primary?.NextIntervalOccurrence?.ScheduledAtMs),
                        undoToken);
                }
            }

            await LoadAsync().ConfigureAwait(false);
        }
        finally
        {
            Interlocked.Decrement(ref _localMutationDepth);
        }
    }

    public async Task SnoozeAsync(IReadOnlyList<string> occurrenceIds, string presetKey, int? minutes = null)
    {
        if (occurrenceIds.Count == 0) return;
        Interlocked.Increment(ref _localMutationDepth);
        try
        {
            long nowMs = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
            string tzId = TimeZoneHelper.GetDefaultIanaTimeZoneId();
            long targetMs = presetKey switch
            {
                "tonight" => ReminderStateMachine.ComputeSnoozeTonightMs(nowMs, tzId),
                "tomorrow" => ReminderStateMachine.ComputeSnoozeTomorrowMorningMs(nowMs, tzId),
                _ => nowMs + Math.Max(1, minutes ?? 10) * 60_000L
            };

            (int snoozedCount, BatchUndoToken? undoToken) = await _repository
                .SnoozeMultipleWithUndoAsync(occurrenceIds, targetMs, nowMs, minutes)
                .ConfigureAwait(false);
            if (snoozedCount > 0)
            {
                MainWindow.ShowUndoBanner(ActionCopyCatalog.FormatSnoozedTo(targetMs), undoToken);
            }

            await LoadAsync().ConfigureAwait(false);
        }
        finally
        {
            Interlocked.Decrement(ref _localMutationDepth);
        }
    }

    /// <summary>
    /// F-12: Batch complete all overdue/needs-attention occurrences with a single atomic UndoToken.
    /// </summary>
    public async Task BatchCompleteAllOverdueAsync()
    {
        List<string> allIds = _allOverdueMerged.SelectMany(x => x.AllOccurrenceIds).Distinct(StringComparer.Ordinal).ToList();
        if (allIds.Count == 0) return;

        Interlocked.Increment(ref _localMutationDepth);
        try
        {
            (int completedCount, BatchUndoToken? undoToken) = await _repository.MarkMultipleDoneWithUndoAsync(allIds).ConfigureAwait(false);
            if (completedCount > 0)
            {
                MainWindow.ShowUndoBanner(ActionCopyCatalog.FormatBatchCompleted(completedCount), undoToken);
            }

            await LoadAsync().ConfigureAwait(false);
        }
        finally
        {
            Interlocked.Decrement(ref _localMutationDepth);
        }
    }

    /// <summary>
    /// F-12: Batch snooze all overdue/needs-attention occurrences to tonight (or next morning past 19:30) with single UndoToken.
    /// </summary>
    public async Task BatchSnoozeAllOverdueTonightAsync()
    {
        List<string> allIds = _allOverdueMerged.SelectMany(x => x.AllOccurrenceIds).Distinct(StringComparer.Ordinal).ToList();
        if (allIds.Count == 0) return;

        Interlocked.Increment(ref _localMutationDepth);
        try
        {
            long nowMs = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
            string tzId = TimeZoneHelper.GetDefaultIanaTimeZoneId();
            long targetMs = ReminderStateMachine.ComputeSnoozeTonightMs(nowMs, tzId);

            (int snoozedCount, BatchUndoToken? undoToken) = await _repository
                .SnoozeMultipleWithUndoAsync(allIds, targetMs, nowMs)
                .ConfigureAwait(false);
            if (snoozedCount > 0)
            {
                MainWindow.ShowUndoBanner(ActionCopyCatalog.FormatSnoozedBatch(snoozedCount, targetMs), undoToken);
            }

            await LoadAsync().ConfigureAwait(false);
        }
        finally
        {
            Interlocked.Decrement(ref _localMutationDepth);
        }
    }

    public async Task ScheduleInboxAsync(string taskId, string title, long targetMs)
    {
        Interlocked.Increment(ref _localMutationDepth);
        try
        {
            (_, InboxScheduleUndoToken? undoToken) = await _repository.ScheduleInboxTaskWithUndoAsync(taskId, targetMs).ConfigureAwait(false);
            MainWindow.ShowUndoBanner(ActionCopyCatalog.FormatScheduledInbox(title, targetMs), undoToken);
            await LoadAsync().ConfigureAwait(false);
        }
        finally
        {
            Interlocked.Decrement(ref _localMutationDepth);
        }
    }

    public async Task ExtendTimerMinutesAsync(string occurrenceId, int minutes)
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

    public async Task ReopenAsync(string occurrenceId, string title)
    {
        Interlocked.Increment(ref _localMutationDepth);
        try
        {
            (_, OccurrenceUndoToken undoToken) = await _repository.ReopenOccurrenceWithUndoAsync(occurrenceId, isUndo: false).ConfigureAwait(false);
            MainWindow.ShowUndoBanner(ActionCopyCatalog.FormatReopened(title), undoToken);
            await LoadAsync().ConfigureAwait(false);
        }
        finally
        {
            Interlocked.Decrement(ref _localMutationDepth);
        }
    }

    public async Task ToggleArchiveAsync(string taskId, bool currentlyArchived, string title)
    {
        Interlocked.Increment(ref _localMutationDepth);
        try
        {
            bool next = !currentlyArchived;
            TaskArchiveUndoToken? undoToken = await _repository.SetTaskArchivedWithUndoAsync(taskId, next).ConfigureAwait(false);
            MainWindow.ShowUndoBanner(ActionCopyCatalog.FormatArchived(title, next), undoToken);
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
            TaskDeleteUndoToken? undoToken = await _repository.SoftDeleteTaskWithUndoAsync(taskId).ConfigureAwait(false);
            MainWindow.ShowUndoBanner(ActionCopyCatalog.FormatDeleted(title), undoToken);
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

    private static string NormalizePresetKey(string? key) => (key?.Trim().ToLowerInvariant()) switch
    {
        DefaultScheduleCalculator.PresetTonight => DefaultScheduleCalculator.PresetTonight,
        DefaultScheduleCalculator.PresetTomorrow => DefaultScheduleCalculator.PresetTomorrow,
        DefaultScheduleCalculator.PresetWeekend => DefaultScheduleCalculator.PresetWeekend,
        DefaultScheduleCalculator.PresetInbox => DefaultScheduleCalculator.PresetInbox,
        _ => DefaultScheduleCalculator.PresetOneHour
    };

    private static string BuildDateSubtitle(DateOnly date)
    {
        string baseDate = $"{date.Year}年{date.Month}月{date.Day}日 · {GetChineseDayOfWeek(date.DayOfWeek)}";
        string lunar = HolidayCalendar.Default.FormatLunarAndDayTag(date);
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

    private static string GetShortChineseWeekday(DayOfWeek dow) => dow switch
    {
        DayOfWeek.Sunday => "日",
        DayOfWeek.Monday => "一",
        DayOfWeek.Tuesday => "二",
        DayOfWeek.Wednesday => "三",
        DayOfWeek.Thursday => "四",
        DayOfWeek.Friday => "五",
        DayOfWeek.Saturday => "六",
        _ => string.Empty
    };
}
