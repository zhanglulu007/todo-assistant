using System.Runtime.InteropServices;
using Microsoft.UI;
using Microsoft.UI.Windowing;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Automation;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Controls.Primitives;
using Microsoft.UI.Xaml.Input;
using TodoAssistant.App.Controls;
using TodoAssistant.App.Services;
using TodoAssistant.App.ViewModels;
using TodoAssistant.Core.Ai;
using TodoAssistant.Core.Data;
using TodoAssistant.Core.Models;
using TodoAssistant.Core.Presentation;
using TodoAssistant.Core.Recurrence;
using TodoAssistant.Core.Settings;
using TodoAssistant.Core.Undo;
using TodoAssistant.Presentation;
using Windows.Graphics;
using Windows.System;
using WinRT.Interop;

namespace TodoAssistant.App.Views;

/// <summary>
/// F-09: Compact 360×480 borderless tray mini-panel popped up on tray left-click and auto-hidden on focus loss.
/// Displays active timers at top, top 8 overdue/today tasks in middle with quick complete/snooze,
/// and inline quick-add input + "打开主窗口" at bottom.
/// </summary>
public sealed class TrayMiniPanelWindow : Window
{
    private const int LogicalWidth = 368;
    private const int LogicalHeight = 492;

    private readonly TodoRepository _repository;
    private readonly AppSettings _settings;
    private readonly DiagnosticsState _diagnostics;
    private readonly Action _onOpenMainWindow;
    private readonly IntPtr _hwnd;
    private readonly AppWindow _appWindow;
    private readonly DispatcherTimer _tickTimer;

    private readonly Grid _rootGrid;
    private readonly Border _outerBorder;
    private readonly TextBlock _headerSubtitle;
    private readonly StackPanel _timersContainer;
    private readonly StackPanel _timersSection;
    private readonly StackPanel _tasksContainer;
    private readonly TextBlock _emptyText;
    private readonly TextBox _quickAddBox;

    private readonly List<(ActiveTimerDisplayItem Item, Border Card, TextBlock TimeBlock)> _activeTimerRows = [];
    private DateTimeOffset _lastShownUtc = DateTimeOffset.MinValue;
    private bool _isVisible;
    private bool _isSubmittingQuickAdd;
    private bool _allowClose;

    public bool IsPanelVisible => _isVisible;

    public TrayMiniPanelWindow(
        TodoRepository repository,
        AppSettings settings,
        DiagnosticsState diagnostics,
        Action onOpenMainWindow)
    {
        _repository = repository;
        _settings = settings;
        _diagnostics = diagnostics;
        _onOpenMainWindow = onOpenMainWindow;

        _rootGrid = new Grid { RequestedTheme = App.ParseElementTheme(settings.ThemeMode) };
        _outerBorder = new Border
        {
            CornerRadius = new CornerRadius(12),
            BorderThickness = new Thickness(1),
            Padding = new Thickness(14, 12, 14, 12)
        };

        var mainGrid = new Grid { RowSpacing = 10 };
        mainGrid.RowDefinitions.Add(new RowDefinition { Height = GridLength.Auto }); // Header
        mainGrid.RowDefinitions.Add(new RowDefinition { Height = new GridLength(1, GridUnitType.Star) }); // Scrollable body
        mainGrid.RowDefinitions.Add(new RowDefinition { Height = GridLength.Auto }); // Footer

        // Header
        var headerGrid = new Grid { ColumnSpacing = 8 };
        headerGrid.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });
        headerGrid.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });

        var titleStack = new StackPanel { Spacing = 2 };
        titleStack.Children.Add(new TextBlock
        {
            Text = "待办助手",
            Style = Application.Current.Resources["ItemTitleStyle"] as Style
        });
        _headerSubtitle = new TextBlock
        {
            Text = "今天",
            Style = Application.Current.Resources["CaptionTextStyle"] as Style
        };
        titleStack.Children.Add(_headerSubtitle);
        Grid.SetColumn(titleStack, 0);

        var openMainTopBtn = new Button
        {
            Content = "打开主窗口",
            Style = Application.Current.Resources["IosChipButtonStyle"] as Style,
            Padding = new Thickness(10, 4, 10, 4),
            VerticalAlignment = VerticalAlignment.Center
        };
        AutomationProperties.SetName(openMainTopBtn, "打开待办助手主窗口");
        openMainTopBtn.Click += (_, _) =>
        {
            HidePanel();
            _onOpenMainWindow();
        };
        Grid.SetColumn(openMainTopBtn, 1);

        headerGrid.Children.Add(titleStack);
        headerGrid.Children.Add(openMainTopBtn);
        Grid.SetRow(headerGrid, 0);

        // Scrollable Body
        var bodyStack = new StackPanel { Spacing = 10 };

        _timersSection = new StackPanel { Spacing = 6, Visibility = Visibility.Collapsed };
        _timersSection.Children.Add(new TextBlock
        {
            Text = "进行中的计时",
            Style = Application.Current.Resources["SectionTitleStyle"] as Style
        });
        _timersContainer = new StackPanel { Spacing = 6 };
        _timersSection.Children.Add(_timersContainer);

        var tasksSection = new StackPanel { Spacing = 6 };
        tasksSection.Children.Add(new TextBlock
        {
            Text = "需要处理与今天",
            Style = Application.Current.Resources["SectionTitleStyle"] as Style
        });
        _tasksContainer = new StackPanel { Spacing = 4 };
        _emptyText = new TextBlock
        {
            Text = "今天暂无待办事项，轻松一下吧。",
            Style = Application.Current.Resources["BodySecondaryStyle"] as Style,
            Margin = new Thickness(4, 12, 4, 12),
            Visibility = Visibility.Collapsed
        };
        tasksSection.Children.Add(_tasksContainer);
        tasksSection.Children.Add(_emptyText);

        bodyStack.Children.Add(_timersSection);
        bodyStack.Children.Add(tasksSection);

        var scroll = new ScrollViewer
        {
            VerticalScrollBarVisibility = ScrollBarVisibility.Auto,
            HorizontalScrollMode = ScrollMode.Disabled,
            Content = bodyStack
        };
        Grid.SetRow(scroll, 1);

        // Footer: Quick-add input
        var footerGrid = new Grid { ColumnSpacing = 6 };
        footerGrid.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });
        footerGrid.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });

        _quickAddBox = new TextBox
        {
            PlaceholderText = "速记待办，按回车添加…",
            CornerRadius = new CornerRadius(8)
        };
        AutomationProperties.SetName(_quickAddBox, "托盘面板速记输入框");
        _quickAddBox.PreviewKeyDown += (_, e) =>
        {
            if (e.Key == VirtualKey.Enter)
            {
                e.Handled = true;
                UiSafe.Run(SubmitQuickAddAsync, "托盘速记");
            }
            else if (e.Key == VirtualKey.Escape)
            {
                e.Handled = true;
                HidePanel();
            }
        };
        Grid.SetColumn(_quickAddBox, 0);

        var addBtn = new Button
        {
            Content = "添加",
            Style = Application.Current.Resources["IosPrimaryButtonStyle"] as Style,
            Padding = new Thickness(12, 6, 12, 6)
        };
        AutomationProperties.SetName(addBtn, "添加托盘速记待办");
        addBtn.Click += (_, _) => UiSafe.Run(SubmitQuickAddAsync, "托盘速记");
        Grid.SetColumn(addBtn, 1);

        footerGrid.Children.Add(_quickAddBox);
        footerGrid.Children.Add(addBtn);
        Grid.SetRow(footerGrid, 2);

        mainGrid.Children.Add(headerGrid);
        mainGrid.Children.Add(scroll);
        mainGrid.Children.Add(footerGrid);

        _outerBorder.Child = mainGrid;
        _rootGrid.Children.Add(_outerBorder);
        _rootGrid.PreviewKeyDown += (_, e) =>
        {
            if (e.Key == VirtualKey.Escape)
            {
                e.Handled = true;
                HidePanel();
            }
        };
        Content = _rootGrid;

        _hwnd = WindowNative.GetWindowHandle(this);
        WindowId windowId = Win32Interop.GetWindowIdFromWindow(_hwnd);
        _appWindow = AppWindow.GetFromWindowId(windowId);
        _appWindow.IsShownInSwitchers = false;

        if (_appWindow.Presenter is OverlappedPresenter presenter)
        {
            presenter.IsAlwaysOnTop = true;
            presenter.IsResizable = false;
            presenter.IsMaximizable = false;
            presenter.IsMinimizable = false;
            presenter.SetBorderAndTitleBar(hasBorder: true, hasTitleBar: false);
        }

        _appWindow.Closing += (_, args) =>
        {
            if (!_allowClose)
            {
                args.Cancel = true;
                HidePanel();
            }
        };

        Activated += (_, args) =>
        {
            if (args.WindowActivationState == WindowActivationState.Deactivated &&
                _isVisible &&
                (DateTimeOffset.UtcNow - _lastShownUtc).TotalMilliseconds > 220)
            {
                HidePanel();
            }
        };

        _tickTimer = new DispatcherTimer { Interval = TimeSpan.FromSeconds(1) };
        _tickTimer.Tick += (_, _) =>
        {
            if (!_isVisible || _activeTimerRows.Count == 0)
            {
                _tickTimer.Stop();
                return;
            }

            long nowMs = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
            foreach (var (item, card, block) in _activeTimerRows)
            {
                bool wasOverdue = item.IsOverdue;
                item.UpdateTick(nowMs);
                block.Text = item.RemainingText;
                if (item.IsOverdue != wasOverdue)
                {
                    card.BorderBrush = ThemeResourceLookup.GetBrush(_rootGrid, item.IsOverdue ? "DangerBorderBrush" : "CardBorderBrush");
                    block.Foreground = ThemeResourceLookup.GetBrush(_rootGrid, item.IsOverdue ? "DangerSoftFgBrush" : "WarningSoftFgBrush");
                }
            }
        };

        _rootGrid.ActualThemeChanged += (_, _) => ApplySurfaceBrushes();
        ApplySurfaceBrushes();
    }

    public void ApplyTheme(ElementTheme theme)
    {
        _rootGrid.RequestedTheme = theme;
        ApplySurfaceBrushes();
    }

    public void TogglePanel()
    {
        if (_isVisible)
        {
            HidePanel();
        }
        else
        {
            ShowPanel();
        }
    }

    public void ShowPanel()
    {
        _lastShownUtc = DateTimeOffset.UtcNow;
        _isVisible = true;
        PositionNearTray();
        _appWindow.Show(activateWindow: true);
        Activate();
        SetForegroundWindow(_hwnd);
        UiSafe.Run(RefreshDataAsync, "刷新托盘面板");
    }

    public void HidePanel()
    {
        _isVisible = false;
        _tickTimer.Stop();
        try { _appWindow.Hide(); } catch { }
    }

    public void ForceClose()
    {
        _allowClose = true;
        _tickTimer.Stop();
        try { Close(); } catch { }
    }

    private void ApplySurfaceBrushes()
    {
        _outerBorder.Background = ThemeResourceLookup.GetBrush(_rootGrid, "AppCanvasBrush");
        _outerBorder.BorderBrush = ThemeResourceLookup.GetBrush(_rootGrid, "CardBorderBrush");
    }

    private void PositionNearTray()
    {
        DisplayArea display = DisplayArea.Primary;
        RectInt32 work = display.WorkArea;
        uint dpi = GetDpiForWindow(_hwnd);
        double scale = dpi > 0 ? dpi / 96.0 : 1.0;

        int w = (int)Math.Round(LogicalWidth * scale);
        int h = (int)Math.Round(LogicalHeight * scale);
        int margin = (int)Math.Round(12 * scale);

        int x = Math.Max(work.X, work.X + work.Width - w - margin);
        int y = Math.Max(work.Y, work.Y + work.Height - h - margin);
        _appWindow.MoveAndResize(new RectInt32(x, y, w, h));
    }

    private async Task RefreshDataAsync()
    {
        TodayViewData data = await _repository.GetTodayViewAsync().ConfigureAwait(false);
        DateTimeOffset nowLocal = DateTimeOffset.Now;

        _diagnostics.RunOnUi(() =>
        {
            _headerSubtitle.Text = $"{RelativeTimeFormatter.FormatRelativeDate(DateOnly.FromDateTime(nowLocal.DateTime))} · 待处理 {data.Overdue.Count + data.TodayActive.Count} 项";

            // Active timers
            _timersContainer.Children.Clear();
            _activeTimerRows.Clear();
            if (data.ActiveTimers.Count > 0)
            {
                _timersSection.Visibility = Visibility.Visible;
                foreach (OccurrenceWithTask t in data.ActiveTimers.Take(3))
                {
                    var disp = new ActiveTimerDisplayItem(t);
                    var card = new Border
                    {
                        Background = ThemeResourceLookup.GetBrush(_rootGrid, "CardSurfaceBrush"),
                        BorderBrush = ThemeResourceLookup.GetBrush(_rootGrid, disp.IsOverdue ? "DangerBorderBrush" : "CardBorderBrush"),
                        BorderThickness = new Thickness(1),
                        CornerRadius = new CornerRadius(10),
                        Padding = new Thickness(10, 8, 10, 8)
                    };
                    var g = new Grid { ColumnSpacing = 8 };
                    g.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });
                    g.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });
                    g.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });

                    var titleBlock = new TextBlock
                    {
                        Text = disp.Title,
                        Style = Application.Current.Resources["BodyTextStyle"] as Style,
                        MaxLines = 1,
                        TextTrimming = TextTrimming.CharacterEllipsis,
                        VerticalAlignment = VerticalAlignment.Center
                    };
                    Grid.SetColumn(titleBlock, 0);

                    var timeBlock = new TextBlock
                    {
                        Text = disp.RemainingText,
                        Style = Application.Current.Resources["ItemTitleStyle"] as Style,
                        Foreground = ThemeResourceLookup.GetBrush(_rootGrid, disp.IsOverdue ? "DangerSoftFgBrush" : "WarningSoftFgBrush"),
                        VerticalAlignment = VerticalAlignment.Center
                    };
                    Microsoft.UI.Xaml.Documents.Typography.SetNumeralAlignment(timeBlock, FontNumeralAlignment.Tabular);
                    Grid.SetColumn(timeBlock, 1);

                    string occId = disp.OccurrenceId;
                    string timerTitle = disp.Title;
                    var doneBtn = new Button
                    {
                        Content = "完成",
                        Style = Application.Current.Resources["IosChipButtonStyle"] as Style,
                        Padding = new Thickness(8, 3, 8, 3)
                    };
                    AutomationProperties.SetName(doneBtn, $"完成计时「{timerTitle}」");
                    doneBtn.Click += (_, _) => UiSafe.Run(async () =>
                    {
                        OccurrenceActionResult result = await _repository.MarkDoneAsync(occId);
                        MainWindow.ShowUndoBanner($"已完成「{timerTitle}」", result.UndoToken);
                        await RefreshDataAsync();
                    }, "完成计时");
                    Grid.SetColumn(doneBtn, 2);

                    g.Children.Add(titleBlock);
                    g.Children.Add(timeBlock);
                    g.Children.Add(doneBtn);
                    card.Child = g;
                    _timersContainer.Children.Add(card);
                    _activeTimerRows.Add((disp, card, timeBlock));
                }

                if (_isVisible && !_tickTimer.IsEnabled)
                {
                    _tickTimer.Start();
                }
            }
            else
            {
                _timersSection.Visibility = Visibility.Collapsed;
                _tickTimer.Stop();
            }

            // Combined overdue + today active (top 8)
            _tasksContainer.Children.Clear();
            var combined = data.Overdue.Select(o => (Item: o, IsOverdue: true))
                .Concat(data.TodayActive.Select(o => (Item: o, IsOverdue: false)))
                .Take(8)
                .ToList();

            _emptyText.Visibility = combined.Count == 0 ? Visibility.Visible : Visibility.Collapsed;

            long nowMs = nowLocal.ToUnixTimeMilliseconds();
            string localTzId = TimeZoneHelper.GetDefaultIanaTimeZoneId();
            foreach (var (occ, isOverdue) in combined)
            {
                OccurrenceWithTask captured = occ;
                PresentationModel pres = ReminderPresentation.Of(
                    captured.Occurrence,
                    captured.Task,
                    nowMs,
                    TimeZoneInfo.Local,
                    timezoneId: localTzId);

                var rowBorder = new Border
                {
                    Background = ThemeResourceLookup.GetBrush(_rootGrid, "CardSurfaceBrush"),
                    BorderBrush = ThemeResourceLookup.GetBrush(_rootGrid, "CardBorderBrush"),
                    BorderThickness = new Thickness(1),
                    CornerRadius = new CornerRadius(10),
                    Padding = new Thickness(10, 8, 8, 8)
                };

                var g = new Grid { ColumnSpacing = 8 };
                g.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });
                g.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });
                g.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });

                var checkBtn = new CircleCheckButton
                {
                    Tone = pres.IndicatorAccent.ToToneString(),
                    TaskTitle = captured.Task.Title,
                    VerticalAlignment = VerticalAlignment.Center
                };
                checkBtn.Click += (_, _) => UiSafe.Run(async () =>
                {
                    OccurrenceActionResult result = await _repository.MarkDoneAsync(captured.Occurrence.Id);
                    MainWindow.ShowUndoBanner($"已完成「{captured.Task.Title}」", result.UndoToken);
                    await RefreshDataAsync();
                }, "完成待办");
                Grid.SetColumn(checkBtn, 0);

                var info = new StackPanel { Spacing = 2, VerticalAlignment = VerticalAlignment.Center };
                info.Children.Add(new TextBlock
                {
                    Text = captured.Task.Title,
                    Style = Application.Current.Resources["BodyTextStyle"] as Style,
                    MaxLines = 1,
                    TextTrimming = TextTrimming.CharacterEllipsis
                });

                string subtitleBrush = pres.Accent switch
                {
                    PresentationAccent.Danger => "DangerSoftFgBrush",
                    PresentationAccent.Warning => "WarningSoftFgBrush",
                    _ => "TextSecondaryBrush"
                };
                info.Children.Add(new TextBlock
                {
                    Text = pres.Subtitle,
                    Style = Application.Current.Resources["CaptionTextStyle"] as Style,
                    Foreground = ThemeResourceLookup.GetBrush(_rootGrid, subtitleBrush)
                });
                Grid.SetColumn(info, 1);

                var snoozeBtn = new Button
                {
                    Content = "稍后",
                    Style = Application.Current.Resources["IosChipButtonStyle"] as Style,
                    Padding = new Thickness(8, 3, 8, 3),
                    VerticalAlignment = VerticalAlignment.Center
                };
                AutomationProperties.SetName(snoozeBtn, $"推迟「{captured.Task.Title}」");
                snoozeBtn.Click += (_, _) => ShowQuickSnoozeMenu(snoozeBtn, captured);
                Grid.SetColumn(snoozeBtn, 2);

                g.Children.Add(checkBtn);
                g.Children.Add(info);
                g.Children.Add(snoozeBtn);
                rowBorder.Child = g;
                _tasksContainer.Children.Add(rowBorder);
            }
        });
    }

    private void ShowQuickSnoozeMenu(FrameworkElement anchor, OccurrenceWithTask target)
    {
        long nowMs = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
        string tz = TimeZoneHelper.GetDefaultIanaTimeZoneId();
        var menu = new MenuFlyout { Placement = FlyoutPlacementMode.BottomEdgeAlignedRight };

        void AddOpt(string label, long untilMs, int? mins = null)
        {
            var mi = new MenuFlyoutItem { Text = label };
            mi.Click += (_, _) => UiSafe.Run(async () =>
            {
                Occurrence prev = target.Occurrence.Clone();
                await _repository.SnoozeOccurrenceAsync(target.Occurrence.Id, untilMs, nowMs, mins);
                MainWindow.ShowUndoBanner(
                    $"已推迟「{target.Task.Title}」至 {label}",
                    new OccurrenceUndoToken(prev, "snooze"));
                await RefreshDataAsync();
            }, "推迟提醒");
            menu.Items.Add(mi);
        }

        AddOpt("10 分钟后", nowMs + 10 * 60_000L, 10);
        AddOpt("1 小时后", nowMs + 60 * 60_000L, 60);
        AddOpt(ReminderStateMachine.GetSnoozeTonightLabel(nowMs, tz), ReminderStateMachine.ComputeSnoozeTonightMs(nowMs, tz));
        menu.ShowAt(anchor);
    }

    private async Task SubmitQuickAddAsync()
    {
        if (_isSubmittingQuickAdd) return;
        string raw = _quickAddBox.Text?.Trim() ?? string.Empty;
        if (string.IsNullOrEmpty(raw)) return;

        _isSubmittingQuickAdd = true;
        try
        {
            long nowMs = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
            string tz = TimeZoneHelper.GetDefaultIanaTimeZoneId();
            AckMode defaultAck = EnumWireExtensions.ParseAckMode(_settings.DefaultAckMode);
            QuietHoursPolicy qh = _settings.GetQuietHoursPolicy();

            InlineQuickAddPreview? parsed = QuickAddInlineParser.TryParse(raw, nowMs, tz, defaultAck);
            TaskItem task;
            if (parsed is not null)
            {
                bool isInbox = parsed.TriggerType == TriggerType.Inbox;
                task = new TaskItem
                {
                    Title = parsed.CleanedTitle,
                    TriggerType = parsed.TriggerType,
                    DueAtMs = parsed.DueAtMs,
                    RRule = parsed.RRule,
                    IntervalDays = parsed.IntervalDays,
                    TimerMinutes = parsed.TimerMinutes,
                    TimeOfDayMinutes = parsed.TimeOfDayMinutes,
                    LunarMonth = parsed.LunarMonth,
                    LunarDay = parsed.LunarDay,
                    LunarIsLeap = parsed.LunarIsLeap,
                    Timezone = tz,
                    AckMode = isInbox ? AckMode.Notify : (parsed.DetectedAckMode ?? defaultAck),
                    NagPolicyJson = new NagPolicy(_settings.DefaultNagIntervalMinutes, _settings.DefaultNagMaxCount, 120).ToJson(),
                    CalendarMode = isInbox ? CalendarMode.Off : EnumWireExtensions.ParseCalendarMode(_settings.DefaultCalendarMode)
                };
                if (parsed.LeadReminders.Count > 0)
                {
                    task.SetLeadReminders(parsed.LeadReminders);
                }
            }
            else
            {
                var (trigger, dueMs, _) = DefaultScheduleCalculator.ComputeQuickAddPreset(_settings.QuickAddDefaultPreset, nowMs, tz, qh);
                bool isInbox = trigger == TriggerType.Inbox;
                task = new TaskItem
                {
                    Title = raw,
                    TriggerType = trigger,
                    DueAtMs = dueMs,
                    Timezone = tz,
                    AckMode = isInbox ? AckMode.Notify : defaultAck,
                    NagPolicyJson = new NagPolicy(_settings.DefaultNagIntervalMinutes, _settings.DefaultNagMaxCount, 120).ToJson(),
                    CalendarMode = isInbox ? CalendarMode.Off : EnumWireExtensions.ParseCalendarMode(_settings.DefaultCalendarMode)
                };
            }

            TaskItem created = await _repository.CreateTaskAsync(task).ConfigureAwait(false);
            _diagnostics.RunOnUi(() =>
            {
                _quickAddBox.Text = string.Empty;
                MainWindow.ShowUndoBanner(
                    ActionCopyCatalog.FormatSaved(created.Title, created.TriggerType, isEdit: false),
                    new TaskCreateUndoToken(created.Id));
            });
            await RefreshDataAsync().ConfigureAwait(false);
        }
        finally
        {
            _isSubmittingQuickAdd = false;
        }
    }

    [DllImport("user32.dll")]
    private static extern uint GetDpiForWindow(IntPtr hwnd);

    [DllImport("user32.dll")]
    [return: MarshalAs(UnmanagedType.Bool)]
    private static extern bool SetForegroundWindow(IntPtr hWnd);
}
