using Microsoft.UI;
using Microsoft.UI.Input;
using Microsoft.UI.Text;
using Microsoft.UI.Windowing;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Automation;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Media;
using Microsoft.UI.Xaml.Shapes;
using TodoAssistant.App.ViewModels;
using Windows.UI;
using Windows.UI.ViewManagement;

namespace TodoAssistant.App.Controls;

/// <summary>
/// U-15: Resolves semantic brushes across App.xaml MergedDictionaries &amp; ThemeDictionaries
/// matching the element's live ActualTheme AND Windows High Contrast accessibility mode.
/// </summary>
public static class ThemeResourceLookup
{
    private static readonly AccessibilitySettings Accessibility = new();

    public static bool IsHighContrast => Accessibility.HighContrast;

    public static void ApplyTitleBarCaptionColors(AppWindow? appWindow, ElementTheme actualTheme)
    {
        if (appWindow is null || !AppWindowTitleBar.IsCustomizationSupported())
        {
            return;
        }

        AppWindowTitleBar titleBar = appWindow.TitleBar;
        bool isDark = ResolveEffectiveIsDark(actualTheme);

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

    public static bool ResolveEffectiveIsDark(ElementTheme theme) => theme switch
    {
        ElementTheme.Dark => true,
        ElementTheme.Light => false,
        _ => Application.Current?.RequestedTheme == ApplicationTheme.Dark
    };

    public static Brush GetBrush(FrameworkElement? scope, string resourceKey)
    {
        string themeKey = Accessibility.HighContrast
            ? "HighContrast"
            : ResolveEffectiveIsDark(scope?.ActualTheme ?? ElementTheme.Default) ? "Dark" : "Light";

        ResourceDictionary? appResources = Application.Current?.Resources;
        if (appResources is not null)
        {
            if (TryFindThemeBrushRecursive(appResources, themeKey, resourceKey, out Brush? found) && found is not null)
            {
                return found;
            }

            if (appResources.TryGetValue(resourceKey, out object? directObj) && directObj is Brush directBrush)
            {
                return directBrush;
            }
        }

        return new SolidColorBrush(Colors.Gray);
    }

    private static bool TryFindThemeBrushRecursive(
        ResourceDictionary dict,
        string themeKey,
        string resourceKey,
        out Brush? brush)
    {
        // Search merged dictionaries in reverse order (last merged wins, matching WinUI precedence).
        for (int i = dict.MergedDictionaries.Count - 1; i >= 0; i--)
        {
            if (TryFindThemeBrushRecursive(dict.MergedDictionaries[i], themeKey, resourceKey, out brush))
            {
                return true;
            }
        }

        if (dict.ThemeDictionaries.TryGetValue(themeKey, out object? tdObj) &&
            tdObj is ResourceDictionary themeDict &&
            themeDict.TryGetValue(resourceKey, out object? val) &&
            val is Brush matched)
        {
            brush = matched;
            return true;
        }

        if (dict.TryGetValue(resourceKey, out object? localObj) && localObj is Brush localBrush)
        {
            brush = localBrush;
            return true;
        }

        brush = null;
        return false;
    }

    /// <summary>
    /// Helper to set hand cursor on interactive non-Button UIElements (U-06 / V12).
    /// </summary>
    public static void SetHandCursor(UIElement element)
    {
        if (element is FrameworkElement)
        {
            ProtectedCursorHelper.SetHand(element);
        }
    }

    private static class ProtectedCursorHelper
    {
        public static void SetHand(UIElement target)
        {
            try
            {
                // ProtectedCursor is protected on UIElement; use reflection cleanly once or ignore on older SDKs.
                var prop = typeof(UIElement).GetProperty(
                    "ProtectedCursor",
                    System.Reflection.BindingFlags.Instance | System.Reflection.BindingFlags.NonPublic);
                prop?.SetValue(target, InputSystemCursor.Create(InputSystemCursorShape.Hand));
            }
            catch
            {
                // Best-effort pointer shape.
            }
        }
    }
}

/// <summary>
/// Crisp iOS/macOS rounded semantic badge ("Accent" | "Danger" | "Warning" | "Success" | "Ai" | "Neutral").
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
/// U-06 / U-07 / V11: Theme-aware user Tag chip with 14% light / 22% dark pastel tint,
/// optional clickable filtering (hover outline + hand cursor), and full High Contrast support.
/// </summary>
public sealed class TagChip : ContentControl
{
    public static readonly DependencyProperty TagIdProperty =
        DependencyProperty.Register(
            nameof(TagId),
            typeof(string),
            typeof(TagChip),
            new PropertyMetadata(string.Empty));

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

    public static readonly DependencyProperty IsClickableProperty =
        DependencyProperty.Register(
            nameof(IsClickable),
            typeof(bool),
            typeof(TagChip),
            new PropertyMetadata(false, OnVisualPropertyChanged));

    private readonly Border _border;
    private readonly Ellipse _dot;
    private readonly TextBlock _label;
    private bool _isHovered;

    public event EventHandler<TagChip>? Clicked;

    public string TagId
    {
        get => (string)GetValue(TagIdProperty);
        set => SetValue(TagIdProperty, value);
    }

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

    public bool IsClickable
    {
        get => (bool)GetValue(IsClickableProperty);
        set => SetValue(IsClickableProperty, value);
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
        PointerEntered += (_, _) =>
        {
            if (IsClickable)
            {
                _isHovered = true;
                ApplyVisuals();
            }
        };
        PointerExited += (_, _) =>
        {
            if (_isHovered)
            {
                _isHovered = false;
                ApplyVisuals();
            }
        };
        Tapped += (_, e) =>
        {
            if (IsClickable)
            {
                e.Handled = true;
                Clicked?.Invoke(this, this);
            }
        };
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
        if (IsClickable)
        {
            ThemeResourceLookup.SetHandCursor(this);
            AutomationProperties.SetName(this, $"按标签筛选：{Text}");
            ToolTipService.SetToolTip(this, $"按标签「{Text}」筛选");
        }

        if (ThemeResourceLookup.IsHighContrast)
        {
            _border.Background = ThemeResourceLookup.GetBrush(this, "CardSurfaceBrush");
            _border.BorderBrush = ThemeResourceLookup.GetBrush(this, _isHovered ? "AccentPrimaryBrush" : "CardBorderBrush");
            _dot.Fill = ThemeResourceLookup.GetBrush(this, "AccentPrimaryBrush");
            _label.Foreground = ThemeResourceLookup.GetBrush(this, "TextPrimaryBrush");
            return;
        }

        Color baseColor = TagBadgeItem.ParseColorOrDefault(ColorHex);
        bool isDark = ThemeResourceLookup.ResolveEffectiveIsDark(ActualTheme);

        if (isDark)
        {
            // U-07: Dark mode 22% tint (alpha 56), brightened readable text.
            Color bright = Blend(baseColor, Colors.White, 0.36);
            byte bgAlpha = _isHovered ? (byte)76 : (byte)56;
            byte borderAlpha = _isHovered ? (byte)160 : (byte)76;
            _border.Background = new SolidColorBrush(Color.FromArgb(bgAlpha, baseColor.R, baseColor.G, baseColor.B));
            _border.BorderBrush = new SolidColorBrush(Color.FromArgb(borderAlpha, bright.R, bright.G, bright.B));
            _dot.Fill = new SolidColorBrush(bright);
            _label.Foreground = new SolidColorBrush(bright);
        }
        else
        {
            // U-07: Light mode 14% tint (alpha 36), darkened readable text.
            Color deep = Blend(baseColor, Color.FromArgb(255, 20, 20, 24), 0.34);
            byte bgAlpha = _isHovered ? (byte)54 : (byte)36;
            byte borderAlpha = _isHovered ? (byte)150 : (byte)64;
            _border.Background = new SolidColorBrush(Color.FromArgb(bgAlpha, baseColor.R, baseColor.G, baseColor.B));
            _border.BorderBrush = new SolidColorBrush(Color.FromArgb(borderAlpha, baseColor.R, baseColor.G, baseColor.B));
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
/// Compact circular status indicator dot mapped to theme-aware semantic brushes.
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
