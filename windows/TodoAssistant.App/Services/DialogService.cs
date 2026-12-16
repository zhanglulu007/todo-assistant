using Microsoft.UI;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Controls.Primitives;
using Microsoft.UI.Xaml.Media;
using Microsoft.UI.Xaml.Shapes;
using TodoAssistant.Presentation;
using Windows.UI;

namespace TodoAssistant.App.Services;

/// <summary>
/// S-08 + U-02: Centralized non-queueing ContentDialog host ensuring:
/// 1) Only one ContentDialog can be open at a time (concurrent callers immediately receive null instead of COMException);
/// 2) XamlRoot and RequestedTheme are always consistently attached;
/// 3) Dark-mode smoke overlay (SmokeLayerBackground) never renders bright grey even on Light Windows OS.
/// </summary>
public sealed class DialogService
{
    private readonly DialogConcurrencyGate _gate = new();

    public bool IsDialogOpen => _gate.IsOpen;

    public Task<ContentDialogResult?> ShowAsync(ContentDialog dialog, FrameworkElement hostElement)
    {
        ArgumentNullException.ThrowIfNull(dialog);
        ArgumentNullException.ThrowIfNull(hostElement);

        if (hostElement.XamlRoot is null)
        {
            return Task.FromResult<ContentDialogResult?>(null);
        }

        return _gate.RunExclusiveAsync(async () =>
        {
            ElementTheme effectiveTheme = hostElement.ActualTheme;
            dialog.XamlRoot = hostElement.XamlRoot;
            dialog.RequestedTheme = effectiveTheme;
            if (dialog.Style is null &&
                Application.Current?.Resources.TryGetValue("DefaultContentDialogStyle", out object? styleObj) == true &&
                styleObj is Style defaultDialogStyle)
            {
                dialog.Style = defaultDialogStyle;
            }

            void OnOpened(ContentDialog sender, ContentDialogOpenedEventArgs _)
            {
                EnsureDarkSafeSmokeLayer(sender.XamlRoot, effectiveTheme);
            }

            dialog.Opened += OnOpened;
            try
            {
                return await dialog.ShowAsync();
            }
            finally
            {
                dialog.Opened -= OnOpened;
            }
        });
    }

    private static void EnsureDarkSafeSmokeLayer(XamlRoot? xamlRoot, ElementTheme effectiveTheme)
    {
        if (xamlRoot is null)
        {
            return;
        }

        try
        {
            Color targetColor = effectiveTheme == ElementTheme.Dark
                ? Color.FromArgb(0x8A, 0x00, 0x00, 0x00)
                : Color.FromArgb(0x66, 0x00, 0x00, 0x00);

            foreach (Popup popup in VisualTreeHelper.GetOpenPopupsForXamlRoot(xamlRoot))
            {
                if (popup.Child is DependencyObject root)
                {
                    ApplySmokeBrushRecursive(root, targetColor);
                }
            }
        }
        catch
        {
            // Best-effort visual safeguard; FluentOverrides.xaml already covers ContentDialogSmokeFill.
        }
    }

    private static void ApplySmokeBrushRecursive(DependencyObject node, Color targetColor)
    {
        if (node is Rectangle rect &&
            string.Equals(rect.Name, "SmokeLayerBackground", StringComparison.Ordinal))
        {
            rect.Fill = new SolidColorBrush(targetColor);
            return;
        }

        int count = VisualTreeHelper.GetChildrenCount(node);
        for (int i = 0; i < count; i++)
        {
            DependencyObject child = VisualTreeHelper.GetChild(node, i);
            ApplySmokeBrushRecursive(child, targetColor);
        }
    }
}
