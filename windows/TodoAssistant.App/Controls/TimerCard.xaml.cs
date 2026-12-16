using System.ComponentModel;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Automation;
using Microsoft.UI.Xaml.Controls;
using TodoAssistant.App.ViewModels;

namespace TodoAssistant.App.Controls;

/// <summary>
/// U-10 / U-17 / F-24 / N-59: Unified countdown timer card shared identically between TodayPage and TimerPage.
/// Features 72px progress ring, 36px Tabular readout, +5 / +10 / 完成 / 取消 actions,
/// overtime danger highlight with breathing pulse, and full UIA AutomationProperties.Name.
/// </summary>
public sealed partial class TimerCard : UserControl
{
    public static readonly DependencyProperty TimerItemProperty =
        DependencyProperty.Register(
            nameof(TimerItem),
            typeof(ActiveTimerDisplayItem),
            typeof(TimerCard),
            new PropertyMetadata(null, OnTimerItemChanged));

    public static readonly DependencyProperty IsCompactProperty =
        DependencyProperty.Register(
            nameof(IsCompact),
            typeof(bool),
            typeof(TimerCard),
            new PropertyMetadata(false, OnIsCompactChanged));

    public event EventHandler<ActiveTimerDisplayItem>? ExtendFiveRequested;
    public event EventHandler<ActiveTimerDisplayItem>? ExtendTenRequested;
    public event EventHandler<ActiveTimerDisplayItem>? CompleteRequested;
    public event EventHandler<ActiveTimerDisplayItem>? CancelRequested;
    public event EventHandler<ActiveTimerDisplayItem>? FloatRequested;

    private ActiveTimerDisplayItem? _subscribedItem;
    private bool _breathingActive;

    public ActiveTimerDisplayItem? TimerItem
    {
        get => (ActiveTimerDisplayItem?)GetValue(TimerItemProperty);
        set => SetValue(TimerItemProperty, value);
    }

    public bool IsCompact
    {
        get => (bool)GetValue(IsCompactProperty);
        set => SetValue(IsCompactProperty, value);
    }

    public TimerCard()
    {
        InitializeComponent();
        ActualThemeChanged += (_, _) => SyncFromItem();
        SizeChanged += (_, _) => ApplyCompactLayout();
        Loaded += (_, _) =>
        {
            AttachItemIfNeeded();
            ApplyCompactLayout();
            SyncFromItem();
        };
        Unloaded += (_, _) =>
        {
            DetachItem();
            StopBreathingIfNeeded();
        };
    }

    private static void OnIsCompactChanged(DependencyObject d, DependencyPropertyChangedEventArgs e)
    {
        if (d is TimerCard card)
        {
            card.ApplyCompactLayout();
        }
    }

    private void ApplyCompactLayout()
    {
        bool useCompact = IsCompact || (ActualWidth > 0 && ActualWidth < 640);
        if (useCompact)
        {
            CardBorder.Padding = new Thickness(14, 12, 14, 12);
            CardContentGrid.ColumnSpacing = 12;
            RingContainer.Width = 52;
            RingContainer.Height = 52;
            NormalRing.Width = 52;
            NormalRing.Height = 52;
            OverdueRing.Width = 52;
            OverdueRing.Height = 52;
            RingGlyph.FontSize = 16;

            RemainingBlock.FontSize = 24;
            Grid.SetRow(RemainingBlock, 0);
            Grid.SetColumn(RemainingBlock, 2);
            Grid.SetColumnSpan(RemainingBlock, 2);

            Grid.SetRow(ActionsPanel, 1);
            Grid.SetColumn(ActionsPanel, 0);
            Grid.SetColumnSpan(ActionsPanel, 4);
        }
        else
        {
            CardBorder.Padding = new Thickness(18, 16, 18, 16);
            CardContentGrid.ColumnSpacing = 16;
            RingContainer.Width = 72;
            RingContainer.Height = 72;
            NormalRing.Width = 72;
            NormalRing.Height = 72;
            OverdueRing.Width = 72;
            OverdueRing.Height = 72;
            RingGlyph.FontSize = 20;

            RemainingBlock.ClearValue(TextBlock.FontSizeProperty);
            Grid.SetRow(RemainingBlock, 0);
            Grid.SetColumn(RemainingBlock, 2);
            Grid.SetColumnSpan(RemainingBlock, 1);

            Grid.SetRow(ActionsPanel, 0);
            Grid.SetColumn(ActionsPanel, 3);
            Grid.SetColumnSpan(ActionsPanel, 1);
        }
    }

    private static void OnTimerItemChanged(DependencyObject d, DependencyPropertyChangedEventArgs e)
    {
        if (d is TimerCard card)
        {
            card.DetachItem();
            if (e.NewValue is ActiveTimerDisplayItem item)
            {
                card._subscribedItem = item;
                item.PropertyChanged += card.OnItemPropertyChanged;
            }

            card.SyncFromItem();
        }
    }

    private void AttachItemIfNeeded()
    {
        if (_subscribedItem is null && TimerItem is ActiveTimerDisplayItem item)
        {
            _subscribedItem = item;
            item.PropertyChanged += OnItemPropertyChanged;
        }
    }

    private void DetachItem()
    {
        if (_subscribedItem is not null)
        {
            _subscribedItem.PropertyChanged -= OnItemPropertyChanged;
            _subscribedItem = null;
        }
    }

    private void OnItemPropertyChanged(object? sender, PropertyChangedEventArgs e)
    {
        SyncFromItem();
    }

    private void SyncFromItem()
    {
        ActiveTimerDisplayItem? item = TimerItem;
        if (item is null)
        {
            StopBreathingIfNeeded();
            return;
        }

        TitleText.Text = item.Title;
        TargetTimeBlock.Text = item.TargetTimeText;
        StatusBadge.Text = item.StatusText;
        StatusBadge.Tone = item.StatusTone;

        AckBadge.Visibility = item.HasAckBadge ? Visibility.Visible : Visibility.Collapsed;
        AckBadge.Text = item.AckBadgeText;
        AckBadge.Tone = item.AckTone;

        RemainingBlock.Text = item.RemainingText;
        NormalRing.Value = item.ProgressPercent;

        bool overdue = item.IsOverdue;
        NormalRing.Visibility = overdue ? Visibility.Collapsed : Visibility.Visible;
        OverdueRing.Visibility = overdue ? Visibility.Visible : Visibility.Collapsed;
        OverdueBorder.Visibility = overdue ? Visibility.Visible : Visibility.Collapsed;
        RingGlyph.Foreground = ThemeResourceLookup.GetBrush(this, overdue ? "DangerPrimaryBrush" : "WarningPrimaryBrush");
        RemainingBlock.Foreground = ThemeResourceLookup.GetBrush(this, overdue ? "DangerPrimaryBrush" : "TextPrimaryBrush");

        if (overdue && !_breathingActive)
        {
            _breathingActive = true;
            MotionHelper.StartBreathingOpacity(OverdueBorder, minOpacity: 0.35f, cycleMs: 1400);
        }
        else if (!overdue && _breathingActive)
        {
            StopBreathingIfNeeded();
        }

        // U-14: Accessible AutomationProperties names bound dynamically to task title.
        AutomationProperties.SetName(Extend5Button, $"延长「{item.Title}」5 分钟");
        AutomationProperties.SetName(Extend10Button, $"延长「{item.Title}」10 分钟");
        AutomationProperties.SetName(DoneButton, $"完成计时「{item.Title}」");
        AutomationProperties.SetName(FloatButton, $"悬浮显示计时「{item.Title}」");
        AutomationProperties.SetName(CancelButton, $"取消计时「{item.Title}」");
    }

    private void StopBreathingIfNeeded()
    {
        if (_breathingActive)
        {
            _breathingActive = false;
            MotionHelper.StopBreathingOpacity(OverdueBorder);
        }
    }

    private void Extend5_Click(object sender, RoutedEventArgs e)
    {
        if (TimerItem is not null) ExtendFiveRequested?.Invoke(this, TimerItem);
    }

    private void Extend10_Click(object sender, RoutedEventArgs e)
    {
        if (TimerItem is not null) ExtendTenRequested?.Invoke(this, TimerItem);
    }

    private void Done_Click(object sender, RoutedEventArgs e)
    {
        if (TimerItem is not null) CompleteRequested?.Invoke(this, TimerItem);
    }

    private void Cancel_Click(object sender, RoutedEventArgs e)
    {
        if (TimerItem is not null) CancelRequested?.Invoke(this, TimerItem);
    }

    private void Float_Click(object sender, RoutedEventArgs e)
    {
        if (TimerItem is not null) FloatRequested?.Invoke(this, TimerItem);
    }
}
