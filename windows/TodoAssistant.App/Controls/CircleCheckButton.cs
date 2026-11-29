using Microsoft.UI;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Markup;
using Microsoft.UI.Xaml.Media;

namespace TodoAssistant.App.Controls;

/// <summary>
/// iOS Reminders-inspired circular task completion button with 34x34 comfortable hit target,
/// 22x22 semantic-colored ring, clean chromeless ControlTemplate (zero WinUI hover square),
/// subtle hover fill preview, and spring bounce on click.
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

    private readonly Border _ring;
    private readonly FontIcon _checkIcon;
    private bool _isHovered;

    public string Tone
    {
        get => (string)GetValue(ToneProperty);
        set => SetValue(ToneProperty, value);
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

        Loaded += (_, _) => ApplyVisuals();
        ActualThemeChanged += (_, _) => ApplyVisuals();
        PointerEntered += (_, _) =>
        {
            _isHovered = true;
            ApplyVisuals();
        };
        PointerExited += (_, _) =>
        {
            _isHovered = false;
            ApplyVisuals();
        };
        Click += (_, _) =>
        {
            _ring.Background = ThemeResourceLookup.GetBrush(this, ResolvePrimaryKey());
            _checkIcon.Foreground = new SolidColorBrush(Colors.White);
            _checkIcon.Opacity = 1;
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

    private string ResolvePrimaryKey() => (Tone?.Trim().ToLowerInvariant()) switch
    {
        "danger" => "DangerPrimaryBrush",
        "warning" => "WarningPrimaryBrush",
        "success" => "SuccessPrimaryBrush",
        "ai" => "AiAccentBrush",
        _ => "AccentPrimaryBrush"
    };

    private string ResolveSoftKey() => (Tone?.Trim().ToLowerInvariant()) switch
    {
        "danger" => "DangerSoftBgBrush",
        "warning" => "WarningSoftBgBrush",
        "success" => "SuccessSoftBgBrush",
        "ai" => "AiSoftBgBrush",
        _ => "AccentSoftBgBrush"
    };

    private void ApplyVisuals()
    {
        Brush primary = ThemeResourceLookup.GetBrush(this, ResolvePrimaryKey());
        _ring.BorderBrush = primary;

        if (_isHovered)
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