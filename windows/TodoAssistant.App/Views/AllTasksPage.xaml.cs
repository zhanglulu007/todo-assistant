using Microsoft.Extensions.DependencyInjection;
using Microsoft.UI.Input;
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
using TodoAssistant.Presentation;
using Windows.System;
using Windows.UI.Core;

namespace TodoAssistant.App.Views;

public sealed partial class AllTasksPage : Page, IRefreshablePage, IInitialFocusTarget
{
    private const double SplitPaneMinWidth = 1100;

    private readonly ReminderOrchestratorService _orchestrator;
    private readonly TodoRepository _repository;
    private readonly AppSettings _settings;
    private readonly DialogService _dialogService;
    private bool _suppressFilterEvents;
    private TaskListDisplayItem? _selectedTaskItem;

    public AllTasksViewModel ViewModel { get; }

    public AllTasksPage()
    {
        ViewModel = App.Services.GetRequiredService<AllTasksViewModel>();
        _orchestrator = App.Services.GetRequiredService<ReminderOrchestratorService>();
        _repository = App.Services.GetRequiredService<TodoRepository>();
        _settings = App.Services.GetRequiredService<AppSettings>();
        _dialogService = App.Services.GetRequiredService<DialogService>();

        InitializeComponent();
        ViewModel.TagOptionsRefreshed += OnTagOptionsRefreshed;
    }

    public Visibility BoolToVis(bool value) => value ? Visibility.Visible : Visibility.Collapsed;
    public Visibility BoolToInverseVis(bool value) => value ? Visibility.Collapsed : Visibility.Visible;

    public Task RefreshAsync() => ViewModel.LoadAsync();

    public void FocusPrimaryControl()
    {
        SearchBox.Focus(FocusState.Pointer);
    }

    public void FocusSearchBox()
    {
        SearchBox.Focus(FocusState.Programmatic);
    }

    public void ApplyFilterStateFromSingleton()
    {
        ViewModel.PullFromFilterState();
        SyncAllFilterControlsFromVm();
        UiSafe.Run(() => ViewModel.LoadAsync(), "加载计划列表");
    }

    protected override void OnNavigatedTo(NavigationEventArgs e)
    {
        base.OnNavigatedTo(e);
        _orchestrator.RemindersUpdated += OnRemindersUpdated;

        ViewModel.PullFromFilterState();
        SyncAllFilterControlsFromVm();
        UiSafe.Run(async () =>
        {
            await ViewModel.LoadAsync();
            SyncTagFilterSelectionUi();
            if (e.Parameter is string param && string.Equals(param, "focus_search", StringComparison.Ordinal))
            {
                FocusSearchBox();
            }
        }, "加载计划列表");
    }

    protected override void OnNavigatedFrom(NavigationEventArgs e)
    {
        base.OnNavigatedFrom(e);
        _orchestrator.RemindersUpdated -= OnRemindersUpdated;
        ViewModel.CancelPendingLoads();
    }

    private void AllTasksPage_SizeChanged(object sender, SizeChangedEventArgs e) => UpdateDetailPaneLayout();

    private bool CanShowInlineDetailPane =>
        _settings.ExperimentalDetailPane && ActualWidth >= SplitPaneMinWidth;

    private void UpdateDetailPaneLayout()
    {
        bool show = _selectedTaskItem is not null && CanShowInlineDetailPane;
        DetailPaneColumn.Width = show ? new GridLength(420) : new GridLength(0);
        DetailPane.Visibility = show ? Visibility.Visible : Visibility.Collapsed;
    }

    private void SyncAllFilterControlsFromVm()
    {
        _suppressFilterEvents = true;
        try
        {
            SearchBox.Text = ViewModel.SearchQuery;
            ShowArchivedSwitch.IsOn = ViewModel.ShowArchived;

            string activeTag = ViewModel.SelectedTriggerType?.ToWireString() ?? string.Empty;
            foreach (UIElement child in TriggerChipsPanel.Children)
            {
                if (child is ToggleButton tb)
                {
                    tb.IsChecked = string.Equals(tb.Tag as string ?? string.Empty, activeTag, StringComparison.OrdinalIgnoreCase);
                }
            }

            SyncTagFilterSelectionUi();
        }
        finally
        {
            _suppressFilterEvents = false;
        }
    }

    private void OnTagOptionsRefreshed(object? sender, EventArgs e) => SyncTagFilterSelectionUi();

    private void SyncTagFilterSelectionUi()
    {
        bool prev = _suppressFilterEvents;
        _suppressFilterEvents = true;
        try
        {
            if (ViewModel.TagOptions.Count == 0) return;
            TagFilterOption? match = ViewModel.TagOptions.FirstOrDefault(o =>
                string.Equals(o.TagId, ViewModel.SelectedTagId, StringComparison.Ordinal));
            TagFilterCombo.SelectedItem = match ?? ViewModel.TagOptions[0];
        }
        finally
        {
            _suppressFilterEvents = prev;
        }
    }

    private void OnRemindersUpdated(object? sender, EventArgs e)
    {
        _ = ViewModel.LoadAsync();
    }

    // =========================================================================
    // I-11: Keyboard Navigation
    // =========================================================================

    private void PageRootGrid_PreviewKeyDown(object sender, KeyRoutedEventArgs e)
    {
        object? focused = XamlRoot is not null ? FocusManager.GetFocusedElement(XamlRoot) : null;
        if (focused is TextBox or PasswordBox or RichEditBox or NumberBox or AutoSuggestBox)
        {
            return;
        }

        if (e.Key == VirtualKey.Escape && _selectedTaskItem is not null)
        {
            e.Handled = true;
            CloseDetailPane();
            return;
        }

        if (_selectedTaskItem is not TaskListDisplayItem selected) return;

        CoreVirtualKeyStates ctrl = InputKeyboardSource.GetKeyStateForCurrentThread(VirtualKey.Control);
        bool isCtrl = (ctrl & CoreVirtualKeyStates.Down) == CoreVirtualKeyStates.Down;

        if (isCtrl && e.Key == VirtualKey.Enter)
        {
            e.Handled = true;
            UiSafe.Run(() => OpenEditTaskAsync(selected.Task), "编辑任务");
        }
        else if (e.Key == VirtualKey.Enter)
        {
            e.Handled = true;
            UiSafe.Run(() => OpenDetailAsync(selected.TaskId, selected.NextOccurrence?.Id), "查看详情");
        }
        else if (e.Key == VirtualKey.Space && selected.CanQuickCheck && selected.NextOccurrence is not null)
        {
            e.Handled = true;
            UiSafe.Run(() => ViewModel.CompleteOccurrenceAsync(selected.NextOccurrence.Id, selected.Title), "完成任务");
        }
        else if (e.Key == VirtualKey.S && selected.NextOccurrence is not null && !selected.IsInbox && !selected.IsTimer)
        {
            e.Handled = true;
            UiSafe.Run(() => ViewModel.SnoozeOccurrenceAsync(selected.NextOccurrence, "10m", 10), "推迟 10 分钟");
        }
        else if (e.Key == VirtualKey.T && selected.NextOccurrence is not null && !selected.IsInbox && !selected.IsTimer)
        {
            e.Handled = true;
            UiSafe.Run(() => ViewModel.SnoozeOccurrenceAsync(selected.NextOccurrence, "tonight"), "推迟到今晚");
        }
        else if (e.Key == VirtualKey.Delete)
        {
            e.Handled = true;
            CloseDetailPane();
            UiSafe.Run(() => ViewModel.DeleteTaskAsync(selected.TaskId, selected.Title), "删除任务");
        }
    }

    // =========================================================================
    // Selection, Detail Pane & TaskRow Events
    // =========================================================================

    private void PlanTasksListView_SelectionChanged(object sender, SelectionChangedEventArgs e)
    {
        if (PlanTasksListView.SelectedItem is not TaskListDisplayItem selected)
        {
            return;
        }

        _selectedTaskItem = selected;
        if (CanShowInlineDetailPane)
        {
            bool wasHidden = DetailPane.Visibility != Visibility.Visible;
            UpdateDetailPaneLayout();
            if (wasHidden)
            {
                MotionHelper.AnimateSlideInFromRight(DetailPane, offsetX: 32, durationMs: 220);
            }

            UiSafe.Run(() => DetailPane.LoadTaskAsync(selected.TaskId, selected.NextOccurrence?.Id), "加载详情");
        }
    }

    private void TaskRow_RowClicked(object? sender, TaskRowActionArgs e) =>
        UiSafe.Run(() => OpenDetailAsync(e.TaskId, e.OccurrenceId), "查看详情");

    private void TaskRow_RowDoubleClicked(object? sender, TaskRowActionArgs e) =>
        UiSafe.Run(() => OpenEditTaskAsync(e.Task), "编辑任务");

    private async Task OpenDetailAsync(string taskId, string? occurrenceId)
    {
        if (CanShowInlineDetailPane)
        {
            _selectedTaskItem = ViewModel.Tasks.FirstOrDefault(t => t.TaskId == taskId) ?? _selectedTaskItem;
            bool wasHidden = DetailPane.Visibility != Visibility.Visible;
            DetailPaneColumn.Width = new GridLength(420);
            DetailPane.Visibility = Visibility.Visible;
            if (wasHidden)
            {
                MotionHelper.AnimateSlideInFromRight(DetailPane, offsetX: 32, durationMs: 220);
            }

            await DetailPane.LoadTaskAsync(taskId, occurrenceId);
            return;
        }

        var pane = new TaskDetailPane { IsHostedInDialog = true };
        var dialog = new ContentDialog
        {
            Title = "任务详情",
            Content = pane,
            CloseButtonText = "关闭",
            DefaultButton = ContentDialogButton.Close
        };

        TaskItem? editTask = null;
        pane.TaskMutated += (_, _) => _ = ViewModel.LoadAsync();
        pane.EditRuleRequested += (_, task) =>
        {
            editTask = task;
            dialog.Hide();
        };
        pane.TagClicked += (_, badge) =>
        {
            dialog.Hide();
            ApplyTagFilter(badge.Id);
        };

        await pane.LoadTaskAsync(taskId, occurrenceId);
        await _dialogService.ShowAsync(dialog, this);

        if (editTask is not null)
        {
            await OpenEditTaskAsync(editTask);
        }
    }

    private void CloseDetailPane()
    {
        _selectedTaskItem = null;
        PlanTasksListView.SelectedItem = null;
        DetailPane.ShowEmpty();
        DetailPaneColumn.Width = new GridLength(0);
        DetailPane.Visibility = Visibility.Collapsed;
    }

    private void DetailPane_CloseRequested(object? sender, EventArgs e) => CloseDetailPane();

    private void DetailPane_TaskMutated(object? sender, EventArgs e) =>
        UiSafe.Run(() => ViewModel.LoadAsync(), "刷新计划列表");

    private void DetailPane_EditRuleRequested(object? sender, TaskItem task) =>
        UiSafe.Run(() => OpenEditTaskAsync(task), "编辑任务");

    private void DetailPane_TagClicked(object? sender, TagBadgeItem badge) => ApplyTagFilter(badge.Id);

    private async Task OpenEditTaskAsync(TaskItem task)
    {
        var dialog = new TaskEditorDialog(_repository, _settings, task);
        if (await _dialogService.ShowAsync(dialog, this) is null)
        {
            return;
        }

        if (dialog.WasSaved || dialog.WasDeleted || dialog.WasArchiveToggled)
        {
            if (dialog.WasDeleted)
            {
                CloseDetailPane();
            }

            await ViewModel.LoadAsync();
            if (dialog.WasSaved && !string.IsNullOrWhiteSpace(dialog.SavedTaskTitle))
            {
                MainWindow.ShowGlobalBanner(
                    ActionCopyCatalog.FormatSaved(dialog.SavedTaskTitle, dialog.SavedTriggerType, isEdit: true),
                    severity: InfoBarSeverity.Success);
            }
        }
    }

    private void TaskRow_CheckClicked(object? sender, TaskRowActionArgs e)
    {
        if (!string.IsNullOrWhiteSpace(e.OccurrenceId))
        {
            UiSafe.Run(() => UiSafe.RunOnceAsync($"done:{e.OccurrenceId}", () => ViewModel.CompleteOccurrenceAsync(e.OccurrenceId, e.Title), "完成任务"), "完成任务");
        }
    }

    private void TaskRow_EditRequested(object? sender, TaskRowActionArgs e) =>
        UiSafe.Run(() => OpenEditTaskAsync(e.Task), "编辑任务");

    private void TaskRow_SkipRequested(object? sender, TaskRowActionArgs e)
    {
        if (!string.IsNullOrWhiteSpace(e.OccurrenceId))
        {
            UiSafe.Run(() => ViewModel.SkipOccurrenceAsync(e.OccurrenceId, e.Title), "跳过任务");
        }
    }

    private void TaskRow_SnoozeRequested(object? sender, TaskRowSnoozeArgs e)
    {
        if (e.Target.Occurrence is not null)
        {
            UiSafe.Run(() => ViewModel.SnoozeOccurrenceAsync(e.Target.Occurrence, e.PresetKey, e.Minutes), "推迟提醒");
        }
    }

    private void TaskRow_ScheduleInboxRequested(object? sender, TaskRowSnoozeArgs e)
    {
        if (e.ExplicitTargetMs.HasValue)
        {
            UiSafe.Run(() => ViewModel.ScheduleInboxAsync(e.Target.TaskId, e.Target.Title, e.ExplicitTargetMs.Value), "安排提醒时间");
        }
    }

    private void TaskRow_StartTimerRequested(object? sender, TaskRowActionArgs e) =>
        UiSafe.Run(() => ViewModel.StartTimerAsync(e.TaskId, e.Title), "开始计时");

    private void TaskRow_ArchiveToggleRequested(object? sender, TaskRowActionArgs e) =>
        UiSafe.Run(() => ViewModel.ToggleArchiveAsync(e.TaskId, e.Task.Archived, e.Title), "切换归档状态");

    private void TaskRow_DeleteRequested(object? sender, TaskRowActionArgs e)
    {
        if (_selectedTaskItem?.TaskId == e.TaskId)
        {
            CloseDetailPane();
        }

        UiSafe.Run(() => ViewModel.DeleteTaskAsync(e.TaskId, e.Title), "删除任务");
    }

    private void TaskRow_TagFilterClicked(object? sender, TagBadgeItem badge) => ApplyTagFilter(badge.Id);

    private void ApplyTagFilter(string tagId)
    {
        ViewModel.SelectedTagId = tagId;
        SyncTagFilterSelectionUi();
        UiSafe.Run(() => ViewModel.LoadAsync(), "按标签筛选");
    }

    // =========================================================================
    // Filter Bar Events & EmptyState CTAs
    // =========================================================================

    private void TriggerChip_Click(object sender, RoutedEventArgs e)
    {
        if (sender is not ToggleButton clicked) return;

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

        UiSafe.Run(() => ViewModel.LoadAsync(), "筛选类型");
    }

    private void SearchBox_TextChanged(AutoSuggestBox sender, AutoSuggestBoxTextChangedEventArgs args)
    {
        if (_suppressFilterEvents) return;
        ViewModel.SearchQuery = sender.Text ?? string.Empty;
        _ = ViewModel.LoadDebouncedAsync(250);
    }

    private void SearchBox_QuerySubmitted(AutoSuggestBox sender, AutoSuggestBoxQuerySubmittedEventArgs args)
    {
        ViewModel.SearchQuery = args.QueryText ?? string.Empty;
        UiSafe.Run(() => ViewModel.LoadAsync(), "搜索任务");
    }

    private void TagFilterCombo_SelectionChanged(object sender, SelectionChangedEventArgs e)
    {
        if (_suppressFilterEvents) return;
        if (TagFilterCombo.SelectedItem is TagFilterOption opt &&
            !string.Equals(ViewModel.SelectedTagId, opt.TagId, StringComparison.Ordinal))
        {
            ViewModel.SelectedTagId = opt.TagId;
            UiSafe.Run(() => ViewModel.LoadAsync(), "按标签筛选");
        }
    }

    private void ShowArchivedSwitch_Toggled(object sender, RoutedEventArgs e)
    {
        if (_suppressFilterEvents) return;
        ViewModel.ShowArchived = ShowArchivedSwitch.IsOn;
        UiSafe.Run(() => ViewModel.LoadAsync(), "切换归档显示");
    }

    private void ClearFilters_Click(object sender, RoutedEventArgs e)
    {
        UiSafe.Run(async () =>
        {
            await ViewModel.ClearFiltersAsync();
            SyncAllFilterControlsFromVm();
        }, "清除筛选");
    }

    private void EmptyPrimary_Click(object sender, RoutedEventArgs e)
    {
        if (ViewModel.HasActiveFilters)
        {
            ClearFilters_Click(sender, e);
            return;
        }

        UiSafe.Run(async () =>
        {
            if (App.MainWindowInstance is MainWindow mw)
            {
                await mw.OpenNewTaskDialogAsync(initialTriggerType: ViewModel.SelectedTriggerType);
            }
        }, "新建待办");
    }

    private void EmptySecondary_Click(object sender, RoutedEventArgs e)
    {
        ShowArchivedSwitch.IsOn = true;
    }
}
