using System.Runtime.InteropServices;
using Microsoft.UI;
using Microsoft.UI.Windowing;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Controls.Primitives;
using Microsoft.UI.Xaml.Input;
using TodoAssistant.Core.Data;
using TodoAssistant.Core.Models;
using TodoAssistant.Core.Recurrence;
using TodoAssistant.Core.Settings;
using Windows.Graphics;
using Windows.System;
using WinRT.Interop;

namespace TodoAssistant.App.Views;

public sealed partial class QuickAddWindow : Window
{
    private readonly TodoRepository _repository;
    private readonly AppSettings _settings;
    private readonly IntPtr _hwnd;
    private readonly AppWindow _appWindow;

    private int _selectedPreset; // 0=1h, 1=tonight, 2=tomorrow 09:00, 3=inbox
    private bool _isSaving;

    public QuickAddWindow(TodoRepository repository, AppSettings settings)
    {
        _repository = repository;
        _settings = settings;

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

        const int width = 560;
        const int height = 310;
        _appWindow.Resize(new SizeInt32(width, height));

        if (_appWindow.Presenter is OverlappedPresenter presenter)
        {
            presenter.IsAlwaysOnTop = true;
            presenter.IsResizable = false;
            presenter.IsMaximizable = false;
            presenter.IsMinimizable = false;
        }

        CenterOnPrimaryDisplay(width, height);

        AckModeCombo.SelectedIndex = EnumWireExtensions.ParseAckMode(_settings.DefaultAckMode) switch
        {
            AckMode.Confirm => 1,
            AckMode.Alarm => 2,
            _ => 0
        };

        UpdateTonightLabelAndPreview();
        Activated += OnWindowActivated;
    }

    public void FocusInputAndBringToFront()
    {
        UpdateTonightLabelAndPreview();
        _appWindow.Show();
        Activate();
        SetForegroundWindow(_hwnd);
        TitleBox.Focus(FocusState.Programmatic);
        TitleBox.SelectAll();
    }

    private void OnWindowActivated(object sender, WindowActivatedEventArgs args)
    {
        if (args.WindowActivationState != WindowActivationState.Deactivated)
        {
            TitleBox.Focus(FocusState.Programmatic);
        }
    }

    private void CenterOnPrimaryDisplay(int width, int height)
    {
        try
        {
            WindowId windowId = Win32Interop.GetWindowIdFromWindow(_hwnd);
            DisplayArea display = DisplayArea.GetFromWindowId(windowId, DisplayAreaFallback.Primary);
            RectInt32 work = display.WorkArea;
            int x = work.X + Math.Max(0, (work.Width - width) / 2);
            int y = work.Y + Math.Max(0, (work.Height - height) / 3);
            _appWindow.Move(new PointInt32(x, y));
        }
        catch
        {
            // Keep OS default position if display query fails.
        }
    }

    private void PresetChip_Click(object sender, RoutedEventArgs e)
    {
        if (sender is not ToggleButton clicked || clicked.Tag is not string tagStr || !int.TryParse(tagStr, out int preset))
        {
            return;
        }

        _selectedPreset = preset;
        PresetOneHourBtn.IsChecked = preset == 0;
        PresetTonightBtn.IsChecked = preset == 1;
        PresetTomorrowBtn.IsChecked = preset == 2;
        PresetInboxBtn.IsChecked = preset == 3;

        AckModeCombo.IsEnabled = preset != 3;
        UpdateTonightLabelAndPreview();
        TitleBox.Focus(FocusState.Programmatic);
    }

    private void UpdateTonightLabelAndPreview()
    {
        long nowMs = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
        string tzId = TimeZoneHelper.GetDefaultIanaTimeZoneId();
        TimeZoneInfo tz = TimeZoneHelper.ResolveTimeZone(tzId);
        DateTimeOffset localNow = TimeZoneHelper.UtcMsToZoned(nowMs, tz);

        PresetTonightBtn.Content = localNow.TimeOfDay < new TimeSpan(19, 30, 0)
            ? "今晚 20:00"
            : "明早 09:00";

        (TriggerType trigger, long? dueMs) = ResolveSelectedSchedule(nowMs, tzId);
        TimePreviewText.Text = trigger == TriggerType.Inbox || !dueMs.HasValue
            ? "将保存到收件箱（不设提醒时间）"
            : $"计划提醒：{DateTimeOffset.FromUnixTimeMilliseconds(dueMs.Value).ToLocalTime():yyyy-MM-dd HH:mm}";
    }

    private (TriggerType Trigger, long? DueMs) ResolveSelectedSchedule(long nowMs, string tzId)
    {
        TimeZoneInfo tz = TimeZoneHelper.ResolveTimeZone(tzId);
        DateOnly localToday = DateOnly.FromDateTime(TimeZoneHelper.UtcMsToZoned(nowMs, tz).DateTime);

        return _selectedPreset switch
        {
            0 => (TriggerType.Once, nowMs + 60 * 60_000L),
            1 => (TriggerType.Once, ReminderStateMachine.ComputeSnoozeTonightMs(nowMs, tzId)),
            2 => (TriggerType.Once, TimeZoneHelper.LocalDateTimeToUtcMs(localToday.AddDays(1), 9 * 60, tz)),
            _ => (TriggerType.Inbox, null)
        };
    }

    private void RootGrid_PreviewKeyDown(object sender, KeyRoutedEventArgs e)
    {
        if (e.Key == VirtualKey.Escape)
        {
            e.Handled = true;
            Close();
        }
    }

    private void TitleBox_KeyDown(object sender, KeyRoutedEventArgs e)
    {
        if (e.Key == VirtualKey.Enter)
        {
            e.Handled = true;
            _ = SaveAndCloseAsync();
        }
    }

    private void CancelButton_Click(object sender, RoutedEventArgs e) => Close();

    private void SaveButton_Click(object sender, RoutedEventArgs e) => _ = SaveAndCloseAsync();

    private async Task SaveAndCloseAsync()
    {
        if (_isSaving)
        {
            return;
        }

        string title = TitleBox.Text?.Trim() ?? string.Empty;
        if (string.IsNullOrEmpty(title))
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
            (TriggerType trigger, long? dueMs) = ResolveSelectedSchedule(nowMs, tzId);

            AckMode ackMode = AckModeCombo.SelectedIndex switch
            {
                1 => AckMode.Confirm,
                2 => AckMode.Alarm,
                _ => AckMode.Notify
            };

            var task = new TaskItem
            {
                Title = title,
                Notes = NotesBox.Text?.Trim() ?? string.Empty,
                TriggerType = trigger,
                DueAtMs = dueMs,
                Timezone = tzId,
                AckMode = ackMode,
                CalendarMode = EnumWireExtensions.ParseCalendarMode(_settings.DefaultCalendarMode),
                NagPolicyJson = new NagPolicy(_settings.DefaultNagIntervalMinutes, _settings.DefaultNagMaxCount, 120).ToJson()
            };

            await _repository.CreateTaskAsync(task, nowMs: nowMs);
            Close();
        }
        catch (Exception ex)
        {
            HintText.Text = $"保存失败：{ex.Message}";
            HintText.Visibility = Visibility.Visible;
            _isSaving = false;
            SaveButton.IsEnabled = true;
        }
    }

    [DllImport("user32.dll")]
    [return: MarshalAs(UnmanagedType.Bool)]
    private static extern bool SetForegroundWindow(IntPtr hWnd);
}
