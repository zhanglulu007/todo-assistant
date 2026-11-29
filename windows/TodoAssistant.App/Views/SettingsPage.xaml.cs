using Microsoft.Extensions.DependencyInjection;
using Microsoft.UI;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Media;
using Microsoft.UI.Xaml.Navigation;
using TodoAssistant.App.Services;
using TodoAssistant.App.ViewModels;
using TodoAssistant.Core.Settings;
using TodoAssistant.Core.Sync;
using Windows.ApplicationModel.DataTransfer;
using Windows.UI;

namespace TodoAssistant.App.Views;

public sealed partial class SettingsPage : Page
{
    private readonly SyncProtocolProcessor _syncProcessor;
    private readonly SettingsStore _settingsStore;
    private ContentDialog? _activePairingDialog;

    public SettingsViewModel ViewModel { get; }

    public SettingsPage()
    {
        ViewModel = App.Services.GetRequiredService<SettingsViewModel>();
        _syncProcessor = App.Services.GetRequiredService<SyncProtocolProcessor>();
        _settingsStore = App.Services.GetRequiredService<SettingsStore>();
        InitializeComponent();
    }

    public static Visibility BoolToVisibility(bool value) =>
        value ? Visibility.Visible : Visibility.Collapsed;

    public static bool NotBool(bool value) => !value;

    public static SolidColorBrush KeyBadgeBackground(bool hasKey) =>
        hasKey
            ? new SolidColorBrush(Color.FromArgb(30, 22, 163, 74))
            : new SolidColorBrush(Color.FromArgb(24, 128, 128, 128));

    public static SolidColorBrush KeyBadgeForeground(bool hasKey) =>
        hasKey
            ? new SolidColorBrush(Color.FromArgb(255, 22, 163, 74))
            : new SolidColorBrush(Color.FromArgb(255, 110, 110, 110));

    public static string FormatWsCount(int count) =>
        count > 0 ? $"{count} 台设备在线实时同步中" : "0 台在线（等待手机连接）";

    protected override async void OnNavigatedTo(NavigationEventArgs e)
    {
        base.OnNavigatedTo(e);
        _syncProcessor.PeerPaired += OnPeerPaired;
        _syncProcessor.RemoteSyncMerged += OnSyncActivity;
        _syncProcessor.SyncPullServed += OnSyncActivity;
        _settingsStore.SettingsSaved += OnSettingsSaved;

        ViewModel.SyncFromState();
        await ViewModel.LoadPairedDevicesAsync();
    }

    protected override void OnNavigatedFrom(NavigationEventArgs e)
    {
        base.OnNavigatedFrom(e);
        _syncProcessor.PeerPaired -= OnPeerPaired;
        _syncProcessor.RemoteSyncMerged -= OnSyncActivity;
        _syncProcessor.SyncPullServed -= OnSyncActivity;
        _settingsStore.SettingsSaved -= OnSettingsSaved;
    }

    private void OnSettingsSaved(object? sender, AppSettings e)
    {
        DispatcherQueue.TryEnqueue(() => ViewModel.SyncFromState());
    }

    private void OnPeerPaired(object? sender, PeerPairedEventArgs e)
    {
        DispatcherQueue.TryEnqueue(() =>
        {
            if (_activePairingDialog is not null)
            {
                try
                {
                    _activePairingDialog.Hide();
                }
                catch
                {
                    // Ignore if dialog is already closing.
                }
            }

            ViewModel.NotifyPeerPaired(e.Peer);
        });
    }

    private void OnSyncActivity(object? sender, EventArgs e)
    {
        _ = ViewModel.LoadPairedDevicesAsync();
    }

    private async void ShowPairingQr_Click(object sender, RoutedEventArgs e)
    {
        if (XamlRoot is null)
        {
            return;
        }

        PairingSession currentSession = ViewModel.CreatePairingSession();

        var qrImage = new Image
        {
            Width = 260,
            Height = 260,
            Stretch = Stretch.Uniform,
            Source = QrCodeBitmapHelper.RenderQrBitmap(currentSession.Uri, targetSizePx: 280)
        };

        var qrFrame = new Border
        {
            Background = new SolidColorBrush(Colors.White),
            CornerRadius = new CornerRadius(12),
            Padding = new Thickness(14),
            HorizontalAlignment = HorizontalAlignment.Center,
            Child = qrImage
        };

        var countdownText = new TextBlock
        {
            HorizontalAlignment = HorizontalAlignment.Center,
            FontWeight = Microsoft.UI.Text.FontWeights.SemiBold,
            FontSize = 14
        };

        var hostInfoText = new TextBlock
        {
            HorizontalAlignment = HorizontalAlignment.Center,
            FontFamily = new FontFamily("Consolas"),
            FontSize = 12,
            TextWrapping = TextWrapping.Wrap,
            TextAlignment = TextAlignment.Center,
            Opacity = 0.75
        };

        var inlineFeedbackText = new TextBlock
        {
            HorizontalAlignment = HorizontalAlignment.Center,
            FontSize = 12,
            Visibility = Visibility.Collapsed
        };

        void UpdateSessionUi(PairingSession session)
        {
            currentSession = session;
            qrImage.Source = QrCodeBitmapHelper.RenderQrBitmap(session.Uri, targetSizePx: 280);
            string hostsStr = session.Hosts.Count > 0 ? string.Join(", ", session.Hosts) : "127.0.0.1";
            hostInfoText.Text = $"局域网候选地址：{hostsStr} · 端口 {session.Port}";
            UpdateCountdownLabel();
        }

        void UpdateCountdownLabel()
        {
            long nowMs = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
            long remainingMs = currentSession.ExpiresAtMs - nowMs;
            if (remainingMs <= 0)
            {
                countdownText.Text = "配对码已过期，请点击「刷新配对码」重新生成";
            }
            else
            {
                TimeSpan rem = TimeSpan.FromMilliseconds(remainingMs);
                countdownText.Text = $"配对码有效期剩余 {(int)rem.TotalMinutes:D2}:{rem.Seconds:D2}（单次有效）";
            }
        }

        UpdateSessionUi(currentSession);

        var refreshBtn = new Button { Content = "刷新配对码" };
        refreshBtn.Click += (_, _) =>
        {
            PairingSession refreshed = ViewModel.CreatePairingSession();
            UpdateSessionUi(refreshed);
            inlineFeedbackText.Text = "已刷新配对二维码（新有效期 5 分钟）";
            inlineFeedbackText.Visibility = Visibility.Visible;
        };

        var copyBtn = new Button { Content = "复制配对链接" };
        copyBtn.Click += (_, _) =>
        {
            var dp = new DataPackage();
            dp.SetText(currentSession.Uri);
            Clipboard.SetContent(dp);
            inlineFeedbackText.Text = "已复制配对链接到剪贴板，可在手机端粘贴配对";
            inlineFeedbackText.Visibility = Visibility.Visible;
        };

        var buttonRow = new StackPanel
        {
            Orientation = Orientation.Horizontal,
            Spacing = 10,
            HorizontalAlignment = HorizontalAlignment.Center
        };
        buttonRow.Children.Add(refreshBtn);
        buttonRow.Children.Add(copyBtn);

        var instructionText = new TextBlock
        {
            Text = "请确保手机与电脑位于同一局域网，打开 Android 端「待办助手」→「设置」→「扫码配对」。配对成功后本窗口将自动关闭。",
            TextWrapping = TextWrapping.Wrap,
            FontSize = 13,
            Opacity = 0.85
        };

        var contentPanel = new StackPanel
        {
            Spacing = 12,
            Width = 380
        };
        contentPanel.Children.Add(instructionText);
        contentPanel.Children.Add(qrFrame);
        contentPanel.Children.Add(countdownText);
        contentPanel.Children.Add(hostInfoText);
        contentPanel.Children.Add(buttonRow);
        contentPanel.Children.Add(inlineFeedbackText);

        var dialog = new ContentDialog
        {
            Title = "局域网配对二维码",
            Content = contentPanel,
            CloseButtonText = "关闭",
            DefaultButton = ContentDialogButton.Close,
            XamlRoot = XamlRoot
        };

        var countdownTimer = new DispatcherTimer { Interval = TimeSpan.FromSeconds(1) };
        countdownTimer.Tick += (_, _) => UpdateCountdownLabel();

        _activePairingDialog = dialog;
        countdownTimer.Start();
        try
        {
            await dialog.ShowAsync();
        }
        finally
        {
            countdownTimer.Stop();
            if (ReferenceEquals(_activePairingDialog, dialog))
            {
                _activePairingDialog = null;
            }
        }
    }

    private async void RemovePeer_Click(object sender, RoutedEventArgs e)
    {
        if (sender is FrameworkElement { Tag: PairedDeviceDisplayItem item })
        {
            await ViewModel.RemovePairedDeviceAsync(item);
        }
    }

    private void SaveAiEndpoints_Click(object sender, RoutedEventArgs e)
    {
        ViewModel.SaveAiEndpointSettings(showToast: true);
    }

    private void AiEndpointInput_LostFocus(object sender, RoutedEventArgs e)
    {
        ViewModel.SaveAiEndpointSettings(showToast: false);
    }

    private void SaveLlmApiKey_Click(object sender, RoutedEventArgs e)
    {
        string raw = LlmApiKeyBox.Password;
        ViewModel.SaveLlmApiKey(raw);
        if (!string.IsNullOrWhiteSpace(raw))
        {
            LlmApiKeyBox.Password = string.Empty;
        }
    }

    private void ClearLlmApiKey_Click(object sender, RoutedEventArgs e)
    {
        LlmApiKeyBox.Password = string.Empty;
        ViewModel.ClearLlmApiKey();
    }

    private void SaveAsrApiKey_Click(object sender, RoutedEventArgs e)
    {
        string raw = AsrApiKeyBox.Password;
        ViewModel.SaveAsrApiKey(raw);
        if (!string.IsNullOrWhiteSpace(raw))
        {
            AsrApiKeyBox.Password = string.Empty;
        }
    }

    private void ClearAsrApiKey_Click(object sender, RoutedEventArgs e)
    {
        AsrApiKeyBox.Password = string.Empty;
        ViewModel.ClearAsrApiKey();
    }

    private async void TestLlmConnection_Click(object sender, RoutedEventArgs e)
    {
        string? unsavedKey = string.IsNullOrWhiteSpace(LlmApiKeyBox.Password) ? null : LlmApiKeyBox.Password;
        await ViewModel.TestLlmConnectionAsync(unsavedKey);
    }
}
