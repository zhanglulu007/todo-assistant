using Microsoft.UI;
using Microsoft.UI.Text;
using Microsoft.UI.Windowing;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Media;
using Microsoft.UI.Xaml.Shapes;
using TodoAssistant.App.ViewModels;
using Windows.UI;

namespace TodoAssistant.App.Controls;

/// <summary>
/// Resolves semantic brushes from App.xaml ThemeDictionaries matching the element's live ActualTheme.
/// </summary>
public static class ThemeResourceLookup
{
    public static void ApplyTitleBarCaptionColors(AppWindow? appWindow, ElementTheme actualTheme)
    {
        if (appWindow is null || !AppWindowTitleBar.IsCustomizationSupported())
        {
            return;
        }

        AppWindowTitleBar titleBar = appWindow.TitleBar;
        bool isDark = actualTheme == ElementTheme.Dark;

        titleBar.ButtonBackgroundColor = Colors.Transparent;
        titleBar.ButtonInactiveBackgroundColor = Colors.Transparent;

        if (isDark)
        {
            titleBar.ButtonForegroundColor = Color.FromArgb(255, 245, 245, 247);
            titleBar.ButtonHoverForegroundColor = Colors.White;
            titleBar.ButtonHoverBackgroundColor = Color.FromArgb(26, 255, 255, 255);
            titleBar.ButtonPressedForegroundColor = Color.FromArgb(255, 220, 220, 224);
            titleBar.ButtonPressedBackgroundColor = Color.FromArgb(40, 255, 255, 255);
            titleBar.ButtonInactiveForegroundColor = Color.FromArgb(255, 130, 130, 138);
        }
        else
        {
            titleBar.ButtonForegroundColor = Color.FromArgb(255, 28, 28, 30);
            titleBar.ButtonHoverForegroundColor = Colors.Black;
            titleBar.ButtonHoverBackgroundColor = Color.FromArgb(16, 0, 0, 0);
            titleBar.ButtonPressedForegroundColor = Color.FromArgb(255, 60, 60, 64);
            titleBar.ButtonPressedBackgroundColor = Color.FromArgb(28, 0, 0, 0);
            titleBar.ButtonInactiveForegroundColor = Color.FromArgb(255, 142, 142, 147);
        }
    }

    public static Brush GetBrush(FrameworkElement? scope, string resourceKey)
    {
        ElementTheme theme = scope?.ActualTheme ?? ElementTheme.Default;
        string themeKey = theme == ElementTheme.Dark ? "Dark" : "Light";

        ResourceDictionary? appResources = Application.Current?.Resources;
        if (appResources is not null)
        {
            if (appResources.ThemeDictionaries.TryGetValue(themeKey, out object? dictObj) &&
                dictObj is ResourceDictionary themeDict &&
                themeDict.TryGetValue(resourceKey, out object? brushObj) &&
                brushObj is Brush themeBrush)
            {
                return themeBrush;
            }

            if (appResources.TryGetValue(resourceKey, out object? directObj) && directObj is Brush directBrush)
            {
                return directBrush;
            }
        }

        return new SolidColorBrush(Colors.Gray);
    }
}

/// <summary>
/// Crisp iOS/macOS rounded semantic badge ("Accent" | "Danger" | "Warning" | "Success" | "Ai" | "Neutral").
/// Uses explicit 6px CornerRadius (never WinUI's distorted 999 oval) and subtle 1px tinted outline.
/// </summary>
public sealed class SemanticBadge : ContentControl
{
    public static readonly DependencyProperty TextProperty =
        DependencyProperty.Register(
            nameof(Text),
            typeof(string),
            typeof(SemanticBadge),
            new PropertyMetadata(string.Empty, OnVisualPropertyChanged));

    public static readonly DependencyProperty ToneProperty =
        DependencyProperty.Register(
            nameof(Tone),
            typeof(string),
            typeof(SemanticBadge),
            new PropertyMetadata("Neutral", OnVisualPropertyChanged));

    public static readonly DependencyProperty ShowDotProperty =
        DependencyProperty.Register(
            nameof(ShowDot),
            typeof(bool),
            typeof(SemanticBadge),
            new PropertyMetadata(false, OnVisualPropertyChanged));

    private readonly Border _pill;
    private readonly Ellipse _dot;
    private readonly TextBlock _label;

    public string Text
    {
        get => (string)GetValue(TextProperty);
        set => SetValue(TextProperty, value);
    }

    public string Tone
    {
        get => (string)GetValue(ToneProperty);
        set => SetValue(ToneProperty, value);
    }

    public bool ShowDot
    {
        get => (bool)GetValue(ShowDotProperty);
        set => SetValue(ShowDotProperty, value);
    }

    public SemanticBadge()
    {
        IsTabStop = false;
        VerticalAlignment = VerticalAlignment.Center;

        _dot = new Ellipse
        {
            Width = 6,
            Height = 6,
            VerticalAlignment = VerticalAlignment.Center,
            Visibility = Visibility.Collapsed
        };

        _label = new TextBlock
        {
            FontSize = 11.5,
            FontWeight = FontWeights.SemiBold,
            VerticalAlignment = VerticalAlignment.Center
        };

        var row = new StackPanel
        {
            Orientation = Orientation.Horizontal,
            Spacing = 5,
            VerticalAlignment = VerticalAlignment.Center
        };
        row.Children.Add(_dot);
        row.Children.Add(_label);

        _pill = new Border
        {
            CornerRadius = new CornerRadius(6),
            BorderThickness = new Thickness(1),
            Padding = new Thickness(7, 2, 7, 2),
            Child = row
        };

        Content = _pill;
        Loaded += (_, _) => ApplyVisuals();
        ActualThemeChanged += (_, _) => ApplyVisuals();
    }

    private static void OnVisualPropertyChanged(DependencyObject d, DependencyPropertyChangedEventArgs e)
    {
        if (d is SemanticBadge badge)
        {
            badge.ApplyVisuals();
        }
    }

    private void ApplyVisuals()
    {
        _label.Text = Text ?? string.Empty;
        _dot.Visibility = ShowDot ? Visibility.Visible : Visibility.Collapsed;

        (string bgKey, string fgKey, string dotKey, string borderKey) = (Tone?.Trim().ToLowerInvariant()) switch
        {
            "accent" => ("AccentSoftBgBrush", "AccentSoftFgBrush", "AccentPrimaryBrush", "AccentSoftBorderBrush"),
            "danger" => ("DangerSoftBgBrush", "DangerSoftFgBrush", "DangerPrimaryBrush", "DangerBorderBrush"),
            "warning" => ("WarningSoftBgBrush", "WarningSoftFgBrush", "WarningPrimaryBrush", "WarningSoftBorderBrush"),
            "success" => ("SuccessSoftBgBrush", "SuccessSoftFgBrush", "SuccessPrimaryBrush", "SuccessSoftBorderBrush"),
            "ai" => ("AiSoftBgBrush", "AiSoftFgBrush", "AiAccentBrush", "AiSoftBorderBrush"),
            _ => ("InputFillBrush", "TextSecondaryBrush", "TextTertiaryBrush", "CardBorderBrush")
        };

        _pill.Background = ThemeResourceLookup.GetBrush(this, bgKey);
        _pill.BorderBrush = ThemeResourceLookup.GetBrush(this, borderKey);
        _label.Foreground = ThemeResourceLookup.GetBrush(this, fgKey);
        _dot.Fill = ThemeResourceLookup.GetBrush(this, dotKey);
    }
}

/// <summary>
/// Theme-aware user Tag chip with crisp 6px rounded rectangle geometry, soft harmonized pastel tint,
/// subtle border, colored dot, and WCAG-readable foreground adapted live for Light and Dark modes.
/// </summary>
public sealed class TagChip : ContentControl
{
    public static readonly DependencyProperty TextProperty =
        DependencyProperty.Register(
            nameof(Text),
            typeof(string),
            typeof(TagChip),
            new PropertyMetadata(string.Empty, OnVisualPropertyChanged));

    public static readonly DependencyProperty ColorHexProperty =
        DependencyProperty.Register(
            nameof(ColorHex),
            typeof(string),
            typeof(TagChip),
            new PropertyMetadata("#007AFF", OnVisualPropertyChanged));

    private readonly Border _border;
    private readonly Ellipse _dot;
    private readonly TextBlock _label;

    public string Text
    {
        get => (string)GetValue(TextProperty);
        set => SetValue(TextProperty, value);
    }

    public string ColorHex
    {
        get => (string)GetValue(ColorHexProperty);
        set => SetValue(ColorHexProperty, value);
    }

    public TagChip()
    {
        IsTabStop = false;
        VerticalAlignment = VerticalAlignment.Center;

        _dot = new Ellipse
        {
            Width = 6,
            Height = 6,
            VerticalAlignment = VerticalAlignment.Center
        };

        _label = new TextBlock
        {
            FontSize = 11.5,
            FontWeight = FontWeights.Medium,
            VerticalAlignment = VerticalAlignment.Center
        };

        var row = new StackPanel
        {
            Orientation = Orientation.Horizontal,
            Spacing = 5,
            VerticalAlignment = VerticalAlignment.Center
        };
        row.Children.Add(_dot);
        row.Children.Add(_label);

        _border = new Border
        {
            CornerRadius = new CornerRadius(6),
            BorderThickness = new Thickness(1),
            Padding = new Thickness(7, 2, 8, 2),
            Child = row
        };

        Content = _border;
        Loaded += (_, _) => ApplyVisuals();
        ActualThemeChanged += (_, _) => ApplyVisuals();
    }

    private static void OnVisualPropertyChanged(DependencyObject d, DependencyPropertyChangedEventArgs e)
    {
        if (d is TagChip chip)
        {
            chip.ApplyVisuals();
        }
    }

    private void ApplyVisuals()
    {
        _label.Text = Text ?? string.Empty;
        Color baseColor = TagBadgeItem.ParseColorOrDefault(ColorHex);
        bool isDark = ActualTheme == ElementTheme.Dark;

        if (isDark)
        {
            // Dark mode: soft 20% luminous tint, crisp brightened text, soft border.
            Color bright = Blend(baseColor, Colors.White, 0.36);
            _border.Background = new SolidColorBrush(Color.FromArgb(46, baseColor.R, baseColor.G, baseColor.B));
            _border.BorderBrush = new SolidColorBrush(Color.FromArgb(72, bright.R, bright.G, bright.B));
            _dot.Fill = new SolidColorBrush(bright);
            _label.Foreground = new SolidColorBrush(bright);
        }
        else
        {
            // Light mode: clean 10% airy pastel tint, rich darkened readable text, delicate border.
            Color deep = Blend(baseColor, Color.FromArgb(255, 20, 20, 24), 0.34);
            _border.Background = new SolidColorBrush(Color.FromArgb(24, baseColor.R, baseColor.G, baseColor.B));
            _border.BorderBrush = new SolidColorBrush(Color.FromArgb(52, baseColor.R, baseColor.G, baseColor.B));
            _dot.Fill = new SolidColorBrush(baseColor);
            _label.Foreground = new SolidColorBrush(deep);
        }
    }

    private static Color Blend(Color from, Color to, double amount)
    {
        double t = Math.Clamp(amount, 0.0, 1.0);
        byte r = (byte)Math.Round(from.R + (to.R - from.R) * t);
        byte g = (byte)Math.Round(from.G + (to.G - from.G) * t);
        byte b = (byte)Math.Round(from.B + (to.B - from.B) * t);
        return Color.FromArgb(255, r, g, b);
    }
}

/// <summary>
/// Compact circular status indicator dot that maps boolean health or explicit tone to theme-aware semantic brushes.
/// </summary>
public sealed class StatusDot : ContentControl
{
    public static readonly DependencyProperty ToneProperty =
        DependencyProperty.Register(
            nameof(Tone),
            typeof(string),
            typeof(StatusDot),
            new PropertyMetadata("Neutral", OnToneChanged));

    public static readonly DependencyProperty DotSizeProperty =
        DependencyProperty.Register(
            nameof(DotSize),
            typeof(double),
            typeof(StatusDot),
            new PropertyMetadata(9.0, OnToneChanged));

    private readonly Ellipse _ellipse;

    public string Tone
    {
        get => (string)GetValue(ToneProperty);
        set => SetValue(ToneProperty, value);
    }

    public double DotSize
    {
        get => (double)GetValue(DotSizeProperty);
        set => SetValue(DotSizeProperty, value);
    }

    public StatusDot()
    {
        IsTabStop = false;
        VerticalAlignment = VerticalAlignment.Center;
        _ellipse = new Ellipse
        {
            Width = 9,
            Height = 9,
            VerticalAlignment = VerticalAlignment.Center
        };
        Content = _ellipse;
        Loaded += (_, _) => ApplyVisuals();
        ActualThemeChanged += (_, _) => ApplyVisuals();
    }

    private static void OnToneChanged(DependencyObject d, DependencyPropertyChangedEventArgs e)
    {
        if (d is StatusDot dot)
        {
            dot.ApplyVisuals();
        }
    }

    private void ApplyVisuals()
    {
        double size = Math.Max(4, DotSize);
        _ellipse.Width = size;
        _ellipse.Height = size;

        string key = (Tone?.Trim().ToLowerInvariant()) switch
        {
            "success" => "SuccessPrimaryBrush",
            "warning" => "WarningPrimaryBrush",
            "danger" => "DangerPrimaryBrush",
            "accent" => "AccentPrimaryBrush",
            "ai" => "AiAccentBrush",
            _ => "TextTertiaryBrush"
        };

        _ellipse.Fill = ThemeResourceLookup.GetBrush(this, key);
    }
}