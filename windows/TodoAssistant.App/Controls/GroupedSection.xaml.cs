using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Markup;

namespace TodoAssistant.App.Controls;

/// <summary>
/// U-05 / U-17: Canonical iOS Grouped List container with section header, optional count pill,
/// optional right-side header actions, and unified 12px rounded CardSurfaceBrush body.
/// </summary>
[ContentProperty(Name = nameof(SectionContent))]
public sealed partial class GroupedSection : UserControl
{
    public static readonly DependencyProperty TitleProperty =
        DependencyProperty.Register(nameof(Title), typeof(string), typeof(GroupedSection),
            new PropertyMetadata(string.Empty, OnVisualChanged));

    public static readonly DependencyProperty CountTextProperty =
        DependencyProperty.Register(nameof(CountText), typeof(string), typeof(GroupedSection),
            new PropertyMetadata(string.Empty, OnVisualChanged));

    public static readonly DependencyProperty AccentToneProperty =
        DependencyProperty.Register(nameof(AccentTone), typeof(string), typeof(GroupedSection),
            new PropertyMetadata("Neutral", OnVisualChanged));

    public static readonly DependencyProperty ShowDotProperty =
        DependencyProperty.Register(nameof(ShowDot), typeof(bool), typeof(GroupedSection),
            new PropertyMetadata(false, OnVisualChanged));

    public static readonly DependencyProperty IsDangerProperty =
        DependencyProperty.Register(nameof(IsDanger), typeof(bool), typeof(GroupedSection),
            new PropertyMetadata(false, OnVisualChanged));

    public static readonly DependencyProperty HeaderActionProperty =
        DependencyProperty.Register(nameof(HeaderAction), typeof(object), typeof(GroupedSection),
            new PropertyMetadata(null, OnHeaderActionChanged));

    public static readonly DependencyProperty SectionContentProperty =
        DependencyProperty.Register(nameof(SectionContent), typeof(object), typeof(GroupedSection),
            new PropertyMetadata(null, OnSectionContentChanged));

    public static readonly DependencyProperty BodyPaddingProperty =
        DependencyProperty.Register(nameof(BodyPadding), typeof(Thickness), typeof(GroupedSection),
            new PropertyMetadata(new Thickness(0), OnVisualChanged));

    public string Title
    {
        get => (string)GetValue(TitleProperty);
        set => SetValue(TitleProperty, value);
    }

    public string CountText
    {
        get => (string)GetValue(CountTextProperty);
        set => SetValue(CountTextProperty, value);
    }

    public string AccentTone
    {
        get => (string)GetValue(AccentToneProperty);
        set => SetValue(AccentToneProperty, value);
    }

    public bool ShowDot
    {
        get => (bool)GetValue(ShowDotProperty);
        set => SetValue(ShowDotProperty, value);
    }

    public bool IsDanger
    {
        get => (bool)GetValue(IsDangerProperty);
        set => SetValue(IsDangerProperty, value);
    }

    public object? HeaderAction
    {
        get => GetValue(HeaderActionProperty);
        set => SetValue(HeaderActionProperty, value);
    }

    public object? SectionContent
    {
        get => GetValue(SectionContentProperty);
        set => SetValue(SectionContentProperty, value);
    }

    public Thickness BodyPadding
    {
        get => (Thickness)GetValue(BodyPaddingProperty);
        set => SetValue(BodyPaddingProperty, value);
    }

    public GroupedSection()
    {
        InitializeComponent();
        Loaded += (_, _) => UpdateVisuals();
        ActualThemeChanged += (_, _) => UpdateVisuals();
    }

    private static void OnVisualChanged(DependencyObject d, DependencyPropertyChangedEventArgs e)
    {
        if (d is GroupedSection gs)
        {
            gs.UpdateVisuals();
        }
    }

    private static void OnHeaderActionChanged(DependencyObject d, DependencyPropertyChangedEventArgs e)
    {
        if (d is GroupedSection gs)
        {
            gs.HeaderActionPresenter.Content = e.NewValue;
        }
    }

    private static void OnSectionContentChanged(DependencyObject d, DependencyPropertyChangedEventArgs e)
    {
        if (d is GroupedSection gs)
        {
            gs.BodyPresenter.Content = e.NewValue;
        }
    }

    private void UpdateVisuals()
    {
        TitleBlock.Text = Title ?? string.Empty;
        HeaderRow.Visibility = string.IsNullOrWhiteSpace(Title) && HeaderAction is null
            ? Visibility.Collapsed
            : Visibility.Visible;

        DotIndicator.Visibility = ShowDot ? Visibility.Visible : Visibility.Collapsed;
        DotIndicator.Tone = AccentTone;

        bool hasCount = !string.IsNullOrWhiteSpace(CountText);
        CountBadge.Visibility = hasCount ? Visibility.Visible : Visibility.Collapsed;
        CountBadge.Text = CountText ?? string.Empty;
        CountBadge.Tone = AccentTone;

        TitleBlock.Foreground = IsDanger
            ? ThemeResourceLookup.GetBrush(this, "DangerSoftFgBrush")
            : ThemeResourceLookup.GetBrush(this, "TextSecondaryBrush");

        ContainerBorder.BorderBrush = IsDanger
            ? ThemeResourceLookup.GetBrush(this, "DangerBorderBrush")
            : ThemeResourceLookup.GetBrush(this, "CardBorderBrush");

        ContainerBorder.Padding = BodyPadding;
    }
}
