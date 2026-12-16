using Microsoft.Extensions.DependencyInjection;
using Microsoft.UI.Input;
using Microsoft.UI.Text;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Input;
using Microsoft.UI.Xaml.Media;
using Microsoft.UI.Xaml.Navigation;
using TodoAssistant.App.Controls;
using TodoAssistant.App.Services;
using TodoAssistant.App.ViewModels;
using TodoAssistant.Core.Ai;
using TodoAssistant.Core.Data;
using TodoAssistant.Core.Models;
using TodoAssistant.Core.Settings;
using TodoAssistant.Presentation;
using Windows.System;
using Windows.UI.Core;

namespace TodoAssistant.App.Views;

public sealed partial class AiAssistantPage : Page, IRefreshablePage, IInitialFocusTarget
{
    private static readonly double[] BarWeights = [0.48, 0.72, 0.92, 1.0, 0.92, 0.72, 0.48];
    private static readonly double[] BarPhaseOffsets = [0.0, 0.7, 1.4, 2.1, 2.8, 3.5, 4.2];

    private readonly AiAssistantService _aiService;
    private readonly TodoRepository _repository;
    private readonly AppSettings _settings;
    private readonly DialogService _dialogService;
    private readonly DispatcherTimer _waveTickTimer;
    private readonly Border[] _waveBars;

    private double _latestLevel;
    private double _smoothedLevel;
    private double _wavePhase;

    public AiAssistantViewModel ViewModel { get; }

    public AiAssistantPage()
    {
        NavigationCacheMode = NavigationCacheMode.Required;

        _aiService = App.Services.GetRequiredService<AiAssistantService>();
        _repository = App.Services.GetRequiredService<TodoRepository>();
        _settings = App.Services.GetRequiredService<AppSettings>();
        _dialogService = App.Services.GetRequiredService<DialogService>();
        ViewModel = App.Services.GetRequiredService<AiAssistantViewModel>();

        InitializeComponent();

        _waveBars = [WaveBar0, WaveBar1, WaveBar2, WaveBar3, WaveBar4, WaveBar5, WaveBar6];
        PopulateExamplePrompts();

        _waveTickTimer = new DispatcherTimer { Interval = TimeSpan.FromMilliseconds(33) };
        _waveTickTimer.Tick += OnWaveTick;

        ActualThemeChanged += (_, _) => UpdateVoiceButtonVisualState();
    }

    public Visibility BoolToVisibility(bool value) => value ? Visibility.Visible : Visibility.Collapsed;
    public bool NotBool(bool value) => !value;
    public bool CanParse(bool isBusy, bool isRecording) => !isBusy && !isRecording;

    public Task RefreshAsync()
    {
        ViewModel.RefreshModeStatus();
        return Task.CompletedTask;
    }

    public void FocusPrimaryControl() => PromptInputBox.Focus(FocusState.Pointer);

    private void PopulateExamplePrompts()
    {
        ExamplePromptsWrap.Children.Clear();
        Style? chipStyle = Application.Current.Resources["IosChipButtonStyle"] as Style;

        foreach (string prompt in ViewModel.ExamplePrompts)
        {
            var btn = new Button
            {
                Content = prompt,
                Tag = prompt,
                Style = chipStyle
            };
            btn.Click += ExampleChip_Click;
            ExamplePromptsWrap.Children.Add(btn);
        }
    }

    protected override async void OnNavigatedTo(NavigationEventArgs e)
    {
        base.OnNavigatedTo(e);
        _aiService.AiConfigChanged += OnAiConfigChanged;
        _aiService.VoiceRecorder.AudioLevelChanged += OnAudioLevelChanged;
        _aiService.VoiceRecorder.AutoStopped += OnRecorderAutoStopped;
        if (App.MainWindowInstance is MainWindow mainWin)
        {
            mainWin.UserVisibilityChanged += OnMainWindowVisibilityChanged;
        }

        ViewModel.RefreshModeStatus();
        UpdateVoiceButtonVisualState();
        await ViewModel.ConsumePendingHandoffIfAnyAsync();
    }

    protected override void OnNavigatedFrom(NavigationEventArgs e)
    {
        base.OnNavigatedFrom(e);
        _aiService.AiConfigChanged -= OnAiConfigChanged;
        _aiService.VoiceRecorder.AudioLevelChanged -= OnAudioLevelChanged;
        _aiService.VoiceRecorder.AutoStopped -= OnRecorderAutoStopped;
        if (App.MainWindowInstance is MainWindow mainWin)
        {
            mainWin.UserVisibilityChanged -= OnMainWindowVisibilityChanged;
        }

        if (_aiService.VoiceRecorder.IsRecording)
        {
            StopWaveformVisuals();
            _ = _aiService.VoiceRecorder.CancelAsync();
            ViewModel.SetRecordingState(false);
            UpdateVoiceButtonVisualState();
        }
    }

    private void OnMainWindowVisibilityChanged(object? sender, bool isVisible)
    {
        if (!isVisible && _aiService.VoiceRecorder.IsRecording)
        {
            DispatcherQueue.TryEnqueue(() =>
            {
                if (_aiService.VoiceRecorder.IsRecording)
                {
                    CancelRecording(silent: true);
                }
            });
        }
    }

    private void OnWaveTick(object? sender, object e)
    {
        if (!_aiService.VoiceRecorder.IsRecording) return;

        _smoothedLevel = (_smoothedLevel * 0.72) + (_latestLevel * 0.28);
        _wavePhase += 0.28;

        double energy = Math.Clamp(_smoothedLevel * 1.45, 0.08, 1.0);
        for (int i = 0; i < _waveBars.Length; i++)
        {
            double wave = 0.65 + (0.35 * Math.Sin(_wavePhase + BarPhaseOffsets[i]));
            double height = 6.0 + (26.0 * energy * BarWeights[i] * wave);
            _waveBars[i].Height = Math.Clamp(height, 6.0, 32.0);
        }

        ViewModel.UpdateRecordingDuration(_aiService.VoiceRecorder.Elapsed);
    }

    private void StartWaveformVisuals()
    {
        _latestLevel = 0;
        _smoothedLevel = 0.12;
        _wavePhase = 0;
        _waveTickTimer.Start();
        MotionHelper.StartBreathingOpacity(RecordingPulseDot, minOpacity: 0.3f, cycleMs: 1100);
        MotionHelper.AnimateFadeSlideIn(VoiceVisualizerStrip, offsetY: 6, durationMs: 180);
        UpdateVoiceButtonVisualState();
    }

    private void StopWaveformVisuals()
    {
        _waveTickTimer.Stop();
        MotionHelper.StopBreathingOpacity(RecordingPulseDot);
        foreach (Border bar in _waveBars) bar.Height = 8;
        UpdateVoiceButtonVisualState();
    }

    private void UpdateVoiceButtonVisualState()
    {
        if (ViewModel.IsRecording)
        {
            Brush dangerBg = ThemeResourceLookup.GetBrush(this, "DangerPrimaryBrush");
            Brush dangerHoverBg = ThemeResourceLookup.GetBrush(this, "DangerSoftFgBrush");
            Brush onDangerFg = ThemeResourceLookup.GetBrush(this, "TextOnAccentFillColorPrimaryBrush");
            VoiceToggleButton.Background = dangerBg;
            VoiceToggleButton.Foreground = onDangerFg;
            VoiceToggleButton.BorderThickness = new Thickness(0);
            VoiceToggleButton.Resources["ButtonBackgroundPointerOver"] = dangerHoverBg;
            VoiceToggleButton.Resources["ButtonBackgroundPressed"] = dangerHoverBg;
            VoiceToggleButton.Resources["ButtonForegroundPointerOver"] = onDangerFg;
            VoiceToggleButton.Resources["ButtonForegroundPressed"] = onDangerFg;
            VoiceToggleIcon.Glyph = "\uE71A";
        }
        else
        {
            VoiceToggleButton.ClearValue(Control.BackgroundProperty);
            VoiceToggleButton.ClearValue(Control.ForegroundProperty);
            VoiceToggleButton.ClearValue(Control.BorderThicknessProperty);
            VoiceToggleButton.Resources.Remove("ButtonBackgroundPointerOver");
            VoiceToggleButton.Resources.Remove("ButtonBackgroundPressed");
            VoiceToggleButton.Resources.Remove("ButtonForegroundPointerOver");
            VoiceToggleButton.Resources.Remove("ButtonForegroundPressed");
            VoiceToggleIcon.Glyph = "\uE720";
        }
    }

    private void OnAiConfigChanged(object? sender, EventArgs e) =>
        DispatcherQueue.TryEnqueue(() => ViewModel.RefreshModeStatus());

    private void OnAudioLevelChanged(object? sender, double level) => _latestLevel = level;

    private void OnRecorderAutoStopped(object? sender, byte[] wavBytes)
    {
        DispatcherQueue.TryEnqueue(async () =>
        {
            ViewModel.SetRecordingState(false);
            StopWaveformVisuals();
            await ViewModel.TranscribeAndParseAudioAsync(wavBytes);
        });
    }

    private void Page_PreviewKeyDown(object sender, KeyRoutedEventArgs e)
    {
        if (e.Key == VirtualKey.Escape && _aiService.VoiceRecorder.IsRecording)
        {
            e.Handled = true;
            CancelRecording();
        }
    }

    private void PromptInputBox_PreviewKeyDown(object sender, KeyRoutedEventArgs e)
    {
        if (e.Key == VirtualKey.Escape && _aiService.VoiceRecorder.IsRecording)
        {
            e.Handled = true;
            CancelRecording();
            return;
        }

        if (e.Key == VirtualKey.Enter)
        {
            CoreVirtualKeyStates ctrl = InputKeyboardSource.GetKeyStateForCurrentThread(VirtualKey.Control);
            if ((ctrl & CoreVirtualKeyStates.Down) == CoreVirtualKeyStates.Down)
            {
                e.Handled = true;
                if (!ViewModel.IsBusy && !ViewModel.IsRecording)
                {
                    _ = ViewModel.ParseInputAsync();
                }
            }
        }
    }

    private void OpenAiSettings_Click(object sender, RoutedEventArgs e) =>
        App.MainWindowInstance?.NavigateToTag("settings", parameter: "ai");

    private void ClearHistory_Click(object sender, RoutedEventArgs e)
    {
        if (sender is FrameworkElement anchor)
        {
            ConfirmFlyoutHelper.ShowDestructiveConfirm(
                anchor,
                title: "清空本地助手记录？",
                description: "仅清除本机显示的最近对话记录，不会影响已创建的待办任务。",
                confirmText: "清空记录",
                onConfirmed: () => ViewModel.ClearAllHistory());
        }
    }

    private void VoiceToggle_Click(object sender, RoutedEventArgs e)
    {
        UiSafe.Run(async () =>
        {
            if (_aiService.VoiceRecorder.IsRecording)
            {
                ViewModel.SetRecordingState(false);
                StopWaveformVisuals();
                byte[] wav = await _aiService.VoiceRecorder.StopAndGetWavAsync();
                await ViewModel.TranscribeAndParseAudioAsync(wav);
                return;
            }

            AiRuntimeConfig cfg = _aiService.GetRuntimeConfig();
            bool asrReady = cfg.AsrProvider switch
            {
                AsrProvider.DeepSeek => _aiService.HasAsrApiKey || _aiService.HasLlmApiKey,
                AsrProvider.OpenAiCompatible => !string.IsNullOrWhiteSpace(cfg.AsrBaseUrl),
                _ => false
            };

            if (!asrReady)
            {
                PromptInputBox.Focus(FocusState.Programmatic);
                MainWindow.ShowGlobalBanner(
                    "尚未配置在线语音识别接口。可点击「去配置」填写 API，或直接在输入框按 Win+H 使用 Windows 系统听写。",
                    title: "语音识别未配置",
                    severity: InfoBarSeverity.Warning,
                    actionLabel: "去配置",
                    actionCallback: () =>
                    {
                        App.MainWindowInstance?.NavigateToTag("settings", parameter: "ai");
                        return Task.CompletedTask;
                    });
                return;
            }

            try
            {
                _latestLevel = 0;
                _aiService.VoiceRecorder.Start();
                ViewModel.SetRecordingState(true);
                StartWaveformVisuals();
            }
            catch (Exception ex)
            {
                ViewModel.SetRecordingState(false);
                StopWaveformVisuals();
                UserFacingErrorInfo err = UserFacingError.From(ex, "启动录音");
                MainWindow.ShowErrorBanner(err.FriendlyMessage, title: "无法启动录音", technicalDetails: err.TechnicalDetails);
            }
        }, "语音输入");
    }

    private void CancelVoice_Click(object sender, RoutedEventArgs e) => CancelRecording(silent: false);

    private void CancelRecording(bool silent = false)
    {
        ViewModel.SetRecordingState(false);
        StopWaveformVisuals();
        _ = _aiService.VoiceRecorder.CancelAsync();
        if (!silent)
        {
            MainWindow.ShowGlobalBanner("已取消本次录音。");
        }
    }

    private void RetryVoice_Click(object sender, RoutedEventArgs e) =>
        UiSafe.Run(() => ViewModel.RetryRetainedAudioAsync(), "重试语音识别");

    private void UseWinH_Click(object sender, RoutedEventArgs e)
    {
        ViewModel.DismissVoiceRetry();
        PromptInputBox.Focus(FocusState.Programmatic);
        MainWindow.ShowGlobalBanner("已聚焦输入框，请按 Win + H 启动 Windows 系统听写。");
    }

    private void DismissVoiceRetry_Click(object sender, RoutedEventArgs e) => ViewModel.DismissVoiceRetry();

    private async void ExampleChip_Click(object sender, RoutedEventArgs e)
    {
        if (sender is FrameworkElement { Tag: string prompt } && !ViewModel.IsBusy && !ViewModel.IsRecording)
        {
            ViewModel.ApplyExamplePrompt(prompt);
            await ViewModel.ParseInputAsync();
        }
    }

    private void QueryMatchRow_Loaded(object sender, RoutedEventArgs e)
    {
        if (sender is UIElement el)
        {
            ThemeResourceLookup.SetHandCursor(el);
        }
    }

    private void QueryMatchRow_PointerEntered(object sender, PointerRoutedEventArgs e)
    {
        if (sender is Border border)
        {
            border.Background = ThemeResourceLookup.GetBrush(this, "HoverFillBrush");
        }
    }

    private void QueryMatchRow_PointerExited(object sender, PointerRoutedEventArgs e)
    {
        if (sender is Border border)
        {
            border.Background = new SolidColorBrush(Microsoft.UI.Colors.Transparent);
        }
    }

    private void QueryMatchRow_Tapped(object sender, TappedRoutedEventArgs e)
    {
        if (sender is not FrameworkElement { Tag: AiQueryMatchDisplayItem match }) return;

        UiSafe.Run(async () =>
        {
            TaskItem? task = await _repository.GetTaskByIdAsync(match.TaskId, includeDeleted: false);
            if (task is null)
            {
                MainWindow.ShowGlobalBanner("未找到该待办（可能已被删除）。", severity: InfoBarSeverity.Warning);
                await ViewModel.RefreshLastQueryAsync();
                return;
            }

            var dialog = new TaskEditorDialog(_repository, _settings, task);
            if (await _dialogService.ShowAsync(dialog, this) is null) return;

            if (dialog.WasSaved || dialog.WasDeleted || dialog.WasArchiveToggled)
            {
                // N-42: Immediately refresh query matches so renamed/deleted items update in place.
                await ViewModel.RefreshLastQueryAsync();
                if (dialog.WasSaved && !string.IsNullOrWhiteSpace(dialog.SavedTaskTitle))
                {
                    MainWindow.ShowGlobalBanner(
                        ActionCopyCatalog.FormatSaved(dialog.SavedTaskTitle, dialog.SavedTriggerType, isEdit: true),
                        severity: InfoBarSeverity.Success);
                }
            }
        }, "编辑查询结果");
    }

    private void ConfirmExecute_Click(object sender, RoutedEventArgs e)
    {
        UiSafe.Run(async () =>
        {
            IReadOnlyList<AiOperation> selected = ViewModel.GetSelectedWriteOperations();
            if (selected.Count == 0)
            {
                MainWindow.ShowGlobalBanner("请至少勾选一项操作后再点击确认执行。", title: "未勾选操作");
                return;
            }

            List<AiOperation> destructiveOps = selected.Where(o => o.IsDestructive).ToList();
            if (destructiveOps.Count > 0)
            {
                var listPanel = new StackPanel { Spacing = 8 };
                listPanel.Children.Add(new TextBlock
                {
                    Text = "您勾选的操作包含删除待办。确认后以下待办将被删除（删除后可通过撤销恢复）：",
                    TextWrapping = TextWrapping.Wrap,
                    Foreground = ThemeResourceLookup.GetBrush(this, "TextSecondaryBrush")
                });

                Brush dangerBrush = ThemeResourceLookup.GetBrush(this, "DangerSoftFgBrush");
                foreach (AiOperation del in destructiveOps)
                {
                    // N-42 / P2-16: Resolve actual matched task title via executor's fuzzy matcher (works for both LLM taskId and offline taskTitleHint).
                    TaskItem? resolved = await _aiService.ResolveTargetTaskAsync(del.TaskId, del.TaskTitleHint, includeArchived: true);
                    string displayTitle = resolved is not null
                        ? resolved.Title
                        : (!string.IsNullOrWhiteSpace(del.TaskTitleHint)
                            ? $"未找到精确匹配（指令关键词：{del.TaskTitleHint}）"
                            : "目标任务");

                    listPanel.Children.Add(new TextBlock
                    {
                        Text = $"• {displayTitle}",
                        FontWeight = FontWeights.SemiBold,
                        Foreground = dangerBrush
                    });
                }

                var dialog = new ContentDialog
                {
                    Title = "确认删除待办？",
                    Content = listPanel,
                    PrimaryButtonText = "确认删除并执行",
                    CloseButtonText = "取消",
                    DefaultButton = ContentDialogButton.Close
                };

                ContentDialogResult? result = await _dialogService.ShowAsync(dialog, this);
                if (result != ContentDialogResult.Primary)
                {
                    return;
                }
            }

            await ViewModel.ExecuteSelectedOperationsAsync();
        }, "执行助手操作");
    }
}
