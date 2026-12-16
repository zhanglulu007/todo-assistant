using Microsoft.UI;
using Microsoft.UI.Text;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Controls.Primitives;
using Microsoft.UI.Xaml.Media;
using TodoAssistant.App.Services;

namespace TodoAssistant.App.Controls;

/// <summary>
/// Shows a clean, iOS-inspired destructive confirmation Flyout anchored to any button.
/// Safe everywhere in WinUI 3, including inside an open ContentDialog (never nests ContentDialog!).
/// </summary>
public static class ConfirmFlyoutHelper
{
    public static void ShowDestructiveConfirm(
        FrameworkElement anchor,
        string title,
        string? description,
        string confirmText,
        Func<Task> onConfirmedAsync)
    {
        ShowInternal(anchor, title, description, confirmText, () => UiSafe.Run(onConfirmedAsync, title));
    }

    public static void ShowDestructiveConfirm(
        FrameworkElement anchor,
        string title,
        string? description,
        string confirmText,
        Action onConfirmed)
    {
        ShowInternal(anchor, title, description, confirmText, onConfirmed);
    }

    private static void ShowInternal(
        FrameworkElement anchor,
        string title,
        string? description,
        string confirmText,
        Action onConfirmed)
    {
        var flyout = new Flyout
        {
            Placement = FlyoutPlacementMode.BottomEdgeAlignedRight
        };

        var root = new StackPanel
        {
            Spacing = 10,
            MaxWidth = 280
        };

        root.Children.Add(new TextBlock
        {
            Text = title,
            FontSize = 14,
            FontWeight = FontWeights.SemiBold,
            TextWrapping = TextWrapping.Wrap,
            Foreground = ThemeResourceLookup.GetBrush(anchor, "TextPrimaryBrush")
        });

        if (!string.IsNullOrWhiteSpace(description))
        {
            root.Children.Add(new TextBlock
            {
                Text = description,
                FontSize = 12,
                TextWrapping = TextWrapping.Wrap,
                Foreground = ThemeResourceLookup.GetBrush(anchor, "TextSecondaryBrush")
            });
        }

        var cancelBtn = new Button
        {
            Content = "取消",
            CornerRadius = new CornerRadius(8),
            Padding = new Thickness(12, 5, 12, 5)
        };
        cancelBtn.Click += (_, _) => flyout.Hide();

        Brush dangerBg = ThemeResourceLookup.GetBrush(anchor, "DangerPrimaryBrush");
        Brush dangerHoverBg = ThemeResourceLookup.GetBrush(anchor, "DangerSoftFgBrush");
        Brush onDangerFg = ThemeResourceLookup.GetBrush(anchor, "TextOnAccentFillColorPrimaryBrush");
        var confirmBtn = new Button
        {
            Content = confirmText,
            CornerRadius = new CornerRadius(8),
            Padding = new Thickness(14, 5, 14, 5),
            Background = dangerBg,
            Foreground = onDangerFg,
            BorderThickness = new Thickness(0),
            FontWeight = FontWeights.SemiBold
        };
        confirmBtn.Resources["ButtonBackgroundPointerOver"] = dangerHoverBg;
        confirmBtn.Resources["ButtonBackgroundPressed"] = dangerHoverBg;
        confirmBtn.Resources["ButtonForegroundPointerOver"] = onDangerFg;
        confirmBtn.Resources["ButtonForegroundPressed"] = onDangerFg;
        confirmBtn.Click += (_, _) =>
        {
            flyout.Hide();
            onConfirmed();
        };

        var buttons = new StackPanel
        {
            Orientation = Orientation.Horizontal,
            Spacing = 8,
            HorizontalAlignment = HorizontalAlignment.Right,
            Margin = new Thickness(0, 4, 0, 0)
        };
        buttons.Children.Add(cancelBtn);
        buttons.Children.Add(confirmBtn);
        root.Children.Add(buttons);

        flyout.Content = root;
        flyout.ShowAt(anchor);
    }
}
