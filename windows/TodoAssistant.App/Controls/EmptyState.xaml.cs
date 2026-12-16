using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Automation;
using Microsoft.UI.Xaml.Controls;

namespace TodoAssistant.App.Controls;

/// <summary>
/// U-17: Unified EmptyState component across Today, Plan, Timer, and Diagnostics:
/// 56px circular icon backdrop + title + subtitle + optional highlight card ("明天第一项") + optional CTA buttons.
/// </summary>
public sealed partial class EmptyState : UserControl
{
    public static readonly DependencyProperty IconGlyphProperty =
        DependencyProperty.Register(nameof(IconGlyph), typeof(string), typeof(EmptyState),
            new PropertyMetadata("\uE73E", OnVisualChanged));

    public static readonly DependencyProperty ToneProperty =
        DependencyProperty.Register(nameof(Tone), typeof(string), typeof(EmptyState),
            new PropertyMetadata("Success", OnVisualChanged));

    public static readonly DependencyProperty TitleProperty =
        DependencyProperty.Register(nameof(Title), typeof(string), typeof(EmptyState),
            new PropertyMetadata(string.Empty, OnVisualChanged));

    public static readonly DependencyProperty SubtitleProperty =
        DependencyProperty.Register(nameof(Subtitle), typeof(string), typeof(EmptyState),
            new PropertyMetadata(string.Empty, OnVisualChanged));

    public static readonly DependencyProperty HighlightNoteProperty =
        DependencyProperty.Register(nameof(HighlightNote), typeof(string), typeof(EmptyState),
            new PropertyMetadata(string.Empty, OnVisualChanged));

    public static readonly DependencyProperty PrimaryActionTextProperty =
        DependencyProperty.Register(nameof(PrimaryActionText), typeof(string), typeof(EmptyState),
            new PropertyMetadata(string.Empty, OnVisualChanged));

    public static readonly DependencyProperty SecondaryActionTextProperty =
        DependencyProperty.Register(nameof(SecondaryActionText), typeof(string), typeof(EmptyState),
            new PropertyMetadata(string.Empty, OnVisualChanged));

    public event RoutedEventHandler? PrimaryActionClicked;
    public event RoutedEventHandler? SecondaryActionClicked;

    public string IconGlyph
    {
        get => (string)GetValue(IconGlyphProperty);
        set => SetValue(IconGlyphProperty, value);
    }

    public string Tone
    {
        get => (string)GetValue(ToneProperty);
        set => SetValue(ToneProperty, value);
    }

    public string Title
    {
        get => (string)GetValue(TitleProperty);
        set => SetValue(TitleProperty, value);
    }

    public string Subtitle
    {
        get => (string)GetValue(SubtitleProperty);
        set => SetValue(SubtitleProperty, value);
    }

    public string HighlightNote
    {
        get => (string)GetValue(HighlightNoteProperty);
        set => SetValue(HighlightNoteProperty, value);
    }

    public string PrimaryActionText
    {
        get => (string)GetValue(PrimaryActionTextProperty);
        set => SetValue(PrimaryActionTextProperty, value);
    }

    public string SecondaryActionText
    {
        get => (string)GetValue(SecondaryActionTextProperty);
        set => SetValue(SecondaryActionTextProperty, value);
    }

    public EmptyState()
    {
        InitializeComponent();
        Loaded += (_, _) => UpdateVisuals();
        ActualThemeChanged += (_, _) => UpdateVisuals();
    }

    private static void OnVisualChanged(DependencyObject d, DependencyPropertyChangedEventArgs e)
    {
        if (d is EmptyState es)
        {
            es.UpdateVisuals();
        }
    }

    private void UpdateVisuals()
    {
        GlyphIcon.Glyph = string.IsNullOrEmpty(IconGlyph) ? "\uE73E" : IconGlyph;
        TitleText.Text = Title ?? string.Empty;
        SubtitleText.Text = Subtitle ?? string.Empty;
        SubtitleText.Visibility = string.IsNullOrWhiteSpace(Subtitle) ? Visibility.Collapsed : Visibility.Visible;

        bool hasHighlight = !string.IsNullOrWhiteSpace(HighlightNote);
        HighlightBorder.Visibility = hasHighlight ? Visibility.Visible : Visibility.Collapsed;
        HighlightText.Text = HighlightNote ?? string.Empty;

        bool hasPrimary = !string.IsNullOrWhiteSpace(PrimaryActionText);
        bool hasSecondary = !string.IsNullOrWhiteSpace(SecondaryActionText);
        PrimaryButton.Content = PrimaryActionText;
        PrimaryButton.Visibility = hasPrimary ? Visibility.Visible : Visibility.Collapsed;
        if (hasPrimary) AutomationProperties.SetName(PrimaryButton, PrimaryActionText);

        SecondaryButton.Content = SecondaryActionText;
        SecondaryButton.Visibility = hasSecondary ? Visibility.Visible : Visibility.Collapsed;
        if (hasSecondary) AutomationProperties.SetName(SecondaryButton, SecondaryActionText);

        ActionPanel.Visibility = hasPrimary || hasSecondary ? Visibility.Visible : Visibility.Collapsed;

        (string bgKey, string fgKey) = (Tone?.Trim().ToLowerInvariant()) switch
        {
            "success" => ("SuccessSoftBgBrush", "SuccessPrimaryBrush"),
            "warning" => ("WarningSoftBgBrush", "WarningPrimaryBrush"),
            "danger" => ("DangerSoftBgBrush", "DangerPrimaryBrush"),
            "ai" => ("AiSoftBgBrush", "AiAccentBrush"),
            "neutral" => ("InputFillBrush", "TextSecondaryBrush"),
            _ => ("AccentSoftBgBrush", "AccentPrimaryBrush")
        };

        IconCircle.Background = ThemeResourceLookup.GetBrush(this, bgKey);
        GlyphIcon.Foreground = ThemeResourceLookup.GetBrush(this, fgKey);
    }

    private void PrimaryButton_Click(object sender, RoutedEventArgs e) =>
        PrimaryActionClicked?.Invoke(this, e);

    private void SecondaryButton_Click(object sender, RoutedEventArgs e) =>
        SecondaryActionClicked?.Invoke(this, e);
}
