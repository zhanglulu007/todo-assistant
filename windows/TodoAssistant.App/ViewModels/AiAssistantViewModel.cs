using System.Collections.ObjectModel;
using System.ComponentModel;
using System.Globalization;
using CommunityToolkit.Mvvm.ComponentModel;
using CommunityToolkit.Mvvm.Input;
using Microsoft.UI.Xaml.Controls;
using TodoAssistant.App.Services;
using TodoAssistant.App.Views;
using TodoAssistant.Core.Ai;
using TodoAssistant.Core.Data;
using TodoAssistant.Core.Models;
using TodoAssistant.Core.Recurrence;
using TodoAssistant.Presentation;

namespace TodoAssistant.App.ViewModels;

public sealed partial class AiOperationPreviewItem : ObservableObject
{
    public AiOperation Operation { get; }

    [ObservableProperty]
    public partial bool IsSelected { get; set; }

    [ObservableProperty]
    public partial string OutcomeBadgeText { get; set; }

    [ObservableProperty]
    public partial string OutcomeTone { get; set; }

    [ObservableProperty]
    public partial bool HasOutcome { get; set; }

    [ObservableProperty]
    public partial string OutcomeDetailText { get; set; }

    [ObservableProperty]
    public partial bool HasOutcomeDetail { get; set; }

    public string BadgeText { get; }
    public string BadgeTone { get; }
    public bool IsDestructive => Operation.IsDestructive;
    public string Summary => Operation.Summary;
    public string DetailLines { get; }
    public bool HasDetails => !string.IsNullOrWhiteSpace(DetailLines);

    public AiOperationPreviewItem(AiOperation operation)
    {
        Operation = operation;
        IsSelected = true;
        OutcomeBadgeText = string.Empty;
        OutcomeTone = "Neutral";
        OutcomeDetailText = string.Empty;
        BadgeText = operation.Kind.ToDisplayBadge();

        BadgeTone = operation.Kind switch
        {
            AiOperationKind.CreateTask => "Accent",
            AiOperationKind.UpdateTask => "Ai",
            AiOperationKind.CompleteOccurrence => "Success",
            AiOperationKind.SnoozeOccurrence => "Warning",
            AiOperationKind.StartTimer => "Warning",
            AiOperationKind.DeleteTask => "Danger",
            _ => "Neutral"
        };

        DetailLines = BuildDetailLines(operation);
    }

    public void MarkOutcome(bool success, string message)
    {
        HasOutcome = true;
        OutcomeBadgeText = success ? "✓ 已执行" : "✗ 执行失败";
        OutcomeTone = success ? "Success" : "Danger";
        OutcomeDetailText = success ? string.Empty : message;
        HasOutcomeDetail = !success && !string.IsNullOrWhiteSpace(message);
    }

    private static string BuildDetailLines(AiOperation op)
    {
        var lines = new List<string>();
        long nowMs = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
        string tz = TimeZoneHelper.GetDefaultIanaTimeZoneId();

        switch (op.Kind)
        {
            case AiOperationKind.CreateTask:
                if (op.TriggerType.HasValue && op.TriggerType.Value != TriggerType.Once)
                {
                    lines.Add($"类型：{op.TriggerType.Value.ToDisplayName()}");
                }
                if (!string.IsNullOrWhiteSpace(op.DueAtIso))
                {
                    lines.Add($"时间：{FormatIsoDisplay(op.DueAtIso)}");
                }
                if (!string.IsNullOrWhiteSpace(op.RRule))
                {
                    lines.Add($"重复：{TaskSummaryFormatter.FormatRRuleSummary(op.RRule)}");
                }
                if (op.IntervalDays.HasValue)
                {
                    lines.Add($"间隔：完成后每隔 {op.IntervalDays.Value} 天");
                }
                if (op.TimerMinutes.HasValue)
                {
                    lines.Add($"倒计时：{op.TimerMinutes.Value} 分钟");
                }
                if (op.LunarMonth.HasValue && op.LunarDay.HasValue)
                {
                    string leap = op.LunarIsLeap == true ? "闰" : string.Empty;
                    lines.Add($"农历：{leap}{op.LunarMonth}月{op.LunarDay}日");
                }
                if (op.TimeOfDayMinutes.HasValue && op.TriggerType is TriggerType.Workday or TriggerType.Lunar or TriggerType.Interval or TriggerType.RRule)
                {
                    int m = Math.Clamp(op.TimeOfDayMinutes.Value, 0, 1439);
                    lines.Add($"时刻：{m / 60:D2}:{m % 60:D2}");
                }
                if (op.LeadReminders is { Count: > 0 })
                {
                    lines.Add($"提前提醒：{string.Join("、", op.LeadReminders.Select(TaskSummaryFormatter.FormatLeadShort))}");
                }
                if (op.AckMode.HasValue)
                {
                    lines.Add($"强度：{op.AckMode.Value.ToDisplayName()}");
                }
                if (op.Tags is { Count: > 0 })
                {
                    lines.Add($"标签：{string.Join("、", op.Tags)}");
                }
                if (op.Subtasks is { Count: > 0 })
                {
                    lines.Add($"子任务：{string.Join(" / ", op.Subtasks)}");
                }
                if (!string.IsNullOrWhiteSpace(op.Notes))
                {
                    lines.Add($"备注：{op.Notes}");
                }
                break;

            case AiOperationKind.UpdateTask:
                // U-11: Diff-style change presentation
                if (!string.IsNullOrWhiteSpace(op.TaskTitleHint)) lines.Add($"目标：{op.TaskTitleHint}");
                if (!string.IsNullOrWhiteSpace(op.NewTitle)) lines.Add($"标题 → {op.NewTitle}");
                if (!string.IsNullOrWhiteSpace(op.DueAtIso)) lines.Add($"时间 → {FormatIsoDisplay(op.DueAtIso)}");
                if (!string.IsNullOrWhiteSpace(op.RRule)) lines.Add($"重复 → {TaskSummaryFormatter.FormatRRuleSummary(op.RRule)}");
                if (op.AckMode.HasValue) lines.Add($"强度 → {op.AckMode.Value.ToDisplayName()}");
                if (op.Archived.HasValue) lines.Add($"状态 → {(op.Archived.Value ? "归档" : "恢复")}");
                break;

            case AiOperationKind.CompleteOccurrence:
                if (!string.IsNullOrWhiteSpace(op.TaskTitleHint)) lines.Add($"目标：{op.TaskTitleHint}");
                lines.Add($"动作：{(op.Action == "skip" ? "跳过本次" : "标记完成")}");
                break;

            case AiOperationKind.SnoozeOccurrence:
                if (!string.IsNullOrWhiteSpace(op.TaskTitleHint)) lines.Add($"目标：{op.TaskTitleHint}");
                if (op.SnoozeMinutes.HasValue)
                {
                    lines.Add($"推迟：{op.SnoozeMinutes.Value} 分钟");
                }
                else if (!string.IsNullOrWhiteSpace(op.SnoozeUntilIso))
                {
                    lines.Add($"推迟至：{FormatIsoDisplay(op.SnoozeUntilIso)}");
                }
                else if (!string.IsNullOrWhiteSpace(op.Preset))
                {
                    // N-41: Share identical snooze preset resolution with executor.
                    lines.Add($"推迟至：{ActionCopyCatalog.DescribeSnoozePreset(op.Preset, nowMs, tz)}");
                }
                break;

            case AiOperationKind.StartTimer:
                if (!string.IsNullOrWhiteSpace(op.TaskTitleHint)) lines.Add($"计时名称：{op.TaskTitleHint}");
                lines.Add(op.TimerMinutes.HasValue
                    ? $"时长：{op.TimerMinutes.Value} 分钟"
                    : "匹配已有计时模板立即开始");
                break;

            case AiOperationKind.DeleteTask:
                if (!string.IsNullOrWhiteSpace(op.TaskTitleHint)) lines.Add($"待删除目标：{op.TaskTitleHint}");
                if (!string.IsNullOrWhiteSpace(op.Reason)) lines.Add($"原因：{op.Reason}");
                lines.Add("执行前将弹出二次确认");
                break;
        }

        return string.Join(" · ", lines);
    }

    private static string FormatIsoDisplay(string iso)
    {
        return DateTimeOffset.TryParse(iso, CultureInfo.InvariantCulture, DateTimeStyles.RoundtripKind, out DateTimeOffset dto)
            ? RelativeTimeFormatter.FormatRelativeDateTime(dto.ToUnixTimeMilliseconds())
            : iso;
    }
}

public sealed class AiQueryMatchDisplayItem
{
    public string TaskId { get; }
    public string Title { get; }
    public string ScheduleSummary { get; }
    public string AckBadgeText { get; }
    public bool HasAckBadge { get; }
    public string AckTone { get; }
    public string TagsText { get; }
    public bool HasTags { get; }

    public AiQueryMatchDisplayItem(AiQueryMatch match)
    {
        TaskId = match.TaskId;
        Title = match.Title;
        ScheduleSummary = match.ScheduleSummary;
        AckBadgeText = match.AckMode.ToDisplayName();
        HasAckBadge = match.AckMode != AckMode.Notify;
        AckTone = match.AckMode == AckMode.Alarm ? "Danger" : "Warning";
        TagsText = match.Tags.Count > 0 ? string.Join(" · ", match.Tags.Select(t => $"#{t}")) : string.Empty;
        HasTags = match.Tags.Count > 0;
    }
}

public sealed class AiHistoryTurnDisplayItem
{
    public string TurnId { get; }
    public string TimeText { get; }
    public string UserInput { get; }
    public string AssistantReply { get; }
    public string ModeLabel { get; }
    public bool HasFallback { get; }
    public string FallbackReason { get; }
    public string OutcomesSummary { get; }
    public bool HasOutcomes { get; }

    public AiHistoryTurnDisplayItem(AiConversationTurn turn)
    {
        TurnId = turn.Id;
        TimeText = RelativeTimeFormatter.FormatRelativeDateTime(turn.AtMs);
        UserInput = turn.UserInput;
        AssistantReply = turn.AssistantReply;
        ModeLabel = turn.ModeLabel;
        HasFallback = turn.UsedOfflineFallback && !string.IsNullOrWhiteSpace(turn.FallbackReason);
        FallbackReason = turn.FallbackReason ?? string.Empty;
        HasOutcomes = turn.Outcomes.Count > 0;
        OutcomesSummary = turn.Outcomes.Count > 0
            ? string.Join("；", turn.Outcomes.Select(o => $"{(o.Success ? "✓" : "✗")} {o.Summary}"))
            : string.Empty;
    }
}

public sealed partial class AiAssistantViewModel : ObservableObject
{
    private readonly AiAssistantService _aiService;
    private readonly TodoRepository _repository;
    private readonly AiConversationStore _conversationStore;
    private readonly DiagnosticsState _diagnostics;
    private bool _suppressOfflineToggle;
    private List<AiOperation> _lastQueryOps = [];
    private AiConversationTurn? _currentTurn;

    public ObservableCollection<AiHistoryTurnDisplayItem> HistoryTurns { get; } = [];
    public ObservableCollection<AiOperationPreviewItem> PendingWriteOperations { get; } = [];
    public ObservableCollection<AiQueryMatchDisplayItem> QueryMatches { get; } = [];

    public IReadOnlyList<string> ExamplePrompts { get; } =
    [
        "每周三晚上8点倒垃圾，要确认",
        "把今晚倒垃圾推到明天，顺便洗衣服开始计时",
        "完成后每隔7天换床单",
        "今天有什么待办"
    ];

    [ObservableProperty]
    public partial string InputText { get; set; }

    [ObservableProperty]
    public partial string ActiveModeText { get; set; }

    [ObservableProperty]
    public partial string ActiveModeTone { get; set; }

    [ObservableProperty]
    public partial bool IsOnlineModeActive { get; set; }

    [ObservableProperty]
    public partial bool PreferOfflineMode { get; set; }

    [ObservableProperty]
    public partial bool IsBusy { get; set; }

    [ObservableProperty]
    public partial string BusyStatusText { get; set; }

    [ObservableProperty]
    public partial bool IsRecording { get; set; }

    [ObservableProperty]
    public partial string RecordingDurationText { get; set; }

    [ObservableProperty]
    public partial string VoiceButtonText { get; set; }

    [ObservableProperty]
    public partial bool HasVoiceRetryAvailable { get; set; }

    [ObservableProperty]
    public partial string VoiceErrorHint { get; set; }

    [ObservableProperty]
    public partial string AssistantReply { get; set; }

    [ObservableProperty]
    public partial bool HasAssistantReply { get; set; }

    [ObservableProperty]
    public partial string FallbackNotice { get; set; }

    [ObservableProperty]
    public partial bool HasFallbackNotice { get; set; }

    [ObservableProperty]
    public partial bool HasPendingWrites { get; set; }

    [ObservableProperty]
    public partial int SelectedWriteCount { get; set; }

    [ObservableProperty]
    public partial string ConfirmExecuteButtonText { get; set; }

    [ObservableProperty]
    public partial string ToggleSelectAllText { get; set; }

    [ObservableProperty]
    public partial bool CanExecuteSelected { get; set; }

    [ObservableProperty]
    public partial bool HasQueryResults { get; set; }

    [ObservableProperty]
    public partial bool HasEmptyQueryResult { get; set; }

    [ObservableProperty]
    public partial string QueryCardHeader { get; set; }

    [ObservableProperty]
    public partial bool HasHistory { get; set; }

    [ObservableProperty]
    public partial bool ShowExamplePrompts { get; set; }

    public AiAssistantViewModel(
        AiAssistantService aiService,
        TodoRepository repository,
        AiConversationStore conversationStore,
        DiagnosticsState diagnostics)
    {
        _aiService = aiService;
        _repository = repository;
        _conversationStore = conversationStore;
        _diagnostics = diagnostics;

        InputText = string.Empty;
        ActiveModeText = string.Empty;
        ActiveModeTone = "Warning";
        BusyStatusText = string.Empty;
        RecordingDurationText = "00:00 / 02:00";
        VoiceButtonText = "语音输入";
        VoiceErrorHint = string.Empty;
        AssistantReply = string.Empty;
        FallbackNotice = string.Empty;
        ConfirmExecuteButtonText = "确认执行 (0)";
        ToggleSelectAllText = "全选";
        QueryCardHeader = "查询结果";

        RefreshModeStatus();
        ReloadHistoryFromStore();
    }

    partial void OnIsBusyChanged(bool value) => UpdateWriteSelectionSummary();

    private void ReloadHistoryFromStore()
    {
        HistoryTurns.Clear();
        foreach (AiConversationTurn turn in _conversationStore.GetTurns())
        {
            HistoryTurns.Add(new AiHistoryTurnDisplayItem(turn));
        }

        UpdateEmptyHeroVisibility();
    }

    private void UpdateEmptyHeroVisibility()
    {
        HasHistory = HistoryTurns.Count > 0;
        ShowExamplePrompts = !HasHistory && !HasPendingWrites && !HasQueryResults && !HasAssistantReply;
    }

    public void RefreshModeStatus()
    {
        _suppressOfflineToggle = true;
        try
        {
            PreferOfflineMode = _aiService.PreferOfflineAiParser;
            ActiveModeText = _aiService.GetActiveModeSummary();
            IsOnlineModeActive = _aiService.IsOnlineModeActive;
            ActiveModeTone = IsOnlineModeActive ? "Success" : "Neutral";
        }
        finally
        {
            _suppressOfflineToggle = false;
        }
    }

    public void UpdateRecordingDuration(TimeSpan elapsed)
    {
        RecordingDurationText = $"{(int)elapsed.TotalMinutes:D2}:{elapsed.Seconds:D2} / 02:00";
        if (IsRecording)
        {
            VoiceButtonText = $"停止录音 {(int)elapsed.TotalMinutes:D2}:{elapsed.Seconds:D2}";
        }
    }

    public async Task ConsumePendingHandoffIfAnyAsync()
    {
        string? pending = _aiService.PendingHandoffInput;
        if (string.IsNullOrWhiteSpace(pending)) return;

        _aiService.PendingHandoffInput = null;
        InputText = pending;
        await ParseInputAsync();
    }

    partial void OnPreferOfflineModeChanged(bool value)
    {
        if (_suppressOfflineToggle) return;
        _aiService.PreferOfflineAiParser = value;
        RefreshModeStatus();
    }

    public void ApplyExamplePrompt(string prompt) => InputText = prompt;

    [RelayCommand]
    public async Task ParseInputAsync()
    {
        string text = InputText?.Trim() ?? string.Empty;
        if (string.IsNullOrEmpty(text))
        {
            MainWindow.ShowGlobalBanner("请先输入自然语言指令，或点击语音输入。", title: "提示");
            return;
        }

        IsBusy = true;
        HasVoiceRetryAvailable = false;
        BusyStatusText = _aiService.IsOnlineModeActive ? "正在解析指令…" : "正在使用离线规则解析…";

        try
        {
            AiPlanResult plan = await _aiService.PlanAsync(text).ConfigureAwait(false);

            var queryOps = plan.Operations.Where(o => o.Kind == AiOperationKind.QueryTasks).ToList();
            var writeOps = plan.Operations.Where(o => o.IsWriteOperation).ToList();
            _lastQueryOps = queryOps;

            var allMatches = new List<AiQueryMatch>();
            string queryHeader = "查询结果";
            if (queryOps.Count > 0)
            {
                queryHeader = queryOps.Count == 1
                    ? queryOps[0].Summary
                    : $"查询结果（{queryOps.Count} 项查询）";

                foreach (AiOperation qOp in queryOps)
                {
                    IReadOnlyList<AiQueryMatch> matches = await _aiService.ExecuteQueryAsync(qOp).ConfigureAwait(false);
                    allMatches.AddRange(matches);
                }
            }

            string modeLabel = plan.UsedOfflineFallback ? "离线" : (plan.ModelUsed ?? _aiService.GetActiveModeSummary());
            var turn = new AiConversationTurn(
                Id: Guid.NewGuid().ToString("N"),
                AtMs: DateTimeOffset.UtcNow.ToUnixTimeMilliseconds(),
                UserInput: text,
                AssistantReply: string.IsNullOrWhiteSpace(plan.AssistantReply)
                    ? (writeOps.Count > 0 ? $"已识别 {writeOps.Count} 项操作，请确认执行。" : $"找到 {allMatches.Count} 条待办。")
                    : plan.AssistantReply,
                ModeLabel: modeLabel,
                UsedOfflineFallback: plan.UsedOfflineFallback,
                FallbackReason: plan.FallbackReason,
                Outcomes: []);
            _currentTurn = turn;
            _conversationStore.AddOrUpdateTurn(turn);

            _diagnostics.RunOnUi(() =>
            {
                InputText = string.Empty;
                AssistantReply = turn.AssistantReply;
                HasAssistantReply = !string.IsNullOrWhiteSpace(turn.AssistantReply);

                FallbackNotice = plan.FallbackReason ?? string.Empty;
                HasFallbackNotice = plan.UsedOfflineFallback && !string.IsNullOrWhiteSpace(plan.FallbackReason);

                ClearWriteItemsInternal();
                foreach (AiOperation wOp in writeOps)
                {
                    var preview = new AiOperationPreviewItem(wOp);
                    preview.PropertyChanged += OnPreviewItemPropertyChanged;
                    PendingWriteOperations.Add(preview);
                }
                UpdateWriteSelectionSummary();

                QueryMatches.Clear();
                foreach (AiQueryMatch m in allMatches)
                {
                    QueryMatches.Add(new AiQueryMatchDisplayItem(m));
                }

                QueryCardHeader = $"{queryHeader}（共 {QueryMatches.Count} 条）";
                HasQueryResults = queryOps.Count > 0;
                HasEmptyQueryResult = queryOps.Count > 0 && QueryMatches.Count == 0;

                ReloadHistoryFromStore();
                RefreshModeStatus();
            });
        }
        catch (Exception ex)
        {
            UserFacingErrorInfo err = UserFacingError.From(ex, "解析指令");
            _diagnostics.RunOnUi(() =>
                MainWindow.ShowErrorBanner(err.FriendlyMessage, title: "解析失败", technicalDetails: err.TechnicalDetails));
        }
        finally
        {
            _diagnostics.RunOnUi(() =>
            {
                IsBusy = false;
                BusyStatusText = string.Empty;
            });
        }
    }

    /// <summary>
    /// N-42: Re-runs the most recent query operations after editing/deleting a query match row.
    /// </summary>
    public async Task RefreshLastQueryAsync()
    {
        if (_lastQueryOps.Count == 0) return;

        try
        {
            var allMatches = new List<AiQueryMatch>();
            foreach (AiOperation qOp in _lastQueryOps)
            {
                IReadOnlyList<AiQueryMatch> matches = await _aiService.ExecuteQueryAsync(qOp).ConfigureAwait(false);
                allMatches.AddRange(matches);
            }

            _diagnostics.RunOnUi(() =>
            {
                QueryMatches.Clear();
                foreach (AiQueryMatch m in allMatches)
                {
                    QueryMatches.Add(new AiQueryMatchDisplayItem(m));
                }

                string headerBase = _lastQueryOps.Count == 1 ? _lastQueryOps[0].Summary : "查询结果";
                QueryCardHeader = $"{headerBase}（共 {QueryMatches.Count} 条）";
                HasEmptyQueryResult = QueryMatches.Count == 0;
            });
        }
        catch
        {
            // Non-fatal refresh error.
        }
    }

    private void OnPreviewItemPropertyChanged(object? sender, PropertyChangedEventArgs e)
    {
        if (e.PropertyName == nameof(AiOperationPreviewItem.IsSelected))
        {
            UpdateWriteSelectionSummary();
        }
    }

    private void ClearWriteItemsInternal()
    {
        foreach (AiOperationPreviewItem item in PendingWriteOperations)
        {
            item.PropertyChanged -= OnPreviewItemPropertyChanged;
        }

        PendingWriteOperations.Clear();
    }

    private void UpdateWriteSelectionSummary()
    {
        int total = PendingWriteOperations.Count;
        int selected = PendingWriteOperations.Count(i => i.IsSelected);
        HasPendingWrites = total > 0;
        SelectedWriteCount = selected;
        ConfirmExecuteButtonText = $"确认执行 ({selected})";
        ToggleSelectAllText = total > 0 && selected == total ? "取消全选" : "全选";
        CanExecuteSelected = !IsBusy && selected > 0;
        UpdateEmptyHeroVisibility();
    }

    [RelayCommand]
    public void ToggleSelectAll()
    {
        if (PendingWriteOperations.Count == 0) return;

        bool selectAll = PendingWriteOperations.Any(i => !i.IsSelected);
        foreach (AiOperationPreviewItem item in PendingWriteOperations)
        {
            item.IsSelected = selectAll;
        }

        UpdateWriteSelectionSummary();
    }

    public IReadOnlyList<AiOperation> GetSelectedWriteOperations() =>
        PendingWriteOperations
            .Where(item => item.IsSelected)
            .Select(item => item.Operation)
            .ToList();

    public async Task ExecuteSelectedOperationsAsync()
    {
        IReadOnlyList<AiOperation> selected = GetSelectedWriteOperations();
        if (selected.Count == 0)
        {
            MainWindow.ShowGlobalBanner("请至少勾选一项待确认操作后再执行。", title: "未勾选操作");
            return;
        }

        IsBusy = true;
        BusyStatusText = "正在执行已确认的操作…";
        try
        {
            // Capture tags before delete operations so undo can restore them too.
            var deletedTagSnapshots = new Dictionary<string, List<string>>(StringComparer.Ordinal);
            foreach (AiOperation op in selected.Where(o => o.Kind == AiOperationKind.DeleteTask && !string.IsNullOrWhiteSpace(o.TaskId)))
            {
                IReadOnlyList<TagItem> tags = await _repository.GetTagsForTaskAsync(op.TaskId!).ConfigureAwait(false);
                deletedTagSnapshots[op.TaskId!] = tags.Select(t => t.Id).ToList();
            }

            AiExecutionSummary summary = await _aiService.ExecuteOperationsAsync(selected).ConfigureAwait(false);

            // Persist outcomes into the active conversation turn (F-28)
            if (_currentTurn is not null)
            {
                List<AiTurnOutcomeItem> updatedOutcomes = _currentTurn.Outcomes.ToList();
                updatedOutcomes.AddRange(summary.Items.Select(r =>
                    new AiTurnOutcomeItem(r.Operation.Summary, r.Operation.Kind.ToDisplayBadge(), r.Success, r.Message)));
                _currentTurn = _currentTurn with { Outcomes = updatedOutcomes };
                _conversationStore.AddOrUpdateTurn(_currentTurn);
            }

            var resultByOp = summary.Items.ToDictionary(i => i.Operation);

            _diagnostics.RunOnUi(() =>
            {
                // U-11 / N-31: Mark per-item badges directly on cards; remove succeeded items, keep failed items with inline error reason.
                for (int i = PendingWriteOperations.Count - 1; i >= 0; i--)
                {
                    AiOperationPreviewItem preview = PendingWriteOperations[i];
                    if (preview.IsSelected && resultByOp.TryGetValue(preview.Operation, out AiExecutionItemResult? itemRes))
                    {
                        preview.MarkOutcome(itemRes.Success, itemRes.Message);
                        if (itemRes.Success)
                        {
                            preview.PropertyChanged -= OnPreviewItemPropertyChanged;
                            PendingWriteOperations.RemoveAt(i);
                        }
                    }
                }

                UpdateWriteSelectionSummary();
                ReloadHistoryFromStore();

                // Wire UndoService for reversible executed operations (create / complete / delete).
                List<AiExecutionItemResult> undoable = summary.Items
                    .Where(r => r.Success &&
                                (r.Operation.Kind == AiOperationKind.CreateTask && !string.IsNullOrWhiteSpace(r.AffectedTaskId)
                                 || r.Operation.Kind == AiOperationKind.CompleteOccurrence && !string.IsNullOrWhiteSpace(r.AffectedOccurrenceId)
                                 || r.Operation.Kind == AiOperationKind.DeleteTask && !string.IsNullOrWhiteSpace(r.AffectedTaskId)))
                    .ToList();

                if (summary.AllSucceeded && undoable.Count > 0)
                {
                    MainWindow.ShowUndoBanner(
                        $"已执行 {summary.SuccessCount} 项操作",
                        async () =>
                        {
                            foreach (AiExecutionItemResult r in undoable)
                            {
                                if (r.Operation.Kind == AiOperationKind.CreateTask && r.AffectedTaskId is not null)
                                {
                                    await _repository.SoftDeleteTaskAsync(r.AffectedTaskId).ConfigureAwait(false);
                                }
                                else if (r.Operation.Kind == AiOperationKind.CompleteOccurrence && r.AffectedOccurrenceId is not null)
                                {
                                    await _repository.ReopenOccurrenceAsync(r.AffectedOccurrenceId, isUndo: true).ConfigureAwait(false);
                                }
                                else if (r.Operation.Kind == AiOperationKind.DeleteTask && r.AffectedTaskId is not null)
                                {
                                    List<string> tagIds = deletedTagSnapshots.TryGetValue(r.AffectedTaskId, out List<string>? saved) ? saved : [];
                                    await _repository.RestoreDeletedTaskAsync(r.AffectedTaskId, tagIds).ConfigureAwait(false);
                                }
                            }
                        });
                }
                else if (summary.AllSucceeded)
                {
                    MainWindow.ShowGlobalBanner($"执行完成（成功 {summary.SuccessCount} 项）", severity: InfoBarSeverity.Success);
                }
                else
                {
                    MainWindow.ShowGlobalBanner(
                        $"成功 {summary.SuccessCount} 项，失败 {summary.FailureCount} 项，请在下方卡片查看失败原因。",
                        title: "部分操作未能执行",
                        severity: InfoBarSeverity.Warning);
                }
            });
        }
        catch (Exception ex)
        {
            UserFacingErrorInfo err = UserFacingError.From(ex, "执行操作");
            _diagnostics.RunOnUi(() =>
                MainWindow.ShowErrorBanner(err.FriendlyMessage, title: "执行异常", technicalDetails: err.TechnicalDetails));
        }
        finally
        {
            _diagnostics.RunOnUi(() =>
            {
                IsBusy = false;
                BusyStatusText = string.Empty;
            });
        }
    }

    [RelayCommand]
    public void ClearPreview()
    {
        ClearWriteItemsInternal();
        UpdateWriteSelectionSummary();
        QueryMatches.Clear();
        _lastQueryOps = [];
        HasQueryResults = false;
        HasEmptyQueryResult = false;
        AssistantReply = string.Empty;
        HasAssistantReply = false;
        FallbackNotice = string.Empty;
        HasFallbackNotice = false;
        UpdateEmptyHeroVisibility();
    }

    public void ClearAllHistory()
    {
        _conversationStore.ClearTurns();
        _currentTurn = null;
        ClearPreview();
        ReloadHistoryFromStore();
    }

    public async Task TranscribeAndParseAudioAsync(byte[] wavBytes)
    {
        _diagnostics.AssertUiThread();
        if (wavBytes.Length <= 44)
        {
            MainWindow.ShowGlobalBanner("录音时间过短，未捕获到有效声音，请重试。", title: "语音识别", severity: InfoBarSeverity.Warning);
            return;
        }

        IsBusy = true;
        HasVoiceRetryAvailable = false;
        BusyStatusText = "正在进行语音转文字…";

        try
        {
            var flow = new AiVoiceFlowCoordinator(_diagnostics);
            await flow.TranscribeAndParseAsync(
                wavBytes,
                (bytes, ct) => _aiService.TranscribeAudioAsync(bytes, ct),
                setInputTextOnUi: text =>
                {
                    _diagnostics.AssertUiThread();
                    _conversationStore.ClearRetainedAudio();
                    InputText = text;
                },
                parseInputOnUiAsync: async () =>
                {
                    _diagnostics.AssertUiThread();
                    await ParseInputAsync();
                },
                showWarningOnUi: (title, msg) =>
                {
                    _conversationStore.RetainFailedAudio(wavBytes);
                    VoiceErrorHint = msg;
                    HasVoiceRetryAvailable = true;
                })
                .ConfigureAwait(false);
        }
        catch (Exception ex)
        {
            // F-28: Retain WAV for 60 seconds in memory so user can click "重试识别" without re-recording!
            _conversationStore.RetainFailedAudio(wavBytes);
            UserFacingErrorInfo err = UserFacingError.From(ex, "语音识别");
            _diagnostics.RunOnUi(() =>
            {
                VoiceErrorHint = err.FriendlyMessage;
                HasVoiceRetryAvailable = true;
                MainWindow.ShowErrorBanner(err.FriendlyMessage, title: "语音识别失败", technicalDetails: err.TechnicalDetails);
            });
        }
        finally
        {
            _diagnostics.RunOnUi(() =>
            {
                _diagnostics.AssertUiThread();
                IsBusy = false;
                BusyStatusText = string.Empty;
            });
        }
    }

    public async Task RetryRetainedAudioAsync()
    {
        byte[]? wav = _conversationStore.TryGetRetainedAudio();
        if (wav is null)
        {
            HasVoiceRetryAvailable = false;
            MainWindow.ShowGlobalBanner("保留的录音已超过 60 秒有效期，请重新录音。", severity: InfoBarSeverity.Warning);
            return;
        }

        await TranscribeAndParseAudioAsync(wav);
    }

    public void DismissVoiceRetry()
    {
        _conversationStore.ClearRetainedAudio();
        HasVoiceRetryAvailable = false;
        VoiceErrorHint = string.Empty;
    }

    public void SetRecordingState(bool recording)
    {
        IsRecording = recording;
        VoiceButtonText = recording ? "停止录音 00:00" : "语音输入";
        if (!recording)
        {
            RecordingDurationText = "00:00 / 02:00";
        }
    }
}
