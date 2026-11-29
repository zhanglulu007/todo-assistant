using Microsoft.Extensions.DependencyInjection;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Input;
using Microsoft.UI.Xaml.Navigation;
using TodoAssistant.App.Controls;
using TodoAssistant.App.Services;
using TodoAssistant.App.ViewModels;
using TodoAssistant.Core.Data;
using TodoAssistant.Core.Models;
using TodoAssistant.Core.Settings;

namespace TodoAssistant.App.Views;

public sealed partial class TimerPage : Page, IRefreshablePage
{
    private readonly ReminderOrchestratorService _orchestrator;
    private readonly TodoRepository _repository;
    private readonly AppSettings _settings;
    private readonly DispatcherTimer _tickTimer;

    public TimerViewModel ViewModel { get; }

    public TimerPage()
    {
        ViewModel = App.Services.GetRequiredService<TimerViewModel>();
        _orchestrator = App.Services.GetRequiredService<ReminderOrchestratorService>();
        _repository = App.Services.GetRequiredService<TodoRepository>();
        _settings = App.Services.GetRequiredService<AppSettings>();

        InitializeComponent();

        _tickTimer = new DispatcherTimer { Interval = TimeSpan.FromSeconds(1) };
        _tickTimer.Tick += (_, _) => ViewModel.TickTimers();
    }

    public static Visibility BoolToVis(bool value) => value ? Visibility.Visible : Visibility.Collapsed;

    public static Visibility BoolToInverseVis(bool value) => value ? Visibility.Collapsed : Visibility.Visible;

    public Task RefreshAsync() => ViewModel.LoadAsync();

    protected override async void OnNavigatedTo(NavigationEventArgs e)
    {
        base.OnNavigatedTo(e);
        _orchestrator.RemindersUpdated += OnRemindersUpdated;
        _tickTimer.Start();
        await ViewModel.LoadAsync();
    }

    protected override void OnNavigatedFrom(NavigationEventArgs e)
    {
        base.OnNavigatedFrom(e);
        _orchestrator.RemindersUpdated -= OnRemindersUpdated;
        _tickTimer.Stop();
    }

    private void OnRemindersUpdated(object? sender, EventArgs e)
    {
        _ = ViewModel.LoadAsync();
    }

    private void TemplateTile_Loaded(object sender, RoutedEventArgs e)
    {
        if (sender is UIElement el)
        {
            MotionHelper.AttachHoverScale(el, hoverScale: 1.012f, pressScale: 0.99f);
        }
    }

    private async void NewTimerTemplate_Click(object sender, RoutedEventArgs e)
    {
        var dialog = new TaskEditorDialog(_repository, _settings, initialTriggerType: TriggerType.Timer)
        {
            XamlRoot = XamlRoot,
            RequestedTheme = ActualTheme
        };
        await dialog.ShowAsync();
        if (dialog.WasSaved || dialog.WasDeleted || dialog.WasArchiveToggled)
        {
            await ViewModel.LoadAsync();
        }
    }

    private async Task OpenEditTemplateAsync(TaskListDisplayItem item)
    {
        var dialog = new TaskEditorDialog(_repository, _settings, item.Task)
        {
            XamlRoot = XamlRoot,
            RequestedTheme = ActualTheme
        };
        await dialog.ShowAsync();
        if (dialog.WasSaved || dialog.WasDeleted || dialog.WasArchiveToggled)
        {
            await ViewModel.LoadAsync();
        }
    }

    private async void TemplateBody_Tapped(object sender, TappedRoutedEventArgs e)
    {
        if (sender is FrameworkElement { Tag: TaskListDisplayItem item })
        {
            await OpenEditTemplateAsync(item);
        }
    }

    private async void StartTemplate_Click(object sender, RoutedEventArgs e)
    {
        if (sender is FrameworkElement { Tag: TaskListDisplayItem item })
        {
            await ViewModel.StartTimerAsync(item.TaskId, item.Title);
        }
    }

    private async void EditTemplate_Click(object sender, RoutedEventArgs e)
    {
        if (sender is FrameworkElement { Tag: TaskListDisplayItem item })
        {
            await OpenEditTemplateAsync(item);
        }
    }

    private void DeleteTemplate_Click(object sender, RoutedEventArgs e)
    {
        if (sender is FrameworkElement { Tag: TaskListDisplayItem item } anchor)
        {
            ConfirmFlyoutHelper.ShowDestructiveConfirm(
                anchor,
                title: "确认删除此计时模板？",
                description: $"将移除模板「{item.Title}」。",
                confirmText: "确认删除",
                onConfirmedAsync: () => ViewModel.DeleteTemplateAsync(item.TaskId, item.Title));
        }
    }

    private async void ActiveTimerDone_Click(object sender, RoutedEventArgs e)
    {
        if (sender is FrameworkElement { Tag: ActiveTimerDisplayItem item })
        {
            await ViewModel.CompleteTimerAsync(item.OccurrenceId, item.Title);
        }
    }

    private async void ActiveTimerExtend10_Click(object sender, RoutedEventArgs e)
    {
        if (sender is FrameworkElement { Tag: ActiveTimerDisplayItem item })
        {
            await ViewModel.ExtendTenMinutesAsync(item.OccurrenceId);
        }
    }

    private void ActiveTimerCancel_Click(object sender, RoutedEventArgs e)
    {
        if (sender is FrameworkElement { Tag: ActiveTimerDisplayItem item } anchor)
        {
            ConfirmFlyoutHelper.ShowDestructiveConfirm(
                anchor,
                title: "取消进行中的倒计时？",
                description: $"「{item.Title}」的本次倒计时将立即停止。",
                confirmText: "确认取消",
                onConfirmedAsync: () => ViewModel.CancelTimerAsync(item.OccurrenceId, item.Title));
        }
    }

    private async void QuickLaunchTimer_Click(object sender, RoutedEventArgs e)
    {
        if (sender is Button { Tag: string minStr } && int.TryParse(minStr, out int minutes))
        {
            await ViewModel.QuickStartAdHocTimerAsync(minutes);
        }
    }

    private async void StarterTemplate_Click(object sender, RoutedEventArgs e)
    {
        if (sender is Button { Tag: string raw })
        {
            string[] parts = raw.Split('|');
            if (parts.Length == 2 && int.TryParse(parts[1], out int minutes))
            {
                await ViewModel.CreateStarterTemplateAsync(parts[0], minutes);
            }
        }
    }
}
