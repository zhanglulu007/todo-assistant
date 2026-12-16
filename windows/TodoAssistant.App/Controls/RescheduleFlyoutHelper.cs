using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Automation;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Controls.Primitives;
using Microsoft.UI.Xaml.Input;
using TodoAssistant.App.Services;
using TodoAssistant.Core.Ai;
using TodoAssistant.Core.Models;
using TodoAssistant.Core.Recurrence;
using TodoAssistant.Presentation;
using Windows.System;

namespace TodoAssistant.App.Controls;

/// <summary>
/// F-03: Reusable arbitrary date/time reschedule ("改到…") and inbox scheduling ("安排…") flyout
/// with CalendarDatePicker, quick time chips (09:00 / 12:00 / 15:00 / 18:00 / 20:00), custom TimePicker,
/// live natural-language input ("下周一上午"), and optional "同时修改任务时间" checkbox for Once/Deadline tasks.
/// </summary>
public static class RescheduleFlyoutHelper
{
    private static readonly (string Label, int Hour, int Minute)[] TimeChips =
    [
        ("09:00", 9, 0),
        ("12:00", 12, 0),
        ("15:00", 15, 0),
        ("18:00", 18, 0),
        ("20:00", 20, 0)
    ];

    public static void ShowRescheduleFlyout(
        FrameworkElement anchor,
        TaskItem task,
        Occurrence occurrence,
        Func<long, bool, Task> onConfirmedAsync)
    {
        bool canAlsoUpdateTask = task.TriggerType is TriggerType.Once or TriggerType.Deadline;
        long initialMs = occurrence.SnoozeUntilMs ?? occurrence.ScheduledAtMs ?? DateTimeOffset.UtcNow.AddHours(1).ToUnixTimeMilliseconds();
        ShowCoreFlyout(
            anchor: anchor,
            headerText: $"改到任意时间 · {task.Title}",
            confirmButtonText: "确定改期",
            initialTargetMs: initialMs,
            showAlsoUpdateTaskCheckbox: canAlsoUpdateTask,
            defaultAlsoUpdateTask: false,
            onConfirmedAsync: onConfirmedAsync);
    }

    public static void ShowScheduleInboxFlyout(
        FrameworkElement anchor,
        TaskItem task,
        Func<long, Task> onConfirmedAsync)
    {
        long nowMs = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
        string tz = TimeZoneHelper.GetDefaultIanaTimeZoneId();
        var (_, defaultMs, _) = DefaultScheduleCalculator.ComputeQuickAddPreset(DefaultScheduleCalculator.PresetOneHour, nowMs, tz);
        long initialMs = defaultMs ?? (nowMs + 60 * 60_000L);

        ShowCoreFlyout(
            anchor: anchor,
            headerText: $"安排提醒时间 · {task.Title}",
            confirmButtonText: "确定安排",
            initialTargetMs: initialMs,
            showAlsoUpdateTaskCheckbox: false,
            defaultAlsoUpdateTask: false,
            onConfirmedAsync: (targetMs, _) => onConfirmedAsync(targetMs));
    }

    private static void ShowCoreFlyout(
        FrameworkElement anchor,
        string headerText,
        string confirmButtonText,
        long initialTargetMs,
        bool showAlsoUpdateTaskCheckbox,
        bool defaultAlsoUpdateTask,
        Func<long, bool, Task> onConfirmedAsync)
    {
        var flyout = new Flyout
        {
            Placement = FlyoutPlacementMode.BottomEdgeAlignedRight
        };

        DateTimeOffset initialLocal = DateTimeOffset.FromUnixTimeMilliseconds(initialTargetMs).ToLocalTime();
        if (initialLocal < DateTimeOffset.Now.AddMinutes(1))
        {
            initialLocal = DateTimeOffset.Now.AddHours(1);
            initialLocal = new DateTimeOffset(initialLocal.Year, initialLocal.Month, initialLocal.Day, initialLocal.Hour, (initialLocal.Minute / 5) * 5, 0, initialLocal.Offset);
        }

        var root = new StackPanel { Spacing = 10, Width = 316 };

        root.Children.Add(new TextBlock
        {
            Text = headerText,
            Style = Application.Current.Resources["ItemTitleStyle"] as Style,
            MaxLines = 1
        });

        // Natural language quick input
        var nlBox = new TextBox
        {
            PlaceholderText = "自然语言：如“下周一上午”、“明天 15:30”、“2 小时后”",
            CornerRadius = new CornerRadius(8)
        };
        AutomationProperties.SetName(nlBox, "自然语言改期输入");

        var nlPreview = new TextBlock
        {
            Style = Application.Current.Resources["CaptionTextStyle"] as Style,
            Foreground = ThemeResourceLookup.GetBrush(anchor, "AccentSoftFgBrush"),
            Visibility = Visibility.Collapsed
        };

        // Date picker
        var datePicker = new CalendarDatePicker
        {
            Header = "日期",
            Date = initialLocal,
            HorizontalAlignment = HorizontalAlignment.Stretch
        };
        AutomationProperties.SetName(datePicker, "选择改期日期");

        // Time chips
        var chipPanel = new FlowWrapPanel { HorizontalSpacing = 6, VerticalSpacing = 6 };
        var timePicker = new TimePicker
        {
            Header = "时间",
            ClockIdentifier = "24HourClock",
            Time = new TimeSpan(initialLocal.Hour, initialLocal.Minute, 0),
            HorizontalAlignment = HorizontalAlignment.Left
        };
        AutomationProperties.SetName(timePicker, "选择改期时间");

        long? nlResolvedMs = null;

        void SyncPreviewFromPickers()
        {
            if (nlResolvedMs.HasValue)
            {
                return;
            }

            if (datePicker.Date.HasValue)
            {
                DateTimeOffset d = datePicker.Date.Value;
                TimeSpan t = timePicker.Time;
                DateOnly localDate = DateOnly.FromDateTime(d.DateTime);
                long targetMs = TimeZoneHelper.LocalDateTimeToUtcMs(localDate, t.Hours * 60 + t.Minutes, TimeZoneInfo.Local);
                nlPreview.Text = $"目标：{RelativeTimeFormatter.FormatRelativeDateTime(targetMs)}";
                nlPreview.Foreground = ThemeResourceLookup.GetBrush(anchor, "AccentSoftFgBrush");
                nlPreview.Visibility = Visibility.Visible;
            }
        }

        foreach (var (label, h, m) in TimeChips)
        {
            int capturedH = h;
            int capturedM = m;
            var chip = new Button
            {
                Content = label,
                Style = Application.Current.Resources["IosChipButtonStyle"] as Style,
                Padding = new Thickness(9, 4, 9, 4)
            };
            AutomationProperties.SetName(chip, $"快速设为 {label}");
            chip.Click += (_, _) =>
            {
                nlResolvedMs = null;
                nlBox.Text = string.Empty;
                timePicker.Time = new TimeSpan(capturedH, capturedM, 0);
                SyncPreviewFromPickers();
            };
            chipPanel.Children.Add(chip);
        }

        bool syncingPickersFromNl = false;

        nlBox.TextChanged += (_, _) =>
        {
            string txt = nlBox.Text?.Trim() ?? string.Empty;
            if (string.IsNullOrEmpty(txt))
            {
                nlResolvedMs = null;
                SyncPreviewFromPickers();
                return;
            }

            long nowMs = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
            string tz = TimeZoneHelper.GetDefaultIanaTimeZoneId();
            nlResolvedMs = OfflineNaturalLanguageParser.ParseRescheduleTargetMs(txt, nowMs, tz);
            if (nlResolvedMs.HasValue)
            {
                DateTimeOffset parsedLocal = DateTimeOffset.FromUnixTimeMilliseconds(nlResolvedMs.Value).ToLocalTime();
                syncingPickersFromNl = true;
                try
                {
                    datePicker.Date = parsedLocal;
                    timePicker.Time = new TimeSpan(parsedLocal.Hour, parsedLocal.Minute, 0);
                }
                finally
                {
                    syncingPickersFromNl = false;
                }

                nlPreview.Text = $"已识别：{RelativeTimeFormatter.FormatRelativeDateTime(nlResolvedMs.Value)}";
                nlPreview.Foreground = ThemeResourceLookup.GetBrush(anchor, "AccentSoftFgBrush");
                nlPreview.Visibility = Visibility.Visible;
            }
            else
            {
                nlPreview.Text = "暂未识别到具体时间，请直接使用下方日历与时间选择";
                nlPreview.Foreground = ThemeResourceLookup.GetBrush(anchor, "TextTertiaryBrush");
                nlPreview.Visibility = Visibility.Visible;
            }
        };

        datePicker.DateChanged += (_, _) =>
        {
            if (syncingPickersFromNl) return;
            nlResolvedMs = null;
            SyncPreviewFromPickers();
        };
        timePicker.TimeChanged += (_, _) =>
        {
            if (syncingPickersFromNl) return;
            nlResolvedMs = null;
            SyncPreviewFromPickers();
        };

        CheckBox? alsoUpdateBox = null;
        if (showAlsoUpdateTaskCheckbox)
        {
            alsoUpdateBox = new CheckBox
            {
                Content = "同时修改任务本身时间",
                IsChecked = defaultAlsoUpdateTask,
                MinWidth = 0
            };
            AutomationProperties.SetName(alsoUpdateBox, "同时修改任务本身时间");
        }

        long ComputeFinalTargetMs()
        {
            if (nlResolvedMs.HasValue)
            {
                return nlResolvedMs.Value;
            }

            DateTimeOffset d = datePicker.Date ?? DateTimeOffset.Now;
            TimeSpan t = timePicker.Time;
            DateOnly localDate = DateOnly.FromDateTime(d.DateTime);
            return TimeZoneHelper.LocalDateTimeToUtcMs(localDate, t.Hours * 60 + t.Minutes, TimeZoneInfo.Local);
        }

        void Submit()
        {
            long targetMs = ComputeFinalTargetMs();
            bool alsoUpdate = alsoUpdateBox?.IsChecked == true;
            flyout.Hide();
            UiSafe.Run(() => onConfirmedAsync(targetMs, alsoUpdate), "改期提醒");
        }

        nlBox.PreviewKeyDown += (_, e) =>
        {
            if (e.Key == VirtualKey.Enter)
            {
                e.Handled = true;
                Submit();
            }
        };

        var actionsRow = new Grid { ColumnSpacing = 8 };
        actionsRow.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });
        actionsRow.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });

        var cancelBtn = new Button
        {
            Content = "取消",
            HorizontalAlignment = HorizontalAlignment.Stretch,
            CornerRadius = new CornerRadius(8)
        };
        AutomationProperties.SetName(cancelBtn, "取消改期");
        cancelBtn.Click += (_, _) => flyout.Hide();
        Grid.SetColumn(cancelBtn, 0);

        var confirmBtn = new Button
        {
            Content = confirmButtonText,
            HorizontalAlignment = HorizontalAlignment.Stretch,
            Style = Application.Current.Resources["IosPrimaryButtonStyle"] as Style
        };
        AutomationProperties.SetName(confirmBtn, confirmButtonText);
        confirmBtn.Click += (_, _) => Submit();
        Grid.SetColumn(confirmBtn, 1);

        actionsRow.Children.Add(cancelBtn);
        actionsRow.Children.Add(confirmBtn);

        root.Children.Add(nlBox);
        root.Children.Add(nlPreview);
        root.Children.Add(datePicker);
        root.Children.Add(chipPanel);
        root.Children.Add(timePicker);
        if (alsoUpdateBox is not null)
        {
            root.Children.Add(alsoUpdateBox);
        }

        root.Children.Add(actionsRow);
        SyncPreviewFromPickers();

        flyout.Content = root;
        flyout.ShowAt(anchor);
    }
}
