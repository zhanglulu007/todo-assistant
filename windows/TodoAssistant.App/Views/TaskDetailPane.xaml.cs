using System.Text.RegularExpressions;
using Microsoft.Extensions.DependencyInjection;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Automation;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Controls.Primitives;
using Microsoft.UI.Xaml.Documents;
using Microsoft.UI.Xaml.Input;
using TodoAssistant.App.Controls;
using TodoAssistant.App.Services;
using TodoAssistant.App.ViewModels;
using TodoAssistant.Core.Data;
using TodoAssistant.Core.Identity;
using TodoAssistant.Core.Models;
using TodoAssistant.Core.Recurrence;
using TodoAssistant.Core.Settings;
using TodoAssistant.Core.Sync;
using TodoAssistant.Presentation;
using Windows.System;
using Windows.UI.Text;

namespace TodoAssistant.App.Views;

/// <summary>
/// I-04 / F-02 / F-26 / F-27: Reusable task detail inspector hosted inline as a 420px master-detail right pane
/// (when page width >= 1100px) or inside a ContentDialog on narrow windows.
/// Supports inline title/notes edit, clickable URLs in notes, interactive subtasks, next-5 fires preview,
/// occurrence + action log history timeline with device names, and skipped occurrence recovery.
/// </summary>
public sealed partial class TaskDetailPane : UserControl
{
    private static readonly Regex UrlRegex = new(
        @"https?://[^\s<>""'）)】》\]]+",
        RegexOptions.IgnoreCase | RegexOptions.Compiled);

    private readonly TodoRepository _repository;
    private readonly AppDatabase _database;
    private readonly AppSettings _settings;
    private readonly DispatcherTimer _timerTick;

    private TaskItem? _task;
    private Occurrence? _occurrence;
    private IReadOnlyList<TagItem> _tags = [];
    private ActiveTimerDisplayItem? _runningTimerItem;
    private bool _isEditingNotes;
    private bool _isHostedInDialog;
    private bool _suppressInlineSave;

    public string? CurrentTaskId => _task?.Id;
    public string? CurrentOccurrenceId => _occurrence?.Id;

    public bool IsHostedInDialog
    {
        get => _isHostedInDialog;
        set
        {
            _isHostedInDialog = value;
            ClosePaneButton.Visibility = value ? Visibility.Collapsed : Visibility.Visible;
            PaneSurface.BorderThickness = value ? new Thickness(0) : new Thickness(1, 0, 0, 0);
        }
    }

    public event EventHandler? CloseRequested;
    public event EventHandler? TaskMutated;
    public event EventHandler<TaskItem>? EditRuleRequested;
    public event EventHandler<TagBadgeItem>? TagClicked;

    public TaskDetailPane()
    {
        InitializeComponent();
        _repository = App.Services.GetRequiredService<TodoRepository>();
        _database = App.Services.GetRequiredService<AppDatabase>();
        _settings = App.Services.GetRequiredService<AppSettings>();

        _timerTick = new DispatcherTimer { Interval = TimeSpan.FromSeconds(1) };
        _timerTick.Tick += (_, _) =>
        {
            _runningTimerItem?.UpdateTick(DateTimeOffset.UtcNow.ToUnixTimeMilliseconds());
        };

        Unloaded += (_, _) => _timerTick.Stop();
    }

    public async Task LoadTaskAsync(string taskId, string? occurrenceId = null)
    {
        if (string.IsNullOrWhiteSpace(taskId))
        {
            ShowEmpty();
            return;
        }

        try
        {
            TaskItem? task = await _repository.GetTaskByIdAsync(taskId, includeDeleted: false);
            if (task is null)
            {
                ShowEmpty();
                return;
            }

            IReadOnlyList<TagItem> tags = await _repository.GetTagsForTaskAsync(task.Id);
            IReadOnlyList<Occurrence> occurrences = await _repository.GetOccurrencesForTaskAsync(task.Id, includeDeleted: false);
            IReadOnlyList<ActionLog> logs = await _repository.GetActionLogsForTaskAsync(task.Id, limit: 20);
            IReadOnlyList<SyncPeerRecord> peers = await _database.GetActiveSyncPeersAsync();

            Occurrence? selectedOcc = null;
            if (!string.IsNullOrWhiteSpace(occurrenceId))
            {
                selectedOcc = occurrences.FirstOrDefault(o => string.Equals(o.Id, occurrenceId, StringComparison.Ordinal));
            }

            selectedOcc ??= occurrences
                .Where(o => o.State is OccurrenceState.Pending or OccurrenceState.Fired or OccurrenceState.Snoozed or OccurrenceState.Missed)
                .OrderBy(o => o.SnoozeUntilMs ?? o.ScheduledAtMs ?? long.MaxValue)
                .FirstOrDefault()
                ?? occurrences.OrderByDescending(o => o.ScheduledAtMs ?? o.UpdatedAtMs).FirstOrDefault();

            _task = task;
            _occurrence = selectedOcc;
            _tags = tags;

            var peerNames = new Dictionary<string, string>(StringComparer.Ordinal);
            foreach (SyncPeerRecord peer in peers)
            {
                peerNames[peer.DeviceId] = string.IsNullOrWhiteSpace(peer.DeviceName) ? "配对设备" : peer.DeviceName;
            }

            Render(task, selectedOcc, tags, occurrences, logs, peerNames);
        }
        catch (Exception ex)
        {
            UserFacingErrorInfo err = UserFacingError.From(ex, "加载任务详情");
            MainWindow.ShowErrorBanner(err.FriendlyMessage, technicalDetails: err.TechnicalDetails);
        }
    }

    public void ShowEmpty()
    {
        _task = null;
        _occurrence = null;
        _runningTimerItem = null;
        _timerTick.Stop();
        MainBodyStack.Visibility = Visibility.Collapsed;
        PlaceholderText.Visibility = Visibility.Visible;
    }

    private void Render(
        TaskItem task,
        Occurrence? occ,
        IReadOnlyList<TagItem> tags,
        IReadOnlyList<Occurrence> allOccurrences,
        IReadOnlyList<ActionLog> logs,
        Dictionary<string, string> peerNames)
    {
        PlaceholderText.Visibility = Visibility.Collapsed;
        MainBodyStack.Visibility = Visibility.Visible;
        ArchivedBadge.Visibility = task.Archived ? Visibility.Visible : Visibility.Collapsed;

        _suppressInlineSave = true;
        try
        {
            TitleInlineBox.Text = task.Title;
            NotesEditBox.Text = task.Notes;
        }
        finally
        {
            _suppressInlineSave = false;
        }

        _isEditingNotes = false;
        RenderNotesDisplay(task.Notes);
        NotesDisplayBorder.Visibility = Visibility.Visible;
        NotesEditBox.Visibility = Visibility.Collapsed;
        ToggleNotesEditButton.Content = "编辑";

        // Badges row
        BadgesRow.Children.Clear();
        BadgesRow.Children.Add(new SemanticBadge { Text = task.TriggerType.ToDisplayName(), Tone = "Accent" });
        if (task.AckMode != AckMode.Notify)
        {
            BadgesRow.Children.Add(new SemanticBadge
            {
                Text = task.AckMode.ToDisplayName(),
                Tone = task.AckMode == AckMode.Alarm ? "Danger" : "Warning"
            });
        }

        if (occ is not null && occ.State is OccurrenceState.Missed or OccurrenceState.Snoozed or OccurrenceState.Skipped or OccurrenceState.Done)
        {
            (string statusText, string statusTone) = occ.State switch
            {
                OccurrenceState.Missed => (ActionCopyCatalog.MissedStateLabel, "Danger"),
                OccurrenceState.Snoozed => ("已推迟", "Warning"),
                OccurrenceState.Skipped => ("已跳过", "Neutral"),
                OccurrenceState.Done => ("已完成", "Success"),
                _ => (string.Empty, "Neutral")
            };
            if (!string.IsNullOrEmpty(statusText))
            {
                BadgesRow.Children.Add(new SemanticBadge { Text = statusText, Tone = statusTone });
            }
        }

        // Running timer card
        Occurrence? runningTimerOcc = task.TriggerType == TriggerType.Timer
            ? allOccurrences.FirstOrDefault(o => o.State is OccurrenceState.Pending or OccurrenceState.Fired or OccurrenceState.Snoozed or OccurrenceState.Missed)
            : null;
        if (runningTimerOcc is not null)
        {
            _runningTimerItem = new ActiveTimerDisplayItem(new OccurrenceWithTask(runningTimerOcc, task, tags));
            ActiveTimerCard.TimerItem = _runningTimerItem;
            ActiveTimerCard.Visibility = Visibility.Visible;
            _timerTick.Start();
        }
        else
        {
            _runningTimerItem = null;
            ActiveTimerCard.TimerItem = null;
            ActiveTimerCard.Visibility = Visibility.Collapsed;
            _timerTick.Stop();
        }

        // Action Bar visibility
        bool hasActiveOcc = occ is not null && occ.State is not OccurrenceState.Done and not OccurrenceState.Skipped;
        bool isInbox = task.TriggerType == TriggerType.Inbox;
        bool isTimer = task.TriggerType == TriggerType.Timer;

        CompleteButton.Visibility = !task.Archived && !isTimer && hasActiveOcc ? Visibility.Visible : Visibility.Collapsed;
        StartTimerButton.Visibility = !task.Archived && isTimer ? Visibility.Visible : Visibility.Collapsed;
        ReopenCurrentButton.Visibility = !task.Archived && occ is not null && occ.State is OccurrenceState.Done or OccurrenceState.Skipped
            ? Visibility.Visible
            : Visibility.Collapsed;
        SnoozeButton.Visibility = !task.Archived && !isInbox && !isTimer && hasActiveOcc ? Visibility.Visible : Visibility.Collapsed;
        ScheduleInboxButton.Visibility = !task.Archived && isInbox ? Visibility.Visible : Visibility.Collapsed;
        SkipButton.Visibility = !task.Archived && !isInbox && !isTimer && hasActiveOcc ? Visibility.Visible : Visibility.Collapsed;

        // Schedule & Reminder Summary
        DateTimeOffset nowLocal = DateTimeOffset.Now;
        ScheduleSummaryBlock.Text = TaskSummaryFormatter.FormatScheduleSummary(task, nowLocal);

        if (occ is not null && !isInbox)
        {
            long? effectiveMs = occ.SnoozeUntilMs ?? occ.ScheduledAtMs;
            if (effectiveMs.HasValue)
            {
                string timeStr = RelativeTimeFormatter.FormatRelativeDateTime(effectiveMs.Value, nowLocal);
                CurrentOccSummaryBlock.Text = occ.State switch
                {
                    OccurrenceState.Snoozed => $"本次已推迟至 {timeStr}",
                    OccurrenceState.Done when occ.CompletedAtMs.HasValue =>
                        $"本次完成于 {RelativeTimeFormatter.FormatRelativeDateTime(occ.CompletedAtMs.Value, nowLocal)}",
                    OccurrenceState.Skipped => $"本次（{timeStr}）已跳过",
                    _ => $"当前节点：{timeStr}"
                };
                CurrentOccRow.Visibility = Visibility.Visible;
            }
            else
            {
                CurrentOccRow.Visibility = Visibility.Collapsed;
            }
        }
        else
        {
            CurrentOccRow.Visibility = Visibility.Collapsed;
        }

        if (!isInbox)
        {
            NagPolicy policy = task.GetNagPolicy();
            string nagDetail = task.AckMode == AckMode.Notify
                ? ActionCopyCatalog.FormatAckTooltip(task.AckMode)
                : $"{task.AckMode.ToDisplayName()} · 每 {policy.IntervalMinutes} 分钟重复" +
                  (policy.MaxCount > 0 ? $"（最多 {policy.MaxCount} 次）" : "（不限次数）");
            AckPolicySummaryBlock.Text = nagDetail;
            AckPolicyRow.Visibility = Visibility.Visible;
        }
        else
        {
            AckPolicyRow.Visibility = Visibility.Collapsed;
        }

        if (!isInbox && !isTimer && task.CalendarMode != CalendarMode.Off)
        {
            CalendarSummaryBlock.Text = $"手机日历（仅 Android 生效）：{task.CalendarMode.ToDisplayName()}";
            CalendarRow.Visibility = Visibility.Visible;
        }
        else
        {
            CalendarRow.Visibility = Visibility.Collapsed;
        }

        string localTz = TimeZoneHelper.GetDefaultIanaTimeZoneId();
        if (!string.IsNullOrWhiteSpace(task.Timezone) &&
            !string.Equals(task.Timezone, localTz, StringComparison.OrdinalIgnoreCase))
        {
            TimezoneDiffBlock.Text = $"任务时区：{task.Timezone}（本机为 {localTz}）";
            TimezoneDiffBlock.Visibility = Visibility.Visible;
        }
        else
        {
            TimezoneDiffBlock.Visibility = Visibility.Collapsed;
        }

        // Subtasks
        RenderSubtasks(task);

        // Tags
        TagsPanel.Children.Clear();
        if (tags.Count == 0)
        {
            NoTagsHint.Visibility = Visibility.Visible;
        }
        else
        {
            NoTagsHint.Visibility = Visibility.Collapsed;
            foreach (TagItem tag in tags)
            {
                TagBadgeItem badge = TagBadgeItem.FromTag(tag);
                var chip = new TagChip
                {
                    TagId = badge.Id,
                    Text = badge.Name,
                    ColorHex = badge.ColorHex,
                    IsClickable = true
                };
                chip.Clicked += (_, _) => TagClicked?.Invoke(this, badge);
                TagsPanel.Children.Add(chip);
            }
        }

        // Next 5 Fires Preview (F-02)
        RenderNextFiresPreview(task, nowLocal);

        // History Timeline (F-02 / F-27)
        RenderHistoryTimeline(allOccurrences, logs, peerNames, nowLocal);

        // Archive label
        ArchiveLabel.Text = task.Archived ? "恢复任务" : "归档任务";
        ArchiveIcon.Glyph = task.Archived ? ActionCopyCatalog.GlyphUnarchive : ActionCopyCatalog.GlyphArchive;
    }

    private void RenderNotesDisplay(string notes)
    {
        NotesRichText.Blocks.Clear();
        var para = new Paragraph();

        if (string.IsNullOrWhiteSpace(notes))
        {
            para.Inlines.Add(new Run
            {
                Text = "点击添加备注（支持网址自动识别）…",
                Foreground = ThemeResourceLookup.GetBrush(this, "TextTertiaryBrush")
            });
            NotesRichText.Blocks.Add(para);
            return;
        }

        int lastIndex = 0;
        foreach (Match m in UrlRegex.Matches(notes))
        {
            if (m.Index > lastIndex)
            {
                para.Inlines.Add(new Run { Text = notes[lastIndex..m.Index] });
            }

            string urlText = m.Value;
            if (Uri.TryCreate(urlText, UriKind.Absolute, out Uri? uri) &&
                (uri.Scheme == Uri.UriSchemeHttp || uri.Scheme == Uri.UriSchemeHttps))
            {
                var link = new Hyperlink();
                link.Inlines.Add(new Run { Text = urlText });
                Uri capturedUri = uri;
                link.Click += async (_, _) =>
                {
                    try
                    {
                        await Launcher.LaunchUriAsync(capturedUri);
                    }
                    catch (Exception ex)
                    {
                        UserFacingErrorInfo err = UserFacingError.From(ex, "打开链接");
                        MainWindow.ShowErrorBanner(err.FriendlyMessage, technicalDetails: err.TechnicalDetails);
                    }
                };
                para.Inlines.Add(link);
            }
            else
            {
                para.Inlines.Add(new Run { Text = urlText });
            }

            lastIndex = m.Index + m.Length;
        }

        if (lastIndex < notes.Length)
        {
            para.Inlines.Add(new Run { Text = notes[lastIndex..] });
        }

        NotesRichText.Blocks.Add(para);
    }

    private void RenderSubtasks(TaskItem task)
    {
        SubtasksPanel.Children.Clear();
        IReadOnlyList<SubtaskItem> subtasks = task.GetSubtasks();
        SubtaskProgressBlock.Text = subtasks.Count > 0
            ? $"{subtasks.Count(s => s.Done)} / {subtasks.Count}"
            : string.Empty;

        foreach (SubtaskItem sub in subtasks)
        {
            string subId = sub.Id;
            string taskId = task.Id;
            bool isDone = sub.Done;

            var cb = new CheckBox
            {
                IsChecked = isDone,
                MinHeight = 28,
                MinWidth = 0,
                Content = new TextBlock
                {
                    Text = sub.Title,
                    Style = Application.Current.Resources["BodyTextStyle"] as Style,
                    TextDecorations = isDone ? TextDecorations.Strikethrough : TextDecorations.None,
                    Opacity = isDone ? 0.52 : 1.0
                }
            };
            AutomationProperties.SetName(cb, $"子任务：{sub.Title}");
            cb.Click += (_, _) =>
            {
                UiSafe.Run(async () =>
                {
                    await _repository.ToggleSubtaskAsync(taskId, subId);
                    await LoadTaskAsync(taskId, _occurrence?.Id);
                    TaskMutated?.Invoke(this, EventArgs.Empty);
                }, "更新子任务");
            };
            SubtasksPanel.Children.Add(cb);
        }
    }

    private void RenderNextFiresPreview(TaskItem task, DateTimeOffset nowLocal)
    {
        NextFiresPanel.Children.Clear();
        long nowMs = nowLocal.ToUnixTimeMilliseconds();
        var upcoming = new List<(long AtMs, string? Note)>();

        if (task.TriggerType == TriggerType.Deadline && task.DueAtMs.HasValue)
        {
            IReadOnlyList<int> leads = task.GetLeadReminders();
            foreach (int lead in leads.Where(m => m > 0).Distinct().OrderDescending())
            {
                long fireMs = task.DueAtMs.Value - lead * 60_000L;
                if (fireMs >= nowMs)
                {
                    upcoming.Add((fireMs, $"提前 {TaskSummaryFormatter.FormatLeadShort(lead)}"));
                }
            }

            if (task.DueAtMs.Value >= nowMs)
            {
                upcoming.Add((task.DueAtMs.Value, "截止时间"));
            }
        }
        else if (task.TriggerType is TriggerType.RRule or TriggerType.Workday or TriggerType.Lunar)
        {
            long windowEndMs = task.TriggerType == TriggerType.Lunar
                ? nowLocal.AddYears(6).ToUnixTimeMilliseconds()
                : nowLocal.AddDays(400).ToUnixTimeMilliseconds();

            IReadOnlyList<long> expanded = RecurrenceEngine.Expand(task, nowMs, windowEndMs);
            foreach (long ms in expanded.Take(5))
            {
                upcoming.Add((ms, null));
            }
        }
        else if (task.TriggerType == TriggerType.Interval && task.IntervalDays.HasValue)
        {
            long baseMs = _occurrence?.ScheduledAtMs ?? task.DueAtMs ?? nowMs;
            if (baseMs >= nowMs)
            {
                upcoming.Add((baseMs, "当前预计"));
            }

            long cursor = Math.Max(baseMs, nowMs);
            for (int i = 0; i < 4 && upcoming.Count < 5; i++)
            {
                cursor = RecurrenceEngine.ComputeNextIntervalMs(task, cursor);
                upcoming.Add((cursor, "若按期完成"));
            }
        }

        if (upcoming.Count == 0)
        {
            NextFiresSection.Visibility = Visibility.Collapsed;
            return;
        }

        NextFiresSection.Visibility = Visibility.Visible;
        foreach (var (atMs, note) in upcoming.Take(5))
        {
            var row = new Grid { ColumnSpacing = 8 };
            row.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });
            row.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });

            var timeBlock = new TextBlock
            {
                Text = RelativeTimeFormatter.FormatRelativeDateTime(atMs, nowLocal),
                Style = Application.Current.Resources["CaptionTextStyle"] as Style,
                Foreground = ThemeResourceLookup.GetBrush(this, "TextPrimaryBrush")
            };
            Grid.SetColumn(timeBlock, 0);
            row.Children.Add(timeBlock);

            if (!string.IsNullOrWhiteSpace(note))
            {
                var noteBlock = new TextBlock
                {
                    Text = note,
                    Style = Application.Current.Resources["CaptionTextStyle"] as Style,
                    Foreground = ThemeResourceLookup.GetBrush(this, "TextTertiaryBrush")
                };
                Grid.SetColumn(noteBlock, 1);
                row.Children.Add(noteBlock);
            }

            NextFiresPanel.Children.Add(row);
        }
    }

    private void RenderHistoryTimeline(
        IReadOnlyList<Occurrence> allOccurrences,
        IReadOnlyList<ActionLog> logs,
        Dictionary<string, string> peerNames,
        DateTimeOffset nowLocal)
    {
        HistoryPanel.Children.Clear();

        // Recent skipped or completed occurrences first (up to 5) so skipped items have one-click F-27 recovery.
        List<Occurrence> recentTerminal = allOccurrences
            .Where(o => o.State is OccurrenceState.Done or OccurrenceState.Skipped or OccurrenceState.Missed)
            .OrderByDescending(o => o.CompletedAtMs ?? o.ScheduledAtMs ?? o.UpdatedAtMs)
            .Take(6)
            .ToList();

        if (recentTerminal.Count == 0 && logs.Count == 0)
        {
            HistoryPanel.Children.Add(new TextBlock
            {
                Text = "暂无执行历史",
                Style = Application.Current.Resources["CaptionTextStyle"] as Style,
                Foreground = ThemeResourceLookup.GetBrush(this, "TextTertiaryBrush")
            });
            return;
        }

        foreach (Occurrence occ in recentTerminal)
        {
            var row = new Grid { ColumnSpacing = 8 };
            row.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });
            row.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });

            string stateLabel = occ.State switch
            {
                OccurrenceState.Done => "已完成",
                OccurrenceState.Skipped => "已跳过",
                OccurrenceState.Missed => ActionCopyCatalog.MissedStateLabel,
                _ => occ.State.ToWireString()
            };
            long ts = occ.CompletedAtMs ?? occ.ScheduledAtMs ?? occ.UpdatedAtMs;
            string timeText = RelativeTimeFormatter.FormatRelativeDateTime(ts, nowLocal);

            var left = new StackPanel { Spacing = 2 };
            left.Children.Add(new TextBlock
            {
                Text = $"{stateLabel} · {timeText}",
                Style = Application.Current.Resources["CaptionTextStyle"] as Style,
                Foreground = ThemeResourceLookup.GetBrush(this, occ.State == OccurrenceState.Missed ? "DangerSoftFgBrush" : "TextPrimaryBrush")
            });
            Grid.SetColumn(left, 0);
            row.Children.Add(left);

            // F-27: Allow recovering skipped occurrences with inline confirmation Flyout.
            if (occ.State == OccurrenceState.Skipped && _task is { Archived: false })
            {
                string capturedOccId = occ.Id;
                string capturedTitle = _task.Title;
                var recoverBtn = new Button
                {
                    Content = "恢复本次",
                    Style = Application.Current.Resources["IosChipButtonStyle"] as Style,
                    Padding = new Thickness(8, 3, 8, 3)
                };
                AutomationProperties.SetName(recoverBtn, $"恢复已跳过的「{capturedTitle}」");
                recoverBtn.Click += (_, _) => ConfirmRecoverSkipped(recoverBtn, capturedOccId, capturedTitle);
                Grid.SetColumn(recoverBtn, 1);
                row.Children.Add(recoverBtn);
            }

            HistoryPanel.Children.Add(row);
        }

        if (logs.Count > 0)
        {
            if (recentTerminal.Count > 0)
            {
                HistoryPanel.Children.Add(new Border
                {
                    Height = 1,
                    Background = ThemeResourceLookup.GetBrush(this, "SubtleDividerBrush"),
                    Margin = new Thickness(0, 2, 0, 2)
                });
            }

            foreach (ActionLog log in logs.Take(10))
            {
                string deviceLabel = string.Equals(log.DeviceId, _settings.DeviceId, StringComparison.OrdinalIgnoreCase)
                    ? "本机"
                    : peerNames.TryGetValue(log.DeviceId, out string? name) ? name : "配对设备";

                string actionDesc = log.Action switch
                {
                    ActionLogType.Fire => log.PayloadJson?.Contains("leadMinutes", StringComparison.OrdinalIgnoreCase) == true
                        ? "提前提醒"
                        : "触发提醒",
                    ActionLogType.Done => "标记完成",
                    ActionLogType.Skip => "跳过本次",
                    ActionLogType.Snooze => "推迟提醒",
                    ActionLogType.Miss => "标记已错过",
                    ActionLogType.StartTimer => "开始计时",
                    ActionLogType.Reopen => log.PayloadJson?.Contains("\"undo\":true", StringComparison.OrdinalIgnoreCase) == true
                        ? "撤销并恢复"
                        : "恢复本次",
                    _ => log.Action.ToWireString()
                };

                string atStr = RelativeTimeFormatter.FormatDiagnosticLogTime(log.AtMs, nowLocal);
                HistoryPanel.Children.Add(new TextBlock
                {
                    Text = $"{atStr} · {actionDesc}（{deviceLabel}）",
                    Style = Application.Current.Resources["CaptionTextStyle"] as Style,
                    Foreground = ThemeResourceLookup.GetBrush(this, "TextSecondaryBrush"),
                    TextWrapping = TextWrapping.Wrap
                });
            }
        }
    }

    private void ConfirmRecoverSkipped(FrameworkElement anchor, string occurrenceId, string title)
    {
        ConfirmFlyoutHelper.ShowDestructiveConfirm(
            anchor,
            title: "恢复此次已跳过记录？",
            description: $"将「{title}」本次记录重新恢复为待处理状态。",
            confirmText: "恢复本次",
            onConfirmedAsync: async () =>
            {
                await _repository.ReopenOccurrenceAsync(occurrenceId, isUndo: false);
                MainWindow.ShowGlobalBanner(ActionCopyCatalog.FormatReopened(title), severity: InfoBarSeverity.Success);
                if (_task is not null)
                {
                    await LoadTaskAsync(_task.Id, occurrenceId);
                }

                TaskMutated?.Invoke(this, EventArgs.Empty);
            });
    }

    // =========================================================================
    // Inline Title & Notes Editing
    // =========================================================================

    private void TitleInlineBox_LostFocus(object sender, RoutedEventArgs e)
    {
        if (_suppressInlineSave || _task is null) return;
        SaveInlineTitleIfChanged();
    }

    private void TitleInlineBox_PreviewKeyDown(object sender, KeyRoutedEventArgs e)
    {
        if (e.Key == VirtualKey.Enter)
        {
            e.Handled = true;
            SaveInlineTitleIfChanged();
        }
        else if (e.Key == VirtualKey.Escape && _task is not null)
        {
            e.Handled = true;
            _suppressInlineSave = true;
            TitleInlineBox.Text = _task.Title;
            _suppressInlineSave = false;
        }
    }

    private void SaveInlineTitleIfChanged()
    {
        if (_task is null) return;
        string trimmed = TitleInlineBox.Text?.Trim() ?? string.Empty;
        if (string.IsNullOrEmpty(trimmed))
        {
            _suppressInlineSave = true;
            TitleInlineBox.Text = _task.Title;
            _suppressInlineSave = false;
            return;
        }

        if (string.Equals(trimmed, _task.Title, StringComparison.Ordinal))
        {
            return;
        }

        TaskItem updated = CloneTaskForUpdate(_task);
        updated.Title = trimmed;
        string taskId = _task.Id;
        string? occId = _occurrence?.Id;

        UiSafe.Run(async () =>
        {
            await _repository.UpdateTaskAsync(updated, tagIds: null);
            await LoadTaskAsync(taskId, occId);
            TaskMutated?.Invoke(this, EventArgs.Empty);
        }, "保存标题");
    }

    private void ToggleNotesEditButton_Click(object sender, RoutedEventArgs e)
    {
        if (_isEditingNotes)
        {
            CommitInlineNotesAndExit();
        }
        else
        {
            EnterNotesEditMode();
        }
    }

    private void NotesDisplayBorder_Tapped(object sender, TappedRoutedEventArgs e)
    {
        if (!_isEditingNotes && _task is not null && string.IsNullOrWhiteSpace(_task.Notes))
        {
            EnterNotesEditMode();
        }
    }

    private void EnterNotesEditMode()
    {
        if (_task is null) return;
        _isEditingNotes = true;
        NotesEditBox.Text = _task.Notes;
        NotesDisplayBorder.Visibility = Visibility.Collapsed;
        NotesEditBox.Visibility = Visibility.Visible;
        ToggleNotesEditButton.Content = "完成";
        NotesEditBox.Focus(FocusState.Programmatic);
        NotesEditBox.SelectionStart = NotesEditBox.Text.Length;
    }

    private void NotesEditBox_LostFocus(object sender, RoutedEventArgs e)
    {
        if (_isEditingNotes)
        {
            CommitInlineNotesAndExit();
        }
    }

    private void NotesEditBox_PreviewKeyDown(object sender, KeyRoutedEventArgs e)
    {
        if (e.Key == VirtualKey.Escape && _task is not null)
        {
            e.Handled = true;
            _isEditingNotes = false;
            NotesEditBox.Text = _task.Notes;
            NotesEditBox.Visibility = Visibility.Collapsed;
            NotesDisplayBorder.Visibility = Visibility.Visible;
            ToggleNotesEditButton.Content = "编辑";
        }
    }

    private void CommitInlineNotesAndExit()
    {
        _isEditingNotes = false;
        NotesEditBox.Visibility = Visibility.Collapsed;
        NotesDisplayBorder.Visibility = Visibility.Visible;
        ToggleNotesEditButton.Content = "编辑";

        if (_task is null) return;
        string nextNotes = NotesEditBox.Text?.Trim() ?? string.Empty;
        RenderNotesDisplay(nextNotes);

        if (string.Equals(nextNotes, _task.Notes, StringComparison.Ordinal))
        {
            return;
        }

        TaskItem updated = CloneTaskForUpdate(_task);
        updated.Notes = nextNotes;
        string taskId = _task.Id;
        string? occId = _occurrence?.Id;

        UiSafe.Run(async () =>
        {
            await _repository.UpdateTaskAsync(updated, tagIds: null);
            await LoadTaskAsync(taskId, occId);
            TaskMutated?.Invoke(this, EventArgs.Empty);
        }, "保存备注");
    }

    private void QuickSubtaskBox_PreviewKeyDown(object sender, KeyRoutedEventArgs e)
    {
        if (e.Key == VirtualKey.Enter)
        {
            e.Handled = true;
            AddQuickSubtask();
        }
    }

    private void QuickSubtaskAdd_Click(object sender, RoutedEventArgs e) => AddQuickSubtask();

    private void AddQuickSubtask()
    {
        if (_task is null) return;
        string title = QuickSubtaskBox.Text?.Trim() ?? string.Empty;
        if (string.IsNullOrEmpty(title)) return;

        List<SubtaskItem> list = _task.GetSubtasks().ToList();
        list.Add(new SubtaskItem(UuidV7Generator.Shared.NextString(), title, false, list.Count));

        TaskItem updated = CloneTaskForUpdate(_task);
        updated.SetSubtasks(list);
        string taskId = _task.Id;
        string? occId = _occurrence?.Id;
        QuickSubtaskBox.Text = string.Empty;

        UiSafe.Run(async () =>
        {
            await _repository.UpdateTaskAsync(updated, tagIds: null);
            await LoadTaskAsync(taskId, occId);
            TaskMutated?.Invoke(this, EventArgs.Empty);
        }, "添加子任务");
    }

    // =========================================================================
    // Action Handlers (All Reversible Actions Wired to UndoService)
    // =========================================================================

    private void CompleteButton_Click(object sender, RoutedEventArgs e)
    {
        if (_task is null || _occurrence is null) return;
        string taskId = _task.Id;
        string occId = _occurrence.Id;
        string title = _task.Title;

        UiSafe.Run(async () =>
        {
            OccurrenceActionResult res = await _repository.MarkDoneAsync(occId);
            MainWindow.ShowUndoBanner(
                ActionCopyCatalog.FormatCompleted(title, res.NextIntervalOccurrence?.ScheduledAtMs),
                async () => await _repository.ReopenOccurrenceAsync(occId, isUndo: true));
            await LoadTaskAsync(taskId, occId);
            TaskMutated?.Invoke(this, EventArgs.Empty);
        }, "完成任务");
    }

    private void StartTimerButton_Click(object sender, RoutedEventArgs e)
    {
        if (_task is null) return;
        string taskId = _task.Id;
        string title = _task.Title;

        UiSafe.Run(async () =>
        {
            Occurrence started = await _repository.StartTimerAsync(taskId);
            MainWindow.ShowGlobalBanner(
                ActionCopyCatalog.FormatTimerStarted(title, started.ScheduledAtMs ?? DateTimeOffset.UtcNow.ToUnixTimeMilliseconds()),
                severity: InfoBarSeverity.Success);
            await LoadTaskAsync(taskId, started.Id);
            TaskMutated?.Invoke(this, EventArgs.Empty);
        }, "开始计时");
    }

    private void ReopenCurrentButton_Click(object sender, RoutedEventArgs e)
    {
        if (_task is null || _occurrence is null) return;
        if (_occurrence.State == OccurrenceState.Skipped)
        {
            ConfirmRecoverSkipped(ReopenCurrentButton, _occurrence.Id, _task.Title);
            return;
        }

        string taskId = _task.Id;
        string occId = _occurrence.Id;
        string title = _task.Title;
        UiSafe.Run(async () =>
        {
            await _repository.ReopenOccurrenceAsync(occId, isUndo: false);
            MainWindow.ShowGlobalBanner(ActionCopyCatalog.FormatReopened(title), severity: InfoBarSeverity.Success);
            await LoadTaskAsync(taskId, occId);
            TaskMutated?.Invoke(this, EventArgs.Empty);
        }, "恢复任务");
    }

    private void SkipButton_Click(object sender, RoutedEventArgs e)
    {
        if (_task is null || _occurrence is null) return;
        string taskId = _task.Id;
        string occId = _occurrence.Id;
        string title = _task.Title;

        UiSafe.Run(async () =>
        {
            OccurrenceActionResult res = await _repository.MarkSkippedAsync(occId);
            MainWindow.ShowUndoBanner(
                ActionCopyCatalog.FormatSkipped(title, res.NextIntervalOccurrence?.ScheduledAtMs),
                async () => await _repository.ReopenOccurrenceAsync(occId, isUndo: true));
            await LoadTaskAsync(taskId, occId);
            TaskMutated?.Invoke(this, EventArgs.Empty);
        }, "跳过任务");
    }

    private void SnoozeButton_Click(object sender, RoutedEventArgs e)
    {
        if (_task is null || _occurrence is null) return;

        long nowMs = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
        string tz = TimeZoneHelper.GetDefaultIanaTimeZoneId();
        var menu = new MenuFlyout { Placement = FlyoutPlacementMode.BottomEdgeAlignedLeft };

        void AddSnooze(string label, Func<long> computeTarget, int? mins = null)
        {
            var mi = new MenuFlyoutItem { Text = label };
            mi.Click += (_, _) =>
            {
                if (_task is null || _occurrence is null) return;
                string taskId = _task.Id;
                Occurrence prev = _occurrence;
                long targetMs = computeTarget();
                UiSafe.Run(async () =>
                {
                    await _repository.SnoozeOccurrenceAsync(prev.Id, targetMs, snoozeMinutes: mins);
                    MainWindow.ShowUndoBanner(
                        ActionCopyCatalog.FormatSnoozedTo(targetMs),
                        async () => await _repository.RestoreSnoozeStateAsync(
                            prev.Id, prev.State, prev.SnoozeUntilMs, prev.NextFireAtMs, prev.NagCount));
                    await LoadTaskAsync(taskId, prev.Id);
                    TaskMutated?.Invoke(this, EventArgs.Empty);
                }, "推迟提醒");
            };
            menu.Items.Add(mi);
        }

        AddSnooze("10 分钟后", () => DateTimeOffset.UtcNow.ToUnixTimeMilliseconds() + 10 * 60_000L, 10);
        AddSnooze("1 小时后", () => DateTimeOffset.UtcNow.ToUnixTimeMilliseconds() + 60 * 60_000L, 60);
        string tonightLabel = ReminderStateMachine.GetSnoozeTonightLabel(nowMs, tz);
        AddSnooze(tonightLabel, () => ReminderStateMachine.ComputeSnoozeTonightMs(DateTimeOffset.UtcNow.ToUnixTimeMilliseconds(), tz));
        if (!tonightLabel.StartsWith("明早", StringComparison.Ordinal))
        {
            AddSnooze(
                ReminderStateMachine.GetTomorrowMorningLabel(nowMs, tz),
                () => ReminderStateMachine.ComputeSnoozeTomorrowMorningMs(DateTimeOffset.UtcNow.ToUnixTimeMilliseconds(), tz));
        }

        menu.Items.Add(new MenuFlyoutSeparator());
        var customItem = new MenuFlyoutItem { Text = "改到…", Icon = new FontIcon { Glyph = ActionCopyCatalog.GlyphSchedule } };
        customItem.Click += (_, _) =>
        {
            if (_task is null || _occurrence is null) return;
            TaskItem capturedTask = _task;
            Occurrence capturedOcc = _occurrence;
            RescheduleFlyoutHelper.ShowRescheduleFlyout(SnoozeButton, capturedTask, capturedOcc, async (targetMs, alsoUpdateTask) =>
            {
                OccurrenceState prevState = capturedOcc.State;
                long? prevSnooze = capturedOcc.SnoozeUntilMs;
                long? prevNext = capturedOcc.NextFireAtMs;
                int prevNag = capturedOcc.NagCount;
                long? prevDue = capturedTask.DueAtMs;

                await _repository.RescheduleOccurrenceAsync(capturedOcc.Id, targetMs, alsoUpdateTask);
                MainWindow.ShowUndoBanner(
                    ActionCopyCatalog.FormatSnoozedTo(targetMs),
                    async () =>
                    {
                        if (alsoUpdateTask && prevDue.HasValue)
                        {
                            TaskItem? cur = await _repository.GetTaskByIdAsync(capturedTask.Id);
                            if (cur is not null)
                            {
                                cur.DueAtMs = prevDue;
                                await _repository.UpdateTaskAsync(cur, tagIds: null);
                            }
                        }
                        else
                        {
                            await _repository.RestoreSnoozeStateAsync(capturedOcc.Id, prevState, prevSnooze, prevNext, prevNag);
                        }
                    });
                await LoadTaskAsync(capturedTask.Id, alsoUpdateTask ? null : capturedOcc.Id);
                TaskMutated?.Invoke(this, EventArgs.Empty);
            });
        };
        menu.Items.Add(customItem);

        menu.ShowAt(SnoozeButton);
    }

    private void ScheduleInboxButton_Click(object sender, RoutedEventArgs e)
    {
        if (_task is null) return;
        long nowMs = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
        string tz = TimeZoneHelper.GetDefaultIanaTimeZoneId();
        var menu = new MenuFlyout { Placement = FlyoutPlacementMode.BottomEdgeAlignedLeft };

        foreach (string key in new[]
        {
            DefaultScheduleCalculator.PresetOneHour,
            DefaultScheduleCalculator.PresetTonight,
            DefaultScheduleCalculator.PresetTomorrow,
            DefaultScheduleCalculator.PresetWeekend
        })
        {
            var (_, targetMs, label) = DefaultScheduleCalculator.ComputeQuickAddPreset(key, nowMs, tz);
            if (!targetMs.HasValue) continue;
            long capturedMs = targetMs.Value;
            var mi = new MenuFlyoutItem { Text = label };
            mi.Click += (_, _) =>
            {
                if (_task is null) return;
                string taskId = _task.Id;
                string title = _task.Title;
                UiSafe.Run(async () =>
                {
                    await _repository.ScheduleInboxTaskAsync(taskId, capturedMs);
                    MainWindow.ShowUndoBanner(
                        ActionCopyCatalog.FormatScheduledInbox(title, capturedMs),
                        async () => await _repository.RevertTaskToInboxAsync(taskId));
                    await LoadTaskAsync(taskId);
                    TaskMutated?.Invoke(this, EventArgs.Empty);
                }, "安排提醒时间");
            };
            menu.Items.Add(mi);
        }

        menu.Items.Add(new MenuFlyoutSeparator());
        var customSchedule = new MenuFlyoutItem { Text = "自定义时间…", Icon = new FontIcon { Glyph = ActionCopyCatalog.GlyphSchedule } };
        customSchedule.Click += (_, _) =>
        {
            if (_task is null) return;
            TaskItem capturedTask = _task;
            RescheduleFlyoutHelper.ShowScheduleInboxFlyout(ScheduleInboxButton, capturedTask, async targetMs =>
            {
                await _repository.ScheduleInboxTaskAsync(capturedTask.Id, targetMs);
                MainWindow.ShowUndoBanner(
                    ActionCopyCatalog.FormatScheduledInbox(capturedTask.Title, targetMs),
                    async () => await _repository.RevertTaskToInboxAsync(capturedTask.Id));
                await LoadTaskAsync(capturedTask.Id);
                TaskMutated?.Invoke(this, EventArgs.Empty);
            });
        };
        menu.Items.Add(customSchedule);

        menu.ShowAt(ScheduleInboxButton);
    }

    private void ActiveTimerCard_ExtendFiveRequested(object? sender, ActiveTimerDisplayItem item) =>
        ExtendTimer(item, 5);

    private void ActiveTimerCard_ExtendTenRequested(object? sender, ActiveTimerDisplayItem item) =>
        ExtendTimer(item, 10);

    private void ExtendTimer(ActiveTimerDisplayItem item, int minutes)
    {
        UiSafe.Run(async () =>
        {
            await _repository.ExtendOccurrenceMinutesAsync(item.OccurrenceId, minutes);
            MainWindow.ShowGlobalBanner(ActionCopyCatalog.FormatExtendedTimer(minutes), severity: InfoBarSeverity.Success);
            await LoadTaskAsync(item.TaskId, item.OccurrenceId);
            TaskMutated?.Invoke(this, EventArgs.Empty);
        }, "延长计时");
    }

    private void ActiveTimerCard_CompleteRequested(object? sender, ActiveTimerDisplayItem item)
    {
        UiSafe.Run(async () =>
        {
            await _repository.MarkDoneAsync(item.OccurrenceId);
            MainWindow.ShowUndoBanner(
                ActionCopyCatalog.FormatCompleted(item.Title),
                async () => await _repository.ReopenOccurrenceAsync(item.OccurrenceId, isUndo: true));
            await LoadTaskAsync(item.TaskId, item.OccurrenceId);
            TaskMutated?.Invoke(this, EventArgs.Empty);
        }, "完成计时");
    }

    private void ActiveTimerCard_CancelRequested(object? sender, ActiveTimerDisplayItem item)
    {
        UiSafe.Run(async () =>
        {
            await _repository.MarkSkippedAsync(item.OccurrenceId);
            MainWindow.ShowUndoBanner(
                ActionCopyCatalog.FormatTimerCancelled(item.Title),
                async () => await _repository.ReopenOccurrenceAsync(item.OccurrenceId, isUndo: true));
            await LoadTaskAsync(item.TaskId, item.OccurrenceId);
            TaskMutated?.Invoke(this, EventArgs.Empty);
        }, "取消计时");
    }

    private void EditRuleButton_Click(object sender, RoutedEventArgs e)
    {
        if (_task is not null)
        {
            EditRuleRequested?.Invoke(this, _task);
        }
    }

    private void ClosePaneButton_Click(object sender, RoutedEventArgs e) =>
        CloseRequested?.Invoke(this, EventArgs.Empty);

    private void ArchiveButton_Click(object sender, RoutedEventArgs e)
    {
        if (_task is null) return;
        string taskId = _task.Id;
        string title = _task.Title;
        bool nextArchived = !_task.Archived;

        UiSafe.Run(async () =>
        {
            await _repository.SetTaskArchivedAsync(taskId, nextArchived);
            MainWindow.ShowUndoBanner(
                ActionCopyCatalog.FormatArchived(title, nextArchived),
                async () => await _repository.SetTaskArchivedAsync(taskId, !nextArchived));
            await LoadTaskAsync(taskId, _occurrence?.Id);
            TaskMutated?.Invoke(this, EventArgs.Empty);
        }, "切换归档状态");
    }

    private void DeleteButton_Click(object sender, RoutedEventArgs e)
    {
        if (_task is null) return;
        string taskId = _task.Id;
        string title = _task.Title;
        List<string> tagIds = _tags.Select(t => t.Id).ToList();

        // I-10 / I-09a: Single-task deletion is immediately reversible via UndoService (no intrusive confirm dialog).
        UiSafe.Run(async () =>
        {
            await _repository.SoftDeleteTaskAsync(taskId);
            MainWindow.ShowUndoBanner(
                ActionCopyCatalog.FormatDeleted(title),
                async () => await _repository.RestoreDeletedTaskAsync(taskId, tagIds));
            ShowEmpty();
            CloseRequested?.Invoke(this, EventArgs.Empty);
            TaskMutated?.Invoke(this, EventArgs.Empty);
        }, "删除任务");
    }

    private static TaskItem CloneTaskForUpdate(TaskItem source) => new()
    {
        Id = source.Id,
        Title = source.Title,
        Notes = source.Notes,
        TriggerType = source.TriggerType,
        RRule = source.RRule,
        IntervalDays = source.IntervalDays,
        TimerMinutes = source.TimerMinutes,
        DueAtMs = source.DueAtMs,
        TimeOfDayMinutes = source.TimeOfDayMinutes,
        Timezone = source.Timezone,
        LeadRemindersJson = source.LeadRemindersJson,
        LunarMonth = source.LunarMonth,
        LunarDay = source.LunarDay,
        LunarIsLeap = source.LunarIsLeap,
        AckMode = source.AckMode,
        NagPolicyJson = source.NagPolicyJson,
        CalendarMode = source.CalendarMode,
        SubtasksJson = source.SubtasksJson,
        Archived = source.Archived,
        CreatedAtMs = source.CreatedAtMs,
        UpdatedAtMs = source.UpdatedAtMs,
        Hlc = source.Hlc,
        Deleted = source.Deleted,
        LocalSeq = source.LocalSeq
    };
}
