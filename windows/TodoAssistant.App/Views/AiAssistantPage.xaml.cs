using Microsoft.Extensions.DependencyInjection;
using Microsoft.UI.Input;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Input;
using Microsoft.UI.Xaml.Media;
using Microsoft.UI.Xaml.Navigation;
using TodoAssistant.App.Services;
using TodoAssistant.App.ViewModels;
using TodoAssistant.Core.Ai;
using Windows.System;
using Windows.UI;
using Windows.UI.Core;

namespace TodoAssistant.App.Views;

public sealed partial class AiAssistantPage : Page
{
    private readonly AiAssistantService _aiService;
    private readonly DispatcherTimer _recordTickTimer;
    private double _latestLevel;

    public AiAssistantViewModel ViewModel { get; }

    public AiAssistantPage()
    {
        _aiService = App.Services.GetRequiredService<AiAssistantService>();
        ViewModel = App.Services.GetRequiredService<AiAssistantViewModel>();
        InitializeComponent();

        _recordTickTimer = new DispatcherTimer { Interval = TimeSpan.FromMilliseconds(150) };
        _recordTickTimer.Tick += (_, _) =>
        {
            if (_aiService.VoiceRecorder.IsRecording)
            {
                ViewModel.UpdateRecordingMetrics(_latestLevel, _aiService.VoiceRecorder.Elapsed);
            }
        };
    }

    public static Visibility BoolToVisibility(bool value) =>
        value ? Visibility.Visible : Visibility.Collapsed;

    public static bool NotBool(bool value) => !value;

    public static bool CanParse(bool isBusy, bool isRecording) => !isBusy && !isRecording;

    public static InfoBarSeverity ErrorToSeverity(bool isError) =>
        isError ? InfoBarSeverity.Error : InfoBarSeverity.Success;

    public static SolidColorBrush ModePillBackground(bool isOnline) =>
        isOnline
            ? new SolidColorBrush(Color.FromArgb(30, 22, 163, 74))
            : new SolidColorBrush(Color.FromArgb(30, 217, 119, 6));

    public static SolidColorBrush ModePillDot(bool isOnline) =>
        isOnline
            ? new SolidColorBrush(Color.FromArgb(255, 22, 163, 74))
            : new SolidColorBrush(Color.FromArgb(255, 217, 119, 6));

    public static SolidColorBrush ModePillForeground(bool isOnline) =>
        isOnline
            ? new SolidColorBrush(Color.FromArgb(255, 22, 163, 74))
            : new SolidColorBrush(Color.FromArgb(255, 180, 83, 9));

    protected override async void OnNavigatedTo(NavigationEventArgs e)
    {
        base.OnNavigatedTo(e);
        _aiService.AiConfigChanged += OnAiConfigChanged;
        _aiService.VoiceRecorder.AudioLevelChanged += OnAudioLevelChanged;
        _aiService.VoiceRecorder.AutoStopped += OnRecorderAutoStopped;

        ViewModel.RefreshModeStatus();
        await ViewModel.ConsumePendingHandoffIfAnyAsync();
    }

    protected override void OnNavigatedFrom(NavigationEventArgs e)
    {
        base.OnNavigatedFrom(e);
        _aiService.AiConfigChanged -= OnAiConfigChanged;
        _aiService.VoiceRecorder.AudioLevelChanged -= OnAudioLevelChanged;
        _aiService.VoiceRecorder.AutoStopped -= OnRecorderAutoStopped;

        if (_aiService.VoiceRecorder.IsRecording)
        {
            _recordTickTimer.Stop();
            _aiService.VoiceRecorder.Cancel();
            ViewModel.SetRecordingState(false);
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
            _recordTickTimer.Stop();
            ViewModel.SetRecordingState(false);
            await ViewModel.TranscribeAndParseAudioAsync(wavBytes);
        });
    }

    private void PromptInputBox_PreviewKeyDown(object sender, KeyRoutedEventArgs e)
    {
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

    private async void VoiceToggle_Click(object sender, RoutedEventArgs e)
    {
        if (_aiService.VoiceRecorder.IsRecording)
        {
            _recordTickTimer.Stop();
            byte[] wav = _aiService.VoiceRecorder.StopAndGetWav();
            ViewModel.SetRecordingState(false);
            await ViewModel.TranscribeAndParseAudioAsync(wav);
            return;
        }

        try
        {
            _latestLevel = 0;
            _aiService.VoiceRecorder.Start();
            ViewModel.SetRecordingState(true);
            _recordTickTimer.Start();
        }
        catch (Exception ex)
        {
            _recordTickTimer.Stop();
            ViewModel.SetRecordingState(false);
            ViewModel.ShowBanner("无法启动录音", ex.Message, isError: true);
        }
    }

    private void CancelVoice_Click(object sender, RoutedEventArgs e)
    {
        _recordTickTimer.Stop();
        _aiService.VoiceRecorder.Cancel();
        ViewModel.SetRecordingState(false);
    }

    private async void ExampleChip_Click(object sender, RoutedEventArgs e)
    {
        if (sender is FrameworkElement { Tag: string prompt } && !ViewModel.IsBusy && !ViewModel.IsRecording)
        {
            ViewModel.ApplyExamplePrompt(prompt);
            await ViewModel.ParseInputAsync();
        }
    }

    private async void ConfirmExecute_Click(object sender, RoutedEventArgs e)
    {
        IReadOnlyList<AiOperation> selected = ViewModel.GetSelectedWriteOperations();
        if (selected.Count == 0)
        {
            ViewModel.ShowBanner("未勾选操作", "请至少勾选一项操作后再点击确认执行。", isError: false);
            return;
        }

        // Destructive secondary confirmation guard per spec/ai-assistant.md §3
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
                Text = "您勾选的操作包含删除待办（破坏性操作）。确认后以下待办将被软删除并同步到其他设备：",
                TextWrapping = TextWrapping.Wrap
            });

            foreach (AiOperation del in destructiveOps)
            {
                string title = del.TaskTitleHint ?? del.TaskId ?? "未知任务";
                listPanel.Children.Add(new TextBlock
                {
                    Text = $"• {title}",
                    FontWeight = Microsoft.UI.Text.FontWeights.SemiBold,
                    Foreground = new SolidColorBrush(Color.FromArgb(255, 220, 38, 38))
                });
            }

            var dialog = new ContentDialog
            {
                Title = "确认删除待办？",
                Content = listPanel,
                PrimaryButtonText = "确认删除并执行",
                CloseButtonText = "取消",
                DefaultButton = ContentDialogButton.Close,
                XamlRoot = XamlRoot
            };

            ContentDialogResult result = await dialog.ShowAsync();
            if (result != ContentDialogResult.Primary)
            {
                return;
            }
        }

        await ViewModel.ExecuteSelectedOperationsAsync();
    }
}
