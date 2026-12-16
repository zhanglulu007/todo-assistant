using System.Text;
using Microsoft.UI;
using Microsoft.UI.Input;
using Microsoft.UI.Text;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Automation;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Controls.Primitives;
using Microsoft.UI.Xaml.Input;
using Microsoft.UI.Xaml.Media;
using Microsoft.UI.Xaml.Shapes;
using TodoAssistant.App.Controls;
using TodoAssistant.App.Services;
using TodoAssistant.App.ViewModels;
using TodoAssistant.Core.Ai;
using TodoAssistant.Core.Data;
using TodoAssistant.Core.Identity;
using TodoAssistant.Core.Models;
using TodoAssistant.Core.Recurrence;
using TodoAssistant.Core.Settings;
using TodoAssistant.Core.Undo;
using TodoAssistant.Presentation;
using Windows.System;
using Windows.UI;
using Windows.UI.Core;
using Windows.UI.Text;

namespace TodoAssistant.App.Views;

/// <summary>
/// I-05 / I-06 / F-18 / F-29 / N-01 / N-02 / N-19 / N-22 / N-34 / U-06 / U-07:
/// Progressive-disclosure task editor with 5 user-centric schedule intents, smart defaults,
/// 300ms offline NL preview, past-time validation, draft discard protection, inline subtask rename &amp; reorder,
/// colored tag toggles, and collapsible Advanced options preserving GraceMinutes &amp; task timezone.
/// </summary>
public sealed partial class TaskEditorDialog : ContentDialog
{
    private static readonly string[] LunarMonthLabels =
        ["正月", "二月", "三月", "四月", "五月", "六月", "七月", "八月", "九月", "十月", "冬月", "腊月"];

    private static readonly string[] LunarDayLabels =
    [
        "初一", "初二", "初三", "初四", "初五", "初六", "初七", "初八", "初九", "初十",
        "十一", "十二", "十三", "十四", "十五", "十六", "十七", "十八", "十九", "二十",
        "廿一", "廿二", "廿三", "廿四", "廿五", "廿六", "廿七", "廿八", "廿九", "三十"
    ];

    private static readonly HashSet<int> PresetLeadMinutes = [4320, 1440, 120, 30];

    private readonly TodoRepository _repository;
    private readonly AppSettings _settings;
    private readonly TaskItem? _existingTask;
    private readonly List<SubtaskItem> _subtasks = [];
    private readonly List<TagItem> _allTags = [];
    private readonly HashSet<string> _selectedTagIds = new(StringComparer.Ordinal);
    private readonly List<int> _customLeadReminders = [];
    private readonly DispatcherTimer _nlDebounceTimer;

    private string _selectedIntent = "once";
    private AckMode _selectedAckMode = AckMode.Notify;
    private bool _isInitializing = true;
    private bool _userChangedAckMode;
    private bool _isSaving;
    private bool _tagsLoaded;
    private bool _confirmedDiscard;
    private bool _nlDismissed;
    private InlineQuickAddPreview? _pendingNlPreview;
    private string _initialSnapshot = string.Empty;
    private int _editingSubtaskIndex = -1;

    public bool WasSaved { get; private set; }
    public bool WasDeleted { get; private set; }
    public bool WasArchiveToggled { get; private set; }
    public string? SavedTaskId { get; private set; }
    public string? SavedTaskTitle { get; private set; }
    public TriggerType SavedTriggerType { get; private set; }

    public TaskEditorDialog(
        TodoRepository repository,
        AppSettings settings,
        TaskItem? existingTask = null,
        TriggerType? initialTriggerType = null,
        string? initialTitle = null,
        string? initialNotes = null,
        long? initialDueAtMs = null,
        AckMode? initialAckMode = null,
        InlineQuickAddPreview? initialNlPreview = null)
    {
        _repository = repository;
        _settings = settings;
        _existingTask = existingTask;

        InitializeComponent();

        ToolTipService.SetToolTip(AckNotifyBtn, ActionCopyCatalog.FormatAckTooltip(AckMode.Notify));
        ToolTipService.SetToolTip(AckConfirmBtn, ActionCopyCatalog.FormatAckTooltip(AckMode.Confirm));
        ToolTipService.SetToolTip(AckAlarmBtn, ActionCopyCatalog.FormatAckTooltip(AckMode.Alarm));

        foreach (string m in LunarMonthLabels) LunarMonthCombo.Items.Add(m);
        foreach (string d in LunarDayLabels) LunarDayCombo.Items.Add(d);

        _nlDebounceTimer = new DispatcherTimer { Interval = TimeSpan.FromMilliseconds(300) };
        _nlDebounceTimer.Tick += (_, _) =>
        {
            _nlDebounceTimer.Stop();
            RunLiveNlPreview();
        };

        Loaded += OnDialogLoaded;
        ActualThemeChanged += (_, _) =>
        {
            UpdateIntentVisuals(animate: false);
            UpdateAckVisuals();
        };

        // 01 §10: Prevent saving before existing task's tags have finished loading.
        if (existingTask is not null)
        {
            IsPrimaryButtonEnabled = false;
        }

        InitializeDefaults(initialTriggerType, initialTitle, initialNotes, initialDueAtMs, initialAckMode);
        if (existingTask is not null)
        {
            PopulateFromExisting(existingTask);
        }
        else if (initialNlPreview is not null)
        {
            ApplyNlPreview(initialNlPreview, animate: false);
        }

        _isInitializing = false;
        UpdateIntentVisuals(animate: false);
        UpdateAckVisuals();
        UpdateRRulePanelsAndPreview();
        UpdatePastTimeValidation();
        _initialSnapshot = CaptureDraftSnapshot();
    }

    private async void OnDialogLoaded(object sender, RoutedEventArgs e)
    {
        // Re-apply theme-dependent segment pills now that the dialog has joined the window's ActualTheme tree.
        UpdateIntentVisuals(animate: false);
        UpdateAckVisuals();
        try
        {
            IReadOnlyList<TagItem> allTags = await _repository.GetTagsAsync();
            _allTags.Clear();
            _allTags.AddRange(allTags);

            if (_existingTask is not null)
            {
                IReadOnlyList<TagItem> assigned = await _repository.GetTagsForTaskAsync(_existingTask.Id);
                _selectedTagIds.Clear();
                foreach (TagItem t in assigned)
                {
                    _selectedTagIds.Add(t.Id);
                }
            }

            RebuildTagsUi();
            _tagsLoaded = true;
            _initialSnapshot = CaptureDraftSnapshot();
        }
        catch (Exception ex)
        {
            _tagsLoaded = true;
            UserFacingErrorInfo err = UserFacingError.From(ex, "加载标签");
            ShowError(err.FriendlyMessage);
        }
        finally
        {
            if (!_isSaving)
            {
                IsPrimaryButtonEnabled = true;
            }
        }
    }

    private void InitializeDefaults(
        TriggerType? initialTriggerType,
        string? initialTitle,
        string? initialNotes,
        long? initialDueAtMs,
        AckMode? initialAckMode)
    {
        long nowMs = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
        string localTzId = TimeZoneHelper.GetDefaultIanaTimeZoneId();
        TimeZoneInfo localTz = TimeZoneHelper.ResolveTimeZone(localTzId);
        DateTimeOffset nowLocal = TimeZoneHelper.UtcMsToZoned(nowMs, localTz);

        // I-06 / N-03: Smart default time ceil(now+1h, 15m) with night & quiet-hours avoidance.
        SmartDefaultTimeResult smart = DefaultScheduleCalculator.ComputeSmartDefaultOnceDueMs(
            nowMs, localTzId, _settings.GetQuietHoursPolicy());

        DateTimeOffset onceTarget = initialDueAtMs.HasValue
            ? TimeZoneHelper.UtcMsToZoned(initialDueAtMs.Value, localTz)
            : TimeZoneHelper.UtcMsToZoned(smart.DueAtMs, localTz);

        OnceDatePicker.Date = onceTarget;
        OnceTimePicker.Time = new TimeSpan(onceTarget.Hour, onceTarget.Minute, 0);
        AvoidedNightBadgeRow.Visibility = !initialDueAtMs.HasValue && smart.AvoidedNight
            ? Visibility.Visible
            : Visibility.Collapsed;

        RRuleStartDatePicker.Date = nowLocal;
        RRuleTimePicker.Time = new TimeSpan(9, 0, 0);
        RepeatKindCombo.SelectedIndex = 0; // daily
        DayMo.IsChecked = true;
        DayWe.IsChecked = true;
        DayFr.IsChecked = true;
        RRuleMonthDayBox.Value = nowLocal.Day;

        IntervalDaysBox.Value = 7;
        IntervalTimePicker.Time = new TimeSpan(9, 0, 0);
        IntervalFirstDatePicker.Date = nowLocal;

        TimerMinutesBox.Value = 30;

        DeadlineDatePicker.Date = nowLocal.AddDays(3);
        DeadlineTimePicker.Time = new TimeSpan(18, 0, 0);

        // F-30: Read default deadline lead reminders from AppSettings.
        ApplyLeadReminders(_settings.GetDefaultLeadReminders());

        LunarMonthCombo.SelectedIndex = 7; // 八月
        LunarDayCombo.SelectedIndex = 14;  // 十五
        LunarTimePicker.Time = new TimeSpan(9, 0, 0);

        WorkdayTimePicker.Time = new TimeSpan(9, 0, 0);

        TriggerType startType = initialTriggerType ?? TriggerType.Once;
        ApplyTriggerTypeSelection(startType);

        if (!string.IsNullOrWhiteSpace(initialTitle))
        {
            TitleBox.Text = initialTitle;
        }

        if (!string.IsNullOrWhiteSpace(initialNotes))
        {
            NotesBox.Text = initialNotes;
        }

        // F-30: Timer uses TimerDefaultAckMode setting instead of hardcoded Confirm.
        if (initialAckMode.HasValue)
        {
            _selectedAckMode = initialAckMode.Value;
            _userChangedAckMode = true;
        }
        else
        {
            _selectedAckMode = startType == TriggerType.Timer
                ? EnumWireExtensions.ParseAckMode(_settings.TimerDefaultAckMode)
                : EnumWireExtensions.ParseAckMode(_settings.DefaultAckMode);
        }

        CalendarModeCombo.SelectedIndex = EnumWireExtensions.ParseCalendarMode(_settings.DefaultCalendarMode) switch
        {
            CalendarMode.Off => 0,
            CalendarMode.Remind => 2,
            _ => 1
        };

        NagIntervalBox.Value = Math.Clamp(_settings.DefaultNagIntervalMinutes, 1, 240);
        NagMaxCountBox.Value = Math.Clamp(_settings.DefaultNagMaxCount, 0, 100);
        GraceMinutesBox.Value = 120;

        TimezoneInfoText.Text = $"任务时区：{localTzId}";
        Title = startType == TriggerType.Timer ? "新建计时模板" : "新建待办";
    }

    private void PopulateFromExisting(TaskItem task)
    {
        Title = task.TriggerType == TriggerType.Timer ? "编辑计时模板" : "编辑待办";
        TitleBox.Text = task.Title;
        NotesBox.Text = task.Notes;
        AvoidedNightBadgeRow.Visibility = Visibility.Collapsed;

        // N-19: Always display existing dates/times in the task's own IANA timezone so save round-trips never shift!
        string taskTzId = string.IsNullOrWhiteSpace(task.Timezone)
            ? TimeZoneHelper.GetDefaultIanaTimeZoneId()
            : task.Timezone;
        TimeZoneInfo taskTz = TimeZoneHelper.ResolveTimeZone(taskTzId);
        DateTimeOffset dueZoned = task.DueAtMs.HasValue
            ? TimeZoneHelper.UtcMsToZoned(task.DueAtMs.Value, taskTz)
            : TimeZoneHelper.UtcMsToZoned(DateTimeOffset.UtcNow.AddHours(1).ToUnixTimeMilliseconds(), taskTz);

        string localTzId = TimeZoneHelper.GetDefaultIanaTimeZoneId();
        TimezoneInfoText.Text = $"任务时区：{taskTzId}";
        if (!string.Equals(taskTzId, localTzId, StringComparison.OrdinalIgnoreCase))
        {
            TimezoneDiffBanner.Text = $"任务时区为 {taskTzId}（与本机 {localTzId} 不同），时间按任务时区显示与保存。";
            TimezoneDiffBanner.Visibility = Visibility.Visible;
        }

        int todMin = Math.Clamp(task.TimeOfDayMinutes ?? (dueZoned.Hour * 60 + dueZoned.Minute), 0, 1439);
        var todSpan = new TimeSpan(todMin / 60, todMin % 60, 0);

        OnceDatePicker.Date = dueZoned;
        OnceTimePicker.Time = new TimeSpan(dueZoned.Hour, dueZoned.Minute, 0);

        RRuleStartDatePicker.Date = dueZoned;
        RRuleTimePicker.Time = new TimeSpan(dueZoned.Hour, dueZoned.Minute, 0);

        IntervalDaysBox.Value = Math.Max(1, task.IntervalDays ?? 7);
        IntervalTimePicker.Time = todSpan;
        IntervalFirstDatePicker.Date = dueZoned;

        TimerMinutesBox.Value = Math.Max(1, task.TimerMinutes ?? 30);

        DeadlineDatePicker.Date = dueZoned;
        DeadlineTimePicker.Time = new TimeSpan(dueZoned.Hour, dueZoned.Minute, 0);
        ApplyLeadReminders(task.GetLeadReminders());

        LunarMonthCombo.SelectedIndex = Math.Clamp((task.LunarMonth ?? 1) - 1, 0, 11);
        LunarDayCombo.SelectedIndex = Math.Clamp((task.LunarDay ?? 1) - 1, 0, 29);
        LunarLeapCheck.IsChecked = task.LunarIsLeap;
        LunarTimePicker.Time = todSpan;

        WorkdayTimePicker.Time = todSpan;

        ApplyTriggerTypeSelection(task.TriggerType);
        if (task.TriggerType == TriggerType.RRule && !string.IsNullOrWhiteSpace(task.RRule))
        {
            PopulateRRuleControls(task.RRule);
        }

        _selectedAckMode = task.AckMode;
        _userChangedAckMode = true;

        NagPolicy policy = task.GetNagPolicy();
        NagIntervalBox.Value = Math.Clamp(policy.IntervalMinutes, 1, 240);
        NagMaxCountBox.Value = Math.Clamp(policy.MaxCount, 0, 100);
        // 01 §10: Preserve original GraceMinutes instead of overwriting with hardcoded 120.
        GraceMinutesBox.Value = Math.Clamp(policy.GraceMinutes, 0, 1440);

        CalendarModeCombo.SelectedIndex = task.CalendarMode switch
        {
            CalendarMode.Off => 0,
            CalendarMode.Remind => 2,
            _ => 1
        };

        _subtasks.Clear();
        _subtasks.AddRange(task.GetSubtasks());
        RebuildSubtasksUi();

        DangerZonePanel.Visibility = Visibility.Visible;
        ArchiveButton.Content = task.Archived ? "恢复任务" : "归档任务";
    }

    private void ApplyTriggerTypeSelection(TriggerType type)
    {
        switch (type)
        {
            case TriggerType.Once:
                _selectedIntent = "once";
                break;
            case TriggerType.Deadline:
                _selectedIntent = "deadline";
                break;
            case TriggerType.Timer:
                _selectedIntent = "timer";
                break;
            case TriggerType.Inbox:
                _selectedIntent = "inbox";
                break;
            case TriggerType.RRule:
                _selectedIntent = "repeat";
                RepeatKindCombo.SelectedIndex = 0; // overridden by PopulateRRuleControls if editing
                break;
            case TriggerType.Interval:
                _selectedIntent = "repeat";
                RepeatKindCombo.SelectedIndex = 4;
                break;
            case TriggerType.Workday:
                _selectedIntent = "repeat";
                RepeatKindCombo.SelectedIndex = 5;
                break;
            case TriggerType.Lunar:
                _selectedIntent = "repeat";
                RepeatKindCombo.SelectedIndex = 6;
                break;
        }
    }

    private void ApplyLeadReminders(IReadOnlyList<int> allLeads)
    {
        var leadSet = new HashSet<int>(allLeads);
        Lead3DaysCheck.IsChecked = leadSet.Contains(4320);
        Lead1DayCheck.IsChecked = leadSet.Contains(1440);
        Lead2HoursCheck.IsChecked = leadSet.Contains(120);
        Lead30MinCheck.IsChecked = leadSet.Contains(30);

        _customLeadReminders.Clear();
        foreach (int lead in allLeads)
        {
            if (lead > 0 && !PresetLeadMinutes.Contains(lead) && !_customLeadReminders.Contains(lead))
            {
                _customLeadReminders.Add(lead);
            }
        }

        RebuildCustomLeadChips();
    }

    private void RebuildCustomLeadChips()
    {
        CustomLeadRemindersPanel.Children.Clear();
        CustomLeadsContainer.Visibility = _customLeadReminders.Count > 0 ? Visibility.Visible : Visibility.Collapsed;

        foreach (int leadMin in _customLeadReminders.ToList())
        {
            int captured = leadMin;
            var label = new StackPanel { Orientation = Orientation.Horizontal, Spacing = 6 };
            label.Children.Add(new TextBlock
            {
                Text = $"提前 {TaskSummaryFormatter.FormatLeadShort(captured)}",
                Style = Application.Current.Resources["CaptionTextStyle"] as Style,
                Foreground = ThemeResourceLookup.GetBrush(this, "AccentSoftFgBrush"),
                VerticalAlignment = VerticalAlignment.Center
            });
            label.Children.Add(new FontIcon
            {
                Glyph = "\uE711",
                FontSize = 10,
                Opacity = 0.75,
                VerticalAlignment = VerticalAlignment.Center
            });

            var chipBtn = new Button
            {
                Content = label,
                CornerRadius = new CornerRadius(6),
                Padding = new Thickness(9, 4, 9, 4),
                Background = ThemeResourceLookup.GetBrush(this, "AccentSoftBgBrush"),
                Foreground = ThemeResourceLookup.GetBrush(this, "AccentSoftFgBrush"),
                BorderBrush = ThemeResourceLookup.GetBrush(this, "AccentSoftBorderBrush"),
                BorderThickness = new Thickness(1)
            };
            AutomationProperties.SetName(chipBtn, $"移除提前 {TaskSummaryFormatter.FormatLeadShort(captured)} 提醒");
            chipBtn.Click += (_, _) =>
            {
                _customLeadReminders.Remove(captured);
                RebuildCustomLeadChips();
                UpdatePastTimeValidation();
            };
            CustomLeadRemindersPanel.Children.Add(chipBtn);
        }
    }

    private void AddCustomLeadButton_Click(object sender, RoutedEventArgs e)
    {
        if (double.IsNaN(CustomLeadValueBox.Value)) return;
        int val = Math.Max(1, (int)Math.Round(CustomLeadValueBox.Value));
        int mult = CustomLeadUnitCombo.SelectedIndex switch
        {
            0 => 1,
            2 => 1440,
            _ => 60
        };
        int totalMin = Math.Clamp(val * mult, 1, 525_600);

        if (totalMin == 4320) Lead3DaysCheck.IsChecked = true;
        else if (totalMin == 1440) Lead1DayCheck.IsChecked = true;
        else if (totalMin == 120) Lead2HoursCheck.IsChecked = true;
        else if (totalMin == 30) Lead30MinCheck.IsChecked = true;
        else if (!_customLeadReminders.Contains(totalMin))
        {
            _customLeadReminders.Add(totalMin);
            _customLeadReminders.Sort((a, b) => b.CompareTo(a));
            RebuildCustomLeadChips();
        }

        UpdatePastTimeValidation();
    }

    // =========================================================================
    // F-18: Live 300ms Offline NL Preview on TitleBox
    // =========================================================================

    private void TitleBox_TextChanged(object sender, TextChangedEventArgs e)
    {
        if (_isInitializing || _existingTask is not null || _nlDismissed)
        {
            return;
        }

        _nlDebounceTimer.Stop();
        string text = TitleBox.Text?.Trim() ?? string.Empty;
        if (text.Length < 2)
        {
            NlPreviewBar.Visibility = Visibility.Collapsed;
            _pendingNlPreview = null;
            return;
        }

        _nlDebounceTimer.Start();
    }

    private void RunLiveNlPreview()
    {
        string raw = TitleBox.Text?.Trim() ?? string.Empty;
        long nowMs = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
        string tz = TimeZoneHelper.GetDefaultIanaTimeZoneId();
        InlineQuickAddPreview? preview = QuickAddInlineParser.TryParse(
            raw, nowMs, tz, EnumWireExtensions.ParseAckMode(_settings.DefaultAckMode));

        _pendingNlPreview = preview;
        NlPreviewPillsPanel.Children.Clear();

        if (preview is null)
        {
            NlPreviewBar.Visibility = Visibility.Collapsed;
            return;
        }

        if (preview.HasScheduleSignal)
        {
            string schedLabel = FormatInlinePreviewSchedule(preview);
            if (!string.IsNullOrEmpty(schedLabel))
            {
                NlPreviewPillsPanel.Children.Add(new SemanticBadge { Text = schedLabel, Tone = "Accent" });
            }
        }

        if (preview.HasAckSignal && preview.DetectedAckMode.HasValue)
        {
            NlPreviewPillsPanel.Children.Add(new SemanticBadge
            {
                Text = preview.DetectedAckMode.Value.ToDisplayName(),
                Tone = preview.DetectedAckMode == AckMode.Alarm ? "Danger" : "Warning"
            });
        }

        NlPreviewBar.Visibility = NlPreviewPillsPanel.Children.Count > 0 ? Visibility.Visible : Visibility.Collapsed;
    }

    private static string FormatInlinePreviewSchedule(InlineQuickAddPreview p)
    {
        return p.TriggerType switch
        {
            TriggerType.Once when p.DueAtMs.HasValue => RelativeTimeFormatter.FormatRelativeDateTime(p.DueAtMs.Value),
            TriggerType.Deadline when p.DueAtMs.HasValue => $"截止 {RelativeTimeFormatter.FormatRelativeDateTime(p.DueAtMs.Value)}",
            TriggerType.RRule when !string.IsNullOrWhiteSpace(p.RRule) => TaskSummaryFormatter.FormatRRuleSummary(p.RRule),
            TriggerType.Interval when p.IntervalDays.HasValue => $"完成后每 {p.IntervalDays.Value} 天",
            TriggerType.Timer when p.TimerMinutes.HasValue => $"倒计时 {p.TimerMinutes.Value} 分钟",
            TriggerType.Workday => "中国工作日",
            TriggerType.Lunar when p.LunarMonth.HasValue && p.LunarDay.HasValue =>
                $"农历{(p.LunarIsLeap ? "闰" : "")}{p.LunarMonth}月{p.LunarDay}日",
            _ => p.TriggerType.ToDisplayName()
        };
    }

    private void ApplyNlPreviewButton_Click(object sender, RoutedEventArgs e)
    {
        if (_pendingNlPreview is not InlineQuickAddPreview p) return;
        ApplyNlPreview(p, animate: true);
    }

    private void ApplyNlPreview(InlineQuickAddPreview p, bool animate)
    {
        TimeZoneInfo localTz = TimeZoneInfo.Local;
        _isInitializing = true;
        try
        {
            if (!string.IsNullOrWhiteSpace(p.CleanedTitle))
            {
                TitleBox.Text = p.CleanedTitle;
                TitleBox.SelectionStart = TitleBox.Text.Length;
            }

            if (p.HasScheduleSignal)
            {
                AvoidedNightBadgeRow.Visibility = Visibility.Collapsed;
                ApplyTriggerTypeSelection(p.TriggerType);

                if (p.DueAtMs.HasValue)
                {
                    DateTimeOffset zoned = TimeZoneHelper.UtcMsToZoned(p.DueAtMs.Value, localTz);
                    OnceDatePicker.Date = zoned;
                    OnceTimePicker.Time = new TimeSpan(zoned.Hour, zoned.Minute, 0);
                    DeadlineDatePicker.Date = zoned;
                    DeadlineTimePicker.Time = new TimeSpan(zoned.Hour, zoned.Minute, 0);
                    RRuleStartDatePicker.Date = zoned;
                    RRuleTimePicker.Time = new TimeSpan(zoned.Hour, zoned.Minute, 0);
                    IntervalFirstDatePicker.Date = zoned;
                }

                if (p.TimeOfDayMinutes.HasValue)
                {
                    var ts = new TimeSpan(p.TimeOfDayMinutes.Value / 60, p.TimeOfDayMinutes.Value % 60, 0);
                    RRuleTimePicker.Time = ts;
                    IntervalTimePicker.Time = ts;
                    WorkdayTimePicker.Time = ts;
                    LunarTimePicker.Time = ts;
                }

                if (p.TriggerType == TriggerType.RRule && !string.IsNullOrWhiteSpace(p.RRule))
                {
                    PopulateRRuleControls(p.RRule);
                }

                if (p.IntervalDays.HasValue)
                {
                    IntervalDaysBox.Value = Math.Clamp(p.IntervalDays.Value, 1, 3650);
                }

                if (p.TimerMinutes.HasValue)
                {
                    TimerMinutesBox.Value = Math.Clamp(p.TimerMinutes.Value, 1, 1440);
                }

                if (p.LeadReminders.Count > 0)
                {
                    ApplyLeadReminders(p.LeadReminders);
                }

                if (p.LunarMonth.HasValue && p.LunarDay.HasValue)
                {
                    LunarMonthCombo.SelectedIndex = Math.Clamp(p.LunarMonth.Value - 1, 0, 11);
                    LunarDayCombo.SelectedIndex = Math.Clamp(p.LunarDay.Value - 1, 0, 29);
                    LunarLeapCheck.IsChecked = p.LunarIsLeap;
                }
            }

            if (p.HasAckSignal && p.DetectedAckMode.HasValue)
            {
                _selectedAckMode = p.DetectedAckMode.Value;
                _userChangedAckMode = true;
            }
        }
        finally
        {
            _isInitializing = false;
        }

        _pendingNlPreview = null;
        NlPreviewBar.Visibility = Visibility.Collapsed;
        UpdateIntentVisuals(animate: animate);
        UpdateAckVisuals();
        UpdateRRulePanelsAndPreview();
        UpdatePastTimeValidation();
    }

    private void DismissNlPreviewButton_Click(object sender, RoutedEventArgs e)
    {
        _nlDismissed = true;
        _pendingNlPreview = null;
        NlPreviewBar.Visibility = Visibility.Collapsed;
    }

    // =========================================================================
    // Schedule Intent & Repeat Controls (I-05)
    // =========================================================================

    private void IntentButton_Click(object sender, RoutedEventArgs e)
    {
        if (sender is not Button btn || btn.Tag is not string intent) return;
        _selectedIntent = intent;

        if (_existingTask is null && !_userChangedAckMode)
        {
            _selectedAckMode = intent == "timer"
                ? EnumWireExtensions.ParseAckMode(_settings.TimerDefaultAckMode)
                : EnumWireExtensions.ParseAckMode(_settings.DefaultAckMode);
            UpdateAckVisuals();
        }

        UpdateIntentVisuals(animate: true);
        UpdateRRulePanelsAndPreview();
        UpdatePastTimeValidation();
    }

    private void RepeatKindCombo_SelectionChanged(object sender, SelectionChangedEventArgs e)
    {
        if (_isInitializing) return;
        UpdateRepeatSubPanels();
        UpdateRRulePanelsAndPreview();
    }

    private void UpdateIntentVisuals(bool animate)
    {
        StyleSegmentButton(IntentOnceBtn, _selectedIntent == "once");
        StyleSegmentButton(IntentRepeatBtn, _selectedIntent == "repeat");
        StyleSegmentButton(IntentDeadlineBtn, _selectedIntent == "deadline");
        StyleSegmentButton(IntentTimerBtn, _selectedIntent == "timer");
        StyleSegmentButton(IntentInboxBtn, _selectedIntent == "inbox");

        OncePanel.Visibility = _selectedIntent == "once" ? Visibility.Visible : Visibility.Collapsed;
        RepeatPanel.Visibility = _selectedIntent == "repeat" ? Visibility.Visible : Visibility.Collapsed;
        DeadlinePanel.Visibility = _selectedIntent == "deadline" ? Visibility.Visible : Visibility.Collapsed;
        TimerPanel.Visibility = _selectedIntent == "timer" ? Visibility.Visible : Visibility.Collapsed;
        InboxPanel.Visibility = _selectedIntent == "inbox" ? Visibility.Visible : Visibility.Collapsed;

        UpdateRepeatSubPanels();

        TriggerType type = GetSelectedTriggerType();
        AckSectionPanel.Visibility = type == TriggerType.Inbox ? Visibility.Collapsed : Visibility.Visible;
        AddCustomLeadRow.Visibility = type == TriggerType.Deadline ? Visibility.Visible : Visibility.Collapsed;
        CalendarModeCombo.Visibility = type is TriggerType.Inbox or TriggerType.Timer
            ? Visibility.Collapsed
            : Visibility.Visible;

        UpdateNagVisibility();

        if (animate)
        {
            UIElement active = _selectedIntent switch
            {
                "once" => OncePanel,
                "repeat" => RepeatPanel,
                "deadline" => DeadlinePanel,
                "timer" => TimerPanel,
                _ => InboxPanel
            };
            MotionHelper.AnimateFadeSlideIn(active, offsetY: 8, durationMs: 180);
        }
    }

    private void UpdateRepeatSubPanels()
    {
        if (_selectedIntent != "repeat") return;
        int idx = RepeatKindCombo.SelectedIndex;
        bool isRRule = idx is 0 or 1 or 2 or 3 or 7;
        RRuleSubPanel.Visibility = isRRule ? Visibility.Visible : Visibility.Collapsed;
        IntervalSubPanel.Visibility = idx == 4 ? Visibility.Visible : Visibility.Collapsed;
        WorkdaySubPanel.Visibility = idx == 5 ? Visibility.Visible : Visibility.Collapsed;
        LunarSubPanel.Visibility = idx == 6 ? Visibility.Visible : Visibility.Collapsed;
    }

    private void StyleSegmentButton(Button btn, bool selected)
    {
        btn.Background = selected
            ? ThemeResourceLookup.GetBrush(this, "CardElevatedBrush")
            : new SolidColorBrush(Colors.Transparent);
        btn.Foreground = selected
            ? ThemeResourceLookup.GetBrush(this, "TextPrimaryBrush")
            : ThemeResourceLookup.GetBrush(this, "TextSecondaryBrush");
        btn.FontWeight = selected ? FontWeights.SemiBold : FontWeights.Normal;
    }

    private void AckSegment_Click(object sender, RoutedEventArgs e)
    {
        if (sender is not Button btn || btn.Tag is not string tag) return;
        _userChangedAckMode = true;
        _selectedAckMode = EnumWireExtensions.ParseAckMode(tag);
        UpdateAckVisuals();
    }

    private void UpdateAckVisuals()
    {
        StyleSegmentButton(AckNotifyBtn, _selectedAckMode == AckMode.Notify);
        StyleSegmentButton(AckConfirmBtn, _selectedAckMode == AckMode.Confirm);
        StyleSegmentButton(AckAlarmBtn, _selectedAckMode == AckMode.Alarm);
        AckDescriptionText.Text = ActionCopyCatalog.FormatAckTooltip(_selectedAckMode);
        UpdateNagVisibility();
    }

    private void UpdateNagVisibility()
    {
        TriggerType type = GetSelectedTriggerType();
        NagPolicyPanel.Visibility = type != TriggerType.Inbox && _selectedAckMode is AckMode.Confirm or AckMode.Alarm
            ? Visibility.Visible
            : Visibility.Collapsed;
    }

    // =========================================================================
    // N-22: Past-Time Validation
    // =========================================================================

    private void OnceDateOrTime_Changed(CalendarDatePicker sender, CalendarDatePickerDateChangedEventArgs args)
    {
        if (_isInitializing) return;
        AvoidedNightBadgeRow.Visibility = Visibility.Collapsed;
        UpdatePastTimeValidation();
    }

    private void OnceDateOrTime_TimeChanged(object sender, TimePickerValueChangedEventArgs e)
    {
        if (_isInitializing) return;
        AvoidedNightBadgeRow.Visibility = Visibility.Collapsed;
        UpdatePastTimeValidation();
    }

    private void DeadlineDateOrTime_Changed(CalendarDatePicker sender, CalendarDatePickerDateChangedEventArgs args)
    {
        if (_isInitializing) return;
        UpdatePastTimeValidation();
    }

    private void DeadlineDateOrTime_TimeChanged(object sender, TimePickerValueChangedEventArgs e)
    {
        if (_isInitializing) return;
        UpdatePastTimeValidation();
    }

    private void DeadlineLeadCheck_Click(object sender, RoutedEventArgs e) => UpdatePastTimeValidation();

    private void UpdatePastTimeValidation()
    {
        TriggerType type = GetSelectedTriggerType();
        long nowMs = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
        string tzId = _existingTask?.Timezone ?? TimeZoneHelper.GetDefaultIanaTimeZoneId();
        TimeZoneInfo tz = TimeZoneHelper.ResolveTimeZone(tzId);

        if (type == TriggerType.Once)
        {
            long dueMs = CombineDateAndTime(OnceDatePicker.Date, OnceTimePicker.Time, tz);
            bool isPast = dueMs < nowMs - 30_000L;
            PastTimeWarningBanner.Visibility = isPast ? Visibility.Visible : Visibility.Collapsed;
            PastTimeWarningText.Text = "提醒时间已过，保存后将立即提醒";
            PastLeadHintText.Visibility = Visibility.Collapsed;
        }
        else if (type == TriggerType.Deadline)
        {
            long dueMs = CombineDateAndTime(DeadlineDatePicker.Date, DeadlineTimePicker.Time, tz);
            bool isPast = dueMs < nowMs - 30_000L;
            PastTimeWarningBanner.Visibility = isPast ? Visibility.Visible : Visibility.Collapsed;
            PastTimeWarningText.Text = "截止时间已过，保存后将立即提醒";

            List<int> leads = CollectSelectedLeadReminders();
            int pastLeads = leads.Count(m => dueMs - m * 60_000L < nowMs);
            if (!isPast && pastLeads > 0)
            {
                PastLeadHintText.Text = $"提示：其中 {pastLeads} 项提前提醒节点时间已过，将自动跳过。";
                PastLeadHintText.Visibility = Visibility.Visible;
            }
            else
            {
                PastLeadHintText.Visibility = Visibility.Collapsed;
            }
        }
        else
        {
            PastTimeWarningBanner.Visibility = Visibility.Collapsed;
            PastLeadHintText.Visibility = Visibility.Collapsed;
        }
    }

    private void MoveToTomorrowButton_Click(object sender, RoutedEventArgs e)
    {
        string tzId = _existingTask?.Timezone ?? TimeZoneHelper.GetDefaultIanaTimeZoneId();
        TimeZoneInfo tz = TimeZoneHelper.ResolveTimeZone(tzId);
        DateTimeOffset tomorrow = TimeZoneHelper.UtcMsToZoned(DateTimeOffset.UtcNow.ToUnixTimeMilliseconds(), tz).AddDays(1);

        if (_selectedIntent == "once")
        {
            OnceDatePicker.Date = tomorrow;
        }
        else if (_selectedIntent == "deadline")
        {
            DeadlineDatePicker.Date = tomorrow;
        }

        UpdatePastTimeValidation();
    }

    // =========================================================================
    // RRULE Handling (01 §10: preserve BYMONTH/BYSETPOS, hide Interval/Count on custom)
    // =========================================================================

    private void PopulateRRuleControls(string rrule)
    {
        string upper = rrule.Trim().ToUpperInvariant();
        if (upper.StartsWith("RRULE:", StringComparison.Ordinal))
        {
            upper = upper["RRULE:".Length..];
        }

        var parts = new Dictionary<string, string>(StringComparer.OrdinalIgnoreCase);
        foreach (string kv in upper.Split(';', StringSplitOptions.RemoveEmptyEntries | StringSplitOptions.TrimEntries))
        {
            int eq = kv.IndexOf('=');
            if (eq > 0)
            {
                parts[kv[..eq]] = kv[(eq + 1)..];
            }
        }

        if (parts.TryGetValue("INTERVAL", out string? intStr) && int.TryParse(intStr, out int interval))
        {
            RRuleIntervalBox.Value = Math.Max(1, interval);
        }

        if (parts.TryGetValue("COUNT", out string? countStr) && int.TryParse(countStr, out int count))
        {
            RRuleCountBox.Value = Math.Max(0, count);
        }

        // 01 §10: Any rule containing UNTIL / WKST / BYMONTH / BYSETPOS / ordinal BYDAY / multi-value BYMONTHDAY
        // routes to custom mode so round-tripping never silently strips parameters.
        bool hasAdvanced = parts.ContainsKey("UNTIL") ||
                           parts.ContainsKey("WKST") ||
                           parts.ContainsKey("BYMONTH") ||
                           parts.ContainsKey("BYSETPOS") ||
                           (parts.TryGetValue("BYDAY", out string? bd) && bd.Any(char.IsDigit)) ||
                           (parts.TryGetValue("BYMONTHDAY", out string? bmd) && bmd.Contains(','));

        if (hasAdvanced)
        {
            RepeatKindCombo.SelectedIndex = 7; // rrule_custom
            RRuleCustomBox.Text = upper;
            return;
        }

        string freq = parts.GetValueOrDefault("FREQ", "DAILY");
        switch (freq)
        {
            case "DAILY":
                RepeatKindCombo.SelectedIndex = 0;
                break;
            case "WEEKLY":
                RepeatKindCombo.SelectedIndex = 1;
                string daysStr = parts.GetValueOrDefault("BYDAY", string.Empty);
                var days = daysStr.Split(',', StringSplitOptions.RemoveEmptyEntries).ToHashSet(StringComparer.OrdinalIgnoreCase);
                DayMo.IsChecked = days.Contains("MO");
                DayTu.IsChecked = days.Contains("TU");
                DayWe.IsChecked = days.Contains("WE");
                DayTh.IsChecked = days.Contains("TH");
                DayFr.IsChecked = days.Contains("FR");
                DaySa.IsChecked = days.Contains("SA");
                DaySu.IsChecked = days.Contains("SU");
                break;
            case "MONTHLY":
                RepeatKindCombo.SelectedIndex = 2;
                if (parts.TryGetValue("BYMONTHDAY", out string? md))
                {
                    if (md == "-1")
                    {
                        RRuleLastDayCheck.IsChecked = true;
                    }
                    else if (int.TryParse(md, out int dayVal))
                    {
                        RRuleLastDayCheck.IsChecked = false;
                        RRuleMonthDayBox.Value = Math.Clamp(dayVal, 1, 31);
                    }
                }
                break;
            case "YEARLY":
                RepeatKindCombo.SelectedIndex = 3;
                break;
            default:
                RepeatKindCombo.SelectedIndex = 7;
                RRuleCustomBox.Text = upper;
                break;
        }
    }

    private void RRuleFieldChanged(NumberBox sender, NumberBoxValueChangedEventArgs args)
    {
        if (_isInitializing) return;
        UpdateRRulePanelsAndPreview();
    }

    private void RRuleDayToggle_Click(object sender, RoutedEventArgs e) => UpdateRRulePanelsAndPreview();
    private void RRuleCustomBox_TextChanged(object sender, TextChangedEventArgs e) => UpdateRRulePanelsAndPreview();

    private void UpdateRRulePanelsAndPreview()
    {
        int idx = RepeatKindCombo.SelectedIndex;
        bool isCustom = idx == 7;
        // 01 §10: Hide Interval/Count inputs in custom RRULE mode so users aren't misled by unused fields.
        RRuleIntervalCountRow.Visibility = isCustom ? Visibility.Collapsed : Visibility.Visible;
        RRuleWeeklyDaysPanel.Visibility = idx == 1 ? Visibility.Visible : Visibility.Collapsed;
        RRuleMonthlyPanel.Visibility = idx == 2 ? Visibility.Visible : Visibility.Collapsed;
        RRuleCustomBox.Visibility = isCustom ? Visibility.Visible : Visibility.Collapsed;
        RRuleMonthDayBox.IsEnabled = RRuleLastDayCheck.IsChecked != true;

        string built = BuildRRuleString();
        if (idx == 1 && !HasAnyWeekdayChecked())
        {
            RRulePreviewText.Text = "请至少选择一个重复星期";
        }
        else if (string.IsNullOrWhiteSpace(built))
        {
            RRulePreviewText.Text = "请输入有效的自定义重复表达式";
        }
        else
        {
            RRulePreviewText.Text = $"重复规律：{TaskSummaryFormatter.FormatRRuleSummary(built)}";
        }
    }

    private bool HasAnyWeekdayChecked() =>
        DayMo.IsChecked == true || DayTu.IsChecked == true || DayWe.IsChecked == true ||
        DayTh.IsChecked == true || DayFr.IsChecked == true || DaySa.IsChecked == true ||
        DaySu.IsChecked == true;

    private string BuildRRuleString()
    {
        int idx = RepeatKindCombo.SelectedIndex;
        if (idx == 7)
        {
            string raw = RRuleCustomBox.Text?.Trim() ?? string.Empty;
            if (raw.StartsWith("RRULE:", StringComparison.OrdinalIgnoreCase))
            {
                raw = raw["RRULE:".Length..].Trim();
            }

            return raw;
        }

        int interval = double.IsNaN(RRuleIntervalBox.Value) ? 1 : Math.Clamp((int)Math.Round(RRuleIntervalBox.Value), 1, 99);
        int count = double.IsNaN(RRuleCountBox.Value) ? 0 : Math.Clamp((int)Math.Round(RRuleCountBox.Value), 0, 999);

        var parts = new List<string>();
        switch (idx)
        {
            case 0:
                parts.Add("FREQ=DAILY");
                break;
            case 1:
                parts.Add("FREQ=WEEKLY");
                var days = new List<string>();
                if (DayMo.IsChecked == true) days.Add("MO");
                if (DayTu.IsChecked == true) days.Add("TU");
                if (DayWe.IsChecked == true) days.Add("WE");
                if (DayTh.IsChecked == true) days.Add("TH");
                if (DayFr.IsChecked == true) days.Add("FR");
                if (DaySa.IsChecked == true) days.Add("SA");
                if (DaySu.IsChecked == true) days.Add("SU");
                if (days.Count > 0) parts.Add($"BYDAY={string.Join(",", days)}");
                break;
            case 2:
                parts.Add("FREQ=MONTHLY");
                if (RRuleLastDayCheck.IsChecked == true)
                {
                    parts.Add("BYMONTHDAY=-1");
                }
                else
                {
                    int day = double.IsNaN(RRuleMonthDayBox.Value) ? 1 : Math.Clamp((int)Math.Round(RRuleMonthDayBox.Value), 1, 31);
                    parts.Add($"BYMONTHDAY={day}");
                }
                break;
            case 3:
                parts.Add("FREQ=YEARLY");
                break;
        }

        if (interval > 1) parts.Add($"INTERVAL={interval}");
        if (count > 0) parts.Add($"COUNT={count}");
        return string.Join(";", parts);
    }

    private void TimerQuickChip_Click(object sender, RoutedEventArgs e)
    {
        if (sender is Button btn && btn.Tag is string s && int.TryParse(s, out int min))
        {
            TimerMinutesBox.Value = min;
        }
    }

    // =========================================================================
    // F-29: Subtasks (Check, Double-Click Inline Rename, Up/Down Reorder, Delete)
    // =========================================================================

    private void AddSubtaskButton_Click(object sender, RoutedEventArgs e) => AddPendingSubtask();

    private void NewSubtaskBox_PreviewKeyDown(object sender, KeyRoutedEventArgs e)
    {
        if (e.Key == VirtualKey.Enter)
        {
            e.Handled = true;
            AddPendingSubtask();
        }
    }

    private void AddPendingSubtask()
    {
        string text = NewSubtaskBox.Text?.Trim() ?? string.Empty;
        if (string.IsNullOrEmpty(text)) return;

        _subtasks.Add(new SubtaskItem(UuidV7Generator.Shared.NextString(), text, false, _subtasks.Count));
        NewSubtaskBox.Text = string.Empty;
        RebuildSubtasksUi();
    }

    private void MoveSubtask(int fromIndex, int delta)
    {
        int toIndex = fromIndex + delta;
        if (fromIndex < 0 || fromIndex >= _subtasks.Count || toIndex < 0 || toIndex >= _subtasks.Count)
        {
            return;
        }

        (_subtasks[fromIndex], _subtasks[toIndex]) = (_subtasks[toIndex], _subtasks[fromIndex]);
        ReindexSubtasks();
        RebuildSubtasksUi();
    }

    private void ReindexSubtasks()
    {
        for (int i = 0; i < _subtasks.Count; i++)
        {
            _subtasks[i] = _subtasks[i] with { SortOrder = i };
        }
    }

    private void RebuildSubtasksUi()
    {
        SubtasksListPanel.Children.Clear();
        for (int i = 0; i < _subtasks.Count; i++)
        {
            SubtaskItem item = _subtasks[i];
            int capturedIndex = i;

            var row = new Grid { ColumnSpacing = 4 };
            row.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });
            row.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });

            if (_editingSubtaskIndex == capturedIndex)
            {
                var editBox = new TextBox
                {
                    Text = item.Title,
                    CornerRadius = new CornerRadius(6)
                };
                AutomationProperties.SetName(editBox, "编辑子任务标题");

                void CommitRename()
                {
                    string next = editBox.Text?.Trim() ?? string.Empty;
                    if (!string.IsNullOrEmpty(next) && capturedIndex < _subtasks.Count)
                    {
                        _subtasks[capturedIndex] = _subtasks[capturedIndex] with { Title = next };
                    }

                    _editingSubtaskIndex = -1;
                    RebuildSubtasksUi();
                }

                editBox.PreviewKeyDown += (_, ke) =>
                {
                    if (ke.Key == VirtualKey.Enter)
                    {
                        ke.Handled = true;
                        CommitRename();
                    }
                    else if (ke.Key == VirtualKey.Escape)
                    {
                        ke.Handled = true;
                        _editingSubtaskIndex = -1;
                        RebuildSubtasksUi();
                    }
                };
                editBox.LostFocus += (_, _) =>
                {
                    if (_editingSubtaskIndex == capturedIndex) CommitRename();
                };
                editBox.Loaded += (_, _) =>
                {
                    editBox.Focus(FocusState.Programmatic);
                    editBox.SelectAll();
                };
                Grid.SetColumn(editBox, 0);
                row.Children.Add(editBox);
            }
            else
            {
                var labelText = new TextBlock
                {
                    Text = item.Title,
                    TextWrapping = TextWrapping.Wrap,
                    TextDecorations = item.Done ? TextDecorations.Strikethrough : TextDecorations.None,
                    Opacity = item.Done ? 0.52 : 1.0
                };
                ToolTipService.SetToolTip(labelText, "双击可重命名子任务");
                labelText.DoubleTapped += (_, de) =>
                {
                    de.Handled = true;
                    _editingSubtaskIndex = capturedIndex;
                    RebuildSubtasksUi();
                };

                var cb = new CheckBox
                {
                    Content = labelText,
                    IsChecked = item.Done,
                    MinWidth = 0
                };
                AutomationProperties.SetName(cb, $"子任务：{item.Title}");
                cb.Checked += (_, _) =>
                {
                    _subtasks[capturedIndex] = _subtasks[capturedIndex] with { Done = true };
                    labelText.TextDecorations = TextDecorations.Strikethrough;
                    labelText.Opacity = 0.52;
                };
                cb.Unchecked += (_, _) =>
                {
                    _subtasks[capturedIndex] = _subtasks[capturedIndex] with { Done = false };
                    labelText.TextDecorations = TextDecorations.None;
                    labelText.Opacity = 1.0;
                };
                cb.PreviewKeyDown += (_, ke) =>
                {
                    CoreVirtualKeyStates alt = InputKeyboardSource.GetKeyStateForCurrentThread(VirtualKey.Menu);
                    if ((alt & CoreVirtualKeyStates.Down) == CoreVirtualKeyStates.Down)
                    {
                        if (ke.Key == VirtualKey.Up) { ke.Handled = true; MoveSubtask(capturedIndex, -1); }
                        else if (ke.Key == VirtualKey.Down) { ke.Handled = true; MoveSubtask(capturedIndex, 1); }
                    }
                };
                Grid.SetColumn(cb, 0);
                row.Children.Add(cb);
            }

            var actions = new StackPanel { Orientation = Orientation.Horizontal, Spacing = 2, VerticalAlignment = VerticalAlignment.Center };

            var renameBtn = new Button
            {
                Content = new FontIcon { Glyph = "\uE70F", FontSize = 11 },
                Style = Application.Current.Resources["IosSubtleIconButtonStyle"] as Style
            };
            ToolTipService.SetToolTip(renameBtn, "重命名");
            AutomationProperties.SetName(renameBtn, $"重命名子任务「{item.Title}」");
            renameBtn.Click += (_, _) =>
            {
                _editingSubtaskIndex = capturedIndex;
                RebuildSubtasksUi();
            };

            var upBtn = new Button
            {
                Content = new FontIcon { Glyph = "\uE74A", FontSize = 11 },
                Style = Application.Current.Resources["IosSubtleIconButtonStyle"] as Style,
                IsEnabled = capturedIndex > 0
            };
            ToolTipService.SetToolTip(upBtn, "上移 (Alt+↑)");
            AutomationProperties.SetName(upBtn, $"上移子任务「{item.Title}」");
            upBtn.Click += (_, _) => MoveSubtask(capturedIndex, -1);

            var downBtn = new Button
            {
                Content = new FontIcon { Glyph = "\uE74B", FontSize = 11 },
                Style = Application.Current.Resources["IosSubtleIconButtonStyle"] as Style,
                IsEnabled = capturedIndex < _subtasks.Count - 1
            };
            ToolTipService.SetToolTip(downBtn, "下移 (Alt+↓)");
            AutomationProperties.SetName(downBtn, $"下移子任务「{item.Title}」");
            downBtn.Click += (_, _) => MoveSubtask(capturedIndex, 1);

            var delBtn = new Button
            {
                Content = new FontIcon { Glyph = "\uE711", FontSize = 11 },
                Style = Application.Current.Resources["IosSubtleIconButtonStyle"] as Style
            };
            ToolTipService.SetToolTip(delBtn, "移除子任务");
            AutomationProperties.SetName(delBtn, $"移除子任务「{item.Title}」");
            delBtn.Click += (_, _) =>
            {
                _subtasks.RemoveAt(capturedIndex);
                _editingSubtaskIndex = -1;
                ReindexSubtasks();
                RebuildSubtasksUi();
            };

            actions.Children.Add(renameBtn);
            actions.Children.Add(upBtn);
            actions.Children.Add(downBtn);
            actions.Children.Add(delBtn);
            Grid.SetColumn(actions, 1);

            row.Children.Add(actions);
            SubtasksListPanel.Children.Add(row);
        }
    }

    // =========================================================================
    // U-06 / U-07: Colored Tags UI
    // =========================================================================

    private void AddTagButton_Click(object sender, RoutedEventArgs e) => _ = CreateAndSelectTagAsync();

    private void NewTagBox_PreviewKeyDown(object sender, KeyRoutedEventArgs e)
    {
        if (e.Key == VirtualKey.Enter)
        {
            e.Handled = true;
            _ = CreateAndSelectTagAsync();
        }
    }

    private async Task CreateAndSelectTagAsync()
    {
        string name = NewTagBox.Text?.Trim() ?? string.Empty;
        if (string.IsNullOrEmpty(name)) return;

        try
        {
            // U-07 / N-16: Repository auto-picks the least-used color from the 8-color iOS palette when colorHex is null.
            TagItem tag = await _repository.CreateOrGetTagAsync(name, colorHex: null);
            if (_allTags.All(t => t.Id != tag.Id))
            {
                _allTags.Add(tag);
            }

            _selectedTagIds.Add(tag.Id);
            NewTagBox.Text = string.Empty;
            RebuildTagsUi();
        }
        catch (Exception ex)
        {
            UserFacingErrorInfo err = UserFacingError.From(ex, "创建标签");
            ShowError(err.FriendlyMessage);
        }
    }

    private void RebuildTagsUi()
    {
        TagsWrapPanel.Children.Clear();
        if (_allTags.Count == 0)
        {
            TagsWrapPanel.Children.Add(new TextBlock
            {
                Text = "暂无标签，可在下方快速新建",
                Style = Application.Current.Resources["CaptionTextStyle"] as Style,
                Foreground = ThemeResourceLookup.GetBrush(this, "TextTertiaryBrush")
            });
            return;
        }

        foreach (TagItem tag in _allTags)
        {
            string tagId = tag.Id;
            Color tagColor = TagBadgeItem.ParseColorOrDefault(tag.ColorHex);
            bool isChecked = _selectedTagIds.Contains(tagId);

            var checkIcon = new FontIcon
            {
                Glyph = "\uE73E",
                FontSize = 10,
                Foreground = new SolidColorBrush(tagColor),
                Visibility = isChecked ? Visibility.Visible : Visibility.Collapsed,
                VerticalAlignment = VerticalAlignment.Center
            };
            var dot = new Ellipse
            {
                Width = 7,
                Height = 7,
                Fill = new SolidColorBrush(tagColor),
                Visibility = isChecked ? Visibility.Collapsed : Visibility.Visible,
                VerticalAlignment = VerticalAlignment.Center
            };
            var textBlock = new TextBlock
            {
                Text = tag.Name,
                Style = Application.Current.Resources["CaptionTextStyle"] as Style,
                VerticalAlignment = VerticalAlignment.Center
            };

            var contentPanel = new StackPanel
            {
                Orientation = Orientation.Horizontal,
                Spacing = 6,
                VerticalAlignment = VerticalAlignment.Center
            };
            contentPanel.Children.Add(checkIcon);
            contentPanel.Children.Add(dot);
            contentPanel.Children.Add(textBlock);

            bool isDark = ThemeResourceLookup.ResolveEffectiveIsDark(ActualTheme);
            Color readableTagFg = isDark
                ? Color.FromArgb(
                    255,
                    (byte)Math.Round(tagColor.R + (255 - tagColor.R) * 0.36),
                    (byte)Math.Round(tagColor.G + (255 - tagColor.G) * 0.36),
                    (byte)Math.Round(tagColor.B + (255 - tagColor.B) * 0.36))
                : Color.FromArgb(
                    255,
                    (byte)Math.Round(tagColor.R + (20 - tagColor.R) * 0.34),
                    (byte)Math.Round(tagColor.G + (20 - tagColor.G) * 0.34),
                    (byte)Math.Round(tagColor.B + (24 - tagColor.B) * 0.34));
            var checkedBg = new SolidColorBrush(Color.FromArgb(isDark ? (byte)64 : (byte)42, tagColor.R, tagColor.G, tagColor.B));
            var checkedHoverBg = new SolidColorBrush(Color.FromArgb(isDark ? (byte)86 : (byte)62, tagColor.R, tagColor.G, tagColor.B));
            var checkedPressedBg = new SolidColorBrush(Color.FromArgb(isDark ? (byte)102 : (byte)78, tagColor.R, tagColor.G, tagColor.B));
            var checkedBorder = new SolidColorBrush(tagColor);
            var checkedFg = new SolidColorBrush(readableTagFg);

            checkIcon.Foreground = checkedFg;

            var tb = new ToggleButton
            {
                Content = contentPanel,
                IsChecked = isChecked,
                CornerRadius = new CornerRadius(8),
                Padding = new Thickness(10, 4, 10, 4)
            };
            // Override WinUI ToggleButton Checked visual state resources so Accent blue fill never obscures colored tag text!
            tb.Resources["ToggleButtonBackgroundChecked"] = checkedBg;
            tb.Resources["ToggleButtonBackgroundCheckedPointerOver"] = checkedHoverBg;
            tb.Resources["ToggleButtonBackgroundCheckedPressed"] = checkedPressedBg;
            tb.Resources["ToggleButtonBorderBrushChecked"] = checkedBorder;
            tb.Resources["ToggleButtonBorderBrushCheckedPointerOver"] = checkedBorder;
            tb.Resources["ToggleButtonBorderBrushCheckedPressed"] = checkedBorder;
            tb.Resources["ToggleButtonForegroundChecked"] = checkedFg;
            tb.Resources["ToggleButtonForegroundCheckedPointerOver"] = checkedFg;
            tb.Resources["ToggleButtonForegroundCheckedPressed"] = checkedFg;
            AutomationProperties.SetName(tb, $"标签：{tag.Name}");

            void ApplyTagToggleVisual(bool selected)
            {
                checkIcon.Visibility = selected ? Visibility.Visible : Visibility.Collapsed;
                dot.Visibility = selected ? Visibility.Collapsed : Visibility.Visible;
                if (selected)
                {
                    tb.Background = checkedBg;
                    tb.BorderBrush = checkedBorder;
                    tb.BorderThickness = new Thickness(1.5);
                    textBlock.Foreground = checkedFg;
                    textBlock.FontWeight = FontWeights.SemiBold;
                }
                else
                {
                    tb.Background = ThemeResourceLookup.GetBrush(this, "CardElevatedBrush");
                    tb.BorderBrush = ThemeResourceLookup.GetBrush(this, "CardBorderBrush");
                    tb.BorderThickness = new Thickness(1);
                    textBlock.Foreground = ThemeResourceLookup.GetBrush(this, "TextPrimaryBrush");
                    textBlock.FontWeight = FontWeights.Normal;
                }
            }

            ApplyTagToggleVisual(isChecked);
            tb.Checked += (_, _) =>
            {
                _selectedTagIds.Add(tagId);
                ApplyTagToggleVisual(true);
            };
            tb.Unchecked += (_, _) =>
            {
                _selectedTagIds.Remove(tagId);
                ApplyTagToggleVisual(false);
            };
            TagsWrapPanel.Children.Add(tb);
        }
    }

    // =========================================================================
    // Shortcuts (Ctrl+S / Ctrl+Enter), Draft Protection (N-01), Save/Archive/Delete
    // =========================================================================

    private void RootContentGrid_PreviewKeyDown(object sender, KeyRoutedEventArgs e)
    {
        CoreVirtualKeyStates ctrl = InputKeyboardSource.GetKeyStateForCurrentThread(VirtualKey.Control);
        bool isCtrl = (ctrl & CoreVirtualKeyStates.Down) == CoreVirtualKeyStates.Down;
        if (isCtrl && e.Key is VirtualKey.S or VirtualKey.Enter)
        {
            e.Handled = true;
            _ = SaveAndCloseProgrammaticallyAsync();
        }
    }

    private async Task SaveAndCloseProgrammaticallyAsync()
    {
        if (_isSaving || (_existingTask is not null && !_tagsLoaded))
        {
            return;
        }

        if (await TrySaveAsync())
        {
            Hide();
        }
    }

    private void ContentDialog_Closing(ContentDialog sender, ContentDialogClosingEventArgs args)
    {
        if (WasSaved || WasDeleted || WasArchiveToggled || _confirmedDiscard || _isSaving)
        {
            return;
        }

        if (args.Result != ContentDialogResult.Primary && IsDirty())
        {
            args.Cancel = true;
            ConfirmFlyoutHelper.ShowDestructiveConfirm(
                TitleBox,
                title: "放弃未保存的修改？",
                description: "你已对当前待办做了修改，关闭将丢失这些改动。",
                confirmText: "放弃修改",
                onConfirmed: () =>
                {
                    _confirmedDiscard = true;
                    Hide();
                });
        }
    }

    private bool IsDirty() =>
        !string.Equals(CaptureDraftSnapshot(), _initialSnapshot, StringComparison.Ordinal);

    private string CaptureDraftSnapshot()
    {
        var sb = new StringBuilder();
        sb.Append(TitleBox.Text?.Trim()).Append('|')
          .Append(NotesBox.Text?.Trim()).Append('|')
          .Append(_selectedIntent).Append('|')
          .Append(RepeatKindCombo.SelectedIndex).Append('|')
          .Append(OnceDatePicker.Date?.ToString("yyyyMMdd")).Append('|')
          .Append(OnceTimePicker.Time).Append('|')
          .Append(RRuleStartDatePicker.Date?.ToString("yyyyMMdd")).Append('|')
          .Append(RRuleTimePicker.Time).Append('|')
          .Append(BuildRRuleString()).Append('|')
          .Append(IntervalDaysBox.Value).Append('|')
          .Append(IntervalTimePicker.Time).Append('|')
          .Append(IntervalFirstDatePicker.Date?.ToString("yyyyMMdd")).Append('|')
          .Append(TimerMinutesBox.Value).Append('|')
          .Append(DeadlineDatePicker.Date?.ToString("yyyyMMdd")).Append('|')
          .Append(DeadlineTimePicker.Time).Append('|')
          .Append(string.Join(",", CollectSelectedLeadReminders())).Append('|')
          .Append(LunarMonthCombo.SelectedIndex).Append('|')
          .Append(LunarDayCombo.SelectedIndex).Append('|')
          .Append(LunarLeapCheck.IsChecked).Append('|')
          .Append(LunarTimePicker.Time).Append('|')
          .Append(WorkdayTimePicker.Time).Append('|')
          .Append(_selectedAckMode).Append('|')
          .Append(NagIntervalBox.Value).Append('|')
          .Append(NagMaxCountBox.Value).Append('|')
          .Append(GraceMinutesBox.Value).Append('|')
          .Append(CalendarModeCombo.SelectedIndex).Append('|')
          .Append(string.Join(",", _subtasks.Select(s => $"{s.Id}:{s.Title}:{s.Done}"))).Append('|')
          .Append(string.Join(",", _selectedTagIds.OrderBy(x => x, StringComparer.Ordinal)));
        return sb.ToString();
    }

    private async void ContentDialog_PrimaryButtonClick(ContentDialog sender, ContentDialogButtonClickEventArgs args)
    {
        if (_isSaving || (_existingTask is not null && !_tagsLoaded))
        {
            args.Cancel = true;
            return;
        }

        ContentDialogButtonClickDeferral deferral = args.GetDeferral();
        try
        {
            bool saved = await TrySaveAsync();
            if (!saved)
            {
                args.Cancel = true;
            }
        }
        finally
        {
            deferral.Complete();
        }
    }

    private async Task<bool> TrySaveAsync()
    {
        if (_isSaving) return false;
        _isSaving = true;
        IsPrimaryButtonEnabled = false;
        try
        {
            ValidationInfoBar.IsOpen = false;
            string title = TitleBox.Text?.Trim() ?? string.Empty;
            if (string.IsNullOrEmpty(title))
            {
                ShowError("请输入待办标题。");
                return false;
            }

            TriggerType trigger = GetSelectedTriggerType();
            string tzId = _existingTask?.Timezone ?? TimeZoneHelper.GetDefaultIanaTimeZoneId();
            TimeZoneInfo tz = TimeZoneHelper.ResolveTimeZone(tzId);

            TaskItem draft = _existingTask is null
                ? new TaskItem()
                : new TaskItem
                {
                    Id = _existingTask.Id,
                    Archived = _existingTask.Archived,
                    CreatedAtMs = _existingTask.CreatedAtMs,
                    UpdatedAtMs = _existingTask.UpdatedAtMs,
                    Hlc = _existingTask.Hlc,
                    Deleted = _existingTask.Deleted,
                    LocalSeq = _existingTask.LocalSeq
                };

            draft.Title = title;
            draft.Notes = NotesBox.Text?.Trim() ?? string.Empty;
            draft.TriggerType = trigger;
            draft.Timezone = tzId;

            draft.RRule = null;
            draft.IntervalDays = null;
            draft.TimerMinutes = null;
            draft.DueAtMs = null;
            draft.TimeOfDayMinutes = null;
            draft.LeadRemindersJson = "[]";
            draft.LunarMonth = null;
            draft.LunarDay = null;
            draft.LunarIsLeap = false;

            switch (trigger)
            {
                case TriggerType.Once:
                    draft.DueAtMs = CombineDateAndTime(OnceDatePicker.Date, OnceTimePicker.Time, tz);
                    break;

                case TriggerType.RRule:
                {
                    if (RepeatKindCombo.SelectedIndex == 1 && !HasAnyWeekdayChecked())
                    {
                        ShowError("每周重复请至少选择一个星期。");
                        return false;
                    }

                    string rule = BuildRRuleString();
                    if (!RecurrenceEngine.TryValidateRRule(rule, out string? ruleErr))
                    {
                        ShowError(ruleErr ?? "请输入有效的重复规则。");
                        return false;
                    }

                    draft.RRule = rule;
                    draft.DueAtMs = CombineDateAndTime(RRuleStartDatePicker.Date, RRuleTimePicker.Time, tz);
                    draft.TimeOfDayMinutes = RRuleTimePicker.Time.Hours * 60 + RRuleTimePicker.Time.Minutes;
                    break;
                }

                case TriggerType.Interval:
                    draft.IntervalDays = double.IsNaN(IntervalDaysBox.Value) ? 1 : Math.Max(1, (int)Math.Round(IntervalDaysBox.Value));
                    draft.TimeOfDayMinutes = IntervalTimePicker.Time.Hours * 60 + IntervalTimePicker.Time.Minutes;
                    draft.DueAtMs = CombineDateAndTime(IntervalFirstDatePicker.Date, IntervalTimePicker.Time, tz);
                    break;

                case TriggerType.Timer:
                    draft.TimerMinutes = double.IsNaN(TimerMinutesBox.Value) ? 30 : Math.Max(1, (int)Math.Round(TimerMinutesBox.Value));
                    break;

                case TriggerType.Deadline:
                    draft.DueAtMs = CombineDateAndTime(DeadlineDatePicker.Date, DeadlineTimePicker.Time, tz);
                    draft.SetLeadReminders(CollectSelectedLeadReminders());
                    break;

                case TriggerType.Lunar:
                    draft.LunarMonth = Math.Clamp(LunarMonthCombo.SelectedIndex + 1, 1, 12);
                    draft.LunarDay = Math.Clamp(LunarDayCombo.SelectedIndex + 1, 1, 30);
                    draft.LunarIsLeap = LunarLeapCheck.IsChecked == true;
                    draft.TimeOfDayMinutes = LunarTimePicker.Time.Hours * 60 + LunarTimePicker.Time.Minutes;
                    break;

                case TriggerType.Workday:
                    draft.TimeOfDayMinutes = WorkdayTimePicker.Time.Hours * 60 + WorkdayTimePicker.Time.Minutes;
                    break;

                case TriggerType.Inbox:
                    break;
            }

            // 01 §10: Inbox always resets AckMode to Notify and CalendarMode to Off.
            draft.AckMode = trigger == TriggerType.Inbox ? AckMode.Notify : _selectedAckMode;

            int nagInterval = double.IsNaN(NagIntervalBox.Value) ? 10 : Math.Clamp((int)Math.Round(NagIntervalBox.Value), 1, 240);
            int nagMax = double.IsNaN(NagMaxCountBox.Value) ? 6 : Math.Clamp((int)Math.Round(NagMaxCountBox.Value), 0, 100);
            int graceMin = double.IsNaN(GraceMinutesBox.Value) ? 120 : Math.Clamp((int)Math.Round(GraceMinutesBox.Value), 0, 1440);
            draft.SetNagPolicy(new NagPolicy(nagInterval, nagMax, graceMin));

            draft.CalendarMode = trigger is TriggerType.Inbox or TriggerType.Timer
                ? CalendarMode.Off
                : CalendarModeCombo.SelectedIndex switch
                {
                    0 => CalendarMode.Off,
                    2 => CalendarMode.Remind,
                    _ => CalendarMode.Display
                };

            ReindexSubtasks();
            draft.SetSubtasks(_subtasks);

            List<string> tagIds = _selectedTagIds.ToList();
            TaskItem savedTask;
            if (_existingTask is null)
            {
                savedTask = await _repository.CreateTaskAsync(draft, tagIds);
            }
            else
            {
                savedTask = await _repository.UpdateTaskAsync(draft, tagIds);
            }

            WasSaved = true;
            SavedTaskId = savedTask.Id;
            SavedTaskTitle = savedTask.Title;
            SavedTriggerType = savedTask.TriggerType;
            return true;
        }
        catch (Exception ex)
        {
            UserFacingErrorInfo err = UserFacingError.From(ex, "保存任务");
            ShowError(err.FriendlyMessage);
            return false;
        }
        finally
        {
            _isSaving = false;
            if (!WasSaved)
            {
                IsPrimaryButtonEnabled = true;
            }
        }
    }

    private void ArchiveButton_Click(object sender, RoutedEventArgs e)
    {
        if (_existingTask is null) return;
        bool nextArchived = !_existingTask.Archived;
        string actionWord = nextArchived ? "归档" : "恢复";

        // N-34: Prompt save-before-archive if draft has unsaved changes.
        if (IsDirty())
        {
            ConfirmFlyoutHelper.ShowDestructiveConfirm(
                ArchiveButton,
                title: $"保存修改并{actionWord}？",
                description: "你已修改了此任务内容，确认后将先保存修改再切换归档状态。",
                confirmText: $"保存并{actionWord}",
                onConfirmedAsync: async () =>
                {
                    if (await TrySaveAsync())
                    {
                        await _repository.SetTaskArchivedAsync(_existingTask.Id, nextArchived);
                        WasArchiveToggled = true;
                        Hide();
                    }
                });
            return;
        }

        string taskId = _existingTask.Id;
        string title = _existingTask.Title;
        UiSafe.Run(async () =>
        {
            TaskArchiveUndoToken? undoToken = await _repository.SetTaskArchivedWithUndoAsync(taskId, nextArchived);
            MainWindow.ShowUndoBanner(ActionCopyCatalog.FormatArchived(title, nextArchived), undoToken);
            WasArchiveToggled = true;
            Hide();
        }, "切换归档状态");
    }

    private void DeleteButton_Click(object sender, RoutedEventArgs e)
    {
        if (_existingTask is null) return;
        string taskId = _existingTask.Id;
        string title = _existingTask.Title;

        ConfirmFlyoutHelper.ShowDestructiveConfirm(
            DeleteButton,
            title: "确认删除此任务？",
            description: $"将删除「{title}」，删除后仍可通过撤销恢复。",
            confirmText: "确认删除",
            onConfirmedAsync: async () =>
            {
                TaskDeleteUndoToken? undoToken = await _repository.SoftDeleteTaskWithUndoAsync(taskId);
                MainWindow.ShowUndoBanner(ActionCopyCatalog.FormatDeleted(title), undoToken);
                WasDeleted = true;
                Hide();
            });
    }

    private List<int> CollectSelectedLeadReminders()
    {
        var leads = new List<int>(_customLeadReminders);
        if (Lead3DaysCheck.IsChecked == true) leads.Add(4320);
        if (Lead1DayCheck.IsChecked == true) leads.Add(1440);
        if (Lead2HoursCheck.IsChecked == true) leads.Add(120);
        if (Lead30MinCheck.IsChecked == true) leads.Add(30);
        return leads.Distinct().OrderDescending().ToList();
    }

    private TriggerType GetSelectedTriggerType()
    {
        return _selectedIntent switch
        {
            "once" => TriggerType.Once,
            "deadline" => TriggerType.Deadline,
            "timer" => TriggerType.Timer,
            "inbox" => TriggerType.Inbox,
            "repeat" => RepeatKindCombo.SelectedIndex switch
            {
                4 => TriggerType.Interval,
                5 => TriggerType.Workday,
                6 => TriggerType.Lunar,
                _ => TriggerType.RRule
            },
            _ => TriggerType.Once
        };
    }

    private void ShowError(string message)
    {
        ValidationInfoBar.Message = message;
        ValidationInfoBar.IsOpen = true;
        EditorScrollViewer.ChangeView(null, 0, null, disableAnimation: false);
    }

    private static long CombineDateAndTime(DateTimeOffset? date, TimeSpan time, TimeZoneInfo tz)
    {
        DateTimeOffset chosenDate = date ?? DateTimeOffset.Now;
        var localDate = DateOnly.FromDateTime(chosenDate.DateTime);
        int minutes = Math.Clamp(time.Hours * 60 + time.Minutes, 0, 1439);
        return TimeZoneHelper.LocalDateTimeToUtcMs(localDate, minutes, tz);
    }
}
