using System.Diagnostics;
using Microsoft.UI;
using Microsoft.UI.Text;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Automation;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Media;
using TodoAssistant.App.Controls;
using TodoAssistant.App.Services;
using TodoAssistant.Core.Ai;
using TodoAssistant.Core.Data;
using TodoAssistant.Core.Diagnostics;
using TodoAssistant.Core.Models;
using TodoAssistant.Core.Recurrence;
using TodoAssistant.Core.Settings;
using TodoAssistant.Core.Sync;
using TodoAssistant.Presentation;
using Windows.UI.Notifications;

namespace TodoAssistant.App.Views;

/// <summary>
/// F-11 / F-22: 4-step first-launch onboarding &amp; notification reachability wizard.
/// Can be skipped at any step and re-opened anytime from Settings › 关于.
/// </summary>
public sealed class OnboardingDialog : ContentDialog
{
    private const int TotalSteps = 4;

    private static readonly (string Title, int Minutes, bool DefaultChecked)[] StarterTimers =
    [
        ("番茄专注", 25, true),
        ("午间小憩", 15, true),
        ("泡茶", 5, true),
        ("拉伸放松", 10, false)
    ];

    private readonly TodoRepository _repository;
    private readonly AppSettings _settings;
    private readonly SettingsStore _settingsStore;
    private readonly NotificationService _notificationService;
    private readonly AutostartService _autostartService;
    private readonly FirewallService _firewallService;
    private readonly PairingSessionManager _pairingManager;
    private readonly LanSyncServerService _lanServer;
    private readonly AiAssistantService _aiService;
    private readonly DiagnosticsState _diagnostics;

    private readonly ProgressBar _stepProgress;
    private readonly TextBlock _stepLabel;
    private readonly ContentPresenter _stepHost;

    // Step 2 live controls
    private SemanticBadge? _toastBadge;
    private TextBlock? _toastDetailText;
    private SemanticBadge? _autostartBadge;
    private TextBlock? _autostartDetailText;
    private ToggleSwitch? _autostartToggle;
    private Button? _openStartupSettingsBtn;
    private TextBlock? _testToastResultText;
    private bool _suppressAutostartToggle;

    // Step 3 live controls
    private SemanticBadge? _firewallBadge;
    private TextBlock? _firewallDetailText;
    private Image? _qrImage;
    private TextBlock? _qrHostText;

    // Step 4 controls
    private ToggleSwitch? _offlineAiToggle;
    private PasswordBox? _apiKeyBox;
    private readonly List<(string Title, int Minutes, CheckBox Box)> _starterBoxes = [];

    private int _currentStep = 1;
    private bool _completedOrSkipped;

    public bool CreatedStarterTemplates { get; private set; }

    public OnboardingDialog(
        TodoRepository repository,
        AppSettings settings,
        SettingsStore settingsStore,
        NotificationService notificationService,
        AutostartService autostartService,
        FirewallService firewallService,
        PairingSessionManager pairingManager,
        LanSyncServerService lanServer,
        AiAssistantService aiService,
        DiagnosticsState diagnostics)
    {
        _repository = repository;
        _settings = settings;
        _settingsStore = settingsStore;
        _notificationService = notificationService;
        _autostartService = autostartService;
        _firewallService = firewallService;
        _pairingManager = pairingManager;
        _lanServer = lanServer;
        _aiService = aiService;
        _diagnostics = diagnostics;

        Title = "欢迎使用待办助手";
        PrimaryButtonText = "下一步";
        SecondaryButtonText = string.Empty;
        CloseButtonText = "跳过引导";
        DefaultButton = ContentDialogButton.Primary;

        _stepLabel = new TextBlock
        {
            Style = Application.Current.Resources["CaptionTextStyle"] as Style
        };
        _stepProgress = new ProgressBar
        {
            Minimum = 0,
            Maximum = TotalSteps,
            Value = 1,
            Height = 4,
            CornerRadius = new CornerRadius(2)
        };
        _stepHost = new ContentPresenter
        {
            MinHeight = 310
        };

        var root = new StackPanel
        {
            Width = 500,
            Spacing = 14
        };
        root.Children.Add(_stepLabel);
        root.Children.Add(_stepProgress);
        root.Children.Add(new ScrollViewer
        {
            MaxHeight = 420,
            VerticalScrollBarVisibility = ScrollBarVisibility.Auto,
            HorizontalScrollMode = ScrollMode.Disabled,
            Content = _stepHost
        });

        Content = root;

        PrimaryButtonClick += OnPrimaryButtonClick;
        SecondaryButtonClick += OnSecondaryButtonClick;
        CloseButtonClick += OnCloseButtonClick;

        RenderStep(1);
    }

    private void OnSecondaryButtonClick(ContentDialog sender, ContentDialogButtonClickEventArgs args)
    {
        args.Cancel = true;
        if (_currentStep > 1)
        {
            RenderStep(_currentStep - 1);
        }
    }

    private async void OnPrimaryButtonClick(ContentDialog sender, ContentDialogButtonClickEventArgs args)
    {
        if (_currentStep < TotalSteps)
        {
            args.Cancel = true;
            RenderStep(_currentStep + 1);
            return;
        }

        // Step 4 Finish
        ContentDialogButtonClickDeferral deferral = args.GetDeferral();
        try
        {
            await ApplyStep4ChoicesAsync();
            MarkOnboardingCompleted();
        }
        catch (Exception ex)
        {
            App.WriteCrashLog("OnboardingFinish", ex);
        }
        finally
        {
            deferral.Complete();
        }
    }

    private void OnCloseButtonClick(ContentDialog sender, ContentDialogButtonClickEventArgs args)
    {
        MarkOnboardingCompleted();
    }

    private void MarkOnboardingCompleted()
    {
        if (_completedOrSkipped) return;
        _completedOrSkipped = true;
        if (!_settings.HasCompletedOnboarding)
        {
            _settings.HasCompletedOnboarding = true;
            if (!Program.IsIsolatedDataDir)
            {
                try { _settingsStore.Save(_settings); } catch { }
            }
        }
    }

    private void RenderStep(int step)
    {
        _currentStep = Math.Clamp(step, 1, TotalSteps);
        _stepProgress.Value = _currentStep;
        _stepLabel.Text = $"步骤 {_currentStep} / {TotalSteps}";
        SecondaryButtonText = _currentStep > 1 ? "上一步" : string.Empty;
        PrimaryButtonText = _currentStep < TotalSteps ? "下一步" : "开始使用";

        switch (_currentStep)
        {
            case 1:
                Title = "欢迎使用待办助手";
                _stepHost.Content = BuildStep1Welcome();
                break;
            case 2:
                Title = "确保提醒准时送达";
                _stepHost.Content = BuildStep2Reachability();
                RefreshReachabilityStatus();
                break;
            case 3:
                Title = "连接手机双向同步（可选）";
                _stepHost.Content = BuildStep3PairPhone();
                RefreshFirewallAndQr();
                break;
            case 4:
                Title = "智能助手与常用计时（可选）";
                _stepHost.Content = BuildStep4AiAndTimers();
                break;
        }
    }

    // =========================================================================
    // Step 1: Welcome & Shortcuts
    // =========================================================================

    private UIElement BuildStep1Welcome()
    {
        var panel = new StackPanel { Spacing = 14 };
        panel.Children.Add(new TextBlock
        {
            Text = "本地优先、跨端局域网同步、原生强提醒引擎，帮你把每一件重要的小事都按时落地。",
            Style = Application.Current.Resources["BodySecondaryStyle"] as Style,
            TextWrapping = TextWrapping.Wrap
        });

        panel.Children.Add(BuildFeatureCard("\uEA8F", "分强度提醒与催办", "支持「仅通知 / 需确认 / 强提醒」三档强度，错过休眠后自动汇总补发。"));
        panel.Children.Add(BuildFeatureCard("\uE895", "纯局域网手机同步", "数据完全留在你的电脑与手机本地，扫码配对后自动双向增量同步。"));
        panel.Children.Add(BuildFeatureCard("\uE99A", "中文速记与悬浮计时", "输入“明天下午3点交报告”或“25分钟番茄专注”即可实时解析，并支持置顶小窗倒计时。"));

        var shortcutHeader = new TextBlock
        {
            Text = "常用快捷键",
            Style = Application.Current.Resources["SectionTitleStyle"] as Style,
            Margin = new Thickness(0, 4, 0, 0)
        };
        panel.Children.Add(shortcutHeader);

        var wrap = new FlowWrapPanel { HorizontalSpacing = 8, VerticalSpacing = 6 };
        (string Key, string Desc)[] keys =
        [
            ("Ctrl+K", "速记浮窗"),
            ("Ctrl+N", "新建待办"),
            ("Ctrl+F", "全局搜索"),
            ("Ctrl+Z", "撤销操作"),
            ("Alt+Shift+Space", "全局呼出")
        ];
        foreach (var (k, d) in keys)
        {
            var chip = new Border
            {
                Background = ThemeResourceLookup.GetBrush(this, "CardSurfaceBrush"),
                BorderBrush = ThemeResourceLookup.GetBrush(this, "CardBorderBrush"),
                BorderThickness = new Thickness(1),
                CornerRadius = new CornerRadius(8),
                Padding = new Thickness(8, 4, 8, 4),
                Child = new StackPanel
                {
                    Orientation = Orientation.Horizontal,
                    Spacing = 6,
                    Children =
                    {
                        new TextBlock { Text = k, Style = Application.Current.Resources["MonoTextStyle"] as Style },
                        new TextBlock { Text = d, Style = Application.Current.Resources["CaptionTextStyle"] as Style }
                    }
                }
            };
            wrap.Children.Add(chip);
        }

        panel.Children.Add(wrap);
        return panel;
    }

    private Border BuildFeatureCard(string glyph, string title, string desc)
    {
        var g = new Grid { ColumnSpacing = 12 };
        g.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });
        g.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });

        var iconBorder = new Border
        {
            Width = 34,
            Height = 34,
            CornerRadius = new CornerRadius(9),
            Background = ThemeResourceLookup.GetBrush(this, "AccentSoftBgBrush"),
            VerticalAlignment = VerticalAlignment.Top,
            Child = new FontIcon
            {
                Glyph = glyph,
                FontSize = 15,
                Foreground = ThemeResourceLookup.GetBrush(this, "AccentSoftFgBrush"),
                HorizontalAlignment = HorizontalAlignment.Center,
                VerticalAlignment = VerticalAlignment.Center
            }
        };
        Grid.SetColumn(iconBorder, 0);

        var textStack = new StackPanel { Spacing = 2 };
        textStack.Children.Add(new TextBlock { Text = title, Style = Application.Current.Resources["ItemTitleStyle"] as Style });
        textStack.Children.Add(new TextBlock
        {
            Text = desc,
            Style = Application.Current.Resources["CaptionTextStyle"] as Style,
            TextWrapping = TextWrapping.Wrap
        });
        Grid.SetColumn(textStack, 1);

        g.Children.Add(iconBorder);
        g.Children.Add(textStack);

        return new Border
        {
            Background = ThemeResourceLookup.GetBrush(this, "CardSurfaceBrush"),
            BorderBrush = ThemeResourceLookup.GetBrush(this, "CardBorderBrush"),
            BorderThickness = new Thickness(1),
            CornerRadius = new CornerRadius(10),
            Padding = new Thickness(12, 10, 12, 10),
            Child = g
        };
    }

    // =========================================================================
    // Step 2: Notification & Autostart Reachability (F-22)
    // =========================================================================

    private UIElement BuildStep2Reachability()
    {
        var panel = new StackPanel { Spacing = 12 };

        // 1) System Toast status card
        _toastBadge = new SemanticBadge { Text = "检测中", Tone = "Neutral" };
        _toastDetailText = new TextBlock
        {
            Style = Application.Current.Resources["CaptionTextStyle"] as Style,
            TextWrapping = TextWrapping.Wrap
        };
        var openNotifBtn = new Button
        {
            Content = "打开系统通知设置",
            Style = Application.Current.Resources["IosChipButtonStyle"] as Style
        };
        AutomationProperties.SetName(openNotifBtn, "打开 Windows 系统通知设置");
        openNotifBtn.Click += (_, _) => OpenWindowsSettings("ms-settings:notifications");

        var refreshBtn = new Button
        {
            Content = "刷新状态",
            Style = Application.Current.Resources["IosChipButtonStyle"] as Style
        };
        refreshBtn.Click += (_, _) => RefreshReachabilityStatus();

        var toastCard = BuildCheckCard(
            "Windows 通知权限",
            _toastBadge,
            _toastDetailText,
            new StackPanel { Orientation = Orientation.Horizontal, Spacing = 8, Children = { openNotifBtn, refreshBtn } });
        panel.Children.Add(toastCard);

        // 2) Autostart status card
        _autostartBadge = new SemanticBadge { Text = "检测中", Tone = "Neutral" };
        _autostartDetailText = new TextBlock
        {
            Style = Application.Current.Resources["CaptionTextStyle"] as Style,
            TextWrapping = TextWrapping.Wrap
        };
        _autostartToggle = new ToggleSwitch
        {
            OffContent = "未开启开机自启",
            OnContent = "已开启开机静默自启",
            MinWidth = 0
        };
        AutomationProperties.SetName(_autostartToggle, "开机静默自启动开关");
        _autostartToggle.Toggled += (_, _) =>
        {
            if (_suppressAutostartToggle) return;
            try
            {
                bool enable = _autostartToggle.IsOn;
                _autostartService.SetEnabled(enable);
                _settings.StartWithWindows = enable;
                if (!Program.IsIsolatedDataDir) _settingsStore.Save(_settings);
                RefreshReachabilityStatus();
            }
            catch (Exception ex)
            {
                UserFacingErrorInfo err = UserFacingError.From(ex, "更新开机自启动");
                _autostartDetailText.Text = err.FriendlyMessage;
                RefreshReachabilityStatus();
            }
        };

        _openStartupSettingsBtn = new Button
        {
            Content = "打开启动应用设置",
            Style = Application.Current.Resources["IosChipButtonStyle"] as Style,
            Visibility = Visibility.Collapsed
        };
        AutomationProperties.SetName(_openStartupSettingsBtn, "打开 Windows 启动应用设置");
        _openStartupSettingsBtn.Click += (_, _) => OpenWindowsSettings("ms-settings:startupapps");

        var autostartCard = BuildCheckCard(
            "开机静默常驻托盘",
            _autostartBadge,
            _autostartDetailText,
            new StackPanel { Orientation = Orientation.Horizontal, Spacing = 8, Children = { _autostartToggle, _openStartupSettingsBtn } });
        panel.Children.Add(autostartCard);

        // 3) Focus Assist / DND explanation
        var focusNote = new Border
        {
            Background = ThemeResourceLookup.GetBrush(this, "AccentSoftBgBrush"),
            BorderBrush = ThemeResourceLookup.GetBrush(this, "AccentSoftBorderBrush"),
            BorderThickness = new Thickness(1),
            CornerRadius = new CornerRadius(10),
            Padding = new Thickness(12, 10, 12, 10),
            Child = new TextBlock
            {
                Text = "提示：Windows「勿扰模式 / 专注助手」开启时会折叠普通通知。如需不错过重要提醒，可在系统通知设置中将「待办助手」加入优先通知列表。",
                Style = Application.Current.Resources["CaptionTextStyle"] as Style,
                Foreground = ThemeResourceLookup.GetBrush(this, "AccentSoftFgBrush"),
                TextWrapping = TextWrapping.Wrap
            }
        };
        panel.Children.Add(focusNote);

        // 4) Test toast button
        var testRow = new StackPanel { Orientation = Orientation.Horizontal, Spacing = 10 };
        var testBtn = new Button
        {
            Content = "发送一条测试提醒",
            Style = Application.Current.Resources["IosPrimaryButtonStyle"] as Style
        };
        AutomationProperties.SetName(testBtn, "发送测试提醒验证系统通知");
        _testToastResultText = new TextBlock
        {
            Style = Application.Current.Resources["CaptionTextStyle"] as Style,
            VerticalAlignment = VerticalAlignment.Center,
            TextWrapping = TextWrapping.Wrap
        };
        testBtn.Click += (_, _) => UiSafe.Run(async () =>
        {
            (bool ok, _, string msg) = await _notificationService.SendTestReminderAsync(
                "待办助手 · 引导测试提醒",
                "看到这条横幅，说明 Windows 通知通道已畅通。");
            _testToastResultText.Text = ok ? "已发送！请留意屏幕右下角系统通知。" : msg;
            RefreshReachabilityStatus();
        }, "发送测试提醒");
        testRow.Children.Add(testBtn);
        testRow.Children.Add(_testToastResultText);
        panel.Children.Add(testRow);

        return panel;
    }

    private Border BuildCheckCard(string title, SemanticBadge badge, TextBlock detail, UIElement actions)
    {
        var stack = new StackPanel { Spacing = 8 };
        var header = new Grid { ColumnSpacing = 8 };
        header.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });
        header.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });
        header.Children.Add(new TextBlock
        {
            Text = title,
            Style = Application.Current.Resources["ItemTitleStyle"] as Style,
            VerticalAlignment = VerticalAlignment.Center
        });
        Grid.SetColumn(badge, 1);
        header.Children.Add(badge);

        stack.Children.Add(header);
        stack.Children.Add(detail);
        stack.Children.Add(actions);

        return new Border
        {
            Background = ThemeResourceLookup.GetBrush(this, "CardSurfaceBrush"),
            BorderBrush = ThemeResourceLookup.GetBrush(this, "CardBorderBrush"),
            BorderThickness = new Thickness(1),
            CornerRadius = new CornerRadius(10),
            Padding = new Thickness(12, 10, 12, 10),
            Child = stack
        };
    }

    private void RefreshReachabilityStatus()
    {
        if (_toastBadge is not null && _toastDetailText is not null)
        {
            NotificationSetting? setting = _notificationService.CurrentNotificationSetting;
            bool ok = _notificationService.IsRegistered && setting == NotificationSetting.Enabled;
            _toastBadge.Text = ok ? "正常" : "需关注";
            _toastBadge.Tone = ok ? "Success" : "Warning";
            _toastDetailText.Text = ok
                ? "系统通知权限正常，应用可以在后台准时弹出提醒。"
                : $"当前状态：{_notificationService.CurrentNotificationSettingDescription}。请点击下方按钮前往系统设置开启。";
        }

        if (_autostartBadge is not null && _autostartDetailText is not null && _autostartToggle is not null && _openStartupSettingsBtn is not null)
        {
            AutostartState state = _autostartService.GetState();
            _suppressAutostartToggle = true;
            try
            {
                _autostartToggle.IsOn = state == AutostartState.Enabled;
            }
            finally
            {
                _suppressAutostartToggle = false;
            }

            switch (state)
            {
                case AutostartState.Enabled:
                    _autostartBadge.Text = "已开启";
                    _autostartBadge.Tone = "Success";
                    _autostartDetailText.Text = "登录后将在后台静默常驻托盘，自动接管全天提醒与局域网同步。";
                    _openStartupSettingsBtn.Visibility = Visibility.Collapsed;
                    break;
                case AutostartState.DisabledBySystem:
                    _autostartBadge.Text = "系统已禁用";
                    _autostartBadge.Tone = "Warning";
                    _autostartDetailText.Text = "开机自启已被任务管理器或 Windows 启动应用页面禁用，请在系统设置中重新启用。";
                    _openStartupSettingsBtn.Visibility = Visibility.Visible;
                    break;
                default:
                    _autostartBadge.Text = "未开启";
                    _autostartBadge.Tone = "Neutral";
                    _autostartDetailText.Text = "建议开启开机静默自启，避免重启电脑后漏掉提醒。";
                    _openStartupSettingsBtn.Visibility = Visibility.Collapsed;
                    break;
            }
        }
    }

    // =========================================================================
    // Step 3: Pair Phone (Optional)
    // =========================================================================

    private UIElement BuildStep3PairPhone()
    {
        var panel = new StackPanel { Spacing = 12 };
        panel.Children.Add(new TextBlock
        {
            Text = "如果你同时使用 Android 端「待办助手」，在同一局域网下扫码即可立即双向同步。也可稍后在「设置 → 同步与设备」中随时配置。",
            Style = Application.Current.Resources["BodySecondaryStyle"] as Style,
            TextWrapping = TextWrapping.Wrap
        });

        _firewallBadge = new SemanticBadge { Text = "检测中", Tone = "Neutral" };
        _firewallDetailText = new TextBlock
        {
            Style = Application.Current.Resources["CaptionTextStyle"] as Style,
            TextWrapping = TextWrapping.Wrap
        };
        var allowFwBtn = new Button
        {
            Content = "一键放行防火墙",
            Style = Application.Current.Resources["IosChipButtonStyle"] as Style
        };
        AutomationProperties.SetName(allowFwBtn, "一键放行局域网同步防火墙规则");
        allowFwBtn.Click += (_, _) => UiSafe.Run(async () =>
        {
            int tcpPort = _lanServer.BoundPort > 0 ? _lanServer.BoundPort : _settings.SyncPort;
            (_, _, string msg) = await _firewallService.RunAddFirewallRulesElevatedAsync(tcpPort, _settings.UdpDiscoveryPort, "Private");
            RefreshFirewallAndQr();
            if (_firewallDetailText is not null && !string.IsNullOrWhiteSpace(msg))
            {
                _firewallDetailText.Text = msg;
            }
        }, "放行防火墙");

        panel.Children.Add(BuildCheckCard("局域网防火墙放行", _firewallBadge, _firewallDetailText, allowFwBtn));

        _qrImage = new Image
        {
            Width = 176,
            Height = 176,
            Stretch = Stretch.Uniform
        };
        // Pure white quiet-zone frame required by optical QR scanners in both light & dark themes.
        var qrFrame = new Border
        {
            Background = new SolidColorBrush(ColorHelper.FromArgb(255, 255, 255, 255)),
            CornerRadius = new CornerRadius(12),
            Padding = new Thickness(10),
            HorizontalAlignment = HorizontalAlignment.Center,
            Child = _qrImage
        };

        _qrHostText = new TextBlock
        {
            Style = Application.Current.Resources["MonoTextStyle"] as Style,
            HorizontalAlignment = HorizontalAlignment.Center,
            TextWrapping = TextWrapping.Wrap
        };

        var refreshQrBtn = new Button
        {
            Content = "刷新配对码",
            Style = Application.Current.Resources["IosChipButtonStyle"] as Style,
            HorizontalAlignment = HorizontalAlignment.Center
        };
        refreshQrBtn.Click += (_, _) => RefreshQrSession();

        panel.Children.Add(qrFrame);
        panel.Children.Add(_qrHostText);
        panel.Children.Add(refreshQrBtn);

        return panel;
    }

    private void RefreshFirewallAndQr()
    {
        int tcpPort = _lanServer.BoundPort > 0 ? _lanServer.BoundPort : _settings.SyncPort;
        FirewallStatusSnapshot fw = _firewallService.CheckStatus(
            expectedTcpPort: tcpPort,
            expectedUdpPort: _settings.UdpDiscoveryPort,
            usedFallbackPort: _lanServer.UsedFallbackPort,
            preferredPort: _lanServer.PreferredPort);

        if (_firewallBadge is not null && _firewallDetailText is not null)
        {
            bool ok = fw.TcpRuleExists && fw.UdpRuleExists;
            _firewallBadge.Text = ok ? "已放行" : "待配置";
            _firewallBadge.Tone = ok ? "Success" : "Warning";
            _firewallDetailText.Text = fw.SummaryText;
        }

        RefreshQrSession();
    }

    private void RefreshQrSession()
    {
        if (_qrImage is null || _qrHostText is null) return;
        _diagnostics.RefreshLanAddresses();
        List<string> hosts = NetworkInfoHelper.GetActiveIpv4Addresses().Select(a => a.IpAddress).ToList();
        if (hosts.Count == 0) hosts.Add("127.0.0.1");
        int port = _lanServer.BoundPort > 0 ? _lanServer.BoundPort : _settings.SyncPort;
        PairingSession session = _pairingManager.CreateSession(_settings.DeviceId, _settings.DeviceName, hosts, port);
        _qrImage.Source = QrCodeBitmapHelper.RenderQrBitmap(session.Uri, targetSizePx: 200);
        _qrHostText.Text = $"局域网地址：{string.Join(", ", session.Hosts)} · 端口 {session.Port}";
    }

    // =========================================================================
    // Step 4: AI Mode & Starter Timer Templates (Optional)
    // =========================================================================

    private UIElement BuildStep4AiAndTimers()
    {
        var panel = new StackPanel { Spacing = 14 };

        // AI section
        var aiCardStack = new StackPanel { Spacing = 8 };
        aiCardStack.Children.Add(new TextBlock
        {
            Text = "自然语言解析",
            Style = Application.Current.Resources["ItemTitleStyle"] as Style
        });
        aiCardStack.Children.Add(new TextBlock
        {
            Text = "内置离线中文规则无需任何 Key 即可使用；如需复杂批量指令解析，也可在此填入 DeepSeek API Key（本机加密保存，绝不参与同步）。",
            Style = Application.Current.Resources["CaptionTextStyle"] as Style,
            TextWrapping = TextWrapping.Wrap
        });

        _offlineAiToggle = new ToggleSwitch
        {
            IsOn = _settings.PreferOfflineAiParser,
            OffContent = "允许云端模型（未配置 Key 时自动回退离线）",
            OnContent = "仅使用本地离线解析",
            MinWidth = 0
        };
        AutomationProperties.SetName(_offlineAiToggle, "仅使用离线解析开关");

        _apiKeyBox = new PasswordBox
        {
            PlaceholderText = _aiService.HasLlmApiKey
                ? "已配置模型 API Key（留空保持不变）"
                : "可选：粘贴 DeepSeek / OpenAI 兼容 API Key",
            CornerRadius = new CornerRadius(8),
            IsEnabled = !_offlineAiToggle.IsOn
        };
        AutomationProperties.SetName(_apiKeyBox, "模型 API Key 输入框");
        _offlineAiToggle.Toggled += (_, _) => _apiKeyBox.IsEnabled = !_offlineAiToggle.IsOn;

        aiCardStack.Children.Add(_offlineAiToggle);
        aiCardStack.Children.Add(_apiKeyBox);

        panel.Children.Add(new Border
        {
            Background = ThemeResourceLookup.GetBrush(this, "CardSurfaceBrush"),
            BorderBrush = ThemeResourceLookup.GetBrush(this, "CardBorderBrush"),
            BorderThickness = new Thickness(1),
            CornerRadius = new CornerRadius(10),
            Padding = new Thickness(12, 10, 12, 10),
            Child = aiCardStack
        });

        // Starter timer templates section
        var timerCardStack = new StackPanel { Spacing = 8 };
        timerCardStack.Children.Add(new TextBlock
        {
            Text = "推荐常用计时模板",
            Style = Application.Current.Resources["ItemTitleStyle"] as Style
        });
        timerCardStack.Children.Add(new TextBlock
        {
            Text = "勾选后将自动创建到「计时」页，随时一键启动或弹出悬浮小窗：",
            Style = Application.Current.Resources["CaptionTextStyle"] as Style,
            TextWrapping = TextWrapping.Wrap
        });

        _starterBoxes.Clear();
        var timerWrap = new FlowWrapPanel { HorizontalSpacing = 12, VerticalSpacing = 4 };
        foreach (var (title, mins, defChecked) in StarterTimers)
        {
            string emoji = TimerEmojiGuesser.Guess(title);
            var cb = new CheckBox
            {
                Content = $"{emoji} {title}（{mins} 分钟）",
                IsChecked = defChecked,
                MinWidth = 0
            };
            _starterBoxes.Add((title, mins, cb));
            timerWrap.Children.Add(cb);
        }

        timerCardStack.Children.Add(timerWrap);

        panel.Children.Add(new Border
        {
            Background = ThemeResourceLookup.GetBrush(this, "CardSurfaceBrush"),
            BorderBrush = ThemeResourceLookup.GetBrush(this, "CardBorderBrush"),
            BorderThickness = new Thickness(1),
            CornerRadius = new CornerRadius(10),
            Padding = new Thickness(12, 10, 12, 10),
            Child = timerCardStack
        });

        return panel;
    }

    private async Task ApplyStep4ChoicesAsync()
    {
        if (_offlineAiToggle is not null)
        {
            _settings.PreferOfflineAiParser = _offlineAiToggle.IsOn;
            if (!Program.IsIsolatedDataDir)
            {
                try { _settingsStore.Save(_settings); } catch { }
            }

            _aiService.NotifyConfigChanged();
        }

        string enteredKey = _apiKeyBox?.Password?.Trim() ?? string.Empty;
        if (!string.IsNullOrEmpty(enteredKey))
        {
            try
            {
                _aiService.SaveLlmApiKey(enteredKey);
            }
            catch
            {
                // Ignore key save error; user can configure later in Settings.
            }
        }

        List<(string Title, int Minutes)> selected = _starterBoxes
            .Where(x => x.Box.IsChecked == true)
            .Select(x => (x.Title, x.Minutes))
            .ToList();

        if (selected.Count > 0)
        {
            IReadOnlyList<TaskWithTags> existing = await _repository.GetTimerTemplatesAsync();
            HashSet<string> existingTitles = existing
                .Select(t => t.Task.Title.Trim())
                .ToHashSet(StringComparer.OrdinalIgnoreCase);

            string tz = TimeZoneHelper.GetDefaultIanaTimeZoneId();
            AckMode timerAck = EnumWireExtensions.ParseAckMode(_settings.TimerDefaultAckMode);
            string nagJson = new NagPolicy(_settings.DefaultNagIntervalMinutes, _settings.DefaultNagMaxCount, 120).ToJson();
            CalendarMode calMode = EnumWireExtensions.ParseCalendarMode(_settings.DefaultCalendarMode);

            int created = 0;
            foreach (var (title, mins) in selected)
            {
                if (existingTitles.Contains(title)) continue;
                var task = new TaskItem
                {
                    Title = title,
                    TriggerType = TriggerType.Timer,
                    TimerMinutes = mins,
                    Timezone = tz,
                    AckMode = timerAck,
                    NagPolicyJson = nagJson,
                    CalendarMode = calMode
                };
                await _repository.CreateTaskAsync(task);
                created++;
            }

            CreatedStarterTemplates = created > 0;
        }
    }

    private static void OpenWindowsSettings(string uri)
    {
        try
        {
            Process.Start(new ProcessStartInfo(uri) { UseShellExecute = true });
        }
        catch
        {
            // Non-fatal.
        }
    }
}
