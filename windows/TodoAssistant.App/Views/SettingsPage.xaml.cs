using Microsoft.Extensions.DependencyInjection;
using Microsoft.UI;
using Microsoft.UI.Text;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Media;
using Microsoft.UI.Xaml.Navigation;
using TodoAssistant.App.Controls;
using TodoAssistant.App.Services;
using TodoAssistant.App.ViewModels;
using TodoAssistant.Core.Settings;
using TodoAssistant.Core.Sync;
using Windows.ApplicationModel.DataTransfer;

namespace TodoAssistant.App.Views;

public sealed partial class SettingsPage : Page, IRefreshablePage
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

        Loaded += (_, _) => UpdateThemeSegmentVisuals();
        ActualThemeChanged += (_, _) => UpdateThemeSegmentVisuals();
    }

    public static Visibility BoolToVisibility(bool value) =>
        value ? Visibility.Visible : Visibility.Collapsed;

    public static bool NotBool(bool value) => !value;

    public static string BoolToStatusTone(bool ok) => ok ? "Success" : "Danger";

    public static string CountToTone(int count) => count > 0 ? "Success" : "Neutral";

    public static string FormatWsCount(int count) =>
        count > 0 ? $"{count} 台实时在线" : "0 台在线";

    public async Task RefreshAsync()
    {
        ViewModel.SyncFromState();
        UpdateThemeSegmentVisuals();
        await ViewModel.RefreshSyncStatusCommand.ExecuteAsync(null);
    }

    protected override async void OnNavigatedTo(NavigationEventArgs e)
    {
        base.OnNavigatedTo(e);
        _syncProcessor.PeerPaired += OnPeerPaired;
        _syncProcessor.RemoteSyncMerged += OnSyncActivity;
        _syncProcessor.SyncPullServed += OnSyncActivity;
        _settingsStore.SettingsSaved += OnSettingsSaved;

        ViewModel.SyncFromState();
        UpdateThemeSegmentVisuals();
        await ViewModel.LoadPairedDevicesAsync();
    }

    protected override void OnNavigatedFrom(NavigationEventArgs e)
    {
        base.OnNavigatedFrom(e);
        ViewModel.FlushPendingDebouncedSave();
        _syncProcessor.PeerPaired -= OnPeerPaired;
        _syncProcessor.RemoteSyncMerged -= OnSyncActivity;
        _syncProcessor.SyncPullServed -= OnSyncActivity;
        _settingsStore.SettingsSaved -= OnSettingsSaved;
    }

    private void ThemeSegment_Click(object sender, RoutedEventArgs e)
    {
        if (sender is Button { Tag: string mode })
        {
            ViewModel.SetThemeMode(mode);
            UpdateThemeSegmentVisuals();
        }
    }

    private void UpdateThemeSegmentVisuals()
    {
        string current = ViewModel.ThemeMode;
        Brush activeBg = ThemeResourceLookup.GetBrush(this, "CardSurfaceBrush");
        Brush activeBorder = ThemeResourceLookup.GetBrush(this, "CardBorderBrush");
        Brush activeFg = ThemeResourceLookup.GetBrush(this, "TextPrimaryBrush");
        Brush inactiveBg = new SolidColorBrush(Colors.Transparent);
        Brush inactiveBorder = new SolidColorBrush(Colors.Transparent);
        Brush inactiveFg = ThemeResourceLookup.GetBrush(this, "TextSecondaryBrush");

        void StyleSegment(Button btn, bool selected)
        {
            btn.Background = selected ? activeBg : inactiveBg;
            btn.BorderBrush = selected ? activeBorder : inactiveBorder;
            btn.Foreground = selected ? activeFg : inactiveFg;
            btn.FontWeight = selected ? FontWeights.SemiBold : FontWeights.Normal;
        }

        StyleSegment(ThemeSystemBtn, current == "system");
        StyleSegment(ThemeLightBtn, current == "light");
        StyleSegment(ThemeDarkBtn, current == "dark");
    }

    private void OnSettingsSaved(object? sender, AppSettings e)
    {
        DispatcherQueue.TryEnqueue(() =>
        {
            if (ViewModel.HasPendingLocalSave)
            {
                return;
            }

            ViewModel.SyncFromState();
            UpdateThemeSegmentVisuals();
        });
    }

    private void CleanupLegacyQuickTimers_Click(object sender, RoutedEventArgs e)
    {
        // F-23 / R11: Preview exact legacy "N分钟快速倒计时" templates before soft-deleting.
        UiSafe.Run(async () =>
        {
            TodoAssistant.Core.Data.TodoRepository repo = App.Services.GetRequiredService<TodoAssistant.Core.Data.TodoRepository>();
            IReadOnlyList<TodoAssistant.Core.Models.TaskItem> legacy = await repo.GetLegacyQuickTimerTemplatesAsync();
            if (legacy.Count == 0)
            {
                MainWindow.ShowGlobalBanner("未发现可清理的旧版「快速倒计时」永久模板。", severity: InfoBarSeverity.Informational);
                return;
            }

            var listPanel = new StackPanel { Spacing = 6 };
            listPanel.Children.Add(new TextBlock
            {
                Text = $"检测到 {legacy.Count} 个旧版快速倒计时模板（不包含运行中的计时和自定义模板）。清理后将软删除并同步到配对设备：",
                TextWrapping = TextWrapping.Wrap
            });

            var previewList = new ListView
            {
                MaxHeight = 200,
                SelectionMode = ListViewSelectionMode.None,
                ItemsSource = legacy.Select(t => $"• {t.Title}（{t.TimerMinutes ?? 1} 分钟）").ToList()
            };
            listPanel.Children.Add(previewList);

            var dialog = new ContentDialog
            {
                Title = "清理旧版快速计时模板",
                Content = listPanel,
                PrimaryButtonText = $"确认清理 ({legacy.Count})",
                CloseButtonText = "取消",
                DefaultButton = ContentDialogButton.Close
            };

            DialogService dialogService = App.Services.GetRequiredService<DialogService>();
            ContentDialogResult? res = await dialogService.ShowAsync(dialog, this);
            if (res == ContentDialogResult.Primary)
            {
                int cleaned = await repo.CleanupLegacyQuickTimerTemplatesAsync(legacy.Select(t => t.Id).ToList());
                MainWindow.ShowGlobalBanner($"已清理 {cleaned} 个旧版快速计时模板。", severity: InfoBarSeverity.Success);
            }
        }, "清理旧快速计时模板");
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
        if (XamlRoot is null) return;

        PairingSession currentSession = ViewModel.CreatePairingSession();

        var qrImage = new Image
        {
            Width = 260,
            Height = 260,
            Stretch = Stretch.Uniform,
            Source = QrCodeBitmapHelper.RenderQrBitmap(currentSession.Uri, targetSizePx: 280)
        };

        // Keep white background for reliable QR camera scanning in both Light and Dark mode.
        var qrFrame = new Border
        {
            Background = new SolidColorBrush(Colors.White),
            CornerRadius = new CornerRadius(14),
            Padding = new Thickness(14),
            HorizontalAlignment = HorizontalAlignment.Center,
            Child = qrImage
        };

        var countdownText = new TextBlock
        {
            HorizontalAlignment = HorizontalAlignment.Center,
            FontWeight = FontWeights.SemiBold,
            FontSize = 14
        };

        var hostInfoText = new TextBlock
        {
            HorizontalAlignment = HorizontalAlignment.Center,
            FontFamily = new FontFamily("Consolas"),
            FontSize = 12,
            TextWrapping = TextWrapping.Wrap,
            TextAlignment = TextAlignment.Center,
            Foreground = ThemeResourceLookup.GetBrush(this, "TextSecondaryBrush")
        };

        var inlineFeedbackText = new TextBlock
        {
            HorizontalAlignment = HorizontalAlignment.Center,
            FontSize = 12,
            Foreground = ThemeResourceLookup.GetBrush(this, "SuccessSoftFgBrush"),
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
                countdownText.Foreground = ThemeResourceLookup.GetBrush(this, "DangerPrimaryBrush");
            }
            else
            {
                TimeSpan rem = TimeSpan.FromMilliseconds(remainingMs);
                countdownText.Text = $"配对码有效期剩余 {(int)rem.TotalMinutes:D2}:{rem.Seconds:D2}（单次有效）";
                countdownText.Foreground = remainingMs < 60_000
                    ? ThemeResourceLookup.GetBrush(this, "DangerPrimaryBrush")
                    : ThemeResourceLookup.GetBrush(this, "TextPrimaryBrush");
            }
        }

        UpdateSessionUi(currentSession);

        var refreshBtn = new Button { Content = "刷新配对码", CornerRadius = new CornerRadius(8) };
        refreshBtn.Click += (_, _) =>
        {
            PairingSession refreshed = ViewModel.CreatePairingSession();
            UpdateSessionUi(refreshed);
            inlineFeedbackText.Text = "已刷新配对二维码（新有效期 5 分钟）";
            inlineFeedbackText.Visibility = Visibility.Visible;
        };

        var copyBtn = new Button { Content = "复制配对链接", CornerRadius = new CornerRadius(8) };
        copyBtn.Click += (_, _) =>
        {
            ClipboardHelper.TrySetText(currentSession.Uri);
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
            Text = "请确保手机与电脑处于同一局域网，打开 Android 端「待办助手」→「设置」→「扫码配对」。配对成功后本窗口将自动关闭。",
            TextWrapping = TextWrapping.Wrap,
            FontSize = 13,
            Foreground = ThemeResourceLookup.GetBrush(this, "TextSecondaryBrush")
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
            DefaultButton = ContentDialogButton.Close
        };

        var countdownTimer = new DispatcherTimer { Interval = TimeSpan.FromSeconds(1) };
        countdownTimer.Tick += (_, _) => UpdateCountdownLabel();

        _activePairingDialog = dialog;
        countdownTimer.Start();
        try
        {
            DialogService dialogService = App.Services.GetRequiredService<DialogService>();
            await dialogService.ShowAsync(dialog, this);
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

    private void RemovePeer_Click(object sender, RoutedEventArgs e)
    {
        if (sender is FrameworkElement { Tag: PairedDeviceDisplayItem item } anchor)
        {
            ConfirmFlyoutHelper.ShowDestructiveConfirm(
                anchor,
                title: "确认解除设备配对？",
                description: $"解除后「{item.DeviceName}」将立即断开同步，如需同步需重新扫码配对。",
                confirmText: "解除配对",
                onConfirmedAsync: () => ViewModel.RemovePairedDeviceAsync(item));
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
        if (sender is not FrameworkElement anchor) return;
        ConfirmFlyoutHelper.ShowDestructiveConfirm(
            anchor,
            title: "确认清除模型 API Key？",
            description: "清除后智能助手将自动回退至本地离线规则解析。",
            confirmText: "确认清除",
            onConfirmed: () =>
            {
                LlmApiKeyBox.Password = string.Empty;
                ViewModel.ClearLlmApiKey();
            });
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
        if (sender is not FrameworkElement anchor) return;
        ConfirmFlyoutHelper.ShowDestructiveConfirm(
            anchor,
            title: "确认清除独立语音 API Key？",
            description: "清除后语音识别将回退共用模型 API Key。",
            confirmText: "确认清除",
            onConfirmed: () =>
            {
                AsrApiKeyBox.Password = string.Empty;
                ViewModel.ClearAsrApiKey();
            });
    }

    private async void TestLlmConnection_Click(object sender, RoutedEventArgs e)
    {
        string? unsavedKey = string.IsNullOrWhiteSpace(LlmApiKeyBox.Password) ? null : LlmApiKeyBox.Password;
        await ViewModel.TestLlmConnectionAsync(unsavedKey);
    }
}
