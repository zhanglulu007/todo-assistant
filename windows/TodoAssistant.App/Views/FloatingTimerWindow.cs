using System.Runtime.InteropServices;
using Microsoft.UI;
using Microsoft.UI.Windowing;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Automation;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Input;
using Microsoft.UI.Xaml.Media;
using TodoAssistant.App.Controls;
using TodoAssistant.App.Services;
using TodoAssistant.App.ViewModels;
using TodoAssistant.Core.Data;
using TodoAssistant.Core.Settings;
using TodoAssistant.Presentation;
using Windows.Graphics;
using WinRT.Interop;

namespace TodoAssistant.App.Views;

/// <summary>
/// F-15: Compact 220×88 always-on-top draggable floating countdown mini-window.
/// Displays circular progress ring, tabular remaining time, title, one-click complete, and close.
/// </summary>
public sealed class FloatingTimerWindow : Window
{
    public const int LogicalWidth = 236;
    public const int LogicalHeight = 84;

    private const int WmNcLButtonDown = 0x00A1;
    private const int HtCaption = 0x0002;

    private readonly IntPtr _hwnd;
    private readonly AppWindow _appWindow;
    private readonly Grid _rootGrid;
    private readonly Border _cardBorder;
    private readonly ProgressRing _ring;
    private readonly TextBlock _titleBlock;
    private readonly TextBlock _remainingBlock;
    private readonly Button _doneBtn;
    private readonly Button _closeBtn;

    private ActiveTimerDisplayItem _item;

    public string OccurrenceId => _item.OccurrenceId;
    public event EventHandler<PointInt32>? PositionChangedByUser;
    public event EventHandler<ActiveTimerDisplayItem>? CompleteRequested;

    public FloatingTimerWindow(ActiveTimerDisplayItem item, ElementTheme theme)
    {
        _item = item;

        _rootGrid = new Grid { RequestedTheme = theme };
        _cardBorder = new Border
        {
            CornerRadius = new CornerRadius(12),
            BorderThickness = new Thickness(1.2),
            Padding = new Thickness(12, 10, 10, 10)
        };

        var layout = new Grid { ColumnSpacing = 10 };
        layout.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });
        layout.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });
        layout.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });

        _ring = new ProgressRing
        {
            Width = 38,
            Height = 38,
            IsIndeterminate = false,
            Minimum = 0,
            Maximum = 100,
            VerticalAlignment = VerticalAlignment.Center
        };
        Grid.SetColumn(_ring, 0);

        var centerStack = new StackPanel { Spacing = 2, VerticalAlignment = VerticalAlignment.Center };
        _titleBlock = new TextBlock
        {
            Style = Application.Current.Resources["CaptionTextStyle"] as Style,
            MaxLines = 1,
            TextTrimming = TextTrimming.CharacterEllipsis
        };
        _remainingBlock = new TextBlock
        {
            Style = Application.Current.Resources["ItemTitleStyle"] as Style,
            MaxLines = 1
        };
        Microsoft.UI.Xaml.Documents.Typography.SetNumeralAlignment(_remainingBlock, FontNumeralAlignment.Tabular);
        centerStack.Children.Add(_titleBlock);
        centerStack.Children.Add(_remainingBlock);
        Grid.SetColumn(centerStack, 1);

        var btnStack = new StackPanel
        {
            Orientation = Orientation.Horizontal,
            Spacing = 4,
            VerticalAlignment = VerticalAlignment.Center
        };

        _doneBtn = new Button
        {
            Width = 28,
            Height = 28,
            Padding = new Thickness(0),
            CornerRadius = new CornerRadius(14),
            Style = Application.Current.Resources["AccentButtonStyle"] as Style,
            Content = new FontIcon { Glyph = "\uE73E", FontSize = 11 }
        };
        AutomationProperties.SetName(_doneBtn, $"完成计时「{item.Title}」");
        ToolTipService.SetToolTip(_doneBtn, "完成计时");
        _doneBtn.Click += (_, _) => CompleteRequested?.Invoke(this, _item);

        _closeBtn = new Button
        {
            Width = 24,
            Height = 24,
            Padding = new Thickness(0),
            CornerRadius = new CornerRadius(12),
            Style = Application.Current.Resources["IosSubtleIconButtonStyle"] as Style,
            Content = new FontIcon { Glyph = "\uE711", FontSize = 10 }
        };
        AutomationProperties.SetName(_closeBtn, "关闭悬浮计时小窗");
        ToolTipService.SetToolTip(_closeBtn, "关闭悬浮窗");
        _closeBtn.Click += (_, _) => Close();

        btnStack.Children.Add(_doneBtn);
        btnStack.Children.Add(_closeBtn);
        Grid.SetColumn(btnStack, 2);

        layout.Children.Add(_ring);
        layout.Children.Add(centerStack);
        layout.Children.Add(btnStack);

        _cardBorder.Child = layout;
        _rootGrid.Children.Add(_cardBorder);
        Content = _rootGrid;

        _cardBorder.PointerPressed += OnCardPointerPressed;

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

        _appWindow.Changed += OnAppWindowChanged;
        _rootGrid.ActualThemeChanged += (_, _) => RefreshVisuals();

        ResizeForDpi();
        RefreshVisuals();
    }

    public void ApplyTheme(ElementTheme theme)
    {
        _rootGrid.RequestedTheme = theme;
        RefreshVisuals();
    }

    public void MoveTo(int x, int y)
    {
        _appWindow.Move(new PointInt32(x, y));
    }

    public SizeInt32 CurrentPixelSize => _appWindow.Size;

    public void UpdateItem(ActiveTimerDisplayItem updated)
    {
        _item = updated;
        RefreshVisuals();
    }

    public void Tick(long nowMs)
    {
        _item.UpdateTick(nowMs);
        RefreshVisuals();
    }

    private void RefreshVisuals()
    {
        bool overdue = _item.IsOverdue;
        _titleBlock.Text = _item.Title;
        _remainingBlock.Text = _item.RemainingText;
        _ring.Value = _item.ProgressPercent;

        _cardBorder.Background = ThemeResourceLookup.GetBrush(_rootGrid, "CardElevatedBrush");
        _cardBorder.BorderBrush = ThemeResourceLookup.GetBrush(_rootGrid, overdue ? "DangerPrimaryBrush" : "CardBorderBrush");
        _ring.Foreground = ThemeResourceLookup.GetBrush(_rootGrid, overdue ? "DangerPrimaryBrush" : "WarningPrimaryBrush");
        _ring.Background = ThemeResourceLookup.GetBrush(_rootGrid, "InputFillBrush");
        _remainingBlock.Foreground = ThemeResourceLookup.GetBrush(_rootGrid, overdue ? "DangerPrimaryBrush" : "TextPrimaryBrush");
        AutomationProperties.SetName(_doneBtn, $"完成计时「{_item.Title}」");
    }

    private void ResizeForDpi()
    {
        uint dpi = GetDpiForWindow(_hwnd);
        double scale = dpi > 0 ? dpi / 96.0 : 1.0;
        _appWindow.Resize(new SizeInt32(
            (int)Math.Round(LogicalWidth * scale),
            (int)Math.Round(LogicalHeight * scale)));
    }

    private void OnCardPointerPressed(object sender, PointerRoutedEventArgs e)
    {
        if (e.GetCurrentPoint(_cardBorder).Properties.IsLeftButtonPressed)
        {
            ReleaseCapture();
            SendMessageW(_hwnd, WmNcLButtonDown, HtCaption, IntPtr.Zero);
        }
    }

    private void OnAppWindowChanged(AppWindow sender, AppWindowChangedEventArgs args)
    {
        if (args.DidPositionChange)
        {
            PositionChangedByUser?.Invoke(this, sender.Position);
        }
    }

    [DllImport("user32.dll")]
    private static extern uint GetDpiForWindow(IntPtr hwnd);

    [DllImport("user32.dll")]
    [return: MarshalAs(UnmanagedType.Bool)]
    private static extern bool ReleaseCapture();

    [DllImport("user32.dll", CharSet = CharSet.Unicode)]
    private static extern IntPtr SendMessageW(IntPtr hWnd, int msg, int wParam, IntPtr lParam);
}

/// <summary>
/// F-15: Coordinates up to 3 stacked FloatingTimerWindow instances with position persistence,
/// shared 1-second tick timer (zero CPU when none open), and automatic close on completion.
/// </summary>
public sealed class FloatingTimerManager : IDisposable
{
    private const int MaxFloatingWindows = 3;

    private readonly TodoRepository _repository;
    private readonly AppSettings _settings;
    private readonly SettingsStore _settingsStore;
    private readonly DiagnosticsState _diagnostics;
    private readonly ReminderOrchestratorService _orchestrator;
    private readonly List<FloatingTimerWindow> _windows = [];
    private DispatcherTimer? _tickTimer;
    private bool _disposed;

    public FloatingTimerManager(
        TodoRepository repository,
        AppSettings settings,
        SettingsStore settingsStore,
        DiagnosticsState diagnostics,
        ReminderOrchestratorService orchestrator)
    {
        _repository = repository;
        _settings = settings;
        _settingsStore = settingsStore;
        _diagnostics = diagnostics;
        _orchestrator = orchestrator;
        _orchestrator.RemindersUpdated += OnRemindersUpdated;
    }

    public void ShowForTimer(ActiveTimerDisplayItem item)
    {
        if (_disposed) return;

        _diagnostics.RunOnUi(() =>
        {
            FloatingTimerWindow? existing = _windows.FirstOrDefault(w =>
                string.Equals(w.OccurrenceId, item.OccurrenceId, StringComparison.Ordinal));
            if (existing is not null)
            {
                existing.UpdateItem(item);
                existing.Activate();
                return;
            }

            if (_windows.Count >= MaxFloatingWindows)
            {
                MainWindow.ShowGlobalBanner($"最多同时打开 {MaxFloatingWindows} 个悬浮计时小窗", severity: InfoBarSeverity.Informational);
                return;
            }

            ElementTheme theme = App.ParseElementTheme(_settings.ThemeMode);
            var win = new FloatingTimerWindow(item, theme);
            int slotIndex = _windows.Count;
            PositionFloatingWindow(win, slotIndex);

            win.PositionChangedByUser += (_, pos) =>
            {
                if (slotIndex == 0 && !Program.IsIsolatedDataDir)
                {
                    _settings.FloatingTimerX = pos.X;
                    _settings.FloatingTimerY = pos.Y;
                    try { _settingsStore.Save(_settings); } catch { }
                }
            };

            win.CompleteRequested += (_, target) =>
            {
                UiSafe.Run(async () =>
                {
                    await _repository.MarkDoneAsync(target.OccurrenceId);
                    MainWindow.ShowUndoBanner(
                        ActionCopyCatalog.FormatCompleted(target.Title),
                        async () => await _repository.ReopenOccurrenceAsync(target.OccurrenceId, isUndo: true));
                }, "完成悬浮计时");
            };

            win.Closed += (_, _) =>
            {
                _windows.Remove(win);
                if (_windows.Count == 0)
                {
                    _tickTimer?.Stop();
                }
            };

            _windows.Add(win);
            win.Activate();
            EnsureTickTimerRunning();
        });
    }

    public void ApplyTheme(ElementTheme theme)
    {
        _diagnostics.RunOnUi(() =>
        {
            foreach (FloatingTimerWindow win in _windows)
            {
                win.ApplyTheme(theme);
            }
        });
    }

    public void CloseAll()
    {
        _diagnostics.RunOnUi(() =>
        {
            _tickTimer?.Stop();
            foreach (FloatingTimerWindow win in _windows.ToList())
            {
                try { win.Close(); } catch { }
            }

            _windows.Clear();
        });
    }

    private void PositionFloatingWindow(FloatingTimerWindow win, int slotIndex)
    {
        DisplayArea display = DisplayArea.Primary;
        RectInt32 work = display.WorkArea;
        SizeInt32 size = win.CurrentPixelSize;
        int gap = 10;

        int baseX = _settings.FloatingTimerX ?? (work.X + work.Width - size.Width - 20);
        int baseY = _settings.FloatingTimerY ?? (work.Y + work.Height - size.Height - 20);

        int x = Math.Clamp(baseX, work.X, Math.Max(work.X, work.X + work.Width - size.Width));
        int y = baseY - slotIndex * (size.Height + gap);
        if (y < work.Y)
        {
            y = baseY + slotIndex * (size.Height + gap);
        }

        y = Math.Clamp(y, work.Y, Math.Max(work.Y, work.Y + work.Height - size.Height));
        win.MoveTo(x, y);
    }

    private void EnsureTickTimerRunning()
    {
        if (_tickTimer is null)
        {
            _tickTimer = new DispatcherTimer { Interval = TimeSpan.FromSeconds(1) };
            _tickTimer.Tick += (_, _) =>
            {
                if (_windows.Count == 0)
                {
                    _tickTimer.Stop();
                    return;
                }

                long nowMs = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
                foreach (FloatingTimerWindow win in _windows.ToList())
                {
                    win.Tick(nowMs);
                }
            };
        }

        if (!_tickTimer.IsEnabled)
        {
            _tickTimer.Start();
        }
    }

    private void OnRemindersUpdated(object? sender, EventArgs e)
    {
        if (_windows.Count == 0 || _disposed) return;

        _ = Task.Run(async () =>
        {
            try
            {
                var active = await _repository.GetActiveTimersAsync().ConfigureAwait(false);
                var map = active.ToDictionary(a => a.Occurrence.Id, StringComparer.Ordinal);
                _diagnostics.RunOnUi(() =>
                {
                    foreach (FloatingTimerWindow win in _windows.ToList())
                    {
                        if (!map.TryGetValue(win.OccurrenceId, out var occ))
                        {
                            try { win.Close(); } catch { }
                        }
                        else
                        {
                            win.UpdateItem(new ActiveTimerDisplayItem(occ));
                        }
                    }
                });
            }
            catch
            {
                // Ignore background sync refresh failure.
            }
        });
    }

    public void Dispose()
    {
        if (_disposed) return;
        _disposed = true;
        _orchestrator.RemindersUpdated -= OnRemindersUpdated;
        CloseAll();
    }
}
