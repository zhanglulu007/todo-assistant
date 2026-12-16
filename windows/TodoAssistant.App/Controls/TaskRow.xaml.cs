using Microsoft.UI;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Automation;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Controls.Primitives;
using Microsoft.UI.Xaml.Documents;
using Microsoft.UI.Xaml.Input;
using Microsoft.UI.Xaml.Media;
using TodoAssistant.App.ViewModels;
using TodoAssistant.Core.Models;
using TodoAssistant.Core.Recurrence;
using TodoAssistant.Presentation;
using Windows.UI.Text;

namespace TodoAssistant.App.Controls;

public sealed record TaskRowActionArgs(
    string TaskId,
    string? OccurrenceId,
    IReadOnlyList<string> AllOccurrenceIds,
    string Title,
    TaskItem Task,
    Occurrence? Occurrence,
    FrameworkElement Anchor);

public sealed record TaskRowSnoozeArgs(
    TaskRowActionArgs Target,
    string PresetKey,
    int? Minutes = null,
    long? ExplicitTargetMs = null);

/// <summary>
/// U-05 / U-06 / I-07: Unified grouped task row component used across Today and Plan pages.
/// Supports both OccurrenceDisplayItem and TaskListDisplayItem, hover-revealed actions + identical right-click menu,
/// 52px-indented divider, clickable TagChips, selection indicator bar, and full UIA AutomationProperties.Name.
/// </summary>
public sealed partial class TaskRow : UserControl
{
    public static readonly DependencyProperty OccurrenceItemProperty =
        DependencyProperty.Register(nameof(OccurrenceItem), typeof(OccurrenceDisplayItem), typeof(TaskRow),
            new PropertyMetadata(null, OnDataChanged));

    public static readonly DependencyProperty TaskItemProperty =
        DependencyProperty.Register(nameof(TaskItem), typeof(TaskListDisplayItem), typeof(TaskRow),
            new PropertyMetadata(null, OnDataChanged));

    public static readonly DependencyProperty IsSelectedRowProperty =
        DependencyProperty.Register(nameof(IsSelectedRow), typeof(bool), typeof(TaskRow),
            new PropertyMetadata(false, OnVisualStateChanged));

    public static readonly DependencyProperty ShowDividerProperty =
        DependencyProperty.Register(nameof(ShowDivider), typeof(bool), typeof(TaskRow),
            new PropertyMetadata(true, OnVisualStateChanged));

    public static readonly DependencyProperty ShowInlineSubtasksProperty =
        DependencyProperty.Register(nameof(ShowInlineSubtasks), typeof(bool), typeof(TaskRow),
            new PropertyMetadata(true, OnDataChanged));

    public static readonly DependencyProperty HighlightQueryProperty =
        DependencyProperty.Register(nameof(HighlightQuery), typeof(string), typeof(TaskRow),
            new PropertyMetadata(string.Empty, OnDataChanged));

    public static readonly DependencyProperty ShowSelectOptionProperty =
        DependencyProperty.Register(nameof(ShowSelectOption), typeof(bool), typeof(TaskRow),
            new PropertyMetadata(false));

    public event EventHandler<TaskRowActionArgs>? CheckClicked;
    public event EventHandler<TaskRowActionArgs>? RowClicked;
    public event EventHandler<TaskRowActionArgs>? RowDoubleClicked;
    public event EventHandler<TaskRowActionArgs>? EditRequested;
    public event EventHandler<TaskRowActionArgs>? SkipRequested;
    public event EventHandler<TaskRowActionArgs>? StartTimerRequested;
    public event EventHandler<TaskRowActionArgs>? ArchiveToggleRequested;
    public event EventHandler<TaskRowActionArgs>? DeleteRequested;
    public event EventHandler<TaskRowActionArgs>? RescheduleRequested;
    public event EventHandler<TaskRowActionArgs>? SelectModeRequested;
    public event EventHandler<TaskRowSnoozeArgs>? SnoozeRequested;
    public event EventHandler<TaskRowSnoozeArgs>? ScheduleInboxRequested;
    public event EventHandler<SubtaskRowItem>? SubtaskToggled;
    public event EventHandler<TagBadgeItem>? TagFilterClicked;

    private bool _isHovered;
    private bool _isPressed;
    private bool _isMenuOpen;
    private bool _isChecking;

    public OccurrenceDisplayItem? OccurrenceItem
    {
        get => (OccurrenceDisplayItem?)GetValue(OccurrenceItemProperty);
        set => SetValue(OccurrenceItemProperty, value);
    }

    public TaskListDisplayItem? TaskItem
    {
        get => (TaskListDisplayItem?)GetValue(TaskItemProperty);
        set => SetValue(TaskItemProperty, value);
    }

    public bool IsSelectedRow
    {
        get => (bool)GetValue(IsSelectedRowProperty);
        set => SetValue(IsSelectedRowProperty, value);
    }

    public bool ShowDivider
    {
        get => (bool)GetValue(ShowDividerProperty);
        set => SetValue(ShowDividerProperty, value);
    }

    public bool ShowInlineSubtasks
    {
        get => (bool)GetValue(ShowInlineSubtasksProperty);
        set => SetValue(ShowInlineSubtasksProperty, value);
    }

    public string HighlightQuery
    {
        get => (string)(GetValue(HighlightQueryProperty) ?? string.Empty);
        set => SetValue(HighlightQueryProperty, value);
    }

    public bool ShowSelectOption
    {
        get => (bool)GetValue(ShowSelectOptionProperty);
        set => SetValue(ShowSelectOptionProperty, value);
    }

    public TaskRow()
    {
        InitializeComponent();
        ThemeResourceLookup.SetHandCursor(BodyHitArea);
        Loaded += (_, _) =>
        {
            BindData();
            UpdateRowStateVisuals();
        };
        ActualThemeChanged += (_, _) => UpdateRowStateVisuals();
    }

    private static void OnDataChanged(DependencyObject d, DependencyPropertyChangedEventArgs e)
    {
        if (d is TaskRow row)
        {
            row.BindData();
            row.UpdateRowStateVisuals();
        }
    }

    private static void OnVisualStateChanged(DependencyObject d, DependencyPropertyChangedEventArgs e)
    {
        if (d is TaskRow row)
        {
            row.UpdateRowStateVisuals();
        }
    }

    private void BindData()
    {
        MetaPanel.Children.Clear();
        InlineSubtasksPanel.Children.Clear();

        if (OccurrenceItem is OccurrenceDisplayItem occItem)
        {
            BindOccurrenceItem(occItem);
        }
        else if (TaskItem is TaskListDisplayItem taskItem)
        {
            BindTaskListItem(taskItem);
        }

        ApplySearchHighlight(TitleBlock, HighlightQuery);
        ApplySearchHighlight(NotesBlock, HighlightQuery);
    }

    private void ApplySearchHighlight(TextBlock block, string query)
    {
        block.TextHighlighters.Clear();
        string trimmed = query?.Trim() ?? string.Empty;
        string text = block.Text ?? string.Empty;
        if (string.IsNullOrEmpty(trimmed) || string.IsNullOrEmpty(text))
        {
            return;
        }

        var highlighter = new TextHighlighter
        {
            Background = ThemeResourceLookup.GetBrush(this, "WarningSoftBgBrush"),
            Foreground = ThemeResourceLookup.GetBrush(this, "WarningSoftFgBrush")
        };

        int index = 0;
        while (index < text.Length)
        {
            int found = text.IndexOf(trimmed, index, StringComparison.OrdinalIgnoreCase);
            if (found < 0) break;
            highlighter.Ranges.Add(new TextRange { StartIndex = found, Length = trimmed.Length });
            index = found + trimmed.Length;
        }

        if (highlighter.Ranges.Count > 0)
        {
            block.TextHighlighters.Add(highlighter);
        }
    }

    private void BindOccurrenceItem(OccurrenceDisplayItem item)
    {
        _isChecking = false;
        CheckButton.IsEnabled = true;
        RowRoot.Opacity = item.IsCompleted ? 0.65 : 1.0;

        CheckButton.Visibility = item.IsCompleted ? Visibility.Collapsed : Visibility.Visible;
        CheckButton.Tone = item.CheckRingTone;
        CheckButton.TaskTitle = item.Title;
        TimerIconSlot.Visibility = Visibility.Collapsed;

        TitleBlock.Text = item.Title;
        TitleBlock.TextDecorations = item.IsCompleted ? TextDecorations.Strikethrough : TextDecorations.None;
        TitleBlock.Foreground = ThemeResourceLookup.GetBrush(this, item.IsCompleted ? "TextTertiaryBrush" : "TextPrimaryBrush");

        RightTimeBlock.Text = item.IsInbox ? string.Empty : item.TimeSummaryText;
        string timeBrushKey = item.TimeSummaryTone switch
        {
            "Danger" => "DangerSoftFgBrush",
            "Warning" => "WarningSoftFgBrush",
            _ => "TextSecondaryBrush"
        };
        RightTimeBlock.Foreground = ThemeResourceLookup.GetBrush(this, timeBrushKey);

        NotesBlock.Text = item.Notes;
        NotesBlock.Visibility = item.HasNotes ? Visibility.Visible : Visibility.Collapsed;

        if (item.HasStatusBadge)
        {
            MetaPanel.Children.Add(new SemanticBadge { Text = item.StatusBadgeText, Tone = item.StatusTone });
        }

        if (item.ShowTriggerBadge)
        {
            MetaPanel.Children.Add(new SemanticBadge { Text = item.TriggerBadgeText, Tone = "Neutral" });
        }

        if (item.HasAckBadge)
        {
            MetaPanel.Children.Add(new SemanticBadge { Text = item.AckBadgeText, Tone = item.AckTone });
        }

        if (item.HasSubtasks)
        {
            MetaPanel.Children.Add(new SemanticBadge { Text = $"子任务 {item.SubtaskProgressText}", Tone = "Neutral" });
        }

        foreach (TagBadgeItem tag in item.TagBadges)
        {
            AddTagChip(tag);
        }

        MetaPanel.Visibility = MetaPanel.Children.Count > 0 ? Visibility.Visible : Visibility.Collapsed;

        StartTimerButton.Visibility = Visibility.Collapsed;
        ScheduleInboxButton.Visibility = item.ShowScheduleInboxAction ? Visibility.Visible : Visibility.Collapsed;
        SnoozeButton.Visibility = item.ShowSnoozeAction ? Visibility.Visible : Visibility.Collapsed;

        AutomationProperties.SetName(SnoozeButton, $"推迟「{item.Title}」");
        AutomationProperties.SetName(ScheduleInboxButton, $"安排「{item.Title}」提醒时间");
        AutomationProperties.SetName(MoreButton, $"「{item.Title}」更多操作");
        AutomationProperties.SetName(this, $"{item.Title} {item.TimeSummaryText}");

        if (ShowInlineSubtasks && item.HasSubtasks && !item.IsCompleted)
        {
            foreach (SubtaskRowItem sub in item.SubtaskRows)
            {
                SubtaskRowItem captured = sub;
                var cb = new CheckBox
                {
                    IsChecked = captured.Done,
                    MinHeight = 26,
                    MinWidth = 0,
                    Content = new TextBlock
                    {
                        Text = captured.Title,
                        Style = Application.Current.Resources["CaptionTextStyle"] as Style,
                        TextDecorations = captured.TitleDecorations,
                        Opacity = captured.TitleOpacity
                    }
                };
                AutomationProperties.SetName(cb, $"子任务：{captured.Title}");
                cb.Click += (_, _) => SubtaskToggled?.Invoke(this, captured);
                InlineSubtasksPanel.Children.Add(cb);
            }

            InlineSubtasksPanel.Visibility = Visibility.Visible;
        }
        else
        {
            InlineSubtasksPanel.Visibility = Visibility.Collapsed;
        }
    }

    private void BindTaskListItem(TaskListDisplayItem item)
    {
        _isChecking = false;
        CheckButton.IsEnabled = true;
        RowRoot.Opacity = item.CardOpacity;

        if (item.IsTimer)
        {
            CheckButton.Visibility = Visibility.Collapsed;
            TimerIconSlot.Visibility = Visibility.Visible;
        }
        else if (item.CanQuickCheck)
        {
            CheckButton.Visibility = Visibility.Visible;
            CheckButton.Tone = item.CheckRingTone;
            CheckButton.TaskTitle = item.Title;
            TimerIconSlot.Visibility = Visibility.Collapsed;
        }
        else
        {
            CheckButton.Visibility = Visibility.Collapsed;
            TimerIconSlot.Visibility = Visibility.Collapsed;
        }

        TitleBlock.Text = item.Title;
        TitleBlock.TextDecorations = TextDecorations.None;
        TitleBlock.Foreground = ThemeResourceLookup.GetBrush(this, "TextPrimaryBrush");

        RightTimeBlock.Text = item.HasNextOccurrence ? item.NextOccurrenceText : item.ScheduleSummaryText;
        RightTimeBlock.Foreground = ThemeResourceLookup.GetBrush(
            this,
            item.IsNextOverdue ? "DangerSoftFgBrush" : (item.HasNextOccurrence ? "AccentSoftFgBrush" : "TextSecondaryBrush"));

        NotesBlock.Text = item.Notes;
        NotesBlock.Visibility = item.HasNotes ? Visibility.Visible : Visibility.Collapsed;

        if (item.IsArchived)
        {
            MetaPanel.Children.Add(new SemanticBadge { Text = "已归档", Tone = "Neutral" });
        }

        if (item.ShowTriggerBadge)
        {
            MetaPanel.Children.Add(new SemanticBadge { Text = item.TriggerBadgeText, Tone = "Neutral" });
        }

        if (item.HasAckBadge)
        {
            MetaPanel.Children.Add(new SemanticBadge { Text = item.AckBadgeText, Tone = item.AckTone });
        }

        if (item.HasSubtasks)
        {
            MetaPanel.Children.Add(new SemanticBadge { Text = $"子任务 {item.SubtaskProgressText}", Tone = "Neutral" });
        }

        if (item.HasNextOccurrence && item.Task.TriggerType != TriggerType.Once)
        {
            MetaPanel.Children.Add(new TextBlock
            {
                Text = item.ScheduleSummaryText,
                Style = Application.Current.Resources["CaptionTextStyle"] as Style,
                VerticalAlignment = VerticalAlignment.Center
            });
        }

        foreach (TagBadgeItem tag in item.TagBadges)
        {
            AddTagChip(tag);
        }

        MetaPanel.Visibility = MetaPanel.Children.Count > 0 ? Visibility.Visible : Visibility.Collapsed;
        InlineSubtasksPanel.Visibility = Visibility.Collapsed;

        StartTimerButton.Visibility = item.CanStartTimer ? Visibility.Visible : Visibility.Collapsed;
        ScheduleInboxButton.Visibility = item.IsInbox && !item.IsArchived ? Visibility.Visible : Visibility.Collapsed;
        SnoozeButton.Visibility = !item.IsArchived && !item.IsInbox && !item.IsTimer && item.NextOccurrence is not null
            ? Visibility.Visible
            : Visibility.Collapsed;

        AutomationProperties.SetName(StartTimerButton, $"开始计时「{item.Title}」");
        AutomationProperties.SetName(ScheduleInboxButton, $"安排「{item.Title}」提醒时间");
        AutomationProperties.SetName(SnoozeButton, $"推迟「{item.Title}」");
        AutomationProperties.SetName(MoreButton, $"「{item.Title}」更多操作");
        AutomationProperties.SetName(this, $"{item.Title} {RightTimeBlock.Text}");
    }

    private void AddTagChip(TagBadgeItem tag)
    {
        TagBadgeItem captured = tag;
        var chip = new TagChip
        {
            TagId = captured.Id,
            Text = captured.Name,
            ColorHex = captured.ColorHex,
            IsClickable = true
        };
        chip.Clicked += (_, _) => TagFilterClicked?.Invoke(this, captured);
        MetaPanel.Children.Add(chip);
    }

    private void UpdateRowStateVisuals()
    {
        BottomDivider.Visibility = ShowDivider ? Visibility.Visible : Visibility.Collapsed;
        SelectionBar.Visibility = IsSelectedRow ? Visibility.Visible : Visibility.Collapsed;

        if (_isPressed)
        {
            RowRoot.Background = ThemeResourceLookup.GetBrush(this, "CardPressedBrush");
        }
        else if (IsSelectedRow)
        {
            RowRoot.Background = ThemeResourceLookup.GetBrush(this, "AccentSoftBgBrush");
        }
        else if (_isHovered || _isMenuOpen)
        {
            RowRoot.Background = ThemeResourceLookup.GetBrush(this, "CardHoverBrush");
        }
        else
        {
            RowRoot.Background = new SolidColorBrush(Colors.Transparent);
        }

        // Keep StartTimer visible for timer rows, hover-reveal Snooze/Schedule/More cleanly (always visible when hovered/selected/menu open).
        bool showHoverControls = _isHovered || _isMenuOpen || IsSelectedRow || StartTimerButton.Visibility == Visibility.Visible;
        HoverActionsPanel.Opacity = showHoverControls ? 1.0 : 0.0;
        HoverActionsPanel.IsHitTestVisible = showHoverControls;
    }

    private TaskRowActionArgs? BuildActionArgs(FrameworkElement anchor)
    {
        if (OccurrenceItem is OccurrenceDisplayItem occ)
        {
            return new TaskRowActionArgs(
                occ.TaskId,
                occ.OccurrenceId,
                occ.AllOccurrenceIds,
                occ.Title,
                occ.Task,
                occ.Occurrence,
                anchor);
        }

        if (TaskItem is TaskListDisplayItem task)
        {
            string? occId = task.NextOccurrence?.Id;
            return new TaskRowActionArgs(
                task.TaskId,
                occId,
                occId is not null ? [occId] : [],
                task.Title,
                task.Task,
                task.NextOccurrence,
                anchor);
        }

        return null;
    }

    private void RowRoot_PointerEntered(object sender, PointerRoutedEventArgs e)
    {
        _isHovered = true;
        UpdateRowStateVisuals();
    }

    private void RowRoot_PointerExited(object sender, PointerRoutedEventArgs e)
    {
        _isHovered = false;
        _isPressed = false;
        UpdateRowStateVisuals();
    }

    private void RowRoot_PointerPressed(object sender, PointerRoutedEventArgs e)
    {
        _isPressed = true;
        UpdateRowStateVisuals();
    }

    private void RowRoot_PointerReleased(object sender, PointerRoutedEventArgs e)
    {
        _isPressed = false;
        UpdateRowStateVisuals();
    }

    private void RowRoot_PointerCanceled(object sender, PointerRoutedEventArgs e)
    {
        _isPressed = false;
        UpdateRowStateVisuals();
    }

    private async void CheckButton_Click(object sender, RoutedEventArgs e)
    {
        if (_isChecking || BuildActionArgs(CheckButton) is not TaskRowActionArgs args)
        {
            return;
        }

        // U-06: Guard against double-click without setting IsEnabled=false (which dims the ring to 0.4 and sticks on container recycling).
        _isChecking = true;
        try
        {
            if (MotionHelper.AnimationsEnabled)
            {
                await Task.Delay(200);
            }

            CheckClicked?.Invoke(this, args);
        }
        finally
        {
            _isChecking = false;
        }
    }

    private void BodyHitArea_Tapped(object sender, TappedRoutedEventArgs e)
    {
        if (BuildActionArgs(BodyHitArea) is TaskRowActionArgs args)
        {
            RowClicked?.Invoke(this, args);
        }
    }

    private void BodyHitArea_DoubleTapped(object sender, DoubleTappedRoutedEventArgs e)
    {
        e.Handled = true;
        if (BuildActionArgs(BodyHitArea) is TaskRowActionArgs args)
        {
            RowDoubleClicked?.Invoke(this, args);
        }
    }

    private void StartTimerButton_Click(object sender, RoutedEventArgs e)
    {
        if (BuildActionArgs(StartTimerButton) is TaskRowActionArgs args)
        {
            StartTimerRequested?.Invoke(this, args);
        }
    }

    private void ScheduleInboxButton_Click(object sender, RoutedEventArgs e)
    {
        ShowScheduleInboxMenu(ScheduleInboxButton);
    }

    private void SnoozeButton_Click(object sender, RoutedEventArgs e)
    {
        ShowSnoozeMenu(SnoozeButton);
    }

    private void MoreButton_Click(object sender, RoutedEventArgs e)
    {
        ShowMoreMenu(MoreButton);
    }

    private void RowRoot_RightTapped(object sender, RightTappedRoutedEventArgs e)
    {
        e.Handled = true;
        ShowMoreMenu(RowRoot, e.GetPosition(RowRoot));
    }

    private void ShowSnoozeMenu(FrameworkElement anchor)
    {
        if (BuildActionArgs(anchor) is not TaskRowActionArgs args)
        {
            return;
        }

        long nowMs = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
        string tz = TimeZoneHelper.GetDefaultIanaTimeZoneId();
        string tonightLabel = ReminderStateMachine.GetSnoozeTonightLabel(nowMs, tz);
        string tomorrowLabel = ReminderStateMachine.GetTomorrowMorningLabel(nowMs, tz);

        var menu = new MenuFlyout { Placement = FlyoutPlacementMode.BottomEdgeAlignedRight };
        AttachMenuOpenTracking(menu);

        var m10 = new MenuFlyoutItem { Text = "10 分钟后", Icon = new FontIcon { Glyph = ActionCopyCatalog.GlyphSnooze } };
        m10.Click += (_, _) => SnoozeRequested?.Invoke(this, new TaskRowSnoozeArgs(args, "10m", Minutes: 10));
        menu.Items.Add(m10);

        var m60 = new MenuFlyoutItem { Text = "1 小时后", Icon = new FontIcon { Glyph = ActionCopyCatalog.GlyphSnooze } };
        m60.Click += (_, _) => SnoozeRequested?.Invoke(this, new TaskRowSnoozeArgs(args, "1h", Minutes: 60));
        menu.Items.Add(m60);

        var mTonight = new MenuFlyoutItem { Text = tonightLabel, Icon = new FontIcon { Glyph = "\uE708" } };
        mTonight.Click += (_, _) => SnoozeRequested?.Invoke(this, new TaskRowSnoozeArgs(args, "tonight"));
        menu.Items.Add(mTonight);

        if (!tonightLabel.StartsWith("明早", StringComparison.Ordinal))
        {
            var mTomorrow = new MenuFlyoutItem { Text = tomorrowLabel, Icon = new FontIcon { Glyph = "\uE706" } };
            mTomorrow.Click += (_, _) => SnoozeRequested?.Invoke(this, new TaskRowSnoozeArgs(args, "tomorrow"));
            menu.Items.Add(mTomorrow);
        }

        menu.Items.Add(new MenuFlyoutSeparator());
        var mCustom = new MenuFlyoutItem { Text = "改到…", Icon = new FontIcon { Glyph = ActionCopyCatalog.GlyphSchedule } };
        mCustom.Click += (_, _) => RescheduleRequested?.Invoke(this, args);
        menu.Items.Add(mCustom);

        menu.ShowAt(anchor);
    }

    private void ShowScheduleInboxMenu(FrameworkElement anchor)
    {
        if (BuildActionArgs(anchor) is not TaskRowActionArgs args)
        {
            return;
        }

        long nowMs = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
        string tz = TimeZoneHelper.GetDefaultIanaTimeZoneId();
        var ( _, oneHourMs, oneHourLabel) = DefaultScheduleCalculator.ComputeQuickAddPreset(DefaultScheduleCalculator.PresetOneHour, nowMs, tz);
        var (_, tonightMs, tonightLabel) = DefaultScheduleCalculator.ComputeQuickAddPreset(DefaultScheduleCalculator.PresetTonight, nowMs, tz);
        var (_, tomorrowMs, tomorrowLabel) = DefaultScheduleCalculator.ComputeQuickAddPreset(DefaultScheduleCalculator.PresetTomorrow, nowMs, tz);
        var (_, weekendMs, weekendLabel) = DefaultScheduleCalculator.ComputeQuickAddPreset(DefaultScheduleCalculator.PresetWeekend, nowMs, tz);

        var menu = new MenuFlyout { Placement = FlyoutPlacementMode.BottomEdgeAlignedRight };
        AttachMenuOpenTracking(menu);

        void AddOption(string text, string key, long? targetMs, string glyph)
        {
            if (!targetMs.HasValue) return;
            var item = new MenuFlyoutItem { Text = text, Icon = new FontIcon { Glyph = glyph } };
            item.Click += (_, _) => ScheduleInboxRequested?.Invoke(this, new TaskRowSnoozeArgs(args, key, ExplicitTargetMs: targetMs));
            menu.Items.Add(item);
        }

        AddOption(oneHourLabel, "1h", oneHourMs, ActionCopyCatalog.GlyphSnooze);
        AddOption(tonightLabel, "tonight", tonightMs, "\uE708");
        if (!tonightLabel.StartsWith("明早", StringComparison.Ordinal))
        {
            AddOption(tomorrowLabel, "tomorrow", tomorrowMs, "\uE706");
        }
        AddOption(weekendLabel, "weekend", weekendMs, ActionCopyCatalog.GlyphSchedule);

        menu.Items.Add(new MenuFlyoutSeparator());
        var custom = new MenuFlyoutItem { Text = "自定义时间…", Icon = new FontIcon { Glyph = ActionCopyCatalog.GlyphSchedule } };
        custom.Click += (_, _) => RescheduleRequested?.Invoke(this, args);
        menu.Items.Add(custom);

        menu.ShowAt(anchor);
    }

    private void ShowMoreMenu(FrameworkElement anchor, Windows.Foundation.Point? point = null)
    {
        if (BuildActionArgs(anchor) is not TaskRowActionArgs args)
        {
            return;
        }

        var menu = new MenuFlyout { Placement = FlyoutPlacementMode.BottomEdgeAlignedRight };
        AttachMenuOpenTracking(menu);

        var editItem = new MenuFlyoutItem { Text = "编辑任务", Icon = new FontIcon { Glyph = ActionCopyCatalog.GlyphEdit } };
        editItem.Click += (_, _) => EditRequested?.Invoke(this, args);
        menu.Items.Add(editItem);

        if (args.Task.TriggerType == TriggerType.Timer && !args.Task.Archived)
        {
            var startTimer = new MenuFlyoutItem { Text = "开始计时", Icon = new FontIcon { Glyph = ActionCopyCatalog.GlyphStartTimer } };
            startTimer.Click += (_, _) => StartTimerRequested?.Invoke(this, args);
            menu.Items.Add(startTimer);
        }

        if (args.Task.TriggerType == TriggerType.Inbox && !args.Task.Archived)
        {
            var scheduleSub = new MenuFlyoutSubItem { Text = "安排提醒时间", Icon = new FontIcon { Glyph = ActionCopyCatalog.GlyphSchedule } };
            long nowMs = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
            string tz = TimeZoneHelper.GetDefaultIanaTimeZoneId();
            foreach (string key in new[] { DefaultScheduleCalculator.PresetOneHour, DefaultScheduleCalculator.PresetTonight, DefaultScheduleCalculator.PresetTomorrow, DefaultScheduleCalculator.PresetWeekend })
            {
                var (_, targetMs, label) = DefaultScheduleCalculator.ComputeQuickAddPreset(key, nowMs, tz);
                if (!targetMs.HasValue) continue;
                var mi = new MenuFlyoutItem { Text = label };
                string capturedKey = key;
                long capturedMs = targetMs.Value;
                mi.Click += (_, _) => ScheduleInboxRequested?.Invoke(this, new TaskRowSnoozeArgs(args, capturedKey, ExplicitTargetMs: capturedMs));
                scheduleSub.Items.Add(mi);
            }

            menu.Items.Add(scheduleSub);
        }

        if (args.Occurrence is not null &&
            args.Task.TriggerType != TriggerType.Inbox &&
            args.Occurrence.State is not OccurrenceState.Done and not OccurrenceState.Skipped)
        {
            var snoozeSub = new MenuFlyoutSubItem { Text = "稍后提醒", Icon = new FontIcon { Glyph = ActionCopyCatalog.GlyphSnooze } };
            long nowMs = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
            string tz = TimeZoneHelper.GetDefaultIanaTimeZoneId();
            var m10 = new MenuFlyoutItem { Text = "10 分钟后" };
            m10.Click += (_, _) => SnoozeRequested?.Invoke(this, new TaskRowSnoozeArgs(args, "10m", Minutes: 10));
            snoozeSub.Items.Add(m10);
            var m60 = new MenuFlyoutItem { Text = "1 小时后" };
            m60.Click += (_, _) => SnoozeRequested?.Invoke(this, new TaskRowSnoozeArgs(args, "1h", Minutes: 60));
            snoozeSub.Items.Add(m60);
            var mTonight = new MenuFlyoutItem { Text = ReminderStateMachine.GetSnoozeTonightLabel(nowMs, tz) };
            mTonight.Click += (_, _) => SnoozeRequested?.Invoke(this, new TaskRowSnoozeArgs(args, "tonight"));
            snoozeSub.Items.Add(mTonight);
            var mTomorrow = new MenuFlyoutItem { Text = ReminderStateMachine.GetTomorrowMorningLabel(nowMs, tz) };
            mTomorrow.Click += (_, _) => SnoozeRequested?.Invoke(this, new TaskRowSnoozeArgs(args, "tomorrow"));
            snoozeSub.Items.Add(mTomorrow);
            snoozeSub.Items.Add(new MenuFlyoutSeparator());
            var mReschedule = new MenuFlyoutItem { Text = "改到… (R)", Icon = new FontIcon { Glyph = ActionCopyCatalog.GlyphSchedule } };
            mReschedule.Click += (_, _) => RescheduleRequested?.Invoke(this, args);
            snoozeSub.Items.Add(mReschedule);
            menu.Items.Add(snoozeSub);

            var skipItem = new MenuFlyoutItem { Text = "跳过本次", Icon = new FontIcon { Glyph = ActionCopyCatalog.GlyphSkip } };
            skipItem.Click += (_, _) => SkipRequested?.Invoke(this, args);
            menu.Items.Add(skipItem);
        }

        if (ShowSelectOption)
        {
            var selectItem = new MenuFlyoutItem { Text = "选择（批量操作）", Icon = new FontIcon { Glyph = "\uE762" } };
            selectItem.Click += (_, _) => SelectModeRequested?.Invoke(this, args);
            menu.Items.Add(selectItem);
        }

        var archiveItem = new MenuFlyoutItem
        {
            Text = args.Task.Archived ? "恢复任务" : "归档任务",
            Icon = new FontIcon { Glyph = args.Task.Archived ? ActionCopyCatalog.GlyphUnarchive : ActionCopyCatalog.GlyphArchive }
        };
        archiveItem.Click += (_, _) => ArchiveToggleRequested?.Invoke(this, args);
        menu.Items.Add(archiveItem);

        menu.Items.Add(new MenuFlyoutSeparator());

        Brush dangerBrush = ThemeResourceLookup.GetBrush(anchor, "DangerSoftFgBrush");
        var deleteItem = new MenuFlyoutItem
        {
            Text = "删除任务",
            Icon = new FontIcon { Glyph = ActionCopyCatalog.GlyphDelete, Foreground = dangerBrush },
            Foreground = dangerBrush
        };
        // I-10: Single-task deletion uses UndoService (reversible -> no intrusive confirm dialog!).
        deleteItem.Click += (_, _) => DeleteRequested?.Invoke(this, args);
        menu.Items.Add(deleteItem);

        if (point.HasValue)
        {
            menu.ShowAt(anchor, new FlyoutShowOptions { Position = point.Value });
        }
        else
        {
            menu.ShowAt(anchor);
        }
    }

    private void AttachMenuOpenTracking(MenuFlyout menu)
    {
        menu.Opened += (_, _) =>
        {
            _isMenuOpen = true;
            UpdateRowStateVisuals();
        };
        menu.Closed += (_, _) =>
        {
            _isMenuOpen = false;
            UpdateRowStateVisuals();
        };
    }
}
