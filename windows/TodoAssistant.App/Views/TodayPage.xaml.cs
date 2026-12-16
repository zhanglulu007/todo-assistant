using Microsoft.Extensions.DependencyInjection;
using Microsoft.UI.Input;
using Microsoft.UI.Text;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Automation;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Controls.Primitives;
using Microsoft.UI.Xaml.Input;
using Microsoft.UI.Xaml.Media;
using Microsoft.UI.Xaml.Navigation;
using Microsoft.UI.Xaml.Shapes;
using TodoAssistant.App.Controls;
using TodoAssistant.App.Services;
using TodoAssistant.App.ViewModels;
using TodoAssistant.Core.Ai;
using TodoAssistant.Core.Data;
using TodoAssistant.Core.Models;
using TodoAssistant.Core.Recurrence;
using TodoAssistant.Core.Settings;
using TodoAssistant.Core.Undo;
using TodoAssistant.Presentation;
using Windows.System;
using Windows.UI.Core;
using Windows.UI.Text;

namespace TodoAssistant.App.Views;

public sealed partial class TodayPage : Page, IRefreshablePage, IInitialFocusTarget
{
    private const double SplitPaneMinWidth = 900;

    private readonly ReminderOrchestratorService _orchestrator;
    private readonly NotificationService _notifications;
    private readonly GlobalHotkeyService _hotkeyService;
    private readonly TodoRepository _repository;
    private readonly AppSettings _settings;
    private readonly DialogService _dialogService;
    private readonly DispatcherTimer _tickTimer;
    private readonly DispatcherTimer _reloadDebounceTimer;
    private readonly DispatcherTimer _inlineNlTimer;

    private bool _isActivePage;
    private bool _completedExpanded;
    private bool _dismissedToastWarning;
    private bool _inlineNlDismissed;
    private bool _suppressListSelection;
    private InlineQuickAddPreview? _activeInlinePreview;
    private OccurrenceDisplayItem? _selectedOccurrence;
    private string? _lastInlineDetailKey;
    private long _lastInlineDetailTicks;

    public TodayViewModel ViewModel { get; }

    public TodayPage()
    {
        ViewModel = App.Services.GetRequiredService<TodayViewModel>();
        _orchestrator = App.Services.GetRequiredService<ReminderOrchestratorService>();
        _notifications = App.Services.GetRequiredService<NotificationService>();
        _hotkeyService = App.Services.GetRequiredService<GlobalHotkeyService>();
        _repository = App.Services.GetRequiredService<TodoRepository>();
        _settings = App.Services.GetRequiredService<AppSettings>();
        _dialogService = App.Services.GetRequiredService<DialogService>();

        InitializeComponent();

        _tickTimer = new DispatcherTimer { Interval = TimeSpan.FromSeconds(1) };
        _tickTimer.Tick += OnSmartTick;

        _reloadDebounceTimer = new DispatcherTimer { Interval = TimeSpan.FromMilliseconds(150) };
        _reloadDebounceTimer.Tick += (_, _) =>
        {
            _reloadDebounceTimer.Stop();
            if (_isActivePage)
            {
                UiSafe.Run(() => ViewModel.LoadAsync(), "刷新今日待办");
            }
        };

        _inlineNlTimer = new DispatcherTimer { Interval = TimeSpan.FromMilliseconds(300) };
        _inlineNlTimer.Tick += (_, _) =>
        {
            _inlineNlTimer.Stop();
            EvaluateInlineNlPreview();
        };
    }

    public Visibility BoolToVis(bool value) => value ? Visibility.Visible : Visibility.Collapsed;
    public Visibility BoolToInverseVis(bool value) => value ? Visibility.Collapsed : Visibility.Visible;

    public Task RefreshAsync() => ViewModel.LoadAsync();

    public void FocusPrimaryControl()
    {
        // U-16: Pointer focus state avoids drawing an unwanted keyboard focus outline on initial page entry.
        QuickAddInput.Focus(FocusState.Pointer);
    }

    protected override void OnNavigatedTo(NavigationEventArgs e)
    {
        base.OnNavigatedTo(e);
        _isActivePage = true;
        _orchestrator.RemindersUpdated += OnRemindersUpdated;
        _orchestrator.DayChanged += OnDayChanged;
        ViewModel.LoadedStateChanged += OnViewModelLoadedStateChanged;
        if (App.MainWindowInstance is MainWindow mainWin)
        {
            mainWin.UserVisibilityChanged += OnWindowVisibilityChanged;
        }

        UpdateQuickAddPlaceholder();
        SyncPresetChipsUi();
        UpdateToastWarningBanner();
        UpdateTickTimerCadence();
        UiSafe.Run(() => ViewModel.LoadAsync(), "加载今日待办");
    }

    protected override void OnNavigatedFrom(NavigationEventArgs e)
    {
        base.OnNavigatedFrom(e);
        _isActivePage = false;
        _orchestrator.RemindersUpdated -= OnRemindersUpdated;
        _orchestrator.DayChanged -= OnDayChanged;
        ViewModel.LoadedStateChanged -= OnViewModelLoadedStateChanged;
        if (App.MainWindowInstance is MainWindow mainWin)
        {
            mainWin.UserVisibilityChanged -= OnWindowVisibilityChanged;
        }

        _tickTimer.Stop();
        _reloadDebounceTimer.Stop();
        _inlineNlTimer.Stop();
    }

    private void TodayPage_SizeChanged(object sender, SizeChangedEventArgs e)
    {
        UpdateDetailPaneLayout();
    }

    private bool CanShowInlineDetailPane =>
        _settings.ExperimentalDetailPane && ActualWidth >= SplitPaneMinWidth;

    private double InlineDetailPaneWidth => ActualWidth >= 1080 ? 420 : 380;

    private void UpdateDetailPaneLayout()
    {
        bool show = _selectedOccurrence is not null && CanShowInlineDetailPane;
        DetailPaneColumn.Width = show ? new GridLength(InlineDetailPaneWidth) : new GridLength(0);
        DetailPane.Visibility = show ? Visibility.Visible : Visibility.Collapsed;
    }

    private void UpdateQuickAddPlaceholder()
    {
        string? hotkey = _hotkeyService.ActiveHintOrNull;
        QuickAddInput.PlaceholderText = string.IsNullOrWhiteSpace(hotkey)
            ? "输入待办，回车添加（支持“明天 9 点开会”）"
            : $"输入待办，回车添加（支持“明天 9 点开会”，按 {hotkey} 随时速记）";
    }

    private void UpdateToastWarningBanner()
    {
        if (Program.IsIsolatedDataDir || _dismissedToastWarning)
        {
            ToastWarningInfoBar.IsOpen = false;
            return;
        }

        if (!_notifications.IsSystemNotificationsEnabled)
        {
            ToastWarningInfoBar.Message = $"当前状态：{_notifications.CurrentNotificationSettingDescription}。提醒可能无法按时弹出，建议前往 Windows 通知设置开启。";
            ToastWarningInfoBar.IsOpen = true;
        }
        else
        {
            ToastWarningInfoBar.IsOpen = false;
        }
    }

    private void ToastWarningInfoBar_Closed(InfoBar sender, InfoBarClosedEventArgs args)
    {
        _dismissedToastWarning = true;
    }

    private void OpenWindowsNotifications_Click(object sender, RoutedEventArgs e)
    {
        UiSafe.Run(async () => await Launcher.LaunchUriAsync(new Uri("ms-settings:notifications")), "打开系统通知设置");
    }

    // =========================================================================
    // 7-Day Date Strip (I-03)
    // =========================================================================

    private void RebuildDateStrip()
    {
        DateStripGrid.Children.Clear();
        DateStripGrid.ColumnDefinitions.Clear();

        for (int i = 0; i < ViewModel.DateStripDays.Count; i++)
        {
            DateStripDayItem day = ViewModel.DateStripDays[i];
            DateStripGrid.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });

            var stack = new StackPanel
            {
                Spacing = 3,
                HorizontalAlignment = HorizontalAlignment.Center,
                VerticalAlignment = VerticalAlignment.Center
            };

            stack.Children.Add(new TextBlock
            {
                Text = day.IsToday ? "今" : day.WeekdayLabel,
                Style = Application.Current.Resources["CaptionTextStyle"] as Style,
                HorizontalAlignment = HorizontalAlignment.Center,
                Foreground = ThemeResourceLookup.GetBrush(
                    this,
                    day.IsSelected ? "TextOnAccentFillColorPrimaryBrush" : (day.IsToday ? "AccentPrimaryBrush" : "TextSecondaryBrush"))
            });

            stack.Children.Add(new TextBlock
            {
                Text = day.DayNumberText,
                Style = Application.Current.Resources["BodyTextStyle"] as Style,
                FontWeight = day.IsSelected || day.IsToday ? FontWeights.SemiBold : FontWeights.Normal,
                HorizontalAlignment = HorizontalAlignment.Center,
                Foreground = ThemeResourceLookup.GetBrush(
                    this,
                    day.IsSelected ? "TextOnAccentFillColorPrimaryBrush" : "TextPrimaryBrush")
            });

            var dot = new Ellipse
            {
                Width = 5,
                Height = 5,
                HorizontalAlignment = HorizontalAlignment.Center,
                Opacity = day.HasTasks ? 1.0 : 0.0,
                Fill = ThemeResourceLookup.GetBrush(
                    this,
                    day.IsSelected ? "TextOnAccentFillColorPrimaryBrush" : "AccentPrimaryBrush")
            };
            stack.Children.Add(dot);

            DateOnly capturedDate = day.Date;
            var btn = new Button
            {
                Content = stack,
                HorizontalAlignment = HorizontalAlignment.Stretch,
                CornerRadius = new CornerRadius(10),
                Padding = new Thickness(4, 7, 4, 7),
                BorderThickness = new Thickness(day.IsToday && !day.IsSelected ? 1.5 : 1),
                Background = ThemeResourceLookup.GetBrush(this, day.IsSelected ? "AccentPrimaryBrush" : "CardSurfaceBrush"),
                BorderBrush = ThemeResourceLookup.GetBrush(
                    this,
                    day.IsSelected ? "AccentPrimaryBrush" : (day.IsToday ? "AccentPrimaryBrush" : "CardBorderBrush"))
            };
            if (day.IsSelected)
            {
                // Preserve high-contrast white-on-blue on PointerOver/Pressed so selected day text never turns invisible!
                Brush accentHover = ThemeResourceLookup.GetBrush(this, "AccentSoftFgBrush");
                Brush accentPrimary = ThemeResourceLookup.GetBrush(this, "AccentPrimaryBrush");
                Brush onAccent = ThemeResourceLookup.GetBrush(this, "TextOnAccentFillColorPrimaryBrush");
                btn.Resources["ButtonBackgroundPointerOver"] = accentHover;
                btn.Resources["ButtonBackgroundPressed"] = accentHover;
                btn.Resources["ButtonBorderBrushPointerOver"] = accentHover;
                btn.Resources["ButtonBorderBrushPressed"] = accentPrimary;
                btn.Resources["ButtonForegroundPointerOver"] = onAccent;
                btn.Resources["ButtonForegroundPressed"] = onAccent;
            }
            AutomationProperties.SetName(btn, $"{day.Date.Month}月{day.Date.Day}日 周{day.WeekdayLabel}{(day.IsToday ? "（今天）" : "")}");
            btn.Click += (_, _) => UiSafe.Run(() => ViewModel.SelectDateAsync(capturedDate), "切换日期");

            Grid.SetColumn(btn, i);
            DateStripGrid.Children.Add(btn);
        }
    }

    private void PrevDayButton_Click(object sender, RoutedEventArgs e) =>
        UiSafe.Run(() => ViewModel.StepDateAsync(-1), "切换前一天");

    private void NextDayButton_Click(object sender, RoutedEventArgs e) =>
        UiSafe.Run(() => ViewModel.StepDateAsync(1), "切换后一天");

    private void BackToTodayButton_Click(object sender, RoutedEventArgs e) =>
        UiSafe.Run(() => ViewModel.JumpToTodayAsync(), "回到今天");

    // =========================================================================
    // Smart Timer Tick & Reload Coalescing
    // =========================================================================

    private void OnSmartTick(object? sender, object e)
    {
        if (!_isActivePage || App.MainWindowInstance?.IsUserVisible == false)
        {
            _tickTimer.Stop();
            return;
        }

        if (ViewModel.HasActiveTimers)
        {
            ViewModel.TickTimers();
        }
        else
        {
            ViewModel.RefreshTimeLabels();
            UpdateTickTimerCadence();
        }
    }

    private void UpdateTickTimerCadence()
    {
        bool windowVisible = App.MainWindowInstance?.IsUserVisible ?? true;
        if (!_isActivePage || !windowVisible)
        {
            _tickTimer.Stop();
            return;
        }

        if (ViewModel.HasActiveTimers)
        {
            TimeSpan oneSec = TimeSpan.FromSeconds(1);
            if (_tickTimer.Interval != oneSec || !_tickTimer.IsEnabled)
            {
                _tickTimer.Stop();
                _tickTimer.Interval = oneSec;
                _tickTimer.Start();
            }
        }
        else
        {
            int secsToNextMin = Math.Max(1, 60 - DateTimeOffset.Now.Second);
            _tickTimer.Stop();
            _tickTimer.Interval = TimeSpan.FromSeconds(secsToNextMin);
            _tickTimer.Start();
        }
    }

    private void OnViewModelLoadedStateChanged(object? sender, EventArgs e)
    {
        RebuildDateStrip();
        SyncPresetChipsUi();
        UpdateTickTimerCadence();
        TodayEmptyState.Title = ViewModel.IsViewingToday ? "今天没有待办了" : $"{ViewModel.PageHeadingTitle}没有待办";
        TodayEmptyState.PrimaryActionText = ViewModel.IsViewingToday ? "新建待办" : "在这一天新建";

        // Refresh open detail pane if still pointing to a valid task.
        if (_selectedOccurrence is not null && DetailPane.Visibility == Visibility.Visible)
        {
            _ = DetailPane.LoadTaskAsync(_selectedOccurrence.TaskId, _selectedOccurrence.OccurrenceId);
        }
    }

    private void OnWindowVisibilityChanged(object? sender, bool isVisible)
    {
        UpdateTickTimerCadence();
        if (isVisible && _isActivePage)
        {
            UiSafe.Run(() => ViewModel.LoadAsync(), "恢复前台刷新");
        }
    }

    private void OnRemindersUpdated(object? sender, EventArgs e)
    {
        if (!_isActivePage || ViewModel.ShouldSuppressExternalReload) return;
        DispatcherQueue.TryEnqueue(() =>
        {
            if (_isActivePage && !ViewModel.ShouldSuppressExternalReload)
            {
                _reloadDebounceTimer.Stop();
                _reloadDebounceTimer.Start();
            }
        });
    }

    private void OnDayChanged(object? sender, EventArgs e)
    {
        if (!_isActivePage) return;
        DispatcherQueue.TryEnqueue(() =>
        {
            if (_isActivePage)
            {
                UiSafe.Run(() => ViewModel.JumpToTodayAsync(), "跨日刷新");
            }
        });
    }

    // =========================================================================
    // Inline QuickAdd & F-18 300ms Live Preview
    // =========================================================================

    private void QuickAddInput_GotFocus(object sender, RoutedEventArgs e)
    {
        if (QuickAddPresetsPanel.Visibility != Visibility.Visible)
        {
            QuickAddPresetsPanel.Visibility = Visibility.Visible;
            MotionHelper.AnimateFadeSlideIn(QuickAddPresetsPanel, offsetY: -6, durationMs: 160);
        }
    }

    private void QuickAddInput_TextChanged(object sender, TextChangedEventArgs e)
    {
        _inlineNlTimer.Stop();
        string text = QuickAddInput.Text?.Trim() ?? string.Empty;
        if (text.Length < 2)
        {
            _inlineNlDismissed = false;
            _activeInlinePreview = null;
            InlineNlPreviewRow.Visibility = Visibility.Collapsed;
            SyncPresetChipsUi();
            return;
        }

        if (!_inlineNlDismissed)
        {
            _inlineNlTimer.Start();
        }
    }

    private void EvaluateInlineNlPreview()
    {
        string raw = QuickAddInput.Text?.Trim() ?? string.Empty;
        if (raw.Length < 2 || _inlineNlDismissed)
        {
            _activeInlinePreview = null;
            InlineNlPreviewRow.Visibility = Visibility.Collapsed;
            return;
        }

        InlineQuickAddPreview? preview = QuickAddInlineParser.TryParse(
            raw,
            DateTimeOffset.UtcNow.ToUnixTimeMilliseconds(),
            TimeZoneHelper.GetDefaultIanaTimeZoneId(),
            EnumWireExtensions.ParseAckMode(_settings.DefaultAckMode));

        _activeInlinePreview = preview;
        InlineNlPillsPanel.Children.Clear();

        if (preview is null)
        {
            InlineNlPreviewRow.Visibility = Visibility.Collapsed;
            return;
        }

        if (preview.HasScheduleSignal)
        {
            string label = preview.TriggerType switch
            {
                TriggerType.Once when preview.DueAtMs.HasValue => RelativeTimeFormatter.FormatRelativeDateTime(preview.DueAtMs.Value),
                TriggerType.Deadline when preview.DueAtMs.HasValue => $"截止 {RelativeTimeFormatter.FormatRelativeDateTime(preview.DueAtMs.Value)}",
                TriggerType.RRule when !string.IsNullOrWhiteSpace(preview.RRule) => TaskSummaryFormatter.FormatRRuleSummary(preview.RRule),
                TriggerType.Interval when preview.IntervalDays.HasValue => $"完成后每 {preview.IntervalDays.Value} 天",
                TriggerType.Timer when preview.TimerMinutes.HasValue => $"倒计时 {preview.TimerMinutes.Value} 分钟",
                TriggerType.Workday => "工作日",
                _ => preview.TriggerType.ToDisplayName()
            };
            InlineNlPillsPanel.Children.Add(new SemanticBadge { Text = $"已识别：{label}", Tone = "Accent" });
        }

        if (preview.HasAckSignal && preview.DetectedAckMode.HasValue)
        {
            InlineNlPillsPanel.Children.Add(new SemanticBadge
            {
                Text = preview.DetectedAckMode.Value.ToDisplayName(),
                Tone = preview.DetectedAckMode == AckMode.Alarm ? "Danger" : "Warning"
            });
        }

        InlineNlPreviewRow.Visibility = InlineNlPillsPanel.Children.Count > 0 ? Visibility.Visible : Visibility.Collapsed;
        SyncPresetChipsUi();
    }

    private void DismissInlineNl_Click(object sender, RoutedEventArgs e)
    {
        _inlineNlDismissed = true;
        _activeInlinePreview = null;
        InlineNlPreviewRow.Visibility = Visibility.Collapsed;
        SyncPresetChipsUi();
    }

    private void QuickAddInput_KeyDown(object sender, KeyRoutedEventArgs e)
    {
        if (e.Key == VirtualKey.Enter && ViewModel.CanQuickAdd)
        {
            e.Handled = true;
            SubmitInlineQuickAdd();
        }
    }

    private void QuickAddSubmit_Click(object sender, RoutedEventArgs e) => SubmitInlineQuickAdd();

    private void SubmitInlineQuickAdd()
    {
        // Flush any pending 300ms NL debounce synchronously so fast Enter never drops parsed schedule!
        if (_inlineNlTimer.IsEnabled)
        {
            _inlineNlTimer.Stop();
            EvaluateInlineNlPreview();
        }

        InlineQuickAddPreview? preview = _inlineNlDismissed ? null : _activeInlinePreview;
        _activeInlinePreview = null;
        _inlineNlDismissed = false;
        InlineNlPreviewRow.Visibility = Visibility.Collapsed;
        SyncPresetChipsUi();
        UiSafe.Run(() => ViewModel.QuickAddAsync(preview), "添加待办");
    }

    private void PresetChip_Click(object sender, RoutedEventArgs e)
    {
        if (sender is ToggleButton { Tag: string key })
        {
            ViewModel.QuickAddPresetKey = key;
            if (_activeInlinePreview is { HasScheduleSignal: true })
            {
                _inlineNlDismissed = true;
                _activeInlinePreview = null;
                InlineNlPreviewRow.Visibility = Visibility.Collapsed;
            }

            SyncPresetChipsUi();
        }
    }

    private void SyncPresetChipsUi()
    {
        bool nlOverrides = !_inlineNlDismissed && _activeInlinePreview is { HasScheduleSignal: true };
        string key = ViewModel.QuickAddPresetKey;
        PresetOneHourChip.IsChecked = !nlOverrides && key == DefaultScheduleCalculator.PresetOneHour;
        PresetTonightChip.IsChecked = !nlOverrides && key == DefaultScheduleCalculator.PresetTonight;
        PresetTomorrowChip.IsChecked = !nlOverrides && key == DefaultScheduleCalculator.PresetTomorrow;
        PresetWeekendChip.IsChecked = !nlOverrides && key == DefaultScheduleCalculator.PresetWeekend;
        PresetInboxChip.IsChecked = !nlOverrides && key == DefaultScheduleCalculator.PresetInbox;
    }

    private void CustomQuickAddButton_Click(object sender, RoutedEventArgs e)
    {
        string draftTitle = QuickAddInput.Text?.Trim() ?? string.Empty;
        UiSafe.Run(async () =>
        {
            long? defaultDue = ViewModel.IsViewingToday
                ? null
                : TimeZoneHelper.LocalDateTimeToUtcMs(ViewModel.SelectedDate, 9 * 60, TimeZoneInfo.Local);
            if (App.MainWindowInstance is MainWindow mw)
            {
                await mw.OpenNewTaskDialogAsync(initialTitle: string.IsNullOrEmpty(draftTitle) ? null : draftTitle, initialDueAtMs: defaultDue);
            }
        }, "新建待办");
    }

    private void NewTaskOnSelectedDate_Click(object sender, RoutedEventArgs e)
    {
        long dueMs = TimeZoneHelper.LocalDateTimeToUtcMs(ViewModel.SelectedDate, 9 * 60, TimeZoneInfo.Local);
        UiSafe.Run(async () =>
        {
            if (App.MainWindowInstance is MainWindow mw)
            {
                await mw.OpenNewTaskDialogAsync(initialTriggerType: TriggerType.Once, initialDueAtMs: dueMs);
            }
        }, "新建待办");
    }

    private void EmptyStateNewTask_Click(object sender, RoutedEventArgs e)
    {
        if (!ViewModel.IsViewingToday)
        {
            NewTaskOnSelectedDate_Click(sender, e);
            return;
        }

        UiSafe.Run(async () =>
        {
            if (App.MainWindowInstance is MainWindow mw)
            {
                await mw.OpenNewTaskDialogAsync();
            }
        }, "新建待办");
    }

    // =========================================================================
    // I-11: Keyboard Navigation (Space / Enter / Ctrl+Enter / S / T / Delete / Alt+←→ / Home / Esc)
    // =========================================================================

    private void PageRootGrid_PreviewKeyDown(object sender, KeyRoutedEventArgs e)
    {
        CoreVirtualKeyStates alt = InputKeyboardSource.GetKeyStateForCurrentThread(VirtualKey.Menu);
        CoreVirtualKeyStates ctrl = InputKeyboardSource.GetKeyStateForCurrentThread(VirtualKey.Control);
        bool isAlt = (alt & CoreVirtualKeyStates.Down) == CoreVirtualKeyStates.Down;
        bool isCtrl = (ctrl & CoreVirtualKeyStates.Down) == CoreVirtualKeyStates.Down;

        if (isAlt && e.Key == VirtualKey.Left)
        {
            e.Handled = true;
            UiSafe.Run(() => ViewModel.StepDateAsync(-1), "切换前一天");
            return;
        }

        if (isAlt && e.Key == VirtualKey.Right)
        {
            e.Handled = true;
            UiSafe.Run(() => ViewModel.StepDateAsync(1), "切换后一天");
            return;
        }

        object? focused = XamlRoot is not null ? FocusManager.GetFocusedElement(XamlRoot) : null;
        if (focused is TextBox or PasswordBox or RichEditBox or NumberBox or AutoSuggestBox)
        {
            return;
        }

        if (e.Key == VirtualKey.Home && !ViewModel.IsViewingToday)
        {
            e.Handled = true;
            UiSafe.Run(() => ViewModel.JumpToTodayAsync(), "回到今天");
            return;
        }

        if (e.Key == VirtualKey.Escape && _selectedOccurrence is not null)
        {
            e.Handled = true;
            CloseDetailPane();
            return;
        }

        if (_selectedOccurrence is not OccurrenceDisplayItem selected)
        {
            return;
        }

        if (isCtrl && e.Key == VirtualKey.Enter)
        {
            e.Handled = true;
            UiSafe.Run(() => OpenEditDialogAsync(selected.Task), "编辑任务");
        }
        else if (e.Key == VirtualKey.Enter)
        {
            e.Handled = true;
            UiSafe.Run(() => OpenDetailAsync(selected.TaskId, selected.OccurrenceId), "查看详情");
        }
        else if (e.Key == VirtualKey.Space && !selected.IsCompleted)
        {
            e.Handled = true;
            UiSafe.Run(() => ViewModel.MarkDoneAsync(selected.AllOccurrenceIds, selected.Title), "完成任务");
        }
        else if (e.Key == VirtualKey.S && selected.ShowSnoozeAction)
        {
            e.Handled = true;
            UiSafe.Run(() => ViewModel.SnoozeAsync(selected.AllOccurrenceIds, "10m", 10), "推迟 10 分钟");
        }
        else if (e.Key == VirtualKey.T && selected.ShowSnoozeAction)
        {
            e.Handled = true;
            UiSafe.Run(() => ViewModel.SnoozeAsync(selected.AllOccurrenceIds, "tonight"), "推迟到今晚");
        }
        else if (e.Key == VirtualKey.R && !selected.IsCompleted)
        {
            e.Handled = true;
            FrameworkElement anchor = FindSelectedRowAnchor(selected) ?? PageRootGrid;
            OpenRescheduleForItem(anchor, selected.Task, selected.Occurrence);
        }
        else if (e.Key == VirtualKey.Delete)
        {
            e.Handled = true;
            CloseDetailPane();
            UiSafe.Run(() => ViewModel.DeleteTaskAsync(selected.TaskId, selected.Title), "删除任务");
        }
    }

    // =========================================================================
    // ListView Selection, Master-Detail & TaskRow Handlers
    // =========================================================================

    private FrameworkElement? FindSelectedRowAnchor(OccurrenceDisplayItem selected)
    {
        foreach (ListView lv in new[] { OverdueListView, TodayActiveListView, InboxListView, UpcomingListView })
        {
            if (lv.ContainerFromItem(selected) is FrameworkElement container)
            {
                return container;
            }
        }

        return null;
    }

    private void TaskList_ContainerContentChanging(ListViewBase sender, ContainerContentChangingEventArgs args)
    {
        if (args.ItemContainer is ListViewItem container && container.ContentTemplateRoot is TaskRow row)
        {
            row.IsSelectedRow = ReferenceEquals(sender.SelectedItem, args.Item);
            row.ShowDivider = args.ItemIndex < sender.Items.Count - 1;
        }
    }

    private void SyncAllTaskListSelectionVisuals()
    {
        foreach (ListView lv in new[] { OverdueListView, TodayActiveListView, InboxListView, UpcomingListView })
        {
            int count = lv.Items.Count;
            for (int i = 0; i < count; i++)
            {
                if (lv.ContainerFromIndex(i) is ListViewItem container &&
                    container.ContentTemplateRoot is TaskRow row)
                {
                    row.IsSelectedRow = ReferenceEquals(lv.SelectedItem, lv.Items[i]);
                    row.ShowDivider = i < count - 1;
                }
            }
        }
    }

    private void TaskList_SelectionChanged(object sender, SelectionChangedEventArgs e)
    {
        if (_suppressListSelection || sender is not ListView activeList) return;
        if (activeList.SelectedItem is not OccurrenceDisplayItem selected)
        {
            SyncAllTaskListSelectionVisuals();
            return;
        }

        _suppressListSelection = true;
        try
        {
            foreach (ListView lv in new[] { OverdueListView, TodayActiveListView, InboxListView, UpcomingListView })
            {
                if (!ReferenceEquals(lv, activeList))
                {
                    lv.SelectedItem = null;
                }
            }
        }
        finally
        {
            _suppressListSelection = false;
        }

        SyncAllTaskListSelectionVisuals();
        _selectedOccurrence = selected;
        if (CanShowInlineDetailPane)
        {
            UiSafe.Run(() => OpenInlineDetailDeduplicatedAsync(selected.TaskId, selected.OccurrenceId), "加载详情");
        }
    }

    private void TaskRow_RowClicked(object? sender, TaskRowActionArgs e)
    {
        UiSafe.Run(() => OpenDetailAsync(e.TaskId, e.OccurrenceId), "查看详情");
    }

    private void TaskRow_RowDoubleClicked(object? sender, TaskRowActionArgs e)
    {
        UiSafe.Run(() => OpenEditDialogAsync(e.Task), "编辑任务");
    }

    private async Task OpenInlineDetailDeduplicatedAsync(string taskId, string? occurrenceId)
    {
        string key = $"{taskId}|{occurrenceId ?? string.Empty}";
        long nowTicks = Environment.TickCount64;
        if (DetailPane.Visibility == Visibility.Visible &&
            string.Equals(_lastInlineDetailKey, key, StringComparison.Ordinal) &&
            nowTicks - _lastInlineDetailTicks < 400)
        {
            return;
        }

        _lastInlineDetailKey = key;
        _lastInlineDetailTicks = nowTicks;

        bool wasHidden = DetailPane.Visibility != Visibility.Visible;
        DetailPaneColumn.Width = new GridLength(InlineDetailPaneWidth);
        DetailPane.Visibility = Visibility.Visible;
        if (wasHidden)
        {
            MotionHelper.AnimateSlideInFromRight(DetailPane, offsetX: 32, durationMs: 220);
        }

        await DetailPane.LoadTaskAsync(taskId, occurrenceId);
    }

    private async Task OpenDetailAsync(string taskId, string? occurrenceId)
    {
        if (CanShowInlineDetailPane)
        {
            _selectedOccurrence = FindOccurrenceItem(taskId, occurrenceId) ?? _selectedOccurrence;
            await OpenInlineDetailDeduplicatedAsync(taskId, occurrenceId);
            return;
        }

        // Narrow window (< 900px): present TaskDetailPane cleanly in a ContentDialog.
        var pane = new TaskDetailPane { IsHostedInDialog = true };
        var dialog = new ContentDialog
        {
            Title = "任务详情",
            Content = pane,
            CloseButtonText = "关闭",
            DefaultButton = ContentDialogButton.Close
        };

        TaskItem? editRequestedTask = null;
        pane.TaskMutated += (_, _) => _ = ViewModel.LoadAsync();
        pane.EditRuleRequested += (_, task) =>
        {
            editRequestedTask = task;
            dialog.Hide();
        };
        pane.TagClicked += (_, badge) =>
        {
            dialog.Hide();
            App.MainWindowInstance?.NavigateToPlanWithFilter(tagId: badge.Id);
        };

        await pane.LoadTaskAsync(taskId, occurrenceId);
        await _dialogService.ShowAsync(dialog, this);

        if (editRequestedTask is not null)
        {
            await OpenEditDialogAsync(editRequestedTask);
        }
    }

    private OccurrenceDisplayItem? FindOccurrenceItem(string taskId, string? occId) =>
        ViewModel.VisibleOverdueItems
            .Concat(ViewModel.TodayActiveItems)
            .Concat(ViewModel.InboxPreviewItems)
            .Concat(ViewModel.UpcomingPreviewItems)
            .Concat(ViewModel.TodayCompletedItems)
            .FirstOrDefault(x => string.Equals(x.TaskId, taskId, StringComparison.Ordinal) &&
                                 (occId is null || string.Equals(x.OccurrenceId, occId, StringComparison.Ordinal)));

    private void CloseDetailPane()
    {
        _selectedOccurrence = null;
        _lastInlineDetailKey = null;
        _suppressListSelection = true;
        try
        {
            OverdueListView.SelectedItem = null;
            TodayActiveListView.SelectedItem = null;
            InboxListView.SelectedItem = null;
            UpcomingListView.SelectedItem = null;
        }
        finally
        {
            _suppressListSelection = false;
        }

        SyncAllTaskListSelectionVisuals();
        DetailPane.ShowEmpty();
        DetailPaneColumn.Width = new GridLength(0);
        DetailPane.Visibility = Visibility.Collapsed;
    }

    private void DetailPane_CloseRequested(object? sender, EventArgs e) => CloseDetailPane();

    private void DetailPane_TaskMutated(object? sender, EventArgs e) =>
        UiSafe.Run(() => ViewModel.LoadAsync(), "刷新今日待办");

    private void DetailPane_EditRuleRequested(object? sender, TaskItem task) =>
        UiSafe.Run(() => OpenEditDialogAsync(task), "编辑任务");

    private void DetailPane_TagClicked(object? sender, TagBadgeItem badge) =>
        App.MainWindowInstance?.NavigateToPlanWithFilter(tagId: badge.Id);

    private async Task OpenEditDialogAsync(TaskItem task)
    {
        var dialog = new TaskEditorDialog(_repository, _settings, task);
        if (await _dialogService.ShowAsync(dialog, this) is null)
        {
            return;
        }

        if (dialog.WasSaved || dialog.WasDeleted || dialog.WasArchiveToggled)
        {
            if (dialog.WasDeleted)
            {
                CloseDetailPane();
            }

            await ViewModel.LoadAsync();
            if (dialog.WasSaved && !string.IsNullOrWhiteSpace(dialog.SavedTaskTitle))
            {
                MainWindow.ShowGlobalBanner(
                    ActionCopyCatalog.FormatSaved(dialog.SavedTaskTitle, dialog.SavedTriggerType, isEdit: true),
                    severity: InfoBarSeverity.Success);
            }
        }
    }

    private void TaskRow_CheckClicked(object? sender, TaskRowActionArgs e) =>
        UiSafe.Run(() => UiSafe.RunOnceAsync($"done:{e.OccurrenceId}", () => ViewModel.MarkDoneAsync(e.AllOccurrenceIds, e.Title), "完成任务"), "完成任务");

    private void TaskRow_EditRequested(object? sender, TaskRowActionArgs e) =>
        UiSafe.Run(() => OpenEditDialogAsync(e.Task), "编辑任务");

    private void TaskRow_SkipRequested(object? sender, TaskRowActionArgs e) =>
        UiSafe.Run(() => ViewModel.MarkSkippedAsync(e.AllOccurrenceIds, e.Title), "跳过任务");

    private void TaskRow_SnoozeRequested(object? sender, TaskRowSnoozeArgs e) =>
        UiSafe.Run(() => ViewModel.SnoozeAsync(e.Target.AllOccurrenceIds, e.PresetKey, e.Minutes), "推迟提醒");

    private void TaskRow_RescheduleRequested(object? sender, TaskRowActionArgs e) =>
        OpenRescheduleForItem(e.Anchor, e.Task, e.Occurrence);

    private void OpenRescheduleForItem(FrameworkElement anchor, TaskItem task, Occurrence? occurrence)
    {
        if (task.TriggerType == TriggerType.Inbox)
        {
            RescheduleFlyoutHelper.ShowScheduleInboxFlyout(anchor, task, async targetMs =>
            {
                await ViewModel.ScheduleInboxAsync(task.Id, task.Title, targetMs);
            });
            return;
        }

        if (occurrence is null) return;
        RescheduleFlyoutHelper.ShowRescheduleFlyout(anchor, task, occurrence, async (targetMs, alsoUpdateTask) =>
        {
            UndoToken? undoToken = await _repository.RescheduleOccurrenceWithUndoAsync(occurrence.Id, targetMs, alsoUpdateTask);
            MainWindow.ShowUndoBanner(ActionCopyCatalog.FormatSnoozedTo(targetMs), undoToken);
            await ViewModel.LoadAsync();
        });
    }

    private void TaskRow_ScheduleInboxRequested(object? sender, TaskRowSnoozeArgs e)
    {
        if (e.ExplicitTargetMs.HasValue)
        {
            UiSafe.Run(() => ViewModel.ScheduleInboxAsync(e.Target.TaskId, e.Target.Title, e.ExplicitTargetMs.Value), "安排提醒时间");
        }
    }

    private void TaskRow_ArchiveToggleRequested(object? sender, TaskRowActionArgs e) =>
        UiSafe.Run(() => ViewModel.ToggleArchiveAsync(e.TaskId, e.Task.Archived, e.Title), "切换归档状态");

    private void TaskRow_DeleteRequested(object? sender, TaskRowActionArgs e)
    {
        if (_selectedOccurrence?.TaskId == e.TaskId)
        {
            CloseDetailPane();
        }

        UiSafe.Run(() => ViewModel.DeleteTaskAsync(e.TaskId, e.Title), "删除任务");
    }

    private void TaskRow_SubtaskToggled(object? sender, SubtaskRowItem sub) =>
        UiSafe.Run(() => ViewModel.ToggleSubtaskAsync(sub.TaskId, sub.SubtaskId), "更新子任务");

    private void TaskRow_TagFilterClicked(object? sender, TagBadgeItem badge) =>
        App.MainWindowInstance?.NavigateToPlanWithFilter(tagId: badge.Id);

    // =========================================================================
    // Batch Overdue, Timers, Inbox Jump, Completed Toggle
    // =========================================================================

    private void BatchCompleteOverdue_Click(object sender, RoutedEventArgs e) =>
        UiSafe.Run(() => ViewModel.BatchCompleteAllOverdueAsync(), "批量完成");

    private void BatchSnoozeOverdueTonight_Click(object sender, RoutedEventArgs e) =>
        UiSafe.Run(() => ViewModel.BatchSnoozeAllOverdueTonightAsync(), "批量推迟");

    private void ToggleOverdueExpand_Click(object sender, RoutedEventArgs e) =>
        ViewModel.ToggleOverdueExpanded();

    private void TimerCard_ExtendFiveRequested(object? sender, ActiveTimerDisplayItem item) =>
        UiSafe.Run(() => ViewModel.ExtendTimerMinutesAsync(item.OccurrenceId, 5), "延长计时");

    private void TimerCard_ExtendTenRequested(object? sender, ActiveTimerDisplayItem item) =>
        UiSafe.Run(() => ViewModel.ExtendTimerMinutesAsync(item.OccurrenceId, 10), "延长计时");

    private void TimerCard_CompleteRequested(object? sender, ActiveTimerDisplayItem item) =>
        UiSafe.Run(() => UiSafe.RunOnceAsync($"done:{item.OccurrenceId}", () => ViewModel.MarkDoneAsync([item.OccurrenceId], item.Title), "完成计时"), "完成计时");

    private void TimerCard_CancelRequested(object? sender, ActiveTimerDisplayItem item) =>
        UiSafe.Run(() => ViewModel.CancelTimerAsync(item.OccurrenceId, item.Title), "取消计时");

    private void TimerCard_FloatRequested(object? sender, ActiveTimerDisplayItem item) =>
        App.Services.GetRequiredService<FloatingTimerManager>().ShowForTimer(item);

    private void ViewAllInbox_Click(object sender, RoutedEventArgs e) =>
        App.MainWindowInstance?.NavigateToPlanSegment(PlanSegment.Inbox);

    private void ViewPlan_Click(object sender, RoutedEventArgs e) =>
        App.MainWindowInstance?.NavigateToTag("plan");

    private void ToggleCompleted_Click(object sender, RoutedEventArgs e)
    {
        _completedExpanded = !_completedExpanded;
        CompletedBodyPanel.Visibility = _completedExpanded ? Visibility.Visible : Visibility.Collapsed;
        ToggleCompletedButton.Content = _completedExpanded ? "收起 ▴" : "展开 ▾";
    }

    private void CompletedRow_Loaded(object sender, RoutedEventArgs e)
    {
        if (sender is UIElement el)
        {
            ThemeResourceLookup.SetHandCursor(el);
        }
    }

    private void CompletedRow_PointerEntered(object sender, PointerRoutedEventArgs e)
    {
        if (sender is Panel panel)
        {
            panel.Background = ThemeResourceLookup.GetBrush(this, "HoverFillBrush");
        }
    }

    private void CompletedRow_PointerExited(object sender, PointerRoutedEventArgs e)
    {
        if (sender is Panel panel)
        {
            panel.Background = new SolidColorBrush(Microsoft.UI.Colors.Transparent);
        }
    }

    private void CompletedRow_Tapped(object sender, TappedRoutedEventArgs e)
    {
        if (IsInsideButton(e.OriginalSource as DependencyObject))
        {
            return;
        }

        if (sender is FrameworkElement { Tag: OccurrenceDisplayItem item })
        {
            UiSafe.Run(() => OpenDetailAsync(item.TaskId, item.OccurrenceId), "查看详情");
        }
    }

    private static bool IsInsideButton(DependencyObject? source)
    {
        DependencyObject? cur = source;
        while (cur is not null)
        {
            if (cur is Microsoft.UI.Xaml.Controls.Primitives.ButtonBase)
            {
                return true;
            }

            cur = VisualTreeHelper.GetParent(cur);
        }

        return false;
    }

    private void CompletedReopen_Click(object sender, RoutedEventArgs e)
    {
        if (sender is FrameworkElement { Tag: OccurrenceDisplayItem item })
        {
            UiSafe.Run(() => ViewModel.ReopenAsync(item.OccurrenceId, item.Title), "恢复待办");
        }
    }
}
