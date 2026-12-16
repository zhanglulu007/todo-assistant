using Microsoft.UI;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Automation;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Markup;
using Microsoft.UI.Xaml.Media;

namespace TodoAssistant.App.Controls;

/// <summary>
/// U-06 / U-15 / V12: iOS Reminders-inspired circular task completion button with:
/// - Hover preview, Pressed scale/tint, and Disabled states;
/// - 600ms locked filled check state upon click (immune to PointerExited flicker);
/// - High-contrast safe foreground (TextOnAccentFillColorPrimaryBrush instead of hardcoded White);
/// - Hand cursor &amp; accessible AutomationProperties.Name.
/// </summary>
public sealed class CircleCheckButton : Button
{
    private static readonly ControlTemplate ChromelessTemplate = (ControlTemplate)XamlReader.Load(
        """
        <ControlTemplate xmlns="http://schemas.microsoft.com/winfx/2006/xaml/presentation" TargetType="Button">
            <Grid Background="Transparent" HorizontalAlignment="Stretch" VerticalAlignment="Stretch">
                <ContentPresenter HorizontalAlignment="Center" VerticalAlignment="Center" />
            </Grid>
        </ControlTemplate>
        """);

    public static readonly DependencyProperty ToneProperty =
        DependencyProperty.Register(
            nameof(Tone),
            typeof(string),
            typeof(CircleCheckButton),
            new PropertyMetadata("Accent", OnToneChanged));

    public static readonly DependencyProperty TaskTitleProperty =
        DependencyProperty.Register(
            nameof(TaskTitle),
            typeof(string),
            typeof(CircleCheckButton),
            new PropertyMetadata(string.Empty, OnTaskTitleChanged));

    private readonly Border _ring;
    private readonly FontIcon _checkIcon;
    private readonly DispatcherTimer _checkedLockTimer;
    private bool _isHovered;
    private bool _isPressed;
    private bool _isCheckedLocked;

    public string Tone
    {
        get => (string)GetValue(ToneProperty);
        set => SetValue(ToneProperty, value);
    }

    public string TaskTitle
    {
        get => (string)GetValue(TaskTitleProperty);
        set => SetValue(TaskTitleProperty, value);
    }

    public CircleCheckButton()
    {
        Template = ChromelessTemplate;
        Width = 34;
        Height = 34;
        MinWidth = 34;
        MinHeight = 34;
        Padding = new Thickness(0);
        Background = new SolidColorBrush(Colors.Transparent);
        BorderThickness = new Thickness(0);
        HorizontalContentAlignment = HorizontalAlignment.Center;
        VerticalContentAlignment = VerticalAlignment.Center;
        UseSystemFocusVisuals = true;
        AutomationProperties.SetName(this, "标记完成");
        ThemeResourceLookup.SetHandCursor(this);

        _checkIcon = new FontIcon
        {
            Glyph = "\uE73E",
            FontSize = 11,
            Opacity = 0,
            HorizontalAlignment = HorizontalAlignment.Center,
            VerticalAlignment = VerticalAlignment.Center
        };

        _ring = new Border
        {
            Width = 22,
            Height = 22,
            CornerRadius = new CornerRadius(11),
            BorderThickness = new Thickness(2),
            Child = _checkIcon,
            HorizontalAlignment = HorizontalAlignment.Center,
            VerticalAlignment = VerticalAlignment.Center
        };

        Content = _ring;

        _checkedLockTimer = new DispatcherTimer { Interval = TimeSpan.FromMilliseconds(600) };
        _checkedLockTimer.Tick += (_, _) =>
        {
            _checkedLockTimer.Stop();
            _isCheckedLocked = false;
            ApplyVisuals();
        };

        Loaded += (_, _) => ApplyVisuals();
        ActualThemeChanged += (_, _) => ApplyVisuals();
        IsEnabledChanged += (_, _) => ApplyVisuals();
        PointerEntered += (_, _) =>
        {
            _isHovered = true;
            ApplyVisuals();
        };
        PointerExited += (_, _) =>
        {
            _isHovered = false;
            _isPressed = false;
            ApplyVisuals();
        };
        PointerPressed += (_, _) =>
        {
            _isPressed = true;
            ApplyVisuals();
        };
        PointerReleased += (_, _) =>
        {
            _isPressed = false;
            ApplyVisuals();
        };
        Click += (_, _) =>
        {
            _isCheckedLocked = true;
            _checkedLockTimer.Stop();
            _checkedLockTimer.Start();
            ApplyVisuals();
            MotionHelper.AnimateCheckBounce(_ring);
        };
    }

    private static void OnToneChanged(DependencyObject d, DependencyPropertyChangedEventArgs e)
    {
        if (d is CircleCheckButton btn)
        {
            btn.ApplyVisuals();
        }
    }

    private static void OnTaskTitleChanged(DependencyObject d, DependencyPropertyChangedEventArgs e)
    {
        if (d is CircleCheckButton btn)
        {
            string title = e.NewValue as string ?? string.Empty;
            AutomationProperties.SetName(btn, string.IsNullOrWhiteSpace(title) ? "标记完成" : $"完成「{title}」");
        }
    }

    private string ResolvePrimaryKey() => (Tone?.Trim().ToLowerInvariant()) switch
    {
        "danger" => "DangerPrimaryBrush",
        "warning" => "WarningPrimaryBrush",
        "success" => "SuccessPrimaryBrush",
        "ai" => "AiAccentBrush",
        "neutral" => "TextTertiaryBrush",
        _ => "AccentPrimaryBrush"
    };

    private string ResolveSoftKey() => (Tone?.Trim().ToLowerInvariant()) switch
    {
        "danger" => "DangerSoftBgBrush",
        "warning" => "WarningSoftBgBrush",
        "success" => "SuccessSoftBgBrush",
        "ai" => "AiSoftBgBrush",
        "neutral" => "InputFillBrush",
        _ => "AccentSoftBgBrush"
    };

    private void ApplyVisuals()
    {
        Brush primary = ThemeResourceLookup.GetBrush(this, ResolvePrimaryKey());
        _ring.Opacity = IsEnabled ? 1.0 : 0.4;
        _ring.BorderBrush = primary;

        if (_isCheckedLocked)
        {
            _ring.Background = primary;
            _checkIcon.Foreground = ThemeResourceLookup.GetBrush(this, "TextOnAccentFillColorPrimaryBrush");
            _checkIcon.Opacity = 1;
        }
        else if (_isPressed && IsEnabled)
        {
            _ring.Background = primary;
            _checkIcon.Foreground = ThemeResourceLookup.GetBrush(this, "TextOnAccentFillColorPrimaryBrush");
            _checkIcon.Opacity = 0.9;
        }
        else if (_isHovered && IsEnabled)
        {
            _ring.Background = ThemeResourceLookup.GetBrush(this, ResolveSoftKey());
            _checkIcon.Foreground = primary;
            _checkIcon.Opacity = 0.85;
        }
        else
        {
            _ring.Background = new SolidColorBrush(Colors.Transparent);
            _checkIcon.Opacity = 0;
        }
    }
}
