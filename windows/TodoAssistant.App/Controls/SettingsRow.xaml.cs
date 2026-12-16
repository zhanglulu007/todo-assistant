using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Markup;

namespace TodoAssistant.App.Controls;

/// <summary>
/// U-09: SettingsCard-style row inside GroupedSection with optional icon, title, description,
/// right-aligned control slot, and search-keyword matching helper.
/// </summary>
[ContentProperty(Name = nameof(ActionContent))]
public sealed partial class SettingsRow : UserControl
{
    public static readonly DependencyProperty HeaderProperty =
        DependencyProperty.Register(nameof(Header), typeof(string), typeof(SettingsRow),
            new PropertyMetadata(string.Empty, OnVisualChanged));

    public static readonly DependencyProperty DescriptionProperty =
        DependencyProperty.Register(nameof(Description), typeof(string), typeof(SettingsRow),
            new PropertyMetadata(string.Empty, OnVisualChanged));

    public static readonly DependencyProperty IconGlyphProperty =
        DependencyProperty.Register(nameof(IconGlyph), typeof(string), typeof(SettingsRow),
            new PropertyMetadata(string.Empty, OnVisualChanged));

    public static readonly DependencyProperty ShowDividerProperty =
        DependencyProperty.Register(nameof(ShowDivider), typeof(bool), typeof(SettingsRow),
            new PropertyMetadata(true, OnVisualChanged));

    public static readonly DependencyProperty ActionContentProperty =
        DependencyProperty.Register(nameof(ActionContent), typeof(object), typeof(SettingsRow),
            new PropertyMetadata(null, OnActionChanged));

    public static readonly DependencyProperty SearchKeywordsProperty =
        DependencyProperty.Register(nameof(SearchKeywords), typeof(string), typeof(SettingsRow),
            new PropertyMetadata(string.Empty));

    public string Header
    {
        get => (string)GetValue(HeaderProperty);
        set => SetValue(HeaderProperty, value);
    }

    public string Description
    {
        get => (string)GetValue(DescriptionProperty);
        set => SetValue(DescriptionProperty, value);
    }

    public string IconGlyph
    {
        get => (string)GetValue(IconGlyphProperty);
        set => SetValue(IconGlyphProperty, value);
    }

    public bool ShowDivider
    {
        get => (bool)GetValue(ShowDividerProperty);
        set => SetValue(ShowDividerProperty, value);
    }

    public object? ActionContent
    {
        get => GetValue(ActionContentProperty);
        set => SetValue(ActionContentProperty, value);
    }

    public string SearchKeywords
    {
        get => (string)GetValue(SearchKeywordsProperty);
        set => SetValue(SearchKeywordsProperty, value);
    }

    public SettingsRow()
    {
        InitializeComponent();
        Loaded += (_, _) => UpdateVisuals();
    }

    public bool MatchesQuery(string? query)
    {
        if (string.IsNullOrWhiteSpace(query))
        {
            return true;
        }

        string q = query.Trim();
        return (Header ?? string.Empty).Contains(q, StringComparison.OrdinalIgnoreCase)
               || (Description ?? string.Empty).Contains(q, StringComparison.OrdinalIgnoreCase)
               || (SearchKeywords ?? string.Empty).Contains(q, StringComparison.OrdinalIgnoreCase);
    }

    private static void OnVisualChanged(DependencyObject d, DependencyPropertyChangedEventArgs e)
    {
        if (d is SettingsRow row)
        {
            row.UpdateVisuals();
        }
    }

    private static void OnActionChanged(DependencyObject d, DependencyPropertyChangedEventArgs e)
    {
        if (d is SettingsRow row)
        {
            row.ActionPresenter.Content = e.NewValue;
        }
    }

    private void UpdateVisuals()
    {
        HeaderBlock.Text = Header ?? string.Empty;
        DescriptionBlock.Text = Description ?? string.Empty;
        DescriptionBlock.Visibility = string.IsNullOrWhiteSpace(Description) ? Visibility.Collapsed : Visibility.Visible;

        bool hasIcon = !string.IsNullOrWhiteSpace(IconGlyph);
        IconBadge.Visibility = hasIcon ? Visibility.Visible : Visibility.Collapsed;
        if (hasIcon)
        {
            RowIcon.Glyph = IconGlyph;
        }

        BottomDivider.Visibility = ShowDivider ? Visibility.Visible : Visibility.Collapsed;
    }
}
