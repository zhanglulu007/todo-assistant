using Microsoft.UI;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Media;

namespace ThemeProbe;

public sealed partial class MainWindow : Window
{
    public MainWindow()
    {
        InitializeComponent();
        Title = "ThemeProbe";
        string[] cmdArgs = Environment.GetCommandLineArgs();
        if (cmdArgs.Any(a => a.Equals("--dark", StringComparison.OrdinalIgnoreCase)))
        {
            RootGrid.RequestedTheme = ElementTheme.Dark;
        }
        else if (cmdArgs.Any(a => a.Equals("--light", StringComparison.OrdinalIgnoreCase)))
        {
            RootGrid.RequestedTheme = ElementTheme.Light;
        }

        if (cmdArgs.Any(a => a.Equals("--dialog", StringComparison.OrdinalIgnoreCase)))
        {
            RootGrid.Loaded += async (_, _) =>
            {
                await Task.Delay(300);
                await ShowProbeDialogAsync();
            };
        }
        else
        {
            RootGrid.Loaded += (_, _) => InputBox.Focus(FocusState.Programmatic);
        }
    }

    private void OnToggleTheme(object sender, RoutedEventArgs e)
    {
        RootGrid.RequestedTheme = RootGrid.ActualTheme == ElementTheme.Dark
            ? ElementTheme.Light
            : ElementTheme.Dark;
    }

    private async void OnOpenDialog(object sender, RoutedEventArgs e)
    {
        await ShowProbeDialogAsync();
    }

    private async Task ShowProbeDialogAsync()
    {
        var dlg = new ContentDialog
        {
            XamlRoot = RootGrid.XamlRoot,
            RequestedTheme = RootGrid.ActualTheme,
            Title = "Dark Smoke Probe",
            Content = new TextBlock { Text = "Checking ContentDialog smoke layer & theme overrides." },
            PrimaryButtonText = "Confirm",
            CloseButtonText = "Close",
            DefaultButton = ContentDialogButton.Primary
        };
        await dlg.ShowAsync();
    }
}
