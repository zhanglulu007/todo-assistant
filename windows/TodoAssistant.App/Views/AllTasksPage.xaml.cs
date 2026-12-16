using Microsoft.Extensions.DependencyInjection;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Controls.Primitives;
using Microsoft.UI.Xaml.Input;
using Microsoft.UI.Xaml.Navigation;
using TodoAssistant.App.Controls;
using TodoAssistant.App.Services;
using TodoAssistant.App.ViewModels;
using TodoAssistant.Core.Data;
using TodoAssistant.Core.Models;
using TodoAssistant.Core.Settings;

namespace TodoAssistant.App.Views;

public sealed partial class AllTasksPage : Page, IRefreshablePage
{
    private readonly ReminderOrchestratorService _orchestrator;
    private readonly TodoRepository _repository;
    private readonly AppSettings _settings;
    private bool _suppressFilterEvents;

    public AllTasksViewModel ViewModel { get; }

    public AllTasksPage()
    {
        ViewModel = App.Services.GetRequiredService<AllTasksViewModel>();
        _orchestrator = App.Services.GetRequiredService<ReminderOrchestratorService>();
        _repository = App.Services.GetRequiredService<TodoRepository>();
        _settings = App.Services.GetRequiredService<AppSettings>();

        InitializeComponent();
        ViewModel.TagOptionsRefreshed += OnTagOptionsRefreshed;
    }

    public static Visibility BoolToVis(bool value) => value ? Visibility.Visible : Visibility.Collapsed;

    public Task RefreshAsync() => ViewModel.LoadAsync();

    protected override async void OnNavigatedTo(NavigationEventArgs e)
    {
        base.OnNavigatedTo(e);
        _orchestrator.RemindersUpdated += OnRemindersUpdated;
        await ViewModel.LoadAsync();
        SyncTagFilterSelectionUi();
    }

    protected override void OnNavigatedFrom(NavigationEventArgs e)
    {
        base.OnNavigatedFrom(e);
        _orchestrator.RemindersUpdated -= OnRemindersUpdated;
        ViewModel.CancelPendingLoads();
    }

    private void OnTagOptionsRefreshed(object? sender, EventArgs e)
    {
        SyncTagFilterSelectionUi();
    }

    private void SyncTagFilterSelectionUi()
    {
        _suppressFilterEvents = true;
        try
        {
            if (ViewModel.TagOptions.Count == 0)
            {
                return;
            }

            TagFilterOption? match = ViewModel.TagOptions.FirstOrDefault(o =>
                string.Equals(o.TagId, ViewModel.SelectedTagId, StringComparison.Ordinal));
            TagFilterCombo.SelectedItem = match ?? ViewModel.TagOptions[0];
        }
        finally
        {
            _suppressFilterEvents = false;
        }
    }

    private void OnRemindersUpdated(object? sender, EventArgs e)
    {
        _ = ViewModel.LoadAsync();
    }

    private async void NewTaskButton_Click(object sender, RoutedEventArgs e)
    {
        DialogService dialogService = App.Services.GetRequiredService<DialogService>();
        var dialog = new TaskEditorDialog(_repository, _settings, initialTriggerType: ViewModel.SelectedTriggerType);
        if (await dialogService.ShowAsync(dialog, this) is null)
        {
            return;
        }

        if (dialog.WasSaved || dialog.WasDeleted || dialog.WasArchiveToggled)
        {
            await ViewModel.LoadAsync();
        }
    }

    private async Task OpenEditTaskAsync(TaskListDisplayItem item)
    {
        DialogService dialogService = App.Services.GetRequiredService<DialogService>();
        var dialog = new TaskEditorDialog(_repository, _settings, item.Task);
        if (await dialogService.ShowAsync(dialog, this) is null)
        {
            return;
        }

        if (dialog.WasSaved || dialog.WasDeleted || dialog.WasArchiveToggled)
        {
            await ViewModel.LoadAsync();
        }
    }

    private async void TaskBody_Tapped(object sender, TappedRoutedEventArgs e)
    {
        if (sender is FrameworkElement { Tag: TaskListDisplayItem item })
        {
            await OpenEditTaskAsync(item);
        }
    }

    private async void EditTask_Click(object sender, RoutedEventArgs e)
    {
        if (sender is FrameworkElement { Tag: TaskListDisplayItem item })
        {
            await OpenEditTaskAsync(item);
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
            await ViewModel.ToggleArchiveAsync(item.TaskId, item.IsArchived, item.Title);
        }
    }

    private void DeleteTask_Click(object sender, RoutedEventArgs e)
    {
        if (sender is FrameworkElement { Tag: TaskListDisplayItem item } anchor)
        {
            ConfirmFlyoutHelper.ShowDestructiveConfirm(
                anchor,
                title: "确认删除此任务？",
                description: $"将删除「{item.Title}」并同步到其他已配对设备。",
                confirmText: "确认删除",
                onConfirmedAsync: () => ViewModel.DeleteTaskAsync(item.TaskId, item.Title));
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

    private void SearchBox_TextChanged(AutoSuggestBox sender, AutoSuggestBoxTextChangedEventArgs args)
    {
        if (_suppressFilterEvents)
        {
            return;
        }

        ViewModel.SearchQuery = sender.Text ?? string.Empty;
        _ = ViewModel.LoadDebouncedAsync(250);
    }

    private async void SearchBox_QuerySubmitted(AutoSuggestBox sender, AutoSuggestBoxQuerySubmittedEventArgs args)
    {
        ViewModel.SearchQuery = args.QueryText ?? string.Empty;
        await ViewModel.LoadAsync();
    }

    private async void TagFilterCombo_SelectionChanged(object sender, SelectionChangedEventArgs e)
    {
        if (_suppressFilterEvents)
        {
            return;
        }

        if (TagFilterCombo.SelectedItem is TagFilterOption opt &&
            !string.Equals(ViewModel.SelectedTagId, opt.TagId, StringComparison.Ordinal))
        {
            ViewModel.SelectedTagId = opt.TagId;
            await ViewModel.LoadAsync();
        }
    }

    private async void ShowArchivedSwitch_Toggled(object sender, RoutedEventArgs e)
    {
        if (_suppressFilterEvents)
        {
            return;
        }

        ViewModel.ShowArchived = ShowArchivedSwitch.IsOn;
        await ViewModel.LoadAsync();
    }

    private async void ClearFilters_Click(object sender, RoutedEventArgs e)
    {
        _suppressFilterEvents = true;
        try
        {
            SearchBox.Text = string.Empty;
            ShowArchivedSwitch.IsOn = false;
            if (ViewModel.TagOptions.Count > 0)
            {
                TagFilterCombo.SelectedIndex = 0;
            }

            foreach (UIElement child in TriggerChipsPanel.Children)
            {
                if (child is ToggleButton tb)
                {
                    tb.IsChecked = string.IsNullOrEmpty(tb.Tag as string);
                }
            }
        }
        finally
        {
            _suppressFilterEvents = false;
        }

        await ViewModel.ClearFiltersAsync();
    }
}
