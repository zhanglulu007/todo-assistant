using Microsoft.Extensions.DependencyInjection;
using Microsoft.UI;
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
using Windows.System;
using Windows.UI.Core;

namespace TodoAssistant.App.Views;

public sealed partial class AiAssistantPage : Page, IRefreshablePage
{
    private static readonly double[] BarWeights = [0.48, 0.72, 0.92, 1.0, 0.92, 0.72, 0.48];
    private static readonly double[] BarPhaseOffsets = [0.0, 0.7, 1.4, 2.1, 2.8, 3.5, 4.2];

    private readonly AiAssistantService _aiService;
    private readonly TodoRepository _repository;
    private readonly AppSettings _settings;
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
        ViewModel = App.Services.GetRequiredService<AiAssistantViewModel>();

        InitializeComponent();

        _waveBars = [WaveBar0, WaveBar1, WaveBar2, WaveBar3, WaveBar4, WaveBar5, WaveBar6];
        PopulateExamplePrompts();

        _waveTickTimer = new DispatcherTimer { Interval = TimeSpan.FromMilliseconds(33) };
        _waveTickTimer.Tick += OnWaveTick;

        ActualThemeChanged += (_, _) => UpdateVoiceButtonVisualState();
    }

    public static Visibility BoolToVisibility(bool value) =>
        value ? Visibility.Visible : Visibility.Collapsed;

    public static bool NotBool(bool value) => !value;

    public static bool CanParse(bool isBusy, bool isRecording) => !isBusy && !isRecording;

    public Task RefreshAsync()
    {
        ViewModel.RefreshModeStatus();
        return Task.CompletedTask;
    }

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
            _aiService.VoiceRecorder.Cancel();
            ViewModel.SetRecordingState(false);
            UpdateVoiceButtonVisualState();
        }
    }

    private void OnMainWindowVisibilityChanged(object? sender, bool isVisible)
    {
        // N-43: Stop active recording immediately when main window is hidden to tray.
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
        if (!_aiService.VoiceRecorder.IsRecording)
        {
            return;
        }

        // Smooth level envelope at ~30 FPS for organic iOS-style live voice bars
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
        foreach (Border bar in _waveBars)
        {
            bar.Height = 8;
        }
        UpdateVoiceButtonVisualState();
    }

    private void UpdateVoiceButtonVisualState()
    {
        if (ViewModel.IsRecording)
        {
            VoiceToggleButton.Background = ThemeResourceLookup.GetBrush(this, "DangerPrimaryBrush");
            VoiceToggleButton.Foreground = new SolidColorBrush(Colors.White);
            VoiceToggleButton.BorderThickness = new Thickness(0);
            VoiceToggleIcon.Glyph = "\uE71A"; // Stop icon
        }
        else
        {
            VoiceToggleButton.ClearValue(Control.BackgroundProperty);
            VoiceToggleButton.ClearValue(Control.ForegroundProperty);
            VoiceToggleButton.ClearValue(Control.BorderThicknessProperty);
            VoiceToggleIcon.Glyph = "\uE720"; // Microphone icon
        }
    }

    private void OnAiConfigChanged(object? sender, EventArgs e)
    {
        DispatcherQueue.TryEnqueue(() => ViewModel.RefreshModeStatus());
    }

    private void OnAudioLevelChanged(object? sender, double level)
    {
        _latestLevel = level;
    }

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
            CoreVirtualKeyStates ctrlState = InputKeyboardSource.GetKeyStateForCurrentThread(VirtualKey.Control);
            if ((ctrlState & CoreVirtualKeyStates.Down) == CoreVirtualKeyStates.Down)
            {
                e.Handled = true;
                if (!ViewModel.IsBusy && !ViewModel.IsRecording)
                {
                    _ = ViewModel.ParseInputAsync();
                }
            }
        }
    }

    private void OpenAiSettings_Click(object sender, RoutedEventArgs e)
    {
        App.MainWindowInstance?.NavigateToTag("settings");
    }

    private void VoiceToggle_Click(object sender, RoutedEventArgs e)
    {
        UiSafe.Run(async () =>
        {
            if (_aiService.VoiceRecorder.IsRecording)
            {
                byte[] wav = _aiService.VoiceRecorder.StopAndGetWav();
                ViewModel.SetRecordingState(false);
                StopWaveformVisuals();
                await ViewModel.TranscribeAndParseAudioAsync(wav);
                return;
            }

            // S-31: Pre-check ASR configuration BEFORE starting microphone recording.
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
                        App.MainWindowInstance?.NavigateToTag("settings");
                        return Task.CompletedTask;
                    },
                    autoDismissMs: 8000);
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
                MainWindow.ShowGlobalBanner(ex.Message, title: "无法启动录音", severity: InfoBarSeverity.Error);
            }
        }, "语音输入");
    }

    private void CancelVoice_Click(object sender, RoutedEventArgs e) => CancelRecording(silent: false);

    private void CancelRecording(bool silent = false)
    {
        _aiService.VoiceRecorder.Cancel();
        ViewModel.SetRecordingState(false);
        StopWaveformVisuals();
        if (!silent)
        {
            MainWindow.ShowGlobalBanner("已取消本次录音。");
        }
    }

    private async void ExampleChip_Click(object sender, RoutedEventArgs e)
    {
        if (sender is FrameworkElement { Tag: string prompt } && !ViewModel.IsBusy && !ViewModel.IsRecording)
        {
            ViewModel.ApplyExamplePrompt(prompt);
            await ViewModel.ParseInputAsync();
        }
    }

    private async void QueryMatchRow_Tapped(object sender, TappedRoutedEventArgs e)
    {
        if (sender is not FrameworkElement { Tag: AiQueryMatchDisplayItem match } || XamlRoot is null)
        {
            return;
        }

        TaskItem? task = await _repository.GetTaskByIdAsync(match.TaskId);
        if (task is null)
        {
            MainWindow.ShowGlobalBanner("未找到该待办（可能已被删除）。", severity: InfoBarSeverity.Warning);
            return;
        }

        DialogService dialogService = App.Services.GetRequiredService<DialogService>();
        var dialog = new TaskEditorDialog(_repository, _settings, task);
        if (await dialogService.ShowAsync(dialog, this) is null)
        {
            return;
        }
        if (dialog.WasSaved || dialog.WasDeleted || dialog.WasArchiveToggled)
        {
            if (dialog.WasSaved)
            {
                MainWindow.ShowGlobalBanner($"已更新「{task.Title}」。", severity: InfoBarSeverity.Success);
            }
            else if (dialog.WasDeleted)
            {
                MainWindow.ShowGlobalBanner($"已删除「{task.Title}」。");
            }
        }
    }

    private async void ConfirmExecute_Click(object sender, RoutedEventArgs e)
    {
        IReadOnlyList<AiOperation> selected = ViewModel.GetSelectedWriteOperations();
        if (selected.Count == 0)
        {
            MainWindow.ShowGlobalBanner("请至少勾选一项操作后再点击确认执行。", title: "未勾选操作");
            return;
        }

        // Preserve destructive secondary confirmation dialog per spec/ai-assistant.md §3
        List<AiOperation> destructiveOps = selected.Where(o => o.IsDestructive).ToList();
        if (destructiveOps.Count > 0)
        {
            if (XamlRoot is null)
            {
                return;
            }

            var listPanel = new StackPanel { Spacing = 8 };
            listPanel.Children.Add(new TextBlock
            {
                Text = "您勾选的操作包含删除待办（破坏性操作）。确认后以下待办将被删除并同步到其他设备：",
                TextWrapping = TextWrapping.Wrap,
                Foreground = ThemeResourceLookup.GetBrush(this, "TextSecondaryBrush")
            });

            Brush dangerBrush = ThemeResourceLookup.GetBrush(this, "DangerSoftFgBrush");
            foreach (AiOperation del in destructiveOps)
            {
                string title = del.TaskTitleHint ?? del.TaskId ?? "未知任务";
                listPanel.Children.Add(new TextBlock
                {
                    Text = $"• {title}",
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

            DialogService dialogService = App.Services.GetRequiredService<DialogService>();
            ContentDialogResult? result = await dialogService.ShowAsync(dialog, this);
            if (result != ContentDialogResult.Primary)
            {
                return;
            }
        }

        await ViewModel.ExecuteSelectedOperationsAsync();
    }
}
