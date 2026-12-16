using System.Globalization;
using System.Runtime.InteropServices;
using Microsoft.Extensions.DependencyInjection;
using Microsoft.UI;
using Microsoft.UI.Input;
using Microsoft.UI.Windowing;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Automation;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Controls.Primitives;
using Microsoft.UI.Xaml.Input;
using TodoAssistant.App.Controls;
using TodoAssistant.App.Services;
using TodoAssistant.Core.Ai;
using TodoAssistant.Core.Data;
using TodoAssistant.Core.Models;
using TodoAssistant.Core.Recurrence;
using TodoAssistant.Core.Settings;
using TodoAssistant.Core.Undo;
using TodoAssistant.Presentation;
using Windows.Graphics;
using Windows.System;
using Windows.UI.Core;
using WinRT.Interop;

namespace TodoAssistant.App.Views;

/// <summary>
/// U-13 / I-08 / I-16 / I-21 / F-18 / N-33 / N-44 / N-45 / N-46:
/// Floating "速记" capture window with 300ms live offline NL preview pills, continuous entry
/// (Enter adds &amp; stays open, Shift+Enter adds &amp; closes, Ctrl+Enter parses with AI),
/// focus-safe Enter handling, AI context hint passthrough, dynamic hotkey pill, and work-area clamping.
/// </summary>
public sealed partial class QuickAddWindow : Window
{
    private const int BaseWidth = 590;
    private const int CompactHeight = 376;
    private const int ExpandedHeight = 548;

    private readonly TodoRepository _repository;
    private readonly AppSettings _settings;
    private readonly AiAssistantService _aiService;
    private readonly GlobalHotkeyService _hotkeyService;
    private readonly UndoService _undoService;
    private readonly IntPtr _hwnd;
    private readonly AppWindow _appWindow;
    private readonly DispatcherTimer _nlDebounceTimer;
    private readonly DispatcherTimer _minuteRefreshTimer;

    private string _selectedPresetKey = DefaultScheduleCalculator.PresetOneHour;
    private bool _isSaving;
    private bool _isAiParsing;
    private bool _hasInitiallyFocused;
    private bool _nlScheduleDismissed;
    private bool _nlAckDismissed;
    private int _sessionAddedCount;
    private string? _lastAddedTaskId;
    private InlineQuickAddPreview? _livePreview;
    private CancellationTokenSource? _aiParseCts;
    private AiPlanResult? _currentAiPlan;

    public QuickAddWindow(TodoRepository repository, AppSettings settings, AiAssistantService aiService)
    {
        _repository = repository;
        _settings = settings;
        _aiService = aiService;
        _hotkeyService = App.Services.GetRequiredService<GlobalHotkeyService>();
        _undoService = App.Services.GetRequiredService<UndoService>();

        InitializeComponent();

        _hwnd = WindowNative.GetWindowHandle(this);
        WindowId windowId = Win32Interop.GetWindowIdFromWindow(_hwnd);
        _appWindow = AppWindow.GetFromWindowId(windowId);

        ExtendsContentIntoTitleBar = true;
        SetTitleBar(TitleBarDragRegion);

        string icoPath = Path.Combine(AppContext.BaseDirectory, "Assets", "app.ico");
        if (File.Exists(icoPath))
        {
            _appWindow.SetIcon(icoPath);
        }

        if (_appWindow.Presenter is OverlappedPresenter presenter)
        {
            presenter.IsAlwaysOnTop = true;
            presenter.IsResizable = false;
            presenter.IsMaximizable = false;
            presenter.IsMinimizable = false;
        }

        _selectedPresetKey = NormalizePresetKey(_settings.QuickAddDefaultPreset);

        AckModeCombo.SelectedIndex = EnumWireExtensions.ParseAckMode(_settings.DefaultAckMode) switch
        {
            AckMode.Confirm => 1,
            AckMode.Alarm => 2,
            _ => 0
        };

        _nlDebounceTimer = new DispatcherTimer { Interval = TimeSpan.FromMilliseconds(300) };
        _nlDebounceTimer.Tick += (_, _) =>
        {
            _nlDebounceTimer.Stop();
            EvaluateLiveNlPreview();
        };

        // N-45: Minute-aligned timer keeps preset labels & preview fresh while QuickAdd stays open.
        _minuteRefreshTimer = new DispatcherTimer { Interval = TimeSpan.FromSeconds(Math.Max(1, 60 - DateTimeOffset.Now.Second)) };
        _minuteRefreshTimer.Tick += (_, _) =>
        {
            UpdatePresetsAndPreview();
            _minuteRefreshTimer.Interval = TimeSpan.FromSeconds(Math.Max(1, 60 - DateTimeOffset.Now.Second));
        };
        _minuteRefreshTimer.Start();

        ResizeAndCenterOnCursorDisplay(BaseWidth, CompactHeight);
        UpdateHotkeyPill();
        SyncPresetButtonsUi();
        UpdatePresetsAndPreview();

        RootGrid.ActualThemeChanged += (_, _) =>
            ThemeResourceLookup.ApplyTitleBarCaptionColors(_appWindow, RootGrid.ActualTheme);
        Activated += OnWindowActivated;
        Closed += OnWindowClosed;
    }

    public void ApplyTheme(ElementTheme theme)
    {
        RootGrid.RequestedTheme = theme;
        ThemeResourceLookup.ApplyTitleBarCaptionColors(_appWindow, RootGrid.ActualTheme);
    }

    public void FocusInputAndBringToFront()
    {
        UpdateHotkeyPill();
        UpdatePresetsAndPreview();
        int targetLogicalH = ComputeDesiredHeight();
        ResizeAndCenterOnCursorDisplay(BaseWidth, targetLogicalH);

        _appWindow.Show();
        Activate();
        ThemeResourceLookup.ApplyTitleBarCaptionColors(_appWindow, RootGrid.ActualTheme);
        SetForegroundWindow(_hwnd);
        MotionHelper.AnimateFadeSlideIn(BodyGrid, offsetY: 10, durationMs: 210);
        TitleBox.Focus(FocusState.Programmatic);
        TitleBox.SelectAll();
        _hasInitiallyFocused = true;
    }

    private void OnWindowActivated(object sender, Microsoft.UI.Xaml.WindowActivatedEventArgs args)
    {
        if (args.WindowActivationState == WindowActivationState.Deactivated)
        {
            return;
        }

        // N-45: Always refresh time labels on activation.
        UpdateHotkeyPill();
        UpdatePresetsAndPreview();

        // U-13 / V6: Focus TitleBox ONLY on first open; never hijack focus from buttons/combos later!
        if (!_hasInitiallyFocused)
        {
            _hasInitiallyFocused = true;
            TitleBox.Focus(FocusState.Programmatic);
        }
    }

    private void OnWindowClosed(object sender, WindowEventArgs args)
    {
        _nlDebounceTimer.Stop();
        _minuteRefreshTimer.Stop();
        _aiParseCts?.Cancel();
        _aiParseCts?.Dispose();
        _aiParseCts = null;
    }

    private void UpdateHotkeyPill()
    {
        string? hint = _hotkeyService.ActiveHintOrNull;
        if (string.IsNullOrWhiteSpace(hint))
        {
            HotkeyPillBorder.Visibility = Visibility.Collapsed;
        }
        else
        {
            HotkeyPillText.Text = hint;
            HotkeyPillBorder.Visibility = Visibility.Visible;
        }
    }

    private int ComputeDesiredHeight()
    {
        int h = AiPreviewBorder.Visibility == Visibility.Visible ? ExpandedHeight : CompactHeight;
        if (InlineNlPillsPanel.Visibility == Visibility.Visible) h += 30;
        if (SessionSavedBar.Visibility == Visibility.Visible) h += 38;
        return h;
    }

    private double GetDpiScale()
    {
        if (RootGrid.XamlRoot is { RasterizationScale: > 0 } root) return root.RasterizationScale;
        uint dpi = GetDpiForWindow(_hwnd);
        return dpi > 0 ? dpi / 96.0 : 1.0;
    }

    private void ResizeClampedForDpi(int logicalWidth, int logicalHeight)
    {
        try
        {
            DisplayArea display = DisplayArea.GetFromWindowId(_appWindow.Id, DisplayAreaFallback.Primary);
            RectInt32 work = display.WorkArea;
            double scale = GetDpiScale();
            // I-16: Always clamp expanded height & width to current monitor work area.
            int physW = Math.Min((int)Math.Round(logicalWidth * scale), Math.Max(420, work.Width - 40));
            int physH = Math.Min((int)Math.Round(logicalHeight * scale), Math.Max(280, work.Height - 40));
            PointInt32 pos = _appWindow.Position;
            int clampedX = Math.Clamp(pos.X, work.X, Math.Max(work.X, work.X + work.Width - physW));
            int clampedY = Math.Clamp(pos.Y, work.Y, Math.Max(work.Y, work.Y + work.Height - physH));
            _appWindow.MoveAndResize(new RectInt32(clampedX, clampedY, physW, physH));
        }
        catch
        {
            double scale = GetDpiScale();
            _appWindow.Resize(new SizeInt32((int)Math.Round(logicalWidth * scale), (int)Math.Round(logicalHeight * scale)));
        }
    }

    private void ResizeAndCenterOnCursorDisplay(int logicalWidth, int logicalHeight)
    {
        try
        {
            DisplayArea display = GetCursorPos(out NativePoint cursor)
                ? DisplayArea.GetFromPoint(new PointInt32(cursor.X, cursor.Y), DisplayAreaFallback.Primary)
                : DisplayArea.GetFromWindowId(_appWindow.Id, DisplayAreaFallback.Primary);

            RectInt32 work = display.WorkArea;
            double scale = GetDpiScale();
            int physW = Math.Min((int)Math.Round(logicalWidth * scale), Math.Max(420, work.Width - 40));
            int physH = Math.Min((int)Math.Round(logicalHeight * scale), Math.Max(280, work.Height - 40));
            int x = work.X + Math.Max(0, (work.Width - physW) / 2);
            int y = work.Y + Math.Max(0, (work.Height - physH) / 3);
            _appWindow.MoveAndResize(new RectInt32(x, y, physW, physH));

            double updatedScale = GetDpiScale();
            if (Math.Abs(updatedScale - scale) > 0.01)
            {
                physW = Math.Min((int)Math.Round(logicalWidth * updatedScale), Math.Max(420, work.Width - 40));
                physH = Math.Min((int)Math.Round(logicalHeight * updatedScale), Math.Max(280, work.Height - 40));
                x = work.X + Math.Max(0, (work.Width - physW) / 2);
                y = work.Y + Math.Max(0, (work.Height - physH) / 3);
                _appWindow.MoveAndResize(new RectInt32(x, y, physW, physH));
            }
        }
        catch
        {
            ResizeClampedForDpi(logicalWidth, logicalHeight);
        }
    }

    // =========================================================================
    // F-18: Live 300ms Offline NL Preview Pills & Presets
    // =========================================================================

    private void TitleBox_TextChanged(object sender, TextChangedEventArgs e)
    {
        if (_currentAiPlan is not null)
        {
            DismissAiPreview();
        }

        _nlDebounceTimer.Stop();
        string text = TitleBox.Text?.Trim() ?? string.Empty;
        if (text.Length < 2)
        {
            _nlScheduleDismissed = false;
            _nlAckDismissed = false;
            _livePreview = null;
            RenderLiveNlPills();
            return;
        }

        _nlDebounceTimer.Start();
    }

    private void EvaluateLiveNlPreview()
    {
        string raw = TitleBox.Text?.Trim() ?? string.Empty;
        if (raw.Length < 2)
        {
            _livePreview = null;
            RenderLiveNlPills();
            return;
        }

        long nowMs = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
        string tzId = TimeZoneHelper.GetDefaultIanaTimeZoneId();
        _livePreview = QuickAddInlineParser.TryParse(raw, nowMs, tzId, GetSelectedAckMode());
        RenderLiveNlPills();
    }

    private bool HasActiveNlSchedule => _livePreview is { HasScheduleSignal: true } && !_nlScheduleDismissed;
    private bool HasActiveNlAck => _livePreview is { HasAckSignal: true, DetectedAckMode: not null } && !_nlAckDismissed;

    private void RenderLiveNlPills()
    {
        InlineNlPillsPanel.Children.Clear();

        if (HasActiveNlSchedule && _livePreview is InlineQuickAddPreview p)
        {
            string schedLabel = p.TriggerType switch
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

            AddDismissiblePreviewPill($"识别时间：{schedLabel}", () =>
            {
                _nlScheduleDismissed = true;
                RenderLiveNlPills();
            });
        }

        if (HasActiveNlAck && _livePreview?.DetectedAckMode is AckMode ack)
        {
            AddDismissiblePreviewPill($"识别强度：{ack.ToDisplayName()}", () =>
            {
                _nlAckDismissed = true;
                RenderLiveNlPills();
            });
        }

        bool visible = InlineNlPillsPanel.Children.Count > 0;
        InlineNlPillsPanel.Visibility = visible ? Visibility.Visible : Visibility.Collapsed;
        SyncPresetButtonsUi();
        UpdatePresetsAndPreview();
        ResizeClampedForDpi(BaseWidth, ComputeDesiredHeight());
    }

    private void AddDismissiblePreviewPill(string text, Action onDismiss)
    {
        var content = new StackPanel { Orientation = Orientation.Horizontal, Spacing = 6 };
        content.Children.Add(new TextBlock
        {
            Text = text,
            Style = Application.Current.Resources["CaptionTextStyle"] as Style,
            Foreground = ThemeResourceLookup.GetBrush(RootGrid, "AccentSoftFgBrush"),
            VerticalAlignment = VerticalAlignment.Center
        });
        content.Children.Add(new FontIcon { Glyph = "\uE711", FontSize = 10, Opacity = 0.75, VerticalAlignment = VerticalAlignment.Center });

        var btn = new Button
        {
            Content = content,
            CornerRadius = new CornerRadius(8),
            Padding = new Thickness(9, 4, 9, 4),
            Background = ThemeResourceLookup.GetBrush(RootGrid, "AccentSoftBgBrush"),
            BorderBrush = ThemeResourceLookup.GetBrush(RootGrid, "AccentSoftBorderBrush"),
            BorderThickness = new Thickness(1)
        };
        AutomationProperties.SetName(btn, $"移除{text}");
        btn.Click += (_, _) => onDismiss();
        InlineNlPillsPanel.Children.Add(btn);
    }

    private void PresetChip_Click(object sender, RoutedEventArgs e)
    {
        if (sender is not ToggleButton { Tag: string key }) return;
        _selectedPresetKey = key;
        if (HasActiveNlSchedule)
        {
            _nlScheduleDismissed = true;
            RenderLiveNlPills();
        }
        else
        {
            SyncPresetButtonsUi();
            UpdatePresetsAndPreview();
        }
    }

    private void SyncPresetButtonsUi()
    {
        // U-13: Auto-uncheck preset chips while an active NL schedule pill takes precedence.
        bool nlOverrides = HasActiveNlSchedule;
        PresetOneHourBtn.IsChecked = !nlOverrides && _selectedPresetKey == DefaultScheduleCalculator.PresetOneHour;
        PresetTonightBtn.IsChecked = !nlOverrides && _selectedPresetKey == DefaultScheduleCalculator.PresetTonight;
        PresetTomorrowBtn.IsChecked = !nlOverrides && _selectedPresetKey == DefaultScheduleCalculator.PresetTomorrow;
        PresetWeekendBtn.IsChecked = !nlOverrides && _selectedPresetKey == DefaultScheduleCalculator.PresetWeekend;
        PresetInboxBtn.IsChecked = !nlOverrides && _selectedPresetKey == DefaultScheduleCalculator.PresetInbox;

        bool isInboxEffective = !nlOverrides && _selectedPresetKey == DefaultScheduleCalculator.PresetInbox;
        AckModeCombo.IsEnabled = !isInboxEffective;
    }

    private void UpdatePresetsAndPreview()
    {
        long nowMs = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
        string tzId = TimeZoneHelper.GetDefaultIanaTimeZoneId();
        QuietHoursPolicy qh = _settings.GetQuietHoursPolicy();

        var (_, oneHourDueMs, oneHourLabel) = DefaultScheduleCalculator.ComputeQuickAddPreset(DefaultScheduleCalculator.PresetOneHour, nowMs, tzId, qh);
        var (_, tonightDueMs, tonightLabel) = DefaultScheduleCalculator.ComputeQuickAddPreset(DefaultScheduleCalculator.PresetTonight, nowMs, tzId, qh);
        var (_, tomorrowDueMs, tomorrowLabel) = DefaultScheduleCalculator.ComputeQuickAddPreset(DefaultScheduleCalculator.PresetTomorrow, nowMs, tzId, qh);
        var (_, _, weekendLabel) = DefaultScheduleCalculator.ComputeQuickAddPreset(DefaultScheduleCalculator.PresetWeekend, nowMs, tzId, qh);

        PresetOneHourBtn.Content = oneHourLabel;
        PresetTonightBtn.Content = tonightLabel;
        PresetTomorrowBtn.Content = tomorrowLabel;
        PresetWeekendBtn.Content = weekendLabel;

        // Deduplicate preset chips when late-evening 1h / tonight / tomorrow roll onto the same morning slot.
        bool hideTonight = oneHourDueMs.HasValue && tonightDueMs.HasValue && oneHourDueMs.Value == tonightDueMs.Value;
        bool hideTomorrow = tonightLabel.StartsWith("明早", StringComparison.Ordinal) ||
            (tomorrowDueMs.HasValue &&
             ((oneHourDueMs.HasValue && tomorrowDueMs.Value == oneHourDueMs.Value) ||
              (tonightDueMs.HasValue && tomorrowDueMs.Value == tonightDueMs.Value)));
        PresetTonightBtn.Visibility = hideTonight ? Visibility.Collapsed : Visibility.Visible;
        PresetTomorrowBtn.Visibility = hideTomorrow ? Visibility.Collapsed : Visibility.Visible;
        if (hideTonight && _selectedPresetKey == DefaultScheduleCalculator.PresetTonight)
        {
            _selectedPresetKey = DefaultScheduleCalculator.PresetOneHour;
            SyncPresetButtonsUi();
        }
        else if (hideTomorrow && _selectedPresetKey == DefaultScheduleCalculator.PresetTomorrow)
        {
            _selectedPresetKey = hideTonight ? DefaultScheduleCalculator.PresetOneHour : DefaultScheduleCalculator.PresetTonight;
            SyncPresetButtonsUi();
        }

        if (HasActiveNlSchedule && _livePreview is InlineQuickAddPreview p)
        {
            TimePreviewText.Text = p.DueAtMs.HasValue
                ? $"计划提醒：{RelativeTimeFormatter.FormatRelativeDateTime(p.DueAtMs.Value)}"
                : $"已识别规则：{p.TriggerType.ToDisplayName()}";
            return;
        }

        var (trigger, dueMs, _) = DefaultScheduleCalculator.ComputeQuickAddPreset(_selectedPresetKey, nowMs, tzId, qh);
        TimePreviewText.Text = trigger == TriggerType.Inbox || !dueMs.HasValue
            ? "将保存到收件箱（不设提醒时间）"
            : $"计划提醒：{RelativeTimeFormatter.FormatRelativeDateTime(dueMs.Value)}";
    }

    private AckMode GetSelectedAckMode() => AckModeCombo.SelectedIndex switch
    {
        1 => AckMode.Confirm,
        2 => AckMode.Alarm,
        _ => AckMode.Notify
    };

    // =========================================================================
    // Focus-Safe Keyboard Handling (I-08 / I-21 / N-33)
    // =========================================================================

    private void RootGrid_PreviewKeyDown(object sender, KeyRoutedEventArgs e)
    {
        if (e.Key == VirtualKey.Escape)
        {
            e.Handled = true;
            if (_isAiParsing)
            {
                _aiParseCts?.Cancel();
                return;
            }

            if (AiPreviewBorder.Visibility == Visibility.Visible)
            {
                DismissAiPreview();
                return;
            }

            if (!_isSaving)
            {
                Close();
            }

            return;
        }

        // N-33: NEVER hijack Enter when focus is on a Button (like Cancel / Open Assistant)!
        if (e.Key == VirtualKey.Enter && RootGrid.XamlRoot is not null)
        {
            object? focused = FocusManager.GetFocusedElement(RootGrid.XamlRoot);
            bool inTextInput = ReferenceEquals(focused, TitleBox) || ReferenceEquals(focused, NotesBox);
            if (!inTextInput)
            {
                return;
            }
        }
    }

    private void InputBox_KeyDown(object sender, KeyRoutedEventArgs e)
    {
        if (e.Key != VirtualKey.Enter) return;
        e.Handled = true;

        if (_currentAiPlan is not null &&
            AiPreviewBorder.Visibility == Visibility.Visible &&
            AiConfirmSaveButton.Visibility == Visibility.Visible)
        {
            _ = ConfirmAiPlanAsync(closeAfter: true);
            return;
        }

        CoreVirtualKeyStates ctrl = InputKeyboardSource.GetKeyStateForCurrentThread(VirtualKey.Control);
        CoreVirtualKeyStates shift = InputKeyboardSource.GetKeyStateForCurrentThread(VirtualKey.Shift);
        bool isCtrl = (ctrl & CoreVirtualKeyStates.Down) == CoreVirtualKeyStates.Down;
        bool isShift = (shift & CoreVirtualKeyStates.Down) == CoreVirtualKeyStates.Down;

        if (isCtrl)
        {
            _ = ParseWithAiAsync();
        }
        else
        {
            // I-08: Enter keeps window open for continuous capture; Shift+Enter saves and closes!
            _ = SaveTaskAsync(closeAfter: isShift);
        }
    }

    private void CancelButton_Click(object sender, RoutedEventArgs e)
    {
        if (_isAiParsing)
        {
            _aiParseCts?.Cancel();
            return;
        }

        Close();
    }

    private void SaveButton_Click(object sender, RoutedEventArgs e) => _ = SaveTaskAsync(closeAfter: false);
    private void AiParseButton_Click(object sender, RoutedEventArgs e) => _ = ParseWithAiAsync();
    private void AiDismissPreview_Click(object sender, RoutedEventArgs e) => DismissAiPreview();
    private void AiConfirmSave_Click(object sender, RoutedEventArgs e) => _ = ConfirmAiPlanAsync(closeAfter: true);

    private void MoreOptionsButton_Click(object sender, RoutedEventArgs e)
    {
        // P2-8: Flush any pending 300ms NL debounce so parsed schedule/repeat/ack carries into full editor.
        if (_nlDebounceTimer.IsEnabled)
        {
            _nlDebounceTimer.Stop();
            EvaluateLiveNlPreview();
        }

        string draftTitle = TitleBox.Text?.Trim() ?? string.Empty;
        string draftNotes = NotesBox.Text?.Trim() ?? string.Empty;
        long nowMs = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
        string tzId = TimeZoneHelper.GetDefaultIanaTimeZoneId();
        InlineQuickAddPreview? nlPreview = HasActiveNlSchedule ? _livePreview : null;
        var (trigger, dueMs, _) = DefaultScheduleCalculator.ComputeQuickAddPreset(_selectedPresetKey, nowMs, tzId, _settings.GetQuietHoursPolicy());
        AckMode ack = trigger == TriggerType.Inbox ? AckMode.Notify : GetSelectedAckMode();

        Close();
        App.MainWindowInstance?.ShowAndActivate();
        if (App.MainWindowInstance is MainWindow mw)
        {
            UiSafe.Run(() => mw.OpenNewTaskDialogAsync(
                initialTriggerType: nlPreview?.TriggerType ?? trigger,
                initialTitle: string.IsNullOrEmpty(draftTitle) ? null : draftTitle,
                initialNotes: string.IsNullOrEmpty(draftNotes) ? null : draftNotes,
                initialDueAtMs: nlPreview?.DueAtMs ?? dueMs,
                initialAckMode: nlPreview?.DetectedAckMode ?? ack,
                initialNlPreview: nlPreview), "打开完整编辑器");
        }
    }

    private void AiOpenAssistant_Click(object sender, RoutedEventArgs e)
    {
        string input = TitleBox.Text?.Trim() ?? string.Empty;
        if (!string.IsNullOrEmpty(input))
        {
            _aiService.PendingHandoffInput = input;
        }

        Close();
        App.MainWindowInstance?.ShowAndActivate();
        App.MainWindowInstance?.NavigateToTag("ai");
    }

    private void DismissAiPreview()
    {
        _currentAiPlan = null;
        AiPreviewBorder.Visibility = Visibility.Collapsed;
        ResizeClampedForDpi(BaseWidth, ComputeDesiredHeight());
    }

    // =========================================================================
    // AI Parse (with N-44 User Preset/Ack Context Hint)
    // =========================================================================

    private async Task ParseWithAiAsync()
    {
        if (_isAiParsing || _isSaving) return;

        string input = TitleBox.Text?.Trim() ?? string.Empty;
        if (string.IsNullOrEmpty(input))
        {
            HintText.Text = "请先输入自然语言指令，例如：明天下午 3 点开会，强提醒。";
            HintText.Visibility = Visibility.Visible;
            TitleBox.Focus(FocusState.Programmatic);
            return;
        }

        _aiParseCts?.Cancel();
        _aiParseCts?.Dispose();
        _aiParseCts = new CancellationTokenSource();
        CancellationToken ct = _aiParseCts.Token;

        _isAiParsing = true;
        AiParseButton.IsEnabled = false;
        SaveButton.IsEnabled = false;
        AiParseSpinner.IsActive = true;
        AiParseSpinner.Visibility = Visibility.Visible;
        AiParseIcon.Visibility = Visibility.Collapsed;
        AiParseButtonLabel.Text = "解析中…";
        HintText.Visibility = Visibility.Collapsed;

        try
        {
            AiPlanResult plan = await _aiService.PlanAsync(input, ct);
            _currentAiPlan = plan;

            string modeLabel = plan.UsedOfflineFallback
                ? "离线"
                : ActionCopyCatalog.DescribeAiProviderMode(false, _aiService.HasLlmApiKey, _settings.LlmBaseUrl, plan.ModelUsed ?? _settings.LlmModel);
            AiPreviewHeaderText.Text = $"智能解析预览 · {modeLabel}";

            var writeOps = plan.Operations.Where(o => o.IsWriteOperation).ToList();
            var queryOps = plan.Operations.Where(o => !o.IsWriteOperation).ToList();
            bool hasDestructive = writeOps.Any(o => o.IsDestructive);

            if (writeOps.Count == 0 && queryOps.Count > 0)
            {
                IReadOnlyList<AiQueryMatch> matches = await _aiService.ExecuteQueryAsync(queryOps[0], ct);
                string topPreview = matches.Count == 0
                    ? "没有找到符合条件的待办。"
                    : $"共找到 {matches.Count} 条：{string.Join("、", matches.Take(3).Select(m => m.Title))}" +
                      (matches.Count > 3 ? " 等" : string.Empty);
                AiPreviewSummaryText.Text = $"{queryOps[0].Summary} — {topPreview}";
                AiConfirmSaveButton.Visibility = Visibility.Collapsed;
                AiOpenAssistantButton.Visibility = Visibility.Visible;
            }
            else if (writeOps.Count == 0)
            {
                AiPreviewSummaryText.Text = plan.AssistantReply;
                AiConfirmSaveButton.Visibility = Visibility.Collapsed;
                AiOpenAssistantButton.Visibility = Visibility.Visible;
            }
            else if (hasDestructive)
            {
                string lines = string.Join("\n", writeOps.Select(o => $"• [{o.Kind.ToDisplayBadge()}] {o.Summary}"));
                AiPreviewSummaryText.Text = $"{lines}\n包含删除操作，请前往「助手」页面进行二次确认。";
                AiConfirmSaveButton.Visibility = Visibility.Collapsed;
                AiOpenAssistantButton.Visibility = Visibility.Visible;
            }
            else if (writeOps.Count == 1)
            {
                AiPreviewSummaryText.Text = writeOps[0].Summary;
                AiConfirmSaveButton.Content = "确认保存";
                AiConfirmSaveButton.Visibility = Visibility.Visible;
                AiOpenAssistantButton.Visibility = Visibility.Collapsed;
            }
            else
            {
                string lines = string.Join("\n", writeOps.Select(o => $"• [{o.Kind.ToDisplayBadge()}] {o.Summary}"));
                AiPreviewSummaryText.Text = $"识别到 {writeOps.Count} 项操作：\n{lines}";
                AiConfirmSaveButton.Content = $"确认全部执行 ({writeOps.Count})";
                AiConfirmSaveButton.Visibility = Visibility.Visible;
                AiOpenAssistantButton.Visibility = Visibility.Visible;
            }

            AiPreviewBorder.Visibility = Visibility.Visible;
            ResizeClampedForDpi(BaseWidth, ComputeDesiredHeight());
            MotionHelper.AnimateFadeSlideIn(AiPreviewBorder, offsetY: 8, durationMs: 200);
        }
        catch (OperationCanceledException)
        {
            HintText.Text = "已取消智能解析。";
            HintText.Visibility = Visibility.Visible;
        }
        catch (Exception ex)
        {
            UserFacingErrorInfo err = UserFacingError.From(ex, "智能解析");
            HintText.Text = err.FriendlyMessage;
            HintText.Visibility = Visibility.Visible;
        }
        finally
        {
            _isAiParsing = false;
            AiParseButton.IsEnabled = true;
            SaveButton.IsEnabled = true;
            AiParseSpinner.IsActive = false;
            AiParseSpinner.Visibility = Visibility.Collapsed;
            AiParseIcon.Visibility = Visibility.Visible;
            AiParseButtonLabel.Text = "智能解析";
        }
    }

    private async Task ConfirmAiPlanAsync(bool closeAfter)
    {
        if (_isSaving || _currentAiPlan is null) return;

        List<AiOperation> writeOps = _currentAiPlan.Operations
            .Where(o => o.IsWriteOperation && !o.IsDestructive)
            .ToList();
        if (writeOps.Count == 0) return;

        // N-44: Respect user-selected QuickAdd preset schedule & AckMode when AI plan left them unset!
        long nowMs = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
        string tzId = TimeZoneHelper.GetDefaultIanaTimeZoneId();
        var (presetTrigger, presetDueMs, _) = DefaultScheduleCalculator.ComputeQuickAddPreset(_selectedPresetKey, nowMs, tzId, _settings.GetQuietHoursPolicy());
        AckMode selectedAck = GetSelectedAckMode();
        string notes = NotesBox.Text?.Trim() ?? string.Empty;

        for (int i = 0; i < writeOps.Count; i++)
        {
            AiOperation op = writeOps[i];
            if (op.Kind != AiOperationKind.CreateTask) continue;

            if (op.TriggerType is null or TriggerType.Inbox && string.IsNullOrWhiteSpace(op.DueAtIso) &&
                string.IsNullOrWhiteSpace(op.RRule) && !op.IntervalDays.HasValue && !op.TimerMinutes.HasValue)
            {
                if (presetTrigger == TriggerType.Once && presetDueMs.HasValue)
                {
                    op = op with
                    {
                        TriggerType = TriggerType.Once,
                        DueAtIso = DateTimeOffset.FromUnixTimeMilliseconds(presetDueMs.Value).ToLocalTime().ToString("O", CultureInfo.InvariantCulture)
                    };
                }
            }

            if (!op.AckMode.HasValue && op.TriggerType != TriggerType.Inbox)
            {
                op = op with { AckMode = selectedAck };
            }

            if (writeOps.Count == 1 && !string.IsNullOrEmpty(notes) && string.IsNullOrWhiteSpace(op.Notes))
            {
                op = op with { Notes = notes };
            }

            writeOps[i] = op;
        }

        _isSaving = true;
        AiConfirmSaveButton.IsEnabled = false;
        SaveButton.IsEnabled = false;
        HintText.Visibility = Visibility.Collapsed;

        try
        {
            AiExecutionSummary summary = await _aiService.ExecuteOperationsAsync(writeOps);
            if (summary.AllSucceeded)
            {
                string msg = $"已执行 {summary.SuccessCount} 项操作";
                List<UndoToken> undoTokens = summary.Items
                    .Where(r => r.Success && r.UndoToken is not null)
                    .Select(r => r.UndoToken!)
                    .ToList();
                if (undoTokens.Count > 0)
                {
                    UndoToken combined = undoTokens.Count == 1
                        ? undoTokens[0]
                        : new BatchUndoToken(undoTokens);
                    MainWindow.ShowUndoBanner(msg, combined);
                }
                else
                {
                    MainWindow.ShowGlobalBanner(msg, severity: InfoBarSeverity.Success);
                }

                NotifyIfMainWindowHidden("速记已完成", msg);
                if (closeAfter)
                {
                    Close();
                }

                return;
            }

            string err = string.Join("；", summary.Items.Where(i => !i.Success).Select(i => i.Message));
            HintText.Text = string.IsNullOrEmpty(err) ? "部分操作未能执行。" : err;
            HintText.Visibility = Visibility.Visible;
        }
        catch (Exception ex)
        {
            UserFacingErrorInfo err = UserFacingError.From(ex, "执行操作");
            HintText.Text = err.FriendlyMessage;
            HintText.Visibility = Visibility.Visible;
        }
        finally
        {
            _isSaving = false;
            AiConfirmSaveButton.IsEnabled = true;
            SaveButton.IsEnabled = true;
        }
    }

    // =========================================================================
    // Save Task (I-08 Continuous Entry + Inline Undo + CalendarMode.Off for Inbox)
    // =========================================================================

    private async Task SaveTaskAsync(bool closeAfter)
    {
        if (_isSaving || _isAiParsing) return;

        // Flush any pending 300ms NL debounce synchronously so fast Enter never drops parsed schedule/ack!
        if (_nlDebounceTimer.IsEnabled)
        {
            _nlDebounceTimer.Stop();
            EvaluateLiveNlPreview();
        }

        string rawTitle = TitleBox.Text?.Trim() ?? string.Empty;
        if (string.IsNullOrEmpty(rawTitle))
        {
            HintText.Text = "请输入待办标题。";
            HintText.Visibility = Visibility.Visible;
            TitleBox.Focus(FocusState.Programmatic);
            return;
        }

        _isSaving = true;
        SaveButton.IsEnabled = false;
        HintText.Visibility = Visibility.Collapsed;

        try
        {
            long nowMs = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
            string tzId = TimeZoneHelper.GetDefaultIanaTimeZoneId();
            QuietHoursPolicy qh = _settings.GetQuietHoursPolicy();
            CalendarMode defaultCal = EnumWireExtensions.ParseCalendarMode(_settings.DefaultCalendarMode);
            string nagJson = new NagPolicy(_settings.DefaultNagIntervalMinutes, _settings.DefaultNagMaxCount, 120).ToJson();

            TaskItem task;
            if (HasActiveNlSchedule && _livePreview is InlineQuickAddPreview p)
            {
                AckMode ack = HasActiveNlAck && p.DetectedAckMode.HasValue
                    ? p.DetectedAckMode.Value
                    : p.TriggerType == TriggerType.Inbox
                        ? AckMode.Notify
                        : p.TriggerType == TriggerType.Timer
                            ? EnumWireExtensions.ParseAckMode(_settings.TimerDefaultAckMode)
                            : GetSelectedAckMode();

                task = new TaskItem
                {
                    Title = p.CleanedTitle,
                    Notes = NotesBox.Text?.Trim() ?? string.Empty,
                    TriggerType = p.TriggerType,
                    DueAtMs = p.DueAtMs,
                    RRule = p.RRule,
                    IntervalDays = p.IntervalDays,
                    TimerMinutes = p.TimerMinutes,
                    TimeOfDayMinutes = p.TimeOfDayMinutes,
                    LunarMonth = p.LunarMonth,
                    LunarDay = p.LunarDay,
                    LunarIsLeap = p.LunarIsLeap,
                    Timezone = tzId,
                    AckMode = ack,
                    CalendarMode = p.TriggerType is TriggerType.Inbox or TriggerType.Timer ? CalendarMode.Off : defaultCal,
                    NagPolicyJson = nagJson
                };
                if (p.LeadReminders.Count > 0)
                {
                    task.SetLeadReminders(p.LeadReminders);
                }
            }
            else
            {
                var (trigger, dueMs, _) = DefaultScheduleCalculator.ComputeQuickAddPreset(_selectedPresetKey, nowMs, tzId, qh);
                AckMode ack = trigger == TriggerType.Inbox
                    ? AckMode.Notify
                    : (HasActiveNlAck && _livePreview?.DetectedAckMode is AckMode detected ? detected : GetSelectedAckMode());

                task = new TaskItem
                {
                    Title = HasActiveNlAck && _livePreview is not null ? _livePreview.CleanedTitle : rawTitle,
                    Notes = NotesBox.Text?.Trim() ?? string.Empty,
                    TriggerType = trigger,
                    DueAtMs = dueMs,
                    Timezone = tzId,
                    AckMode = ack,
                    // I-08: Inbox always forces CalendarMode.Off.
                    CalendarMode = trigger == TriggerType.Inbox ? CalendarMode.Off : defaultCal,
                    NagPolicyJson = nagJson
                };
            }

            TaskItem created = await _repository.CreateTaskAsync(task, nowMs: nowMs);
            string savedMsg = ActionCopyCatalog.FormatSaved(created.Title, created.TriggerType, isEdit: false);
            var createUndo = new TaskCreateUndoToken(created.Id);
            _undoService.Push(savedMsg, () => _repository.UndoAsync(createUndo));
            NotifyIfMainWindowHidden("速记已保存", savedMsg);

            if (closeAfter)
            {
                Close();
                return;
            }

            // I-08: Continuous entry — clear fields, stay open, show session counter + inline Undo!
            _sessionAddedCount++;
            _lastAddedTaskId = created.Id;
            SessionSavedText.Text = $"已添加 {_sessionAddedCount} 条（最近：{created.Title}）";
            SessionSavedBar.Visibility = Visibility.Visible;
            UndoLastQuickAddButton.Visibility = Visibility.Visible;

            TitleBox.Text = string.Empty;
            NotesBox.Text = string.Empty;
            _livePreview = null;
            _nlScheduleDismissed = false;
            _nlAckDismissed = false;
            RenderLiveNlPills();
            TitleBox.Focus(FocusState.Programmatic);
        }
        catch (Exception ex)
        {
            UserFacingErrorInfo err = UserFacingError.From(ex, "保存待办");
            HintText.Text = err.FriendlyMessage;
            HintText.Visibility = Visibility.Visible;
        }
        finally
        {
            _isSaving = false;
            SaveButton.IsEnabled = true;
        }
    }

    private void UndoLastQuickAdd_Click(object sender, RoutedEventArgs e)
    {
        if (string.IsNullOrWhiteSpace(_lastAddedTaskId)) return;
        string taskId = _lastAddedTaskId;
        _lastAddedTaskId = null;
        UndoLastQuickAddButton.Visibility = Visibility.Collapsed;

        UiSafe.Run(async () =>
        {
            await _repository.SoftDeleteTaskAsync(taskId);
            _sessionAddedCount = Math.Max(0, _sessionAddedCount - 1);
            SessionSavedText.Text = _sessionAddedCount > 0
                ? $"已撤销上一条（本次保留 {_sessionAddedCount} 条）"
                : "已撤销上一条";
        }, "撤销上一条速记");
    }

    private static string NormalizePresetKey(string? key) => (key?.Trim().ToLowerInvariant()) switch
    {
        DefaultScheduleCalculator.PresetTonight => DefaultScheduleCalculator.PresetTonight,
        DefaultScheduleCalculator.PresetTomorrow => DefaultScheduleCalculator.PresetTomorrow,
        DefaultScheduleCalculator.PresetWeekend => DefaultScheduleCalculator.PresetWeekend,
        DefaultScheduleCalculator.PresetInbox => DefaultScheduleCalculator.PresetInbox,
        _ => DefaultScheduleCalculator.PresetOneHour
    };

    private static void NotifyIfMainWindowHidden(string title, string body)
    {
        if (App.MainWindowInstance?.IsUserVisible == true) return;
        _ = Task.Run(async () =>
        {
            try
            {
                NotificationService notifications = App.Services.GetRequiredService<NotificationService>();
                await notifications.SendActionConfirmationToastAsync(title, body).ConfigureAwait(false);
            }
            catch
            {
                // Best-effort confirmation Toast.
            }
        });
    }

    [StructLayout(LayoutKind.Sequential)]
    private struct NativePoint
    {
        public int X;
        public int Y;
    }

    [DllImport("user32.dll")]
    [return: MarshalAs(UnmanagedType.Bool)]
    private static extern bool SetForegroundWindow(IntPtr hWnd);

    [DllImport("user32.dll")]
    private static extern uint GetDpiForWindow(IntPtr hWnd);

    [DllImport("user32.dll")]
    [return: MarshalAs(UnmanagedType.Bool)]
    private static extern bool GetCursorPos(out NativePoint lpPoint);
}
