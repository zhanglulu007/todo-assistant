namespace TodoAssistant.App.Views;

/// <summary>
/// Implemented by top-level pages that support global F5 refresh from MainWindow.
/// </summary>
public interface IRefreshablePage
{
    Task RefreshAsync();
}
