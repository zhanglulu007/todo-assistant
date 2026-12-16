using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Controls.Primitives;
using Microsoft.UI.Xaml.Input;
using Microsoft.UI.Xaml.Media;
using Microsoft.UI.Xaml.Shapes;
using TodoAssistant.App.Controls;
using TodoAssistant.App.ViewModels;
using TodoAssistant.Core.Data;
using TodoAssistant.Core.Identity;
using TodoAssistant.Core.Models;
using TodoAssistant.Core.Recurrence;
using TodoAssistant.Core.Settings;
using Windows.System;
using Windows.UI.Text;

namespace TodoAssistant.App.Views;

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
    private bool _isInitializing = true;
    private bool _userChangedAckMode;
    private bool _isSaving;

    public bool WasSaved { get; private set; }
    public bool WasDeleted { get; private set; }
    public bool WasArchiveToggled { get; private set; }

    public TaskEditorDialog(
        TodoRepository repository,
        AppSettings settings,
        TaskItem? existingTask = null,
        TriggerType? initialTriggerType = null)
    {
        _repository = repository;
        _settings = settings;
        _existingTask = existingTask;

        InitializeComponent();

        foreach (string m in LunarMonthLabels) LunarMonthCombo.Items.Add(m);
        foreach (string d in LunarDayLabels) LunarDayCombo.Items.Add(d);

        Loaded += OnDialogLoaded;

        InitializeDefaults(initialTriggerType);
        if (existingTask is not null)
        {
            PopulateFromExisting(existingTask);
        }

        _isInitializing = false;
        UpdateVisibleTriggerPanel(animate: false);
        UpdateRRulePanelsAndPreview();
        UpdateNagPanelVisibility();
    }

    private async void OnDialogLoaded(object sender, RoutedEventArgs e)
    {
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
        }
        catch
        {
            // Ignore transient load error.
        }
    }

    private void InitializeDefaults(TriggerType? initialTriggerType)
    {
        DateTimeOffset nowLocal = DateTimeOffset.Now;
        DateTimeOffset oneHourLater = nowLocal.AddHours(1);
        var defaultTime = new TimeSpan(oneHourLater.Hour, (oneHourLater.Minute / 5) * 5, 0);

        OnceDatePicker.Date = oneHourLater;
        OnceTimePicker.Time = defaultTime;

        RRuleStartDatePicker.Date = nowLocal;
        RRuleTimePicker.Time = new TimeSpan(9, 0, 0);
        RRulePresetCombo.SelectedIndex = 0;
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

        LunarMonthCombo.SelectedIndex = 7; // 八月
        LunarDayCombo.SelectedIndex = 14;  // 十五
        LunarTimePicker.Time = new TimeSpan(9, 0, 0);

        WorkdayTimePicker.Time = new TimeSpan(9, 0, 0);

        AckMode defaultAck = initialTriggerType == TriggerType.Timer
            ? AckMode.Confirm
            : EnumWireExtensions.ParseAckMode(_settings.DefaultAckMode);

        AckModeCombo.SelectedIndex = defaultAck switch
        {
            AckMode.Confirm => 1,
            AckMode.Alarm => 2,
            _ => 0
        };

        CalendarModeCombo.SelectedIndex = EnumWireExtensions.ParseCalendarMode(_settings.DefaultCalendarMode) switch
        {
            CalendarMode.Off => 0,
            CalendarMode.Remind => 2,
            _ => 1
        };

        NagIntervalBox.Value = _settings.DefaultNagIntervalMinutes;
        NagMaxCountBox.Value = _settings.DefaultNagMaxCount;

        TriggerType startType = initialTriggerType ?? TriggerType.Once;
        TriggerTypeCombo.SelectedIndex = TriggerTypeToIndex(startType);
        Title = startType == TriggerType.Timer ? "新建计时模板" : "新建待办";
    }

    private void PopulateFromExisting(TaskItem task)
    {
        Title = task.TriggerType == TriggerType.Timer ? "编辑计时模板" : "编辑待办";
        TitleBox.Text = task.Title;
        NotesBox.Text = task.Notes;
        TriggerTypeCombo.SelectedIndex = TriggerTypeToIndex(task.TriggerType);

        // N-19: Always display existing dates/times in the task's own IANA timezone so save round-trips never shift!
        string taskTzId = string.IsNullOrWhiteSpace(task.Timezone)
            ? TimeZoneHelper.GetDefaultIanaTimeZoneId()
            : task.Timezone;
        TimeZoneInfo taskTz = TimeZoneHelper.ResolveTimeZone(taskTzId);
        DateTimeOffset dueZoned = task.DueAtMs.HasValue
            ? TimeZoneHelper.UtcMsToZoned(task.DueAtMs.Value, taskTz)
            : TimeZoneHelper.UtcMsToZoned(DateTimeOffset.UtcNow.AddHours(1).ToUnixTimeMilliseconds(), taskTz);

        string localTzId = TimeZoneHelper.GetDefaultIanaTimeZoneId();
        TimezoneHintText.Text = string.Equals(taskTzId, localTzId, StringComparison.OrdinalIgnoreCase)
            ? $"任务时区：{taskTzId}"
            : $"任务时区：{taskTzId}（与本机时区 {localTzId} 不同，时间按任务时区显示与保存）";
        TimezoneHintText.Visibility = Visibility.Visible;

        int todMin = Math.Clamp(task.TimeOfDayMinutes ?? (dueZoned.Hour * 60 + dueZoned.Minute), 0, 1439);
        var todSpan = new TimeSpan(todMin / 60, todMin % 60, 0);

        OnceDatePicker.Date = dueZoned;
        OnceTimePicker.Time = new TimeSpan(dueZoned.Hour, dueZoned.Minute, 0);

        RRuleStartDatePicker.Date = dueZoned;
        RRuleTimePicker.Time = new TimeSpan(dueZoned.Hour, dueZoned.Minute, 0);
        if (!string.IsNullOrWhiteSpace(task.RRule))
        {
            PopulateRRuleControls(task.RRule);
        }

        IntervalDaysBox.Value = Math.Max(1, task.IntervalDays ?? 7);
        IntervalTimePicker.Time = todSpan;
        IntervalFirstDatePicker.Date = dueZoned;

        TimerMinutesBox.Value = Math.Max(1, task.TimerMinutes ?? 30);

        DeadlineDatePicker.Date = dueZoned;
        DeadlineTimePicker.Time = new TimeSpan(dueZoned.Hour, dueZoned.Minute, 0);

        // Preserve both preset lead reminders and custom non-preset lead reminders (zero data loss).
        IReadOnlyList<int> allLeads = task.GetLeadReminders();
        var leadSet = new HashSet<int>(allLeads);
        Lead3DaysCheck.IsChecked = leadSet.Contains(4320);
        Lead1DayCheck.IsChecked = leadSet.Contains(1440);
        Lead2HoursCheck.IsChecked = leadSet.Contains(120);
        Lead30MinCheck.IsChecked = leadSet.Contains(30);

        _customLeadReminders.Clear();
        foreach (int lead in allLeads)
        {
            if (!PresetLeadMinutes.Contains(lead))
            {
                _customLeadReminders.Add(lead);
            }
        }
        RebuildCustomLeadChips();

        LunarMonthCombo.SelectedIndex = Math.Clamp((task.LunarMonth ?? 1) - 1, 0, 11);
        LunarDayCombo.SelectedIndex = Math.Clamp((task.LunarDay ?? 1) - 1, 0, 29);
        LunarLeapCheck.IsChecked = task.LunarIsLeap;
        LunarTimePicker.Time = todSpan;

        WorkdayTimePicker.Time = todSpan;

        AckModeCombo.SelectedIndex = task.AckMode switch
        {
            AckMode.Confirm => 1,
            AckMode.Alarm => 2,
            _ => 0
        };
        _userChangedAckMode = true;

        NagPolicy policy = task.GetNagPolicy();
        NagIntervalBox.Value = policy.IntervalMinutes;
        NagMaxCountBox.Value = policy.MaxCount;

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
                FontSize = 12,
                VerticalAlignment = VerticalAlignment.Center
            });
            label.Children.Add(new FontIcon
            {
                Glyph = "\uE711",
                FontSize = 10,
                Opacity = 0.7,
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
            chipBtn.Click += (_, _) =>
            {
                _customLeadReminders.Remove(captured);
                RebuildCustomLeadChips();
            };
            CustomLeadRemindersPanel.Children.Add(chipBtn);
        }
    }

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

        bool hasAdvanced = parts.ContainsKey("UNTIL") || parts.ContainsKey("WKST") ||
            (parts.TryGetValue("BYDAY", out string? bd) && bd.Any(char.IsDigit));

        if (hasAdvanced)
        {
            RRulePresetCombo.SelectedIndex = 4;
            RRuleCustomBox.Text = upper;
            return;
        }

        string freq = parts.GetValueOrDefault("FREQ", "DAILY");
        switch (freq)
        {
            case "DAILY":
                RRulePresetCombo.SelectedIndex = 0;
                break;
            case "WEEKLY":
                RRulePresetCombo.SelectedIndex = 1;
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
                RRulePresetCombo.SelectedIndex = 2;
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
                RRulePresetCombo.SelectedIndex = 3;
                break;
            default:
                RRulePresetCombo.SelectedIndex = 4;
                RRuleCustomBox.Text = upper;
                break;
        }
    }

    private void TriggerTypeCombo_SelectionChanged(object sender, SelectionChangedEventArgs e)
    {
        if (_isInitializing) return;

        TriggerType selected = GetSelectedTriggerType();
        if (_existingTask is null && !_userChangedAckMode && selected == TriggerType.Timer)
        {
            AckModeCombo.SelectedIndex = 1; // Timer defaults to confirm per spec
        }

        UpdateVisibleTriggerPanel(animate: true);
    }

    private void UpdateVisibleTriggerPanel(bool animate)
    {
        TriggerType type = GetSelectedTriggerType();

        OncePanel.Visibility = type == TriggerType.Once ? Visibility.Visible : Visibility.Collapsed;
        RRulePanel.Visibility = type == TriggerType.RRule ? Visibility.Visible : Visibility.Collapsed;
        IntervalPanel.Visibility = type == TriggerType.Interval ? Visibility.Visible : Visibility.Collapsed;
        TimerPanel.Visibility = type == TriggerType.Timer ? Visibility.Visible : Visibility.Collapsed;
        DeadlinePanel.Visibility = type == TriggerType.Deadline ? Visibility.Visible : Visibility.Collapsed;
        LunarPanel.Visibility = type == TriggerType.Lunar ? Visibility.Visible : Visibility.Collapsed;
        WorkdayPanel.Visibility = type == TriggerType.Workday ? Visibility.Visible : Visibility.Collapsed;
        InboxPanel.Visibility = type == TriggerType.Inbox ? Visibility.Visible : Visibility.Collapsed;

        PolicyPanel.Visibility = type == TriggerType.Inbox ? Visibility.Collapsed : Visibility.Visible;

        bool showCalendarSync = type is not TriggerType.Inbox and not TriggerType.Timer;
        CalendarModeCombo.Visibility = showCalendarSync ? Visibility.Visible : Visibility.Collapsed;
        CalendarModeColumn.Width = showCalendarSync ? new GridLength(1, GridUnitType.Star) : new GridLength(0);

        if (animate)
        {
            UIElement activePanel = type switch
            {
                TriggerType.Once => OncePanel,
                TriggerType.RRule => RRulePanel,
                TriggerType.Interval => IntervalPanel,
                TriggerType.Timer => TimerPanel,
                TriggerType.Deadline => DeadlinePanel,
                TriggerType.Lunar => LunarPanel,
                TriggerType.Workday => WorkdayPanel,
                _ => InboxPanel
            };
            MotionHelper.AnimateFadeSlideIn(activePanel, offsetY: 8, durationMs: 180);
        }
    }

    private void RRulePresetCombo_SelectionChanged(object sender, SelectionChangedEventArgs e)
    {
        if (_isInitializing) return;
        UpdateRRulePanelsAndPreview();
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
        int idx = RRulePresetCombo.SelectedIndex;
        RRuleWeeklyDaysPanel.Visibility = idx == 1 ? Visibility.Visible : Visibility.Collapsed;
        RRuleMonthlyPanel.Visibility = idx == 2 ? Visibility.Visible : Visibility.Collapsed;
        RRuleCustomBox.Visibility = idx == 4 ? Visibility.Visible : Visibility.Collapsed;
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
            string human = TaskSummaryFormatter.FormatRRuleSummary(built);
            RRulePreviewText.Text = $"重复规律：{human}";
        }
    }

    private bool HasAnyWeekdayChecked() =>
        DayMo.IsChecked == true || DayTu.IsChecked == true || DayWe.IsChecked == true ||
        DayTh.IsChecked == true || DayFr.IsChecked == true || DaySa.IsChecked == true ||
        DaySu.IsChecked == true;

    private string BuildRRuleString()
    {
        if (RRulePresetCombo.SelectedIndex == 4)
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
        switch (RRulePresetCombo.SelectedIndex)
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
                if (days.Count > 0)
                {
                    parts.Add($"BYDAY={string.Join(",", days)}");
                }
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

        if (interval > 1)
        {
            parts.Add($"INTERVAL={interval}");
        }

        if (count > 0)
        {
            parts.Add($"COUNT={count}");
        }

        return string.Join(";", parts);
    }

    private void TimerQuickChip_Click(object sender, RoutedEventArgs e)
    {
        if (sender is Button btn && btn.Tag is string s && int.TryParse(s, out int min))
        {
            TimerMinutesBox.Value = min;
        }
    }

    private void AckModeCombo_SelectionChanged(object sender, SelectionChangedEventArgs e)
    {
        if (!_isInitializing)
        {
            _userChangedAckMode = true;
        }

        UpdateNagPanelVisibility();
    }

    private void UpdateNagPanelVisibility()
    {
        NagPolicyPanel.Visibility = AckModeCombo.SelectedIndex is 1 or 2
            ? Visibility.Visible
            : Visibility.Collapsed;
    }

    // =========================================================================
    // Subtasks UI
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

    private void RebuildSubtasksUi()
    {
        SubtasksListPanel.Children.Clear();
        for (int i = 0; i < _subtasks.Count; i++)
        {
            SubtaskItem item = _subtasks[i];
            int capturedIndex = i;

            var row = new Grid { ColumnSpacing = 8 };
            row.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });
            row.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });

            var labelText = new TextBlock
            {
                Text = item.Title,
                TextWrapping = TextWrapping.Wrap,
                TextDecorations = item.Done ? TextDecorations.Strikethrough : TextDecorations.None,
                Opacity = item.Done ? 0.52 : 1.0
            };

            var cb = new CheckBox
            {
                Content = labelText,
                IsChecked = item.Done,
                MinWidth = 0
            };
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
            Grid.SetColumn(cb, 0);

            var delBtn = new Button
            {
                Content = new FontIcon { Glyph = "\uE711", FontSize = 11 },
                Style = Application.Current.Resources["IosSubtleIconButtonStyle"] as Style,
                VerticalAlignment = VerticalAlignment.Center
            };
            ToolTipService.SetToolTip(delBtn, "移除子任务");
            delBtn.Click += (_, _) =>
            {
                _subtasks.RemoveAt(capturedIndex);
                RebuildSubtasksUi();
            };
            Grid.SetColumn(delBtn, 1);

            row.Children.Add(cb);
            row.Children.Add(delBtn);
            SubtasksListPanel.Children.Add(row);
        }
    }

    // =========================================================================
    // Tags UI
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
            string color = TagBadgeItem.Palette[_allTags.Count % TagBadgeItem.Palette.Length];
            TagItem tag = await _repository.CreateOrGetTagAsync(name, color);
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
            ShowError($"创建标签失败：{ex.Message}");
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
                FontSize = 12,
                Foreground = ThemeResourceLookup.GetBrush(this, "TextTertiaryBrush")
            });
            return;
        }

        foreach (TagItem tag in _allTags)
        {
            string tagId = tag.Id;
            var dot = new Ellipse
            {
                Width = 7,
                Height = 7,
                Fill = new SolidColorBrush(TagBadgeItem.ParseColorOrDefault(tag.ColorHex)),
                VerticalAlignment = VerticalAlignment.Center
            };
            var contentPanel = new StackPanel
            {
                Orientation = Orientation.Horizontal,
                Spacing = 6,
                VerticalAlignment = VerticalAlignment.Center
            };
            contentPanel.Children.Add(dot);
            contentPanel.Children.Add(new TextBlock
            {
                Text = tag.Name,
                FontSize = 12,
                VerticalAlignment = VerticalAlignment.Center
            });

            var tb = new ToggleButton
            {
                Content = contentPanel,
                IsChecked = _selectedTagIds.Contains(tagId),
                CornerRadius = new CornerRadius(8),
                Padding = new Thickness(10, 4, 10, 4)
            };
            tb.Checked += (_, _) => _selectedTagIds.Add(tagId);
            tb.Unchecked += (_, _) => _selectedTagIds.Remove(tagId);
            TagsWrapPanel.Children.Add(tb);
        }
    }

    // =========================================================================
    // Save / Archive / Delete (Non-mutating draft + Inline Flyout Delete Confirm)
    // =========================================================================

    private async void ContentDialog_PrimaryButtonClick(ContentDialog sender, ContentDialogButtonClickEventArgs args)
    {
        // N-29: Prevent double-submit during async save deferral by disabling PrimaryButton immediately.
        if (_isSaving)
        {
            args.Cancel = true;
            return;
        }

        _isSaving = true;
        IsPrimaryButtonEnabled = false;
        ContentDialogButtonClickDeferral deferral = args.GetDeferral();
        try
        {
            ValidationInfoBar.IsOpen = false;
            string title = TitleBox.Text?.Trim() ?? string.Empty;
            if (string.IsNullOrEmpty(title))
            {
                ShowError("请输入待办标题。");
                args.Cancel = true;
                return;
            }

            TriggerType trigger = GetSelectedTriggerType();
            string tzId = _existingTask?.Timezone ?? TimeZoneHelper.GetDefaultIanaTimeZoneId();
            TimeZoneInfo tz = TimeZoneHelper.ResolveTimeZone(tzId);

            // Build a detached draft copy so failed validation or DB error never mutates _existingTask in memory.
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
                    if (RRulePresetCombo.SelectedIndex == 1 && !HasAnyWeekdayChecked())
                    {
                        ShowError("每周重复请至少选择一个星期。");
                        args.Cancel = true;
                        return;
                    }

                    string rule = BuildRRuleString();
                    if (!RecurrenceEngine.TryValidateRRule(rule, out string? ruleErr))
                    {
                        ShowError(ruleErr ?? "请输入有效的重复规则。");
                        args.Cancel = true;
                        return;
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
                {
                    draft.DueAtMs = CombineDateAndTime(DeadlineDatePicker.Date, DeadlineTimePicker.Time, tz);
                    var leads = new List<int>(_customLeadReminders);
                    if (Lead3DaysCheck.IsChecked == true) leads.Add(4320);
                    if (Lead1DayCheck.IsChecked == true) leads.Add(1440);
                    if (Lead2HoursCheck.IsChecked == true) leads.Add(120);
                    if (Lead30MinCheck.IsChecked == true) leads.Add(30);
                    draft.SetLeadReminders(leads);
                    break;
                }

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

            draft.AckMode = AckModeCombo.SelectedIndex switch
            {
                1 => AckMode.Confirm,
                2 => AckMode.Alarm,
                _ => AckMode.Notify
            };

            int nagInterval = double.IsNaN(NagIntervalBox.Value) ? 10 : Math.Clamp((int)Math.Round(NagIntervalBox.Value), 1, 240);
            int nagMax = double.IsNaN(NagMaxCountBox.Value) ? 6 : Math.Clamp((int)Math.Round(NagMaxCountBox.Value), 0, 100);
            draft.SetNagPolicy(new NagPolicy(nagInterval, nagMax, 120));

            draft.CalendarMode = trigger is TriggerType.Inbox or TriggerType.Timer
                ? CalendarMode.Off
                : CalendarModeCombo.SelectedIndex switch
                {
                    0 => CalendarMode.Off,
                    2 => CalendarMode.Remind,
                    _ => CalendarMode.Display
                };

            draft.SetSubtasks(_subtasks);

            List<string> tagIds = _selectedTagIds.ToList();
            if (_existingTask is null)
            {
                await _repository.CreateTaskAsync(draft, tagIds);
            }
            else
            {
                await _repository.UpdateTaskAsync(draft, tagIds);
            }

            WasSaved = true;
        }
        catch (Exception ex)
        {
            ShowError($"保存失败：{ex.Message}");
            args.Cancel = true;
        }
        finally
        {
            _isSaving = false;
            if (args.Cancel)
            {
                IsPrimaryButtonEnabled = true;
            }

            deferral.Complete();
        }
    }

    private void ArchiveButton_Click(object sender, RoutedEventArgs e)
    {
        if (_existingTask is null) return;
        TodoAssistant.App.Services.UiSafe.Run(async () =>
        {
            await _repository.SetTaskArchivedAsync(_existingTask.Id, !_existingTask.Archived);
            WasArchiveToggled = true;
            Hide();
        }, "切换归档状态");
    }

    private void DeleteButton_Click(object sender, RoutedEventArgs e)
    {
        if (_existingTask is null) return;

        // Inline Flyout confirmation (NEVER nest ContentDialog inside ContentDialog in WinUI 3!)
        ConfirmFlyoutHelper.ShowDestructiveConfirm(
            DeleteButton,
            title: "确认删除此任务？",
            description: $"将删除「{_existingTask.Title}」并同步到其他已配对设备。",
            confirmText: "确认删除",
            onConfirmedAsync: async () =>
            {
                await _repository.SoftDeleteTaskAsync(_existingTask.Id);
                WasDeleted = true;
                Hide();
            });
    }

    private void ShowError(string message)
    {
        ValidationInfoBar.Message = message;
        ValidationInfoBar.IsOpen = true;
        EditorScrollViewer.ChangeView(null, 0, null, disableAnimation: false);
    }

    private TriggerType GetSelectedTriggerType() => TriggerTypeCombo.SelectedIndex switch
    {
        0 => TriggerType.Once,
        1 => TriggerType.RRule,
        2 => TriggerType.Interval,
        3 => TriggerType.Timer,
        4 => TriggerType.Deadline,
        5 => TriggerType.Lunar,
        6 => TriggerType.Workday,
        7 => TriggerType.Inbox,
        _ => TriggerType.Once
    };

    private static int TriggerTypeToIndex(TriggerType type) => type switch
    {
        TriggerType.Once => 0,
        TriggerType.RRule => 1,
        TriggerType.Interval => 2,
        TriggerType.Timer => 3,
        TriggerType.Deadline => 4,
        TriggerType.Lunar => 5,
        TriggerType.Workday => 6,
        TriggerType.Inbox => 7,
        _ => 0
    };

    private static long CombineDateAndTime(DateTimeOffset? date, TimeSpan time, TimeZoneInfo tz)
    {
        DateTimeOffset chosenDate = date ?? DateTimeOffset.Now;
        var localDate = DateOnly.FromDateTime(chosenDate.DateTime);
        int minutes = Math.Clamp(time.Hours * 60 + time.Minutes, 0, 1439);
        return TimeZoneHelper.LocalDateTimeToUtcMs(localDate, minutes, tz);
    }
}
