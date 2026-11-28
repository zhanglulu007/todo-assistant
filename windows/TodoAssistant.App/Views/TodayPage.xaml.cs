using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;

namespace TodoAssistant.App.Views;

public sealed partial class TodayPage : Page
{
    public TodayPage()
    {
        InitializeComponent();
    }

    private void GoToDiagnostics_Click(object sender, RoutedEventArgs e)
    {
        App.MainWindowInstance?.NavigateToTag("diagnostics");
    }
}
