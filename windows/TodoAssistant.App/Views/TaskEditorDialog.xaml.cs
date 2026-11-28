using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Controls.Primitives;
using Microsoft.UI.Xaml.Input;
using TodoAssistant.Core.Data;
using TodoAssistant.Core.Identity;
using TodoAssistant.Core.Models;
using TodoAssistant.Core.Recurrence;
using TodoAssistant.Core.Settings;
using Windows.System;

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

    private static readonly string[] TagPalette =
        ["#2563EB", "#059669", "#D97706", "#DC2626", "#7C3AED", "#0891B2", "#DB2777"];

    private readonly TodoRepository _repository;
    private readonly AppSettings _settings;
    private readonly TaskItem? _existingTask;
    private readonly List<SubtaskItem> _subtasks = [];
    private readonly List<TagItem> _allTags = [];
    private readonly HashSet<string> _selectedTagIds = new(StringComparer.Ordinal);
    private bool _isInitializing = true;
    private bool _userChangedAckMode;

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
        UpdateVisibleTriggerPanel();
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
        Title = "编辑待办";
        TitleBox.Text = task.Title;
        NotesBox.Text = task.Notes;
        TriggerTypeCombo.SelectedIndex = TriggerTypeToIndex(task.TriggerType);

        DateTimeOffset dueLocal = task.DueAtMs.HasValue
            ? DateTimeOffset.FromUnixTimeMilliseconds(task.DueAtMs.Value).ToLocalTime()
            : DateTimeOffset.Now.AddHours(1);

        int todMin = Math.Clamp(task.TimeOfDayMinutes ?? (dueLocal.Hour * 60 + dueLocal.Minute), 0, 1439);
        var todSpan = new TimeSpan(todMin / 60, todMin % 60, 0);

        OnceDatePicker.Date = dueLocal;
        OnceTimePicker.Time = new TimeSpan(dueLocal.Hour, dueLocal.Minute, 0);

        RRuleStartDatePicker.Date = dueLocal;
        RRuleTimePicker.Time = new TimeSpan(dueLocal.Hour, dueLocal.Minute, 0);
        if (!string.IsNullOrWhiteSpace(task.RRule))
        {
            PopulateRRuleControls(task.RRule);
        }

        IntervalDaysBox.Value = Math.Max(1, task.IntervalDays ?? 7);
        IntervalTimePicker.Time = todSpan;
        IntervalFirstDatePicker.Date = dueLocal;

        TimerMinutesBox.Value = Math.Max(1, task.TimerMinutes ?? 30);

        DeadlineDatePicker.Date = dueLocal;
        DeadlineTimePicker.Time = new TimeSpan(dueLocal.Hour, dueLocal.Minute, 0);
        var leads = new HashSet<int>(task.GetLeadReminders());
        Lead3DaysCheck.IsChecked = leads.Contains(4320);
        Lead1DayCheck.IsChecked = leads.Contains(1440);
        Lead2HoursCheck.IsChecked = leads.Contains(120);
        Lead30MinCheck.IsChecked = leads.Contains(30);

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
        ArchiveButton.Content = task.Archived ? "取消归档" : "归档任务";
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

        // If advanced clauses (UNTIL, WKST, ordinal BYDAY like 1MO) exist, open in custom mode to preserve exact rule.
        bool hasAdvanced = parts.ContainsKey("UNTIL") || parts.ContainsKey("WKST") ||
            (parts.TryGetValue("BYDAY", out string? bd) && bd.Any(char.IsDigit));

        if (hasAdvanced)
        {
            RRulePresetCombo.SelectedIndex = 4; // custom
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

        UpdateVisibleTriggerPanel();
    }

    private void UpdateVisibleTriggerPanel()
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
        RRulePreviewText.Text = string.IsNullOrEmpty(built) ? string.Empty : $"规则预览：RRULE:{built}";
    }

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

    private void NewSubtaskBox_KeyDown(object sender, KeyRoutedEventArgs e)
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

            var cb = new CheckBox
            {
                Content = item.Title,
                IsChecked = item.Done,
                MinWidth = 0
            };
            cb.Checked += (_, _) => _subtasks[capturedIndex] = _subtasks[capturedIndex] with { Done = true };
            cb.Unchecked += (_, _) => _subtasks[capturedIndex] = _subtasks[capturedIndex] with { Done = false };
            Grid.SetColumn(cb, 0);

            var delBtn = new Button
            {
                Content = "移除",
                FontSize = 12,
                Padding = new Thickness(8, 2, 8, 2)
            };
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

    private void NewTagBox_KeyDown(object sender, KeyRoutedEventArgs e)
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
            string color = TagPalette[_allTags.Count % TagPalette.Length];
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
                Opacity = 0.65
            });
            return;
        }

        foreach (TagItem tag in _allTags)
        {
            string tagId = tag.Id;
            var tb = new ToggleButton
            {
                Content = $"#{tag.Name}",
                IsChecked = _selectedTagIds.Contains(tagId),
                Padding = new Thickness(10, 4, 10, 4),
                FontSize = 12
            };
            tb.Checked += (_, _) => _selectedTagIds.Add(tagId);
            tb.Unchecked += (_, _) => _selectedTagIds.Remove(tagId);
            TagsWrapPanel.Children.Add(tb);
        }
    }

    // =========================================================================
    // Save / Archive / Delete
    // =========================================================================

    private async void ContentDialog_PrimaryButtonClick(ContentDialog sender, ContentDialogButtonClickEventArgs args)
    {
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

            TaskItem target = _existingTask ?? new TaskItem();
            target.Title = title;
            target.Notes = NotesBox.Text?.Trim() ?? string.Empty;
            target.TriggerType = trigger;
            target.Timezone = tzId;

            // Reset trigger-specific fields before setting current trigger values.
            target.RRule = null;
            target.IntervalDays = null;
            target.TimerMinutes = null;
            target.DueAtMs = null;
            target.TimeOfDayMinutes = null;
            target.LeadRemindersJson = "[]";
            target.LunarMonth = null;
            target.LunarDay = null;
            target.LunarIsLeap = false;

            switch (trigger)
            {
                case TriggerType.Once:
                    target.DueAtMs = CombineDateAndTime(OnceDatePicker.Date, OnceTimePicker.Time, tz);
                    break;

                case TriggerType.RRule:
                {
                    string rule = BuildRRuleString();
                    if (string.IsNullOrWhiteSpace(rule))
                    {
                        ShowError("请输入有效的 RRULE 重复规则。");
                        args.Cancel = true;
                        return;
                    }

                    target.RRule = rule;
                    target.DueAtMs = CombineDateAndTime(RRuleStartDatePicker.Date, RRuleTimePicker.Time, tz);
                    target.TimeOfDayMinutes = RRuleTimePicker.Time.Hours * 60 + RRuleTimePicker.Time.Minutes;
                    break;
                }

                case TriggerType.Interval:
                    target.IntervalDays = double.IsNaN(IntervalDaysBox.Value) ? 1 : Math.Max(1, (int)Math.Round(IntervalDaysBox.Value));
                    target.TimeOfDayMinutes = IntervalTimePicker.Time.Hours * 60 + IntervalTimePicker.Time.Minutes;
                    target.DueAtMs = CombineDateAndTime(IntervalFirstDatePicker.Date, IntervalTimePicker.Time, tz);
                    break;

                case TriggerType.Timer:
                    target.TimerMinutes = double.IsNaN(TimerMinutesBox.Value) ? 30 : Math.Max(1, (int)Math.Round(TimerMinutesBox.Value));
                    break;

                case TriggerType.Deadline:
                {
                    target.DueAtMs = CombineDateAndTime(DeadlineDatePicker.Date, DeadlineTimePicker.Time, tz);
                    var leads = new List<int>();
                    if (Lead3DaysCheck.IsChecked == true) leads.Add(4320);
                    if (Lead1DayCheck.IsChecked == true) leads.Add(1440);
                    if (Lead2HoursCheck.IsChecked == true) leads.Add(120);
                    if (Lead30MinCheck.IsChecked == true) leads.Add(30);
                    target.SetLeadReminders(leads);
                    break;
                }

                case TriggerType.Lunar:
                    target.LunarMonth = Math.Clamp(LunarMonthCombo.SelectedIndex + 1, 1, 12);
                    target.LunarDay = Math.Clamp(LunarDayCombo.SelectedIndex + 1, 1, 30);
                    target.LunarIsLeap = LunarLeapCheck.IsChecked == true;
                    target.TimeOfDayMinutes = LunarTimePicker.Time.Hours * 60 + LunarTimePicker.Time.Minutes;
                    break;

                case TriggerType.Workday:
                    target.TimeOfDayMinutes = WorkdayTimePicker.Time.Hours * 60 + WorkdayTimePicker.Time.Minutes;
                    break;

                case TriggerType.Inbox:
                    break;
            }

            target.AckMode = AckModeCombo.SelectedIndex switch
            {
                1 => AckMode.Confirm,
                2 => AckMode.Alarm,
                _ => AckMode.Notify
            };

            int nagInterval = double.IsNaN(NagIntervalBox.Value) ? 10 : Math.Clamp((int)Math.Round(NagIntervalBox.Value), 1, 240);
            int nagMax = double.IsNaN(NagMaxCountBox.Value) ? 6 : Math.Clamp((int)Math.Round(NagMaxCountBox.Value), 0, 100);
            target.SetNagPolicy(new NagPolicy(nagInterval, nagMax, 120));

            target.CalendarMode = CalendarModeCombo.SelectedIndex switch
            {
                0 => CalendarMode.Off,
                2 => CalendarMode.Remind,
                _ => CalendarMode.Display
            };

            target.SetSubtasks(_subtasks);

            List<string> tagIds = _selectedTagIds.ToList();
            if (_existingTask is null)
            {
                await _repository.CreateTaskAsync(target, tagIds);
            }
            else
            {
                await _repository.UpdateTaskAsync(target, tagIds);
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
            deferral.Complete();
        }
    }

    private async void ArchiveButton_Click(object sender, RoutedEventArgs e)
    {
        if (_existingTask is null) return;
        await _repository.SetTaskArchivedAsync(_existingTask.Id, !_existingTask.Archived);
        WasArchiveToggled = true;
        Hide();
    }

    private async void DeleteButton_Click(object sender, RoutedEventArgs e)
    {
        if (_existingTask is null) return;
        await _repository.SoftDeleteTaskAsync(_existingTask.Id);
        WasDeleted = true;
        Hide();
    }

    private void ShowError(string message)
    {
        ValidationInfoBar.Message = message;
        ValidationInfoBar.IsOpen = true;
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
