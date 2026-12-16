using System.Numerics;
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
using TodoAssistant.Core.Recurrence;
using TodoAssistant.Core.Settings;
using TodoAssistant.Presentation;
using Windows.System;
using Windows.UI.Core;

namespace TodoAssistant.App.Views;

public sealed partial class AllTasksPage : Page, IRefreshablePage, IInitialFocusTarget
{
    private const double SplitPaneMinWidth = 900;

    private readonly ReminderOrchestratorService _orchestrator;
    private readonly TodoRepository _repository;
    private readonly AppSettings _settings;
    private readonly DialogService _dialogService;
    private bool _suppressFilterEvents;
    private bool _isMultiSelectMode;
    private string? _selectedTaskId;
    private Occurrence? _selectedOccurrence;
    private string? _lastInlineDetailKey;
    private long _lastInlineDetailTicks;

    public AllTasksViewModel ViewModel { get; }

    public AllTasksPage()
    {
        ViewModel = App.Services.GetRequiredService<AllTasksViewModel>();
        _orchestrator = App.Services.GetRequiredService<ReminderOrchestratorService>();
        _repository = App.Services.GetRequiredService<TodoRepository>();
        _settings = App.Services.GetRequiredService<AppSettings>();
        _dialogService = App.Services.GetRequiredService<DialogService>();

        InitializeComponent();
        BatchActionBar.Translation = new Vector3(0, 0, 24);
        ActualThemeChanged += (_, _) => RenderCompletionTrendBars(ViewModel.CompletionStats);
    }

    private void OnCompletionStatsUpdated(object? sender, CompletionStatsSummary? stats)
    {
        RenderCompletionTrendBars(stats);
    }

    private void RenderCompletionTrendBars(CompletionStatsSummary? stats)
    {
        CompletionTrendBarsGrid.Children.Clear();
        CompletionTrendBarsGrid.ColumnDefinitions.Clear();
        if (stats is null || stats.DailyBuckets.Count == 0)
        {
            return;
        }

        int maxCount = Math.Max(1, stats.DailyBuckets.Max(b => b.CompletedCount));
        var activeBrush = ThemeResourceLookup.GetBrush(this, "SuccessPrimaryBrush");
        var zeroBrush = ThemeResourceLookup.GetBrush(this, "InputFillBrush");

        for (int i = 0; i < stats.DailyBuckets.Count; i++)
        {
            DailyCompletionBucket bucket = stats.DailyBuckets[i];
            CompletionTrendBarsGrid.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });

            double barHeight = bucket.CompletedCount == 0
                ? 4
                : Math.Max(8, Math.Round(52.0 * bucket.CompletedCount / maxCount));

            var bar = new Border
            {
                Height = barHeight,
                CornerRadius = new CornerRadius(3, 3, 1, 1),
                VerticalAlignment = VerticalAlignment.Bottom,
                Background = bucket.CompletedCount > 0 ? activeBrush : zeroBrush
            };
            string tipDate = $"{bucket.Date.Month}月{bucket.Date.Day}日";
            ToolTipService.SetToolTip(bar, $"{tipDate}：完成 {bucket.CompletedCount} 项");
            Grid.SetColumn(bar, i);
            CompletionTrendBarsGrid.Children.Add(bar);
        }
    }

    public Visibility BoolToVis(bool value) => value ? Visibility.Visible : Visibility.Collapsed;
    public Visibility BoolToInverseVis(bool value) => value ? Visibility.Collapsed : Visibility.Visible;
    public Visibility BoolAndNotEmptyToVis(bool isSegment, bool isEmpty) =>
        isSegment && !isEmpty ? Visibility.Visible : Visibility.Collapsed;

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
        ExitMultiSelectMode();
        ViewModel.PullFromFilterState();
        SyncAllFilterControlsFromVm();
        UiSafe.Run(() => ViewModel.LoadAsync(), "加载计划列表");
    }

    protected override void OnNavigatedTo(NavigationEventArgs e)
    {
        base.OnNavigatedTo(e);
        _orchestrator.RemindersUpdated += OnRemindersUpdated;
        _orchestrator.DayChanged += OnDayChanged;
        ViewModel.TagOptionsRefreshed += OnTagOptionsRefreshed;
        ViewModel.CompletionStatsUpdated += OnCompletionStatsUpdated;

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
        _orchestrator.DayChanged -= OnDayChanged;
        ViewModel.TagOptionsRefreshed -= OnTagOptionsRefreshed;
        ViewModel.CompletionStatsUpdated -= OnCompletionStatsUpdated;
        ViewModel.CancelPendingLoads();
    }

    private void AllTasksPage_SizeChanged(object sender, SizeChangedEventArgs e) => UpdateDetailPaneLayout();

    private bool CanShowInlineDetailPane =>
        _settings.ExperimentalDetailPane && ActualWidth >= SplitPaneMinWidth;

    private double InlineDetailPaneWidth => ActualWidth >= 1080 ? 420 : 380;

    private void UpdateDetailPaneLayout()
    {
        bool show = !string.IsNullOrEmpty(_selectedTaskId) && CanShowInlineDetailPane && !_isMultiSelectMode;
        DetailPaneColumn.Width = show ? new GridLength(InlineDetailPaneWidth) : new GridLength(0);
        DetailPane.Visibility = show ? Visibility.Visible : Visibility.Collapsed;
    }

    private void SyncAllFilterControlsFromVm()
    {
        _suppressFilterEvents = true;
        try
        {
            SearchBox.Text = ViewModel.SearchQuery;
            SortOrderCombo.SelectedIndex = ViewModel.SortOrderIndex;
            Visibility filterRowVis = ViewModel.ActiveSegment is PlanSegment.All or PlanSegment.Inbox
                ? Visibility.Visible
                : Visibility.Collapsed;
            TagFilterCombo.Visibility = filterRowVis;
            FilterControlsPanel.Visibility = filterRowVis;

            UpdateSegmentButtonVisuals();
            UpdateArchiveViewButtonVisuals();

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

    private void UpdateSegmentButtonVisuals()
    {
        Style? normal = Application.Current.Resources.TryGetValue("IosSegmentButtonStyle", out object? nObj) ? nObj as Style : null;
        Style? selected = Application.Current.Resources.TryGetValue("IosSegmentButtonSelectedStyle", out object? sObj) ? sObj as Style : normal;
        SegUpcomingBtn.Style = ViewModel.ActiveSegment == PlanSegment.Upcoming ? selected : normal;
        SegInboxBtn.Style = ViewModel.ActiveSegment == PlanSegment.Inbox ? selected : normal;
        SegAllBtn.Style = ViewModel.ActiveSegment == PlanSegment.All ? selected : normal;
        SegCompletedBtn.Style = ViewModel.ActiveSegment == PlanSegment.Completed ? selected : normal;
    }

    private void UpdateArchiveViewButtonVisuals()
    {
        Style? normal = Application.Current.Resources.TryGetValue("IosSegmentButtonStyle", out object? nObj) ? nObj as Style : null;
        Style? selected = Application.Current.Resources.TryGetValue("IosSegmentButtonSelectedStyle", out object? sObj) ? sObj as Style : normal;
        ActiveTasksBtn.Style = !ViewModel.ArchivedOnly ? selected : normal;
        ArchivedTasksBtn.Style = ViewModel.ArchivedOnly ? selected : normal;
        BatchArchiveBtn.Content = ViewModel.ArchivedOnly ? "恢复" : "归档";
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
                !o.IsManageAction && string.Equals(o.TagId, ViewModel.SelectedTagId, StringComparison.Ordinal));
            TagFilterCombo.SelectedItem = match ?? ViewModel.TagOptions[0];
        }
        finally
        {
            _suppressFilterEvents = prev;
        }
    }

    private void OnRemindersUpdated(object? sender, EventArgs e) => _ = ViewModel.LoadAsync();

    private void OnDayChanged(object? sender, EventArgs e)
    {
        DispatcherQueue.TryEnqueue(() => UiSafe.Run(() => ViewModel.LoadAsync(), "跨日刷新计划"));
    }

    // =========================================================================
    // Segment Switching & Filter Bar Events
    // =========================================================================

    private void SegmentButton_Click(object sender, RoutedEventArgs e)
    {
        if (sender is not Button { Tag: string tag }) return;
        PlanSegment next = tag switch
        {
            "inbox" => PlanSegment.Inbox,
            "all" => PlanSegment.All,
            "completed" => PlanSegment.Completed,
            _ => PlanSegment.Upcoming
        };

        if (ViewModel.ActiveSegment == next) return;
        ExitMultiSelectMode();
        CloseDetailPane();
        ViewModel.ActiveSegment = next;
        SyncAllFilterControlsFromVm();
        UiSafe.Run(() => ViewModel.LoadAsync(), "切换计划分段");
    }

    private void ArchiveViewSegment_Click(object sender, RoutedEventArgs e)
    {
        if (sender is not Button { Tag: string tag }) return;
        bool archivedOnly = string.Equals(tag, "archived", StringComparison.OrdinalIgnoreCase);
        if (ViewModel.ArchivedOnly == archivedOnly) return;

        ExitMultiSelectMode();
        ViewModel.ArchivedOnly = archivedOnly;
        UpdateArchiveViewButtonVisuals();
        UiSafe.Run(() => ViewModel.LoadAsync(), "切换归档视图");
    }

    private void SortOrderCombo_SelectionChanged(object sender, SelectionChangedEventArgs e)
    {
        if (_suppressFilterEvents) return;
        UiSafe.Run(() => ViewModel.LoadAsync(), "调整排序");
    }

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
        // F-08: Ignore programmatic / IME intermediate churn by only triggering on UserInput with debounce.
        if (args.Reason == AutoSuggestionBoxTextChangeReason.UserInput)
        {
            ViewModel.SearchQuery = sender.Text ?? string.Empty;
            _ = ViewModel.LoadDebouncedAsync(260);
        }
    }

    private void SearchBox_QuerySubmitted(AutoSuggestBox sender, AutoSuggestBoxQuerySubmittedEventArgs args)
    {
        ViewModel.SearchQuery = args.QueryText ?? string.Empty;
        UiSafe.Run(() => ViewModel.LoadAsync(), "搜索任务");
    }

    private void TagFilterCombo_SelectionChanged(object sender, SelectionChangedEventArgs e)
    {
        if (_suppressFilterEvents) return;
        if (TagFilterCombo.SelectedItem is not TagFilterOption opt) return;

        if (opt.IsManageAction)
        {
            SyncTagFilterSelectionUi();
            UiSafe.Run(OpenTagManagerAsync, "管理标签");
            return;
        }

        if (!string.Equals(ViewModel.SelectedTagId, opt.TagId, StringComparison.Ordinal))
        {
            ViewModel.SelectedTagId = opt.TagId;
            UiSafe.Run(() => ViewModel.LoadAsync(), "按标签筛选");
        }
    }

    private async Task OpenTagManagerAsync()
    {
        var dialog = new TagManagerDialog(_repository);
        await _dialogService.ShowAsync(dialog, this);
        if (dialog.WasMutated)
        {
            await ViewModel.LoadAsync();
            SyncTagFilterSelectionUi();
        }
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

        if (ViewModel.ActiveSegment == PlanSegment.All && ViewModel.ArchivedOnly)
        {
            ViewModel.ArchivedOnly = false;
            UpdateArchiveViewButtonVisuals();
            UiSafe.Run(() => ViewModel.LoadAsync(), "查看进行中");
            return;
        }

        TriggerType? initialTrigger = ViewModel.ActiveSegment == PlanSegment.Inbox
            ? TriggerType.Inbox
            : ViewModel.SelectedTriggerType;

        UiSafe.Run(async () =>
        {
            if (App.MainWindowInstance is MainWindow mw)
            {
                await mw.OpenNewTaskDialogAsync(initialTriggerType: initialTrigger);
            }
        }, "新建待办");
    }

    private void EmptySecondary_Click(object sender, RoutedEventArgs e)
    {
        ViewModel.ArchivedOnly = true;
        UpdateArchiveViewButtonVisuals();
        UiSafe.Run(() => ViewModel.LoadAsync(), "查看已归档");
    }

    private void AddTaskOnUpcomingDate_Click(object sender, RoutedEventArgs e)
    {
        if (sender is Button { Tag: DateOnly date })
        {
            long dueMs = TimeZoneHelper.LocalDateTimeToUtcMs(date, 9 * 60, TimeZoneInfo.Local);
            UiSafe.Run(async () =>
            {
                if (App.MainWindowInstance is MainWindow mw)
                {
                    await mw.OpenNewTaskDialogAsync(initialTriggerType: TriggerType.Once, initialDueAtMs: dueMs);
                }
            }, "新建待办");
        }
    }

    private void LoadMoreCompleted_Click(object sender, RoutedEventArgs e) =>
        UiSafe.Run(() => ViewModel.LoadMoreCompletedAsync(), "加载更多已完成记录");

    private void CompletedItem_Loaded(object sender, RoutedEventArgs e)
    {
        if (sender is UIElement el)
        {
            ThemeResourceLookup.SetHandCursor(el);
        }
    }

    private void CompletedItem_PointerEntered(object sender, PointerRoutedEventArgs e)
    {
        if (sender is Border border)
        {
            border.Background = ThemeResourceLookup.GetBrush(this, "HoverFillBrush");
        }
    }

    private void CompletedItem_PointerExited(object sender, PointerRoutedEventArgs e)
    {
        if (sender is Border border)
        {
            border.Background = new Microsoft.UI.Xaml.Media.SolidColorBrush(Microsoft.UI.Colors.Transparent);
        }
    }

    private void CompletedItem_Tapped(object sender, TappedRoutedEventArgs e)
    {
        DependencyObject? cur = e.OriginalSource as DependencyObject;
        while (cur is not null)
        {
            if (cur is Microsoft.UI.Xaml.Controls.Primitives.ButtonBase)
            {
                return;
            }

            cur = Microsoft.UI.Xaml.Media.VisualTreeHelper.GetParent(cur);
        }

        if (sender is FrameworkElement { Tag: OccurrenceDisplayItem item })
        {
            UiSafe.Run(() => OpenDetailAsync(item.TaskId, item.OccurrenceId), "查看详情");
        }
    }

    private void CompletedReopen_Click(object sender, RoutedEventArgs e)
    {
        if (sender is FrameworkElement { Tag: OccurrenceDisplayItem item })
        {
            UiSafe.Run(() => ViewModel.ReopenOccurrenceAsync(item.OccurrenceId, item.Title), "恢复待办");
        }
    }

    // =========================================================================
    // F-04: Multi-Select & Floating Batch Action Bar
    // =========================================================================

    private void MultiSelectToggle_Click(object sender, RoutedEventArgs e)
    {
        if (MultiSelectToggle.IsChecked == true)
        {
            EnterMultiSelectMode();
        }
        else
        {
            ExitMultiSelectMode();
        }
    }

    private void EnterMultiSelectMode(TaskListDisplayItem? initialItem = null)
    {
        if (ViewModel.ActiveSegment != PlanSegment.All) return;
        _isMultiSelectMode = true;
        MultiSelectToggle.IsChecked = true;
        CloseDetailPane();
        PlanTasksListView.SelectionMode = ListViewSelectionMode.Multiple;
        if (initialItem is not null && !PlanTasksListView.SelectedItems.Contains(initialItem))
        {
            PlanTasksListView.SelectedItems.Add(initialItem);
        }

        SyncListSelectionVisuals(PlanTasksListView);
        UpdateBatchBarVisuals();
    }

    private void ExitMultiSelectMode()
    {
        if (!_isMultiSelectMode && PlanTasksListView.SelectionMode != ListViewSelectionMode.Multiple)
        {
            BatchActionBar.Visibility = Visibility.Collapsed;
            return;
        }

        _isMultiSelectMode = false;
        MultiSelectToggle.IsChecked = false;
        PlanTasksListView.SelectedItems.Clear();
        PlanTasksListView.SelectionMode = ListViewSelectionMode.Single;
        SyncListSelectionVisuals(PlanTasksListView);
        BatchActionBar.Visibility = Visibility.Collapsed;
    }

    private List<TaskListDisplayItem> GetSelectedBatchItems() =>
        PlanTasksListView.SelectedItems.OfType<TaskListDisplayItem>().ToList();

    private void UpdateBatchBarVisuals()
    {
        if (!_isMultiSelectMode)
        {
            BatchActionBar.Visibility = Visibility.Collapsed;
            return;
        }

        int count = PlanTasksListView.SelectedItems.Count;
        BatchCountText.Text = $"已选 {count} 项";
        BatchActionBar.Visibility = count > 0 ? Visibility.Visible : Visibility.Collapsed;
    }

    private void TaskRow_SelectModeRequested(object? sender, TaskRowActionArgs e)
    {
        TaskListDisplayItem? item = ViewModel.Tasks.FirstOrDefault(t => t.TaskId == e.TaskId);
        EnterMultiSelectMode(item);
    }

    private void BatchComplete_Click(object sender, RoutedEventArgs e)
    {
        List<string> ids = GetSelectedBatchItems().Select(t => t.TaskId).ToList();
        if (ids.Count == 0) return;
        ExitMultiSelectMode();
        UiSafe.Run(() => ViewModel.BatchCompleteAsync(ids), "批量完成");
    }

    private void BatchSnooze_Click(object sender, RoutedEventArgs e)
    {
        List<string> ids = GetSelectedBatchItems().Select(t => t.TaskId).ToList();
        if (ids.Count == 0) return;

        long nowMs = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
        string tz = TimeZoneHelper.GetDefaultIanaTimeZoneId();
        var menu = new MenuFlyout { Placement = FlyoutPlacementMode.Top };

        void AddOption(string label, long targetMs, int? mins = null)
        {
            var mi = new MenuFlyoutItem { Text = label };
            mi.Click += (_, _) =>
            {
                ExitMultiSelectMode();
                UiSafe.Run(() => ViewModel.BatchSnoozeAsync(ids, targetMs, mins), "批量推迟");
            };
            menu.Items.Add(mi);
        }

        AddOption("10 分钟后", nowMs + 10 * 60_000L, 10);
        AddOption("1 小时后", nowMs + 60 * 60_000L, 60);
        AddOption(ReminderStateMachine.GetSnoozeTonightLabel(nowMs, tz), ReminderStateMachine.ComputeSnoozeTonightMs(nowMs, tz));
        AddOption(ReminderStateMachine.GetTomorrowMorningLabel(nowMs, tz), ReminderStateMachine.ComputeSnoozeTomorrowMorningMs(nowMs, tz));
        menu.ShowAt(BatchSnoozeBtn);
    }

    private void BatchTag_Click(object sender, RoutedEventArgs e)
    {
        List<string> ids = GetSelectedBatchItems().Select(t => t.TaskId).ToList();
        if (ids.Count == 0) return;

        var menu = new MenuFlyout { Placement = FlyoutPlacementMode.Top };
        if (ViewModel.AllTagsSnapshot.Count == 0)
        {
            menu.Items.Add(new MenuFlyoutItem { Text = "暂无可用标签", IsEnabled = false });
        }
        else
        {
            foreach (TagItem tag in ViewModel.AllTagsSnapshot)
            {
                TagItem captured = tag;
                var mi = new MenuFlyoutItem { Text = captured.Name };
                mi.Click += (_, _) =>
                {
                    ExitMultiSelectMode();
                    UiSafe.Run(() => ViewModel.BatchAssignTagAsync(ids, captured), "批量打标签");
                };
                menu.Items.Add(mi);
            }
        }

        menu.Items.Add(new MenuFlyoutSeparator());
        var manage = new MenuFlyoutItem { Text = "管理标签…" };
        manage.Click += (_, _) => UiSafe.Run(OpenTagManagerAsync, "管理标签");
        menu.Items.Add(manage);
        menu.ShowAt(BatchTagBtn);
    }

    private void BatchArchive_Click(object sender, RoutedEventArgs e)
    {
        List<string> ids = GetSelectedBatchItems().Select(t => t.TaskId).ToList();
        if (ids.Count == 0) return;
        bool targetArchived = !ViewModel.ArchivedOnly;
        ExitMultiSelectMode();
        UiSafe.Run(() => ViewModel.BatchSetArchivedAsync(ids, targetArchived), targetArchived ? "批量归档" : "批量恢复");
    }

    private void BatchDelete_Click(object sender, RoutedEventArgs e)
    {
        List<TaskListDisplayItem> selected = GetSelectedBatchItems();
        if (selected.Count == 0) return;

        List<string> ids = selected.Select(t => t.TaskId).ToList();
        if (ids.Count == 1)
        {
            string title = selected[0].Title;
            ExitMultiSelectMode();
            UiSafe.Run(() => ViewModel.DeleteTaskAsync(ids[0], title), "删除任务");
            return;
        }

        // F-04: Batch deletion of >= 2 tasks requires ContentDialog confirmation!
        UiSafe.Run(async () =>
        {
            var dialog = new ContentDialog
            {
                Title = $"确认删除 {ids.Count} 项任务？",
                Content = $"将删除所选的 {ids.Count} 项任务及其后续提醒（删除后可在 8 秒内按 Ctrl+Z 撤销）。",
                PrimaryButtonText = "删除",
                CloseButtonText = "取消",
                DefaultButton = ContentDialogButton.Close
            };
            ContentDialogResult? res = await _dialogService.ShowAsync(dialog, this);
            if (res == ContentDialogResult.Primary)
            {
                ExitMultiSelectMode();
                await ViewModel.BatchDeleteAsync(ids);
            }
        }, "批量删除");
    }

    private void BatchCancel_Click(object sender, RoutedEventArgs e) => ExitMultiSelectMode();

    // =========================================================================
    // I-11 / F-03 / F-04: Keyboard Navigation
    // =========================================================================

    private void PageRootGrid_PreviewKeyDown(object sender, KeyRoutedEventArgs e)
    {
        object? focused = XamlRoot is not null ? FocusManager.GetFocusedElement(XamlRoot) : null;
        if (focused is TextBox or PasswordBox or RichEditBox or NumberBox or AutoSuggestBox)
        {
            return;
        }

        CoreVirtualKeyStates ctrl = InputKeyboardSource.GetKeyStateForCurrentThread(VirtualKey.Control);
        bool isCtrl = (ctrl & CoreVirtualKeyStates.Down) == CoreVirtualKeyStates.Down;

        if (e.Key == VirtualKey.Escape)
        {
            if (_isMultiSelectMode)
            {
                e.Handled = true;
                ExitMultiSelectMode();
                return;
            }

            if (!string.IsNullOrEmpty(_selectedTaskId))
            {
                e.Handled = true;
                CloseDetailPane();
                return;
            }
        }

        // F-04: Ctrl+A selects all items in All segment!
        if (isCtrl && e.Key == VirtualKey.A && ViewModel.ActiveSegment == PlanSegment.All && ViewModel.Tasks.Count > 0)
        {
            e.Handled = true;
            EnterMultiSelectMode();
            PlanTasksListView.SelectAll();
            SyncListSelectionVisuals(PlanTasksListView);
            UpdateBatchBarVisuals();
            return;
        }

        if (_isMultiSelectMode) return;

        TaskListDisplayItem? selectedTask = PlanTasksListView.SelectedItem as TaskListDisplayItem
            ?? InboxListView.SelectedItem as TaskListDisplayItem;
        if (selectedTask is null) return;

        if (isCtrl && e.Key == VirtualKey.Enter)
        {
            e.Handled = true;
            UiSafe.Run(() => OpenEditTaskAsync(selectedTask.Task), "编辑任务");
        }
        else if (e.Key == VirtualKey.Enter)
        {
            e.Handled = true;
            UiSafe.Run(() => OpenDetailAsync(selectedTask.TaskId, selectedTask.NextOccurrence?.Id), "查看详情");
        }
        else if (e.Key == VirtualKey.Space && selectedTask.CanQuickCheck && selectedTask.NextOccurrence is not null)
        {
            e.Handled = true;
            UiSafe.Run(() => ViewModel.CompleteOccurrenceAsync(selectedTask.NextOccurrence.Id, selectedTask.Title), "完成任务");
        }
        else if (e.Key == VirtualKey.S && selectedTask.NextOccurrence is not null && !selectedTask.IsInbox && !selectedTask.IsTimer)
        {
            e.Handled = true;
            UiSafe.Run(() => ViewModel.SnoozeOccurrenceAsync(selectedTask.NextOccurrence, "10m", 10), "推迟 10 分钟");
        }
        else if (e.Key == VirtualKey.T && selectedTask.NextOccurrence is not null && !selectedTask.IsInbox && !selectedTask.IsTimer)
        {
            e.Handled = true;
            UiSafe.Run(() => ViewModel.SnoozeOccurrenceAsync(selectedTask.NextOccurrence, "tonight"), "推迟到今晚");
        }
        else if (e.Key == VirtualKey.R && !selectedTask.IsTimer)
        {
            e.Handled = true;
            FrameworkElement anchor =
                PlanTasksListView.ContainerFromItem(selectedTask) as FrameworkElement
                ?? InboxListView.ContainerFromItem(selectedTask) as FrameworkElement
                ?? PageRootGrid;
            OpenRescheduleForTask(anchor, selectedTask.Task, selectedTask.NextOccurrence);
        }
        else if (e.Key == VirtualKey.Delete)
        {
            e.Handled = true;
            CloseDetailPane();
            UiSafe.Run(() => ViewModel.DeleteTaskAsync(selectedTask.TaskId, selectedTask.Title), "删除任务");
        }
    }

    // =========================================================================
    // Selection, Detail Pane & TaskRow Events
    // =========================================================================

    private void UpcomingRepeater_ElementPrepared(ItemsRepeater sender, ItemsRepeaterElementPreparedEventArgs args)
    {
        if (args.Element is TaskRow row)
        {
            int count = sender.ItemsSourceView?.Count ?? 0;
            row.ShowDivider = args.Index < count - 1;
        }
    }

    private void PlanListView_ContainerContentChanging(ListViewBase sender, ContainerContentChangingEventArgs args)
    {
        if (args.ItemContainer is ListViewItem container && container.ContentTemplateRoot is TaskRow row)
        {
            bool isSelected = sender.SelectionMode == ListViewSelectionMode.Multiple
                ? sender.SelectedItems.Contains(args.Item)
                : ReferenceEquals(sender.SelectedItem, args.Item);
            row.IsSelectedRow = isSelected;
            row.ShowDivider = args.ItemIndex < sender.Items.Count - 1;
        }
    }

    private static void SyncListSelectionVisuals(ListView listView)
    {
        bool multi = listView.SelectionMode == ListViewSelectionMode.Multiple;
        int count = listView.Items.Count;
        for (int i = 0; i < count; i++)
        {
            if (listView.ContainerFromIndex(i) is ListViewItem container &&
                container.ContentTemplateRoot is TaskRow row)
            {
                object item = listView.Items[i];
                row.IsSelectedRow = multi
                    ? listView.SelectedItems.Contains(item)
                    : ReferenceEquals(listView.SelectedItem, item);
                row.ShowDivider = i < count - 1;
            }
        }
    }

    private void PlanTasksListView_SelectionChanged(object sender, SelectionChangedEventArgs e)
    {
        if (sender is ListView changedList)
        {
            SyncListSelectionVisuals(changedList);
        }

        if (_isMultiSelectMode)
        {
            UpdateBatchBarVisuals();
            return;
        }

        if (sender is not ListView lv || lv.SelectedItem is not TaskListDisplayItem selected)
        {
            return;
        }

        // Ctrl+Click in All segment automatically enters multi-select mode!
        if (ReferenceEquals(lv, PlanTasksListView))
        {
            CoreVirtualKeyStates ctrl = InputKeyboardSource.GetKeyStateForCurrentThread(VirtualKey.Control);
            if ((ctrl & CoreVirtualKeyStates.Down) == CoreVirtualKeyStates.Down)
            {
                EnterMultiSelectMode(selected);
                return;
            }
        }

        _selectedTaskId = selected.TaskId;
        _selectedOccurrence = selected.NextOccurrence;
        if (CanShowInlineDetailPane)
        {
            UiSafe.Run(() => OpenInlineDetailDeduplicatedAsync(selected.TaskId, selected.NextOccurrence?.Id), "加载详情");
        }
    }

    private void TaskRow_RowClicked(object? sender, TaskRowActionArgs e)
    {
        if (_isMultiSelectMode)
        {
            // ListView(SelectionMode=Multiple) already toggled selection natively on tap.
            return;
        }

        UiSafe.Run(() => OpenDetailAsync(e.TaskId, e.OccurrenceId), "查看详情");
    }

    private async Task OpenInlineDetailDeduplicatedAsync(string taskId, string? occurrenceId)
    {
        string key = $"{taskId}|{occurrenceId ?? string.Empty}";
        long nowTicks = Environment.TickCount64;
        if (DetailPane.Visibility == Visibility.Visible &&
            string.Equals(_lastInlineDetailKey, key, StringComparison.Ordinal) &&
            nowTicks - _lastInlineDetailTicks < 400)
        {
            return;
        }

        _lastInlineDetailKey = key;
        _lastInlineDetailTicks = nowTicks;

        bool wasHidden = DetailPane.Visibility != Visibility.Visible;
        DetailPaneColumn.Width = new GridLength(InlineDetailPaneWidth);
        DetailPane.Visibility = Visibility.Visible;
        if (wasHidden)
        {
            MotionHelper.AnimateSlideInFromRight(DetailPane, offsetX: 32, durationMs: 220);
        }

        await DetailPane.LoadTaskAsync(taskId, occurrenceId);
    }

    private void TaskRow_RowDoubleClicked(object? sender, TaskRowActionArgs e)
    {
        if (_isMultiSelectMode) return;
        UiSafe.Run(() => OpenEditTaskAsync(e.Task), "编辑任务");
    }

    public async Task OpenDetailAsync(string taskId, string? occurrenceId = null)
    {
        _selectedTaskId = taskId;
        if (CanShowInlineDetailPane)
        {
            await OpenInlineDetailDeduplicatedAsync(taskId, occurrenceId);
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
        _selectedTaskId = null;
        _selectedOccurrence = null;
        _lastInlineDetailKey = null;
        if (!_isMultiSelectMode)
        {
            PlanTasksListView.SelectedItem = null;
            InboxListView.SelectedItem = null;
            SyncListSelectionVisuals(PlanTasksListView);
            SyncListSelectionVisuals(InboxListView);
        }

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

    private void TaskRow_RescheduleRequested(object? sender, TaskRowActionArgs e) =>
        OpenRescheduleForTask(e.Anchor, e.Task, e.Occurrence);

    private void OpenRescheduleForTask(FrameworkElement anchor, TaskItem task, Occurrence? occurrence)
    {
        if (task.TriggerType == TriggerType.Inbox)
        {
            RescheduleFlyoutHelper.ShowScheduleInboxFlyout(anchor, task, async targetMs =>
            {
                await ViewModel.ScheduleInboxAsync(task.Id, task.Title, targetMs);
            });
            return;
        }

        if (occurrence is null) return;
        RescheduleFlyoutHelper.ShowRescheduleFlyout(anchor, task, occurrence, async (targetMs, alsoUpdateTask) =>
        {
            await ViewModel.RescheduleOccurrenceAsync(task, occurrence, targetMs, alsoUpdateTask);
        });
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
        if (_selectedTaskId == e.TaskId)
        {
            CloseDetailPane();
        }

        UiSafe.Run(() => ViewModel.DeleteTaskAsync(e.TaskId, e.Title), "删除任务");
    }

    private void TaskRow_TagFilterClicked(object? sender, TagBadgeItem badge) => ApplyTagFilter(badge.Id);

    private void ApplyTagFilter(string tagId)
    {
        if (ViewModel.ActiveSegment is PlanSegment.Upcoming or PlanSegment.Completed)
        {
            ViewModel.ActiveSegment = PlanSegment.All;
        }

        ViewModel.SelectedTagId = tagId;
        SyncAllFilterControlsFromVm();
        UiSafe.Run(() => ViewModel.LoadAsync(), "按标签筛选");
    }
}
