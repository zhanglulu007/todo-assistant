using Microsoft.Extensions.DependencyInjection;
using Microsoft.UI;
using Microsoft.UI.Text;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Input;
using Microsoft.UI.Xaml.Media;
using Microsoft.UI.Xaml.Navigation;
using TodoAssistant.App.Controls;
using TodoAssistant.App.Services;
using TodoAssistant.App.ViewModels;
using TodoAssistant.Core.Data;
using TodoAssistant.Core.Models;
using TodoAssistant.Core.Settings;
using TodoAssistant.Core.Sync;
using TodoAssistant.Presentation;

namespace TodoAssistant.App.Views;

public sealed partial class SettingsPage : Page, IRefreshablePage, IInitialFocusTarget
{
    private const double WideSettingsMinWidth = 900;

    private readonly SyncProtocolProcessor _syncProcessor;
    private readonly SettingsStore _settingsStore;
    private readonly DialogService _dialogService;
    private ContentDialog? _activePairingDialog;
    private string _activeSection = "general";

    public SettingsViewModel ViewModel { get; }
    public DiagnosticsViewModel DiagViewModel { get; }

    public SettingsPage()
    {
        ViewModel = App.Services.GetRequiredService<SettingsViewModel>();
        DiagViewModel = App.Services.GetRequiredService<DiagnosticsViewModel>();
        _syncProcessor = App.Services.GetRequiredService<SyncProtocolProcessor>();
        _settingsStore = App.Services.GetRequiredService<SettingsStore>();
        _dialogService = App.Services.GetRequiredService<DialogService>();

        InitializeComponent();
        BuildTopCategoryStrip();

        Loaded += (_, _) =>
        {
            UpdateResponsiveLayout();
            ApplyCategoryVisibility();
            UpdateThemeSegmentVisuals();
        };
        ActualThemeChanged += (_, _) =>
        {
            UpdateThemeSegmentVisuals();
            UpdateCategoryNavVisuals();
        };
    }

    public Visibility BoolToVisibility(bool value) => value ? Visibility.Visible : Visibility.Collapsed;
    public Visibility HasTextToVisibility(string? value) => string.IsNullOrWhiteSpace(value) ? Visibility.Collapsed : Visibility.Visible;
    public bool NotBool(bool value) => !value;
    public bool HasText(string? value) => !string.IsNullOrWhiteSpace(value);
    public string BoolToStatusTone(bool ok) => ok ? "Success" : "Danger";
    public string CountToTone(int count) => count > 0 ? "Success" : "Neutral";
    public string FormatReady(bool ok) => ok ? "正常" : "异常";
    public string FormatRunning(bool ok) => ok ? "运行中" : "未启动";
    public string FormatFirewallReady(bool tcp, bool udp) => tcp && udp ? "已放行" : "待配置";
    public string FirewallTone(bool tcp, bool udp) => tcp && udp ? "Success" : "Warning";
    public string FormatPeerAndWs(int peers, int ws) => $"{peers} 台已配对 · {ws} 台在线";
    public static string FormatLogTime(long unixMs) => RelativeTimeFormatter.FormatDiagnosticLogTime(unixMs);

    public void FocusPrimaryControl() => SettingsSearchBox.Focus(FocusState.Pointer);
    public void FocusSearchBox() => SettingsSearchBox.Focus(FocusState.Programmatic);

    public void SelectSection(string section)
    {
        string normalized = (section?.Trim().ToLowerInvariant()) switch
        {
            "reminders" => "reminders",
            "ai" => "ai",
            "sync" => "sync",
            "data" => "data",
            "advanced" or "diagnostics" => "advanced",
            "about" => "about",
            _ => "general"
        };

        _activeSection = normalized;
        if (!string.IsNullOrEmpty(SettingsSearchBox.Text))
        {
            SettingsSearchBox.Text = string.Empty;
        }

        ApplyCategoryVisibility();
        SettingsScrollViewer.ChangeView(null, 0, null, disableAnimation: true);
    }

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

        if (e.Parameter is string section && !string.IsNullOrWhiteSpace(section))
        {
            SelectSection(section);
        }

        ViewModel.SyncFromState();
        UpdateThemeSegmentVisuals();
        ApplyCategoryVisibility();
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

    // =========================================================================
    // Category Navigation, Responsive Layout & Search Filtering (U-09)
    // =========================================================================

    private (string Tag, string Label)[] CategorySpecs =>
    [
        ("general", "通用"),
        ("reminders", "提醒与静默"),
        ("ai", "智能助手"),
        ("sync", "同步与设备"),
        ("data", "数据与维护"),
        ("advanced", "高级与诊断"),
        ("about", "关于")
    ];

    private StackPanel[] AllSectionPanels =>
        [SectionGeneral, SectionReminders, SectionAi, SectionSync, SectionData, SectionAdvanced, SectionAbout];

    private Button[] LeftRailButtons =>
        [NavGeneralBtn, NavRemindersBtn, NavAiBtn, NavSyncBtn, NavDataBtn, NavAdvancedBtn, NavAboutBtn];

    private void BuildTopCategoryStrip()
    {
        TopCategoryStrip.Children.Clear();
        Style? chipStyle = Application.Current.Resources["IosChipButtonStyle"] as Style;
        foreach (var (tag, label) in CategorySpecs)
        {
            var btn = new Button
            {
                Tag = tag,
                Content = label,
                Style = chipStyle
            };
            btn.Click += CategoryNav_Click;
            TopCategoryStrip.Children.Add(btn);
        }
    }

    private void SettingsPage_SizeChanged(object sender, SizeChangedEventArgs e) => UpdateResponsiveLayout();

    private void UpdateResponsiveLayout()
    {
        bool wide = ActualWidth >= WideSettingsMinWidth;
        LeftRailColumn.Width = wide ? new GridLength(192) : new GridLength(0);
        LeftCategoryRail.Visibility = wide ? Visibility.Visible : Visibility.Collapsed;
        TopCategoryStrip.Visibility = wide ? Visibility.Collapsed : Visibility.Visible;
    }

    private void CategoryNav_Click(object sender, RoutedEventArgs e)
    {
        if (sender is Button { Tag: string tag })
        {
            SelectSection(tag);
        }
    }

    private void SettingsSearchBox_TextChanged(AutoSuggestBox sender, AutoSuggestBoxTextChangedEventArgs args)
    {
        ApplySearchOrCategoryFilter(sender.Text ?? string.Empty);
    }

    private void ApplyCategoryVisibility()
    {
        ApplySearchOrCategoryFilter(SettingsSearchBox.Text ?? string.Empty);
        UpdateCategoryNavVisuals();
    }

    private void ApplySearchOrCategoryFilter(string rawQuery)
    {
        string query = rawQuery.Trim();
        bool isSearching = !string.IsNullOrEmpty(query);
        int visibleSectionCount = 0;

        foreach (StackPanel section in AllSectionPanels)
        {
            string tag = section.Tag as string ?? string.Empty;
            if (!isSearching)
            {
                bool active = string.Equals(tag, _activeSection, StringComparison.OrdinalIgnoreCase);
                section.Visibility = active ? Visibility.Visible : Visibility.Collapsed;
                RestoreAllRowsInSection(section);
                if (active) visibleSectionCount++;
            }
            else
            {
                bool anyMatch = FilterRowsInSection(section, query);
                section.Visibility = anyMatch ? Visibility.Visible : Visibility.Collapsed;
                if (anyMatch) visibleSectionCount++;
            }
        }

        SearchEmptyState.Visibility = isSearching && visibleSectionCount == 0
            ? Visibility.Visible
            : Visibility.Collapsed;
    }

    private void RestoreAllRowsInSection(DependencyObject root)
    {
        foreach (GroupedSection gs in EnumerateDescendants<GroupedSection>(root))
        {
            gs.Visibility = Visibility.Visible;
        }

        foreach (SettingsRow row in EnumerateDescendants<SettingsRow>(root))
        {
            if (ReferenceEquals(row, OpenAiAsrSettingsRow))
            {
                // Preserve conditional visibility binding driven by ViewModel.IsOpenAiAsrSelected.
                row.Visibility = BoolToVisibility(ViewModel.IsOpenAiAsrSelected);
            }
            else
            {
                row.Visibility = Visibility.Visible;
            }
        }
    }

    private static bool FilterRowsInSection(DependencyObject root, string query)
    {
        bool anyInSection = false;
        var handledRows = new HashSet<SettingsRow>();

        foreach (GroupedSection gs in EnumerateDescendants<GroupedSection>(root))
        {
            bool anyInGroup = false;
            foreach (SettingsRow row in EnumerateDescendants<SettingsRow>(gs))
            {
                handledRows.Add(row);
                bool match = row.MatchesQuery(query);
                row.Visibility = match ? Visibility.Visible : Visibility.Collapsed;
                if (match)
                {
                    anyInGroup = true;
                    anyInSection = true;
                }
            }

            gs.Visibility = anyInGroup ? Visibility.Visible : Visibility.Collapsed;
        }

        foreach (SettingsRow row in EnumerateDescendants<SettingsRow>(root))
        {
            if (!handledRows.Add(row)) continue;
            bool match = row.MatchesQuery(query);
            row.Visibility = match ? Visibility.Visible : Visibility.Collapsed;
            if (match) anyInSection = true;
        }

        return anyInSection;
    }

    private static IEnumerable<T> EnumerateDescendants<T>(DependencyObject root) where T : DependencyObject =>
        EnumerateDescendantsCore<T>(root, new HashSet<DependencyObject>(ReferenceEqualityComparer.Instance));

    private static IEnumerable<T> EnumerateDescendantsCore<T>(DependencyObject root, HashSet<DependencyObject> visited) where T : DependencyObject
    {
        int count = VisualTreeHelper.GetChildrenCount(root);
        for (int i = 0; i < count; i++)
        {
            DependencyObject child = VisualTreeHelper.GetChild(root, i);
            if (!visited.Add(child)) continue;
            if (child is T target) yield return target;
            foreach (T nested in EnumerateDescendantsCore<T>(child, visited))
            {
                yield return nested;
            }
        }

        // Also walk logical Content of GroupedSection / Panel children before visual tree expansion.
        if (root is GroupedSection gs && gs.SectionContent is DependencyObject contentObj && visited.Add(contentObj))
        {
            if (contentObj is T target) yield return target;
            foreach (T nested in EnumerateDescendantsCore<T>(contentObj, visited))
            {
                yield return nested;
            }
        }
        else if (root is Panel panel)
        {
            foreach (UIElement child in panel.Children)
            {
                if (!visited.Add(child)) continue;
                if (child is T target) yield return target;
                foreach (T nested in EnumerateDescendantsCore<T>(child, visited))
                {
                    yield return nested;
                }
            }
        }
    }

    private void UpdateCategoryNavVisuals()
    {
        Brush activeBg = ThemeResourceLookup.GetBrush(this, "AccentSoftBgBrush");
        Brush activeFg = ThemeResourceLookup.GetBrush(this, "AccentSoftFgBrush");
        Brush inactiveBg = new SolidColorBrush(Colors.Transparent);
        Brush inactiveFg = ThemeResourceLookup.GetBrush(this, "TextSecondaryBrush");

        foreach (Button btn in LeftRailButtons)
        {
            bool selected = string.Equals(btn.Tag as string, _activeSection, StringComparison.OrdinalIgnoreCase);
            btn.Background = selected ? activeBg : inactiveBg;
            btn.Foreground = selected ? activeFg : inactiveFg;
            btn.FontWeight = selected ? FontWeights.SemiBold : FontWeights.Normal;
        }

        foreach (UIElement el in TopCategoryStrip.Children)
        {
            if (el is Button btn)
            {
                bool selected = string.Equals(btn.Tag as string, _activeSection, StringComparison.OrdinalIgnoreCase);
                btn.Background = selected ? activeBg : ThemeResourceLookup.GetBrush(this, "CardSurfaceBrush");
                btn.Foreground = selected ? activeFg : ThemeResourceLookup.GetBrush(this, "TextPrimaryBrush");
                btn.FontWeight = selected ? FontWeights.SemiBold : FontWeights.Normal;
            }
        }
    }

    // =========================================================================
    // Theme Segment (U-03 / V8: Selected uses CardElevatedBrush!)
    // =========================================================================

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
        Brush activeBg = ThemeResourceLookup.GetBrush(this, "CardElevatedBrush");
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

    private void GlobalHotkeyRecorder_HotkeyRecorded(object? sender, HotkeySpec spec)
    {
        ViewModel.UpdateGlobalHotkey(spec);
    }

    private void OnSettingsSaved(object? sender, AppSettings e)
    {
        DispatcherQueue.TryEnqueue(() =>
        {
            if (ViewModel.HasPendingLocalSave) return;

            // I-22 / 01 §10: Skip overwriting focused text inputs during external SettingsSaved events.
            bool editingText = XamlRoot is not null &&
                               FocusManager.GetFocusedElement(XamlRoot) is TextBox or PasswordBox or NumberBox;
            ViewModel.SyncFromState(skipTextFields: editingText);
            UpdateThemeSegmentVisuals();
        });
    }

    // =========================================================================
    // Maintenance, Pairing QR, Peers, AI Keys & Diagnostics Actions
    // =========================================================================

    private void CleanupLegacyQuickTimers_Click(object sender, RoutedEventArgs e)
    {
        UiSafe.Run(async () =>
        {
            TodoRepository repo = App.Services.GetRequiredService<TodoRepository>();
            IReadOnlyList<TaskItem> legacy = await repo.GetLegacyQuickTimerTemplatesAsync();
            if (legacy.Count == 0)
            {
                MainWindow.ShowGlobalBanner("未发现可清理的旧版「快速倒计时」永久模板。");
                return;
            }

            var listPanel = new StackPanel { Spacing = 6 };
            listPanel.Children.Add(new TextBlock
            {
                Text = $"检测到 {legacy.Count} 个旧版快速倒计时模板（不包含运行中的计时和自定义模板）：",
                TextWrapping = TextWrapping.Wrap
            });
            listPanel.Children.Add(new ListView
            {
                MaxHeight = 200,
                SelectionMode = ListViewSelectionMode.None,
                ItemsSource = legacy.Select(t => $"• {t.Title}（{t.TimerMinutes ?? 1} 分钟）").ToList()
            });

            var dialog = new ContentDialog
            {
                Title = "清理旧版快速计时模板",
                Content = listPanel,
                PrimaryButtonText = $"确认清理 ({legacy.Count})",
                CloseButtonText = "取消",
                DefaultButton = ContentDialogButton.Close
            };

            ContentDialogResult? res = await _dialogService.ShowAsync(dialog, this);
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
                try { _activePairingDialog.Hide(); } catch { }
            }

            ViewModel.NotifyPeerPaired(e.Peer);
        });
    }

    private void OnSyncActivity(object? sender, EventArgs e) => _ = ViewModel.LoadPairedDevicesAsync();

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

        // White quiet-zone frame is required for optical QR scanners in both Light and Dark mode.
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
            Style = Application.Current.Resources["BodyTextStyle"] as Style,
            FontWeight = FontWeights.SemiBold
        };

        var hostInfoText = new TextBlock
        {
            HorizontalAlignment = HorizontalAlignment.Center,
            Style = Application.Current.Resources["MonoTextStyle"] as Style,
            TextWrapping = TextWrapping.Wrap,
            TextAlignment = TextAlignment.Center
        };

        var inlineFeedbackText = new TextBlock
        {
            HorizontalAlignment = HorizontalAlignment.Center,
            Style = Application.Current.Resources["CaptionTextStyle"] as Style,
            Foreground = ThemeResourceLookup.GetBrush(this, "SuccessSoftFgBrush"),
            Visibility = Visibility.Collapsed
        };

        void UpdateCountdownLabel()
        {
            long remainingMs = currentSession.ExpiresAtMs - DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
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

        void UpdateSessionUi(PairingSession session)
        {
            currentSession = session;
            qrImage.Source = QrCodeBitmapHelper.RenderQrBitmap(session.Uri, targetSizePx: 280);
            string hostsStr = session.Hosts.Count > 0 ? string.Join(", ", session.Hosts) : "127.0.0.1";
            hostInfoText.Text = $"局域网地址：{hostsStr} · 端口 {session.Port}";
            UpdateCountdownLabel();
        }

        UpdateSessionUi(currentSession);

        var refreshBtn = new Button { Content = "刷新配对码", CornerRadius = new CornerRadius(8) };
        refreshBtn.Click += (_, _) =>
        {
            UpdateSessionUi(ViewModel.CreatePairingSession());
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

        var buttonRow = new StackPanel { Orientation = Orientation.Horizontal, Spacing = 10, HorizontalAlignment = HorizontalAlignment.Center };
        buttonRow.Children.Add(refreshBtn);
        buttonRow.Children.Add(copyBtn);

        var contentPanel = new StackPanel { Spacing = 12, Width = 380 };
        contentPanel.Children.Add(new TextBlock
        {
            Text = "请确保手机与电脑处于同一局域网，打开 Android 端「待办助手」→「设置」→「扫码配对」。配对成功后窗口将自动关闭。",
            Style = Application.Current.Resources["BodySecondaryStyle"] as Style
        });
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
            await _dialogService.ShowAsync(dialog, this);
        }
        finally
        {
            countdownTimer.Stop();
            App.Services.GetRequiredService<PairingSessionManager>().ClearSession();
            if (ReferenceEquals(_activePairingDialog, dialog)) _activePairingDialog = null;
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

    private void SaveAiEndpoints_Click(object sender, RoutedEventArgs e) => ViewModel.SaveAiEndpointSettings(showToast: true);
    private void AiEndpointInput_LostFocus(object sender, RoutedEventArgs e) => ViewModel.SaveAiEndpointSettings(showToast: false);

    private void SaveLlmApiKey_Click(object sender, RoutedEventArgs e)
    {
        // 01 §10: Keep PasswordBox content if save fails so user does not lose their typed/pasted key.
        if (ViewModel.SaveLlmApiKey(LlmApiKeyBox.Password))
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
            description: "清除后助手将自动回退至本地离线规则解析。",
            confirmText: "确认清除",
            onConfirmed: () =>
            {
                LlmApiKeyBox.Password = string.Empty;
                ViewModel.ClearLlmApiKey();
            });
    }

    private void SaveAsrApiKey_Click(object sender, RoutedEventArgs e)
    {
        if (ViewModel.SaveAsrApiKey(AsrApiKeyBox.Password))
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

    private void TestLlmConnection_Click(object sender, RoutedEventArgs e)
    {
        string? unsavedKey = string.IsNullOrWhiteSpace(LlmApiKeyBox.Password) ? null : LlmApiKeyBox.Password;
        UiSafe.Run(() => ViewModel.TestLlmConnectionAsync(unsavedKey), "测试模型连通");
    }

    private void CopyPingUrl_Click(object sender, RoutedEventArgs e)
    {
        if (sender is Button { Tag: string ip } && !string.IsNullOrWhiteSpace(ip))
        {
            DiagViewModel.CopyPingUrl(ip);
        }
    }

    private void ClearEventLog_Click(object sender, RoutedEventArgs e)
    {
        if (sender is FrameworkElement anchor)
        {
            ConfirmFlyoutHelper.ShowDestructiveConfirm(
                anchor,
                title: "确认清空本地事件日志？",
                description: "清空后本地数据库中的通知与同步日志记录将无法恢复。",
                confirmText: "确认清空",
                onConfirmedAsync: () => DiagViewModel.ClearEventLogAsync());
        }
    }

    // =========================================================================
    // M4 Settings Handlers: Tag Manager, Extra Quiet Windows, Backup/Restore, Onboarding
    // =========================================================================

    private void OpenTagManager_Click(object sender, RoutedEventArgs e)
    {
        UiSafe.Run(async () =>
        {
            TodoRepository repo = App.Services.GetRequiredService<TodoRepository>();
            var dialog = new TagManagerDialog(repo);
            await _dialogService.ShowAsync(dialog, this);
        }, "打开标签管理");
    }

    private void AddExtraQuietWindow_Click(object sender, RoutedEventArgs e)
    {
        if (sender is not FrameworkElement anchor) return;

        var startPicker = new TimePicker
        {
            ClockIdentifier = "24HourClock",
            Time = new TimeSpan(12, 30, 0),
            HorizontalAlignment = HorizontalAlignment.Left
        };
        var endPicker = new TimePicker
        {
            ClockIdentifier = "24HourClock",
            Time = new TimeSpan(14, 0, 0),
            HorizontalAlignment = HorizontalAlignment.Left
        };

        var flyout = new Flyout();
        var panel = new StackPanel { Spacing = 10, Width = 280 };
        panel.Children.Add(new TextBlock
        {
            Text = "添加额外静默时段",
            Style = Application.Current.Resources["ItemTitleStyle"] as Style
        });
        panel.Children.Add(new TextBlock
        {
            Text = "开始时间",
            Style = Application.Current.Resources["CaptionTextStyle"] as Style
        });
        panel.Children.Add(startPicker);
        panel.Children.Add(new TextBlock
        {
            Text = "结束时间",
            Style = Application.Current.Resources["CaptionTextStyle"] as Style
        });
        panel.Children.Add(endPicker);

        var addBtn = new Button
        {
            Content = "添加该时段",
            Style = Application.Current.Resources["IosPrimaryButtonStyle"] as Style,
            HorizontalAlignment = HorizontalAlignment.Right
        };
        addBtn.Click += (_, _) =>
        {
            int startMin = startPicker.Time.Hours * 60 + startPicker.Time.Minutes;
            int endMin = endPicker.Time.Hours * 60 + endPicker.Time.Minutes;
            flyout.Hide();
            ViewModel.AddExtraQuietWindow(startMin, endMin);
        };
        panel.Children.Add(addBtn);

        flyout.Content = panel;
        flyout.ShowAt(anchor);
    }

    private void RemoveExtraQuietWindow_Click(object sender, RoutedEventArgs e)
    {
        if (sender is Button { Tag: int idx })
        {
            ViewModel.RemoveExtraQuietWindow(idx);
        }
    }

    private void ExportJsonBackup_Click(object sender, RoutedEventArgs e)
    {
        IntPtr hwnd = App.MainWindowInstance?.WindowHandle ?? IntPtr.Zero;
        string defaultName = $"todo-assistant-backup-{DateTime.Now:yyyyMMdd}.json";
        string? targetPath = NativeFileDialogHelper.ShowSaveFileDialog(
            hwnd,
            "导出 JSON 全量备份（与 Android 互通）",
            defaultName,
            "JSON 备份文件 (*.json)\0*.json\0所有文件 (*.*)\0*.*\0\0",
            "json");

        if (string.IsNullOrWhiteSpace(targetPath)) return;

        UiSafe.Run(async () =>
        {
            BackupAndSnapshotService backup = App.Services.GetRequiredService<BackupAndSnapshotService>();
            await backup.ExportJsonBackupAsync(targetPath);
            MainWindow.ShowGlobalBanner($"已导出 JSON 备份至：{Path.GetFileName(targetPath)}", severity: InfoBarSeverity.Success);
        }, "导出 JSON 备份");
    }

    private void ImportJsonBackup_Click(object sender, RoutedEventArgs e)
    {
        IntPtr hwnd = App.MainWindowInstance?.WindowHandle ?? IntPtr.Zero;
        string? sourcePath = NativeFileDialogHelper.ShowOpenFileDialog(
            hwnd,
            "选择要导入的 JSON 备份文件（支持 Android / Windows 备份）",
            "JSON 备份文件 (*.json)\0*.json\0所有文件 (*.*)\0*.*\0\0");

        if (string.IsNullOrWhiteSpace(sourcePath)) return;

        UiSafe.Run(async () =>
        {
            BackupAndSnapshotService backup = App.Services.GetRequiredService<BackupAndSnapshotService>();
            (int applied, long exportedAtMs) = await backup.ImportJsonBackupAsync(sourcePath);
            string whenText = exportedAtMs > 0
                ? $"（备份时间：{RelativeTimeFormatter.FormatRelativeDateTime(exportedAtMs)}）"
                : string.Empty;
            MainWindow.ShowGlobalBanner(
                $"已合并导入 {applied} 条记录{whenText}。",
                severity: InfoBarSeverity.Success);
        }, "导入 JSON 备份");
    }

    private void ExportTasksCsv_Click(object sender, RoutedEventArgs e)
    {
        IntPtr hwnd = App.MainWindowInstance?.WindowHandle ?? IntPtr.Zero;
        string defaultName = $"todo-assistant-tasks-{DateTime.Now:yyyyMMdd}.csv";
        string? targetPath = NativeFileDialogHelper.ShowSaveFileDialog(
            hwnd,
            "导出任务列表（CSV）",
            defaultName,
            "CSV 表格文件 (*.csv)\0*.csv\0所有文件 (*.*)\0*.*\0\0",
            "csv");

        if (string.IsNullOrWhiteSpace(targetPath)) return;

        UiSafe.Run(async () =>
        {
            BackupAndSnapshotService backup = App.Services.GetRequiredService<BackupAndSnapshotService>();
            await backup.ExportCsvAsync(targetPath);
            MainWindow.ShowGlobalBanner($"已导出 CSV 任务表格至：{Path.GetFileName(targetPath)}", severity: InfoBarSeverity.Success);
        }, "导出 CSV 表格");
    }

    private void ExportCalendarIcs_Click(object sender, RoutedEventArgs e)
    {
        IntPtr hwnd = App.MainWindowInstance?.WindowHandle ?? IntPtr.Zero;
        string defaultName = $"todo-assistant-calendar-{DateTime.Now:yyyyMMdd}.ics";
        string? targetPath = NativeFileDialogHelper.ShowSaveFileDialog(
            hwnd,
            "导出日历日程（ICS，未来 60 天）",
            defaultName,
            "iCalendar 日历文件 (*.ics)\0*.ics\0所有文件 (*.*)\0*.*\0\0",
            "ics");

        if (string.IsNullOrWhiteSpace(targetPath)) return;

        UiSafe.Run(async () =>
        {
            BackupAndSnapshotService backup = App.Services.GetRequiredService<BackupAndSnapshotService>();
            await backup.ExportIcsAsync(targetPath, daysAhead: 60);
            MainWindow.ShowGlobalBanner($"已导出未来 60 天 ICS 日历至：{Path.GetFileName(targetPath)}", severity: InfoBarSeverity.Success);
        }, "导出 ICS 日历");
    }

    private void ManageSnapshots_Click(object sender, RoutedEventArgs e)
    {
        UiSafe.Run(async () =>
        {
            BackupAndSnapshotService backup = App.Services.GetRequiredService<BackupAndSnapshotService>();
            IReadOnlyList<DatabaseSnapshotInfo> snapshots = backup.ListSnapshots();
            if (snapshots.Count == 0)
            {
                MainWindow.ShowGlobalBanner("当前暂无可用的数据库快照，可先点击「立即创建快照」。");
                return;
            }

            var panel = new StackPanel { Spacing = 10, Width = 440 };
            panel.Children.Add(new TextBlock
            {
                Text = "选择要恢复的历史数据库快照。恢复前会自动将当前数据库备份为 .pre-restore 文件并重启应用。",
                Style = Application.Current.Resources["BodySecondaryStyle"] as Style,
                TextWrapping = TextWrapping.Wrap
            });

            var warningBorder = new Border
            {
                Background = ThemeResourceLookup.GetBrush(this, "WarningSoftBgBrush"),
                CornerRadius = new CornerRadius(8),
                Padding = new Thickness(10, 8, 10, 8),
                Child = new TextBlock
                {
                    Text = "同步提示：由于双向同步采用最新写入优先（LWW），恢复旧快照后，手机端时间更新的数据会在下次连接同步时覆盖本地对应记录。",
                    Style = Application.Current.Resources["CaptionTextStyle"] as Style,
                    Foreground = ThemeResourceLookup.GetBrush(this, "WarningSoftFgBrush"),
                    TextWrapping = TextWrapping.Wrap
                }
            };
            panel.Children.Add(warningBorder);

            var list = new ListView
            {
                MaxHeight = 220,
                SelectionMode = ListViewSelectionMode.Single
            };
            foreach (DatabaseSnapshotInfo snap in snapshots)
            {
                string timeText = RelativeTimeFormatter.FormatRelativeDateTime(snap.CreatedUtc.ToUnixTimeMilliseconds());
                list.Items.Add(new ListViewItem
                {
                    Tag = snap,
                    Content = $"{snap.FileName}  ·  {timeText}  ·  {BackupAndSnapshotService.FormatFileSize(snap.SizeBytes)}"
                });
            }

            list.SelectedIndex = 0;
            panel.Children.Add(list);

            var dialog = new ContentDialog
            {
                Title = "查看与恢复数据库快照",
                Content = panel,
                PrimaryButtonText = "恢复选中快照并重启",
                CloseButtonText = "取消",
                DefaultButton = ContentDialogButton.Close
            };

            ContentDialogResult? res = await _dialogService.ShowAsync(dialog, this);
            if (res == ContentDialogResult.Primary &&
                list.SelectedItem is ListViewItem { Tag: DatabaseSnapshotInfo chosen })
            {
                await App.RestoreDatabaseSnapshotAndRestartAsync(chosen.FilePath);
            }
        }, "管理数据库快照");
    }

    private void OpenOnboarding_Click(object sender, RoutedEventArgs e)
    {
        if (App.MainWindowInstance is not null)
        {
            UiSafe.Run(() => App.MainWindowInstance.ShowOnboardingDialogAsync(), "打开使用引导");
        }
    }
}
