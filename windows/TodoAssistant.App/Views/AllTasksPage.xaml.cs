using Microsoft.Extensions.DependencyInjection;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Controls.Primitives;
using Microsoft.UI.Xaml.Navigation;
using TodoAssistant.App.Services;
using TodoAssistant.App.ViewModels;
using TodoAssistant.Core.Data;
using TodoAssistant.Core.Models;
using TodoAssistant.Core.Settings;

namespace TodoAssistant.App.Views;

public sealed partial class AllTasksPage : Page
{
    private readonly ReminderOrchestratorService _orchestrator;
    private readonly TodoRepository _repository;
    private readonly AppSettings _settings;

    public AllTasksViewModel ViewModel { get; }

    public AllTasksPage()
    {
        ViewModel = App.Services.GetRequiredService<AllTasksViewModel>();
        _orchestrator = App.Services.GetRequiredService<ReminderOrchestratorService>();
        _repository = App.Services.GetRequiredService<TodoRepository>();
        _settings = App.Services.GetRequiredService<AppSettings>();

        InitializeComponent();
    }

    protected override async void OnNavigatedTo(NavigationEventArgs e)
    {
        base.OnNavigatedTo(e);
        _orchestrator.RemindersUpdated += OnRemindersUpdated;
        await ViewModel.LoadAsync();
        DispatcherQueue.TryEnqueue(() =>
        {
            if (TagFilterCombo.SelectedIndex < 0 && ViewModel.TagOptions.Count > 0)
            {
                TagFilterCombo.SelectedIndex = 0;
            }
        });
    }

    protected override void OnNavigatedFrom(NavigationEventArgs e)
    {
        base.OnNavigatedFrom(e);
        _orchestrator.RemindersUpdated -= OnRemindersUpdated;
    }

    private void OnRemindersUpdated(object? sender, EventArgs e)
    {
        _ = ViewModel.LoadAsync();
    }

    private async void NewTaskButton_Click(object sender, RoutedEventArgs e)
    {
        var dialog = new TaskEditorDialog(_repository, _settings, initialTriggerType: ViewModel.SelectedTriggerType)
        {
            XamlRoot = XamlRoot
        };
        await dialog.ShowAsync();
        if (dialog.WasSaved || dialog.WasDeleted || dialog.WasArchiveToggled)
        {
            await ViewModel.LoadAsync();
        }
    }

    private async void EditTask_Click(object sender, RoutedEventArgs e)
    {
        if (sender is FrameworkElement { Tag: TaskListDisplayItem item })
        {
            var dialog = new TaskEditorDialog(_repository, _settings, item.Task)
            {
                XamlRoot = XamlRoot
            };
            await dialog.ShowAsync();
            if (dialog.WasSaved || dialog.WasDeleted || dialog.WasArchiveToggled)
            {
                await ViewModel.LoadAsync();
            }
        }
    }

    private async void StartTimer_Click(object sender, RoutedEventArgs e)
    {
        if (sender is FrameworkElement { Tag: TaskListDisplayItem item })
        {
            await ViewModel.StartTimerAsync(item.TaskId, item.Title);
        }
    }

    private async void ToggleArchive_Click(object sender, RoutedEventArgs e)
    {
        if (sender is FrameworkElement { Tag: TaskListDisplayItem item })
        {
            await ViewModel.ToggleArchiveAsync(item.TaskId, item.IsArchived);
        }
    }

    private async void DeleteTask_Click(object sender, RoutedEventArgs e)
    {
        if (sender is FrameworkElement { Tag: TaskListDisplayItem item })
        {
            await ViewModel.DeleteTaskAsync(item.TaskId, item.Title);
        }
    }

    private async void TriggerChip_Click(object sender, RoutedEventArgs e)
    {
        if (sender is not ToggleButton clicked)
        {
            return;
        }

        foreach (UIElement child in TriggerChipsPanel.Children)
        {
            if (child is ToggleButton tb)
            {
                tb.IsChecked = ReferenceEquals(tb, clicked);
            }
        }

        string tag = clicked.Tag as string ?? string.Empty;
        ViewModel.SelectedTriggerType = string.IsNullOrEmpty(tag)
            ? null
            : EnumWireExtensions.ParseTriggerType(tag);

        await ViewModel.LoadAsync();
    }

    private async void SearchBox_TextChanged(object sender, TextChangedEventArgs e)
    {
        ViewModel.SearchQuery = SearchBox.Text ?? string.Empty;
        await ViewModel.LoadAsync();
    }

    private async void TagFilterCombo_SelectionChanged(object sender, SelectionChangedEventArgs e)
    {
        if (TagFilterCombo.SelectedItem is TagFilterOption opt)
        {
            if (ViewModel.SelectedTagId != opt.TagId)
            {
                ViewModel.SelectedTagId = opt.TagId;
                await ViewModel.LoadAsync();
            }
        }
    }

    private async void ShowArchivedCheck_Click(object sender, RoutedEventArgs e)
    {
        ViewModel.ShowArchived = ShowArchivedCheck.IsChecked == true;
        await ViewModel.LoadAsync();
    }
}
