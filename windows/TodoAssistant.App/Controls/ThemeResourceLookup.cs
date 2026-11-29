using Microsoft.UI;
using Microsoft.UI.Text;
using Microsoft.UI.Windowing;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Media;
using Microsoft.UI.Xaml.Shapes;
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
/// Lightweight theme-aware semantic pill badge ("Accent" | "Danger" | "Warning" | "Success" | "Ai" | "Neutral").
/// Automatically refreshes colors whenever Light / Dark / System theme changes.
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
            CornerRadius = new CornerRadius(999),
            Padding = new Thickness(8, 2.5, 8, 2.5),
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

        (string bgKey, string fgKey, string dotKey) = (Tone?.Trim().ToLowerInvariant()) switch
        {
            "accent" => ("AccentSoftBgBrush", "AccentSoftFgBrush", "AccentPrimaryBrush"),
            "danger" => ("DangerSoftBgBrush", "DangerSoftFgBrush", "DangerPrimaryBrush"),
            "warning" => ("WarningSoftBgBrush", "WarningSoftFgBrush", "WarningPrimaryBrush"),
            "success" => ("SuccessSoftBgBrush", "SuccessSoftFgBrush", "SuccessPrimaryBrush"),
            "ai" => ("AiSoftBgBrush", "AiSoftFgBrush", "AiAccentBrush"),
            _ => ("InputFillBrush", "TextSecondaryBrush", "TextTertiaryBrush")
        };

        _pill.Background = ThemeResourceLookup.GetBrush(this, bgKey);
        _label.Foreground = ThemeResourceLookup.GetBrush(this, fgKey);
        _dot.Fill = ThemeResourceLookup.GetBrush(this, dotKey);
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
