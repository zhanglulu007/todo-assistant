using Microsoft.Extensions.DependencyInjection;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Automation;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Controls.Primitives;
using Microsoft.UI.Xaml.Input;
using Microsoft.UI.Xaml.Navigation;
using TodoAssistant.App.Controls;
using TodoAssistant.App.Services;
using TodoAssistant.App.ViewModels;
using TodoAssistant.Core.Data;
using TodoAssistant.Core.Models;
using TodoAssistant.Core.Settings;
using TodoAssistant.Presentation;

namespace TodoAssistant.App.Views;

public sealed partial class TimerPage : Page, IRefreshablePage
{
    private readonly ReminderOrchestratorService _orchestrator;
    private readonly TodoRepository _repository;
    private readonly AppSettings _settings;
    private readonly DialogService _dialogService;
    private readonly DispatcherTimer _tickTimer;
    private readonly DispatcherTimer _reloadDebounceTimer;
    private bool _isActivePage;

    public TimerViewModel ViewModel { get; }

    public TimerPage()
    {
        ViewModel = App.Services.GetRequiredService<TimerViewModel>();
        _orchestrator = App.Services.GetRequiredService<ReminderOrchestratorService>();
        _repository = App.Services.GetRequiredService<TodoRepository>();
        _settings = App.Services.GetRequiredService<AppSettings>();
        _dialogService = App.Services.GetRequiredService<DialogService>();

        InitializeComponent();

        _tickTimer = new DispatcherTimer { Interval = TimeSpan.FromSeconds(1) };
        _tickTimer.Tick += (_, _) =>
        {
            if (!_isActivePage || App.MainWindowInstance?.IsUserVisible == false || !ViewModel.HasActiveTimers)
            {
                _tickTimer.Stop();
                return;
            }

            ViewModel.TickTimers();
        };

        _reloadDebounceTimer = new DispatcherTimer { Interval = TimeSpan.FromMilliseconds(150) };
        _reloadDebounceTimer.Tick += (_, _) =>
        {
            _reloadDebounceTimer.Stop();
            if (_isActivePage)
            {
                UiSafe.Run(() => ViewModel.LoadAsync(), "刷新计时器");
            }
        };
    }

    public Visibility BoolToVis(bool value) => value ? Visibility.Visible : Visibility.Collapsed;
    public Task RefreshAsync() => ViewModel.LoadAsync();

    protected override void OnNavigatedTo(NavigationEventArgs e)
    {
        base.OnNavigatedTo(e);
        _isActivePage = true;
        _orchestrator.RemindersUpdated += OnRemindersUpdated;
        _orchestrator.DayChanged += OnDayChanged;
        ViewModel.LoadedStateChanged += OnLoadedStateChanged;
        if (App.MainWindowInstance is MainWindow mainWin)
        {
            mainWin.UserVisibilityChanged += OnWindowVisibilityChanged;
        }

        UpdateTickTimerState();
        UiSafe.Run(() => ViewModel.LoadAsync(), "加载计时器");
    }

    protected override void OnNavigatedFrom(NavigationEventArgs e)
    {
        base.OnNavigatedFrom(e);
        _isActivePage = false;
        _orchestrator.RemindersUpdated -= OnRemindersUpdated;
        _orchestrator.DayChanged -= OnDayChanged;
        ViewModel.LoadedStateChanged -= OnLoadedStateChanged;
        if (App.MainWindowInstance is MainWindow mainWin)
        {
            mainWin.UserVisibilityChanged -= OnWindowVisibilityChanged;
        }

        _tickTimer.Stop();
        _reloadDebounceTimer.Stop();
    }

    private void UpdateTickTimerState()
    {
        bool windowVisible = App.MainWindowInstance?.IsUserVisible ?? true;
        bool shouldRun = _isActivePage && windowVisible && ViewModel.HasActiveTimers;
        if (shouldRun && !_tickTimer.IsEnabled)
        {
            _tickTimer.Start();
        }
        else if (!shouldRun && _tickTimer.IsEnabled)
        {
            _tickTimer.Stop();
        }
    }

    private void OnLoadedStateChanged(object? sender, EventArgs e) => UpdateTickTimerState();

    private void OnWindowVisibilityChanged(object? sender, bool isVisible)
    {
        UpdateTickTimerState();
        if (isVisible && _isActivePage)
        {
            UiSafe.Run(() => ViewModel.LoadAsync(), "恢复前台刷新计时");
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
                UiSafe.Run(() => ViewModel.LoadAsync(), "跨日刷新计时");
            }
        });
    }

    private void TemplateTile_Loaded(object sender, RoutedEventArgs e)
    {
        if (sender is UIElement el)
        {
            MotionHelper.AttachHoverScale(el, hoverScale: 1.012f, pressScale: 0.99f);
        }
    }

    private void NewTimerTemplate_Click(object sender, RoutedEventArgs e)
    {
        UiSafe.Run(async () =>
        {
            var dialog = new TaskEditorDialog(_repository, _settings, initialTriggerType: TriggerType.Timer);
            if (await _dialogService.ShowAsync(dialog, this) is null) return;

            if (dialog.WasSaved || dialog.WasDeleted || dialog.WasArchiveToggled)
            {
                await ViewModel.LoadAsync();
            }
        }, "新建计时模板");
    }

    private async Task OpenEditTemplateAsync(TaskListDisplayItem item)
    {
        var dialog = new TaskEditorDialog(_repository, _settings, item.Task);
        if (await _dialogService.ShowAsync(dialog, this) is null) return;

        if (dialog.WasSaved || dialog.WasDeleted || dialog.WasArchiveToggled)
        {
            await ViewModel.LoadAsync();
        }
    }

    private void TemplateBody_Tapped(object sender, TappedRoutedEventArgs e)
    {
        if (sender is FrameworkElement { Tag: TaskListDisplayItem item })
        {
            UiSafe.Run(() => OpenEditTemplateAsync(item), "编辑计时模板");
        }
    }

    private void StartTemplate_Click(object sender, RoutedEventArgs e)
    {
        if (sender is not FrameworkElement { Tag: TaskListDisplayItem item } anchor) return;

        // U-10: Clicking "运行中 · mm:ss" scrolls smoothly to the active timer card; "再开一个" is in the ⋯ menu.
        if (item.IsRunningTimer || ViewModel.IsTemplateRunning(item.TaskId))
        {
            PageScrollViewer.ChangeView(null, 0, null, disableAnimation: !MotionHelper.AnimationsEnabled);
            return;
        }

        UiSafe.Run(() => StartTemplateSafeAsync(anchor as Control, item), "开始计时");
    }

    private async Task StartTemplateSafeAsync(Control? button, TaskListDisplayItem item)
    {
        await UiSafe.RunOnceAsync($"start-timer:{item.TaskId}", async () =>
        {
            if (button is not null) button.IsEnabled = false;
            try
            {
                await ViewModel.StartTimerAsync(item.TaskId, item.Title);
            }
            finally
            {
                if (button is not null) button.IsEnabled = true;
            }
        }, "开始计时");
    }

    private void TemplateMore_Click(object sender, RoutedEventArgs e)
    {
        if (sender is FrameworkElement { Tag: TaskListDisplayItem item } anchor)
        {
            ShowTemplateContextMenu(anchor, item, null);
        }
    }

    private void TemplateTile_RightTapped(object sender, RightTappedRoutedEventArgs e)
    {
        if (sender is FrameworkElement { Tag: TaskListDisplayItem item } anchor)
        {
            e.Handled = true;
            ShowTemplateContextMenu(anchor, item, e.GetPosition(anchor));
        }
    }

    private void ShowTemplateContextMenu(FrameworkElement anchor, TaskListDisplayItem item, Windows.Foundation.Point? point)
    {
        var menu = new MenuFlyout { Placement = FlyoutPlacementMode.BottomEdgeAlignedRight };

        if (item.IsRunningTimer || ViewModel.IsTemplateRunning(item.TaskId))
        {
            var another = new MenuFlyoutItem { Text = "再开一个计时", Icon = new FontIcon { Glyph = ActionCopyCatalog.GlyphStartTimer } };
            another.Click += (_, _) => UiSafe.Run(() => StartTemplateSafeAsync(null, item), "开始计时");
            menu.Items.Add(another);
        }

        var edit = new MenuFlyoutItem { Text = "编辑模板", Icon = new FontIcon { Glyph = ActionCopyCatalog.GlyphEdit } };
        edit.Click += (_, _) => UiSafe.Run(() => OpenEditTemplateAsync(item), "编辑计时模板");
        menu.Items.Add(edit);

        var emojiItem = new MenuFlyoutItem { Text = "更改图标（Emoji）…", Icon = new FontIcon { Glyph = "\uE76E" } };
        emojiItem.Click += (_, _) => ShowEmojiPickerFlyout(anchor, item);
        menu.Items.Add(emojiItem);

        var dup = new MenuFlyoutItem { Text = "复制模板", Icon = new FontIcon { Glyph = "\uE8C8" } };
        dup.Click += (_, _) => UiSafe.Run(() => ViewModel.DuplicateTemplateAsync(item.TaskId), "复制计时模板");
        menu.Items.Add(dup);

        int idx = ViewModel.Templates.IndexOf(item);
        if (ViewModel.Templates.Count > 1 && idx >= 0)
        {
            menu.Items.Add(new MenuFlyoutSeparator());
            var movePrev = new MenuFlyoutItem { Text = "前移", Icon = new FontIcon { Glyph = "\uE76B" }, IsEnabled = idx > 0 };
            movePrev.Click += (_, _) => UiSafe.Run(() => ViewModel.MoveTemplateAsync(item.TaskId, -1), "前移模板");
            menu.Items.Add(movePrev);

            var moveNext = new MenuFlyoutItem { Text = "后移", Icon = new FontIcon { Glyph = "\uE76C" }, IsEnabled = idx < ViewModel.Templates.Count - 1 };
            moveNext.Click += (_, _) => UiSafe.Run(() => ViewModel.MoveTemplateAsync(item.TaskId, 1), "后移模板");
            menu.Items.Add(moveNext);
        }

        menu.Items.Add(new MenuFlyoutSeparator());

        var del = new MenuFlyoutItem
        {
            Text = "删除模板",
            Icon = new FontIcon { Glyph = ActionCopyCatalog.GlyphDelete, Foreground = ThemeResourceLookup.GetBrush(anchor, "DangerSoftFgBrush") },
            Foreground = ThemeResourceLookup.GetBrush(anchor, "DangerSoftFgBrush")
        };
        // I-10 / I-09a: Template deletion is immediately undoable via UndoService.
        del.Click += (_, _) => UiSafe.Run(() => ViewModel.DeleteTemplateAsync(item.TaskId, item.Title), "删除计时模板");
        menu.Items.Add(del);

        if (point.HasValue)
        {
            menu.ShowAt(anchor, new FlyoutShowOptions { Position = point.Value });
        }
        else
        {
            menu.ShowAt(anchor);
        }
    }

    // =========================================================================
    // Active TimerCard Events (U-10 / F-24)
    // =========================================================================

    private void TimerCard_ExtendFiveRequested(object? sender, ActiveTimerDisplayItem item) =>
        UiSafe.Run(() => ViewModel.ExtendMinutesAsync(item.OccurrenceId, 5), "延长计时");

    private void TimerCard_ExtendTenRequested(object? sender, ActiveTimerDisplayItem item) =>
        UiSafe.Run(() => ViewModel.ExtendMinutesAsync(item.OccurrenceId, 10), "延长计时");

    private void TimerCard_CompleteRequested(object? sender, ActiveTimerDisplayItem item) =>
        UiSafe.Run(() => UiSafe.RunOnceAsync($"done:{item.OccurrenceId}", () => ViewModel.CompleteTimerAsync(item.OccurrenceId, item.Title), "完成计时"), "完成计时");

    private void ShowEmojiPickerFlyout(FrameworkElement anchor, TaskListDisplayItem item)
    {
        var flyout = new Flyout { Placement = FlyoutPlacementMode.BottomEdgeAlignedRight };
        var root = new StackPanel { Spacing = 8, Width = 240 };
        root.Children.Add(new TextBlock
        {
            Text = $"选择「{item.Title}」图标",
            Style = Application.Current.Resources["CaptionTextStyle"] as Style
        });

        var wrap = new FlowWrapPanel { HorizontalSpacing = 6, VerticalSpacing = 6 };
        foreach (string emoji in TimerEmojiGuesser.CandidateEmojis)
        {
            string captured = emoji;
            var btn = new Button
            {
                Content = captured,
                Width = 36,
                Height = 36,
                Padding = new Thickness(0),
                CornerRadius = new CornerRadius(8),
                Style = Application.Current.Resources["IosChipButtonStyle"] as Style
            };
            AutomationProperties.SetName(btn, $"选择图标 {captured}");
            btn.Click += (_, _) =>
            {
                flyout.Hide();
                UiSafe.Run(() => ViewModel.SetTemplateEmojiAsync(item.TaskId, captured), "设置模板图标");
            };
            wrap.Children.Add(btn);
        }

        var autoBtn = new Button
        {
            Content = $"按标题自动猜测（{TimerEmojiGuesser.Guess(item.Title)}）",
            HorizontalAlignment = HorizontalAlignment.Stretch,
            Style = Application.Current.Resources["IosChipButtonStyle"] as Style
        };
        AutomationProperties.SetName(autoBtn, "恢复按标题自动猜测图标");
        autoBtn.Click += (_, _) =>
        {
            flyout.Hide();
            UiSafe.Run(() => ViewModel.SetTemplateEmojiAsync(item.TaskId, null), "重置模板图标");
        };

        root.Children.Add(wrap);
        root.Children.Add(autoBtn);
        flyout.Content = root;
        flyout.ShowAt(anchor);
    }

    private void TimerCard_CancelRequested(object? sender, ActiveTimerDisplayItem item) =>
        UiSafe.Run(() => ViewModel.CancelTimerAsync(item.OccurrenceId, item.Title), "取消计时");

    private void TimerCard_FloatRequested(object? sender, ActiveTimerDisplayItem item) =>
        App.Services.GetRequiredService<FloatingTimerManager>().ShowForTimer(item);

    // =========================================================================
    // Quick Ad-hoc Launch & Custom Minutes Flyout
    // =========================================================================

    private void QuickLaunchTimer_Click(object sender, RoutedEventArgs e)
    {
        if (sender is Button { Tag: string minStr } btn && int.TryParse(minStr, out int minutes))
        {
            UiSafe.Run(() => UiSafe.RunOnceAsync($"quick-timer:{minutes}", async () =>
            {
                btn.IsEnabled = false;
                try
                {
                    await ViewModel.QuickStartAdHocTimerAsync(minutes);
                }
                finally
                {
                    btn.IsEnabled = true;
                }
            }, "启动临时倒计时"), "启动临时倒计时");
        }
    }

    private void CustomTimerButton_Click(object sender, RoutedEventArgs e)
    {
        var flyout = new Flyout { Placement = FlyoutPlacementMode.BottomEdgeAlignedLeft };
        var panel = new StackPanel { Spacing = 10, Width = 260 };

        var minBox = new NumberBox
        {
            Header = "倒计时时长（分钟）",
            Minimum = 1,
            Maximum = 1440,
            Value = 20,
            SpinButtonPlacementMode = NumberBoxSpinButtonPlacementMode.Compact
        };
        AutomationProperties.SetName(minBox, "自定义倒计时分钟数");

        var titleBox = new TextBox
        {
            Header = "名称（可选）",
            PlaceholderText = "例如：炖汤 / 休息",
            CornerRadius = new CornerRadius(8)
        };
        AutomationProperties.SetName(titleBox, "自定义倒计时名称");

        var startBtn = new Button
        {
            Content = "立即开始",
            HorizontalAlignment = HorizontalAlignment.Stretch,
            Style = Application.Current.Resources["IosPrimaryButtonStyle"] as Style
        };
        AutomationProperties.SetName(startBtn, "立即开始自定义倒计时");
        startBtn.Click += (_, _) =>
        {
            int mins = double.IsNaN(minBox.Value) ? 20 : Math.Clamp((int)Math.Round(minBox.Value), 1, 1440);
            string? customName = titleBox.Text?.Trim();
            flyout.Hide();
            UiSafe.Run(() => ViewModel.QuickStartAdHocTimerAsync(mins, customName), "启动自定义倒计时");
        };

        panel.Children.Add(minBox);
        panel.Children.Add(titleBox);
        panel.Children.Add(startBtn);
        flyout.Content = panel;
        flyout.ShowAt(CustomTimerButton);
    }

    private void StarterTemplate_Click(object sender, RoutedEventArgs e)
    {
        if (sender is Button { Tag: StarterTemplateSpec spec } btn)
        {
            UiSafe.Run(() => UiSafe.RunOnceAsync($"starter:{spec.Title}", async () =>
            {
                btn.IsEnabled = false;
                try
                {
                    await ViewModel.CreateStarterTemplateAsync(spec.Title, spec.Minutes);
                }
                finally
                {
                    btn.IsEnabled = true;
                }
            }, "添加推荐模板"), "添加推荐模板");
        }
    }

    private void AddAllStarters_Click(object sender, RoutedEventArgs e) =>
        UiSafe.Run(() => ViewModel.AddAllRemainingStartersAsync(), "添加全部推荐模板");
}
