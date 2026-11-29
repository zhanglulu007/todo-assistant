using System.Runtime.InteropServices;
using Microsoft.UI;
using Microsoft.UI.Windowing;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Controls.Primitives;
using Microsoft.UI.Xaml.Input;
using TodoAssistant.App.Services;
using TodoAssistant.Core.Ai;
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
    private const int BaseWidth = 580;
    private const int CompactHeight = 315;
    private const int ExpandedHeight = 450;

    private readonly TodoRepository _repository;
    private readonly AppSettings _settings;
    private readonly AiAssistantService _aiService;
    private readonly IntPtr _hwnd;
    private readonly AppWindow _appWindow;

    private int _selectedPreset; // 0=1h, 1=tonight, 2=tomorrow 09:00, 3=inbox
    private bool _isSaving;
    private bool _isAiParsing;
    private AiPlanResult? _currentAiPlan;

    public QuickAddWindow(TodoRepository repository, AppSettings settings, AiAssistantService aiService)
    {
        _repository = repository;
        _settings = settings;
        _aiService = aiService;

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

        _appWindow.Resize(new SizeInt32(BaseWidth, CompactHeight));

        if (_appWindow.Presenter is OverlappedPresenter presenter)
        {
            presenter.IsAlwaysOnTop = true;
            presenter.IsResizable = false;
            presenter.IsMaximizable = false;
            presenter.IsMinimizable = false;
        }

        CenterOnPrimaryDisplay(BaseWidth, CompactHeight);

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

    private void TitleBox_TextChanged(object sender, TextChangedEventArgs e)
    {
        if (_currentAiPlan is not null)
        {
            DismissAiPreview();
        }
    }

    private void CancelButton_Click(object sender, RoutedEventArgs e) => Close();

    private void SaveButton_Click(object sender, RoutedEventArgs e) => _ = SaveAndCloseAsync();

    private void AiParseButton_Click(object sender, RoutedEventArgs e) => _ = ParseWithAiAsync();

    private void AiDismissPreview_Click(object sender, RoutedEventArgs e) => DismissAiPreview();

    private void AiConfirmSave_Click(object sender, RoutedEventArgs e) => _ = ConfirmAiPlanAndCloseAsync();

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
        _appWindow.Resize(new SizeInt32(BaseWidth, CompactHeight));
    }

    private async Task ParseWithAiAsync()
    {
        if (_isAiParsing || _isSaving)
        {
            return;
        }

        string input = TitleBox.Text?.Trim() ?? string.Empty;
        if (string.IsNullOrEmpty(input))
        {
            HintText.Text = "请先输入自然语言指令，例如：明天下午3点开会，强提醒。";
            HintText.Visibility = Visibility.Visible;
            TitleBox.Focus(FocusState.Programmatic);
            return;
        }

        _isAiParsing = true;
        AiParseButton.IsEnabled = false;
        SaveButton.IsEnabled = false;
        AiParseButtonLabel.Text = "解析中...";
        HintText.Visibility = Visibility.Collapsed;

        try
        {
            AiPlanResult plan = await _aiService.PlanAsync(input);
            _currentAiPlan = plan;

            string modeLabel = plan.UsedOfflineFallback
                ? "离线规则解析"
                : $"在线模型 · {plan.ModelUsed ?? _settings.LlmModel}";
            AiPreviewHeaderText.Text = $"AI 解析预览（{modeLabel}）";

            var writeOps = plan.Operations.Where(o => o.IsWriteOperation).ToList();
            var queryOps = plan.Operations.Where(o => !o.IsWriteOperation).ToList();
            bool hasDestructive = writeOps.Any(o => o.IsDestructive);

            if (writeOps.Count == 0 && queryOps.Count > 0)
            {
                IReadOnlyList<AiQueryMatch> matches = await _aiService.ExecuteQueryAsync(queryOps[0]);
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
                AiPreviewSummaryText.Text = $"{lines}\n包含删除操作，请前往「智能助手」页面进行安全二次确认。";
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
            _appWindow.Resize(new SizeInt32(BaseWidth, ExpandedHeight));
        }
        catch (Exception ex)
        {
            HintText.Text = $"AI 解析失败：{ex.Message}";
            HintText.Visibility = Visibility.Visible;
        }
        finally
        {
            _isAiParsing = false;
            AiParseButton.IsEnabled = true;
            SaveButton.IsEnabled = true;
            AiParseButtonLabel.Text = "AI 解析";
        }
    }

    private async Task ConfirmAiPlanAndCloseAsync()
    {
        if (_isSaving || _currentAiPlan is null)
        {
            return;
        }

        List<AiOperation> writeOps = _currentAiPlan.Operations
            .Where(o => o.IsWriteOperation && !o.IsDestructive)
            .ToList();

        if (writeOps.Count == 0)
        {
            return;
        }

        // Attach optional user notes if single create_task has no notes
        string notes = NotesBox.Text?.Trim() ?? string.Empty;
        if (!string.IsNullOrEmpty(notes) && writeOps.Count == 1 &&
            writeOps[0].Kind == AiOperationKind.CreateTask &&
            string.IsNullOrWhiteSpace(writeOps[0].Notes))
        {
            writeOps[0] = writeOps[0] with { Notes = notes };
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
                Close();
                return;
            }

            string err = string.Join("；", summary.Items.Where(i => !i.Success).Select(i => i.Message));
            HintText.Text = string.IsNullOrEmpty(err) ? "部分操作执行失败。" : err;
            HintText.Visibility = Visibility.Visible;
        }
        catch (Exception ex)
        {
            HintText.Text = $"执行失败：{ex.Message}";
            HintText.Visibility = Visibility.Visible;
        }
        finally
        {
            _isSaving = false;
            AiConfirmSaveButton.IsEnabled = true;
            SaveButton.IsEnabled = true;
        }
    }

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
