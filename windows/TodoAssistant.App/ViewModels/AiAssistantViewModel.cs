using System.Collections.ObjectModel;
using System.ComponentModel;
using System.Globalization;
using CommunityToolkit.Mvvm.ComponentModel;
using CommunityToolkit.Mvvm.Input;
using Microsoft.UI.Xaml.Controls;
using TodoAssistant.App.Services;
using TodoAssistant.App.Views;
using TodoAssistant.Core.Ai;
using TodoAssistant.Core.Models;
using TodoAssistant.Presentation;

namespace TodoAssistant.App.ViewModels;

public sealed partial class AiOperationPreviewItem : ObservableObject
{
    public AiOperation Operation { get; }

    [ObservableProperty]
    public partial bool IsSelected { get; set; }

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

    private static string BuildDetailLines(AiOperation op)
    {
        var lines = new List<string>();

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
                    lines.Add($"提醒时刻：{m / 60:D2}:{m % 60:D2}");
                }
                if (op.LeadReminders is { Count: > 0 })
                {
                    lines.Add($"提前提醒：{string.Join("、", op.LeadReminders.Select(TaskSummaryFormatter.FormatLeadShort))}");
                }
                if (op.AckMode.HasValue)
                {
                    lines.Add($"提醒方式：{op.AckMode.Value.ToDisplayName()}");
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
                if (!string.IsNullOrWhiteSpace(op.TaskTitleHint)) lines.Add($"目标任务：{op.TaskTitleHint}");
                if (!string.IsNullOrWhiteSpace(op.NewTitle)) lines.Add($"新标题：{op.NewTitle}");
                if (!string.IsNullOrWhiteSpace(op.DueAtIso)) lines.Add($"新时间：{FormatIsoDisplay(op.DueAtIso)}");
                if (!string.IsNullOrWhiteSpace(op.RRule)) lines.Add($"新重复规律：{TaskSummaryFormatter.FormatRRuleSummary(op.RRule)}");
                if (op.AckMode.HasValue) lines.Add($"新提醒方式：{op.AckMode.Value.ToDisplayName()}");
                if (op.Archived.HasValue) lines.Add($"归档状态：{(op.Archived.Value ? "归档" : "恢复")}");
                break;

            case AiOperationKind.CompleteOccurrence:
                if (!string.IsNullOrWhiteSpace(op.TaskTitleHint)) lines.Add($"目标：{op.TaskTitleHint}");
                lines.Add($"动作：{(op.Action == "skip" ? "跳过本次" : "标记已完成")}");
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
                    string presetZh = op.Preset switch
                    {
                        "10m" => "10 分钟后",
                        "1h" => "1 小时后",
                        "tonight" => "今晚 20:00",
                        "tomorrow_morning" => "明天早上 09:00",
                        _ => op.Preset
                    };
                    lines.Add($"推迟至：{presetZh}");
                }
                break;

            case AiOperationKind.StartTimer:
                if (!string.IsNullOrWhiteSpace(op.TaskTitleHint)) lines.Add($"计时名称：{op.TaskTitleHint}");
                lines.Add(op.TimerMinutes.HasValue
                    ? $"时长：{op.TimerMinutes.Value} 分钟（如无同名模板将自动创建并开始）"
                    : "将匹配已有计时模板并立即开始");
                break;

            case AiOperationKind.DeleteTask:
                if (!string.IsNullOrWhiteSpace(op.TaskTitleHint)) lines.Add($"待删除目标：{op.TaskTitleHint}");
                if (!string.IsNullOrWhiteSpace(op.Reason)) lines.Add($"原因：{op.Reason}");
                lines.Add("执行前将弹出二次确认，确认后同步移除该任务。");
                break;
        }

        return string.Join(" · ", lines);
    }

    private static string FormatIsoDisplay(string iso)
    {
        return DateTimeOffset.TryParse(iso, CultureInfo.InvariantCulture, DateTimeStyles.RoundtripKind, out DateTimeOffset dto)
            ? dto.ToLocalTime().ToString("yyyy-MM-dd HH:mm", CultureInfo.InvariantCulture)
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

public sealed partial class AiAssistantViewModel : ObservableObject
{
    private readonly AiAssistantService _aiService;
    private readonly DiagnosticsState _diagnostics;
    private bool _suppressOfflineToggle;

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

    public AiAssistantViewModel(AiAssistantService aiService, DiagnosticsState diagnostics)
    {
        _aiService = aiService;
        _diagnostics = diagnostics;

        InputText = string.Empty;
        ActiveModeText = string.Empty;
        ActiveModeTone = "Warning";
        BusyStatusText = string.Empty;
        RecordingDurationText = "00:00 / 02:00";
        VoiceButtonText = "语音输入";
        AssistantReply = string.Empty;
        FallbackNotice = string.Empty;
        ConfirmExecuteButtonText = "确认执行 (0)";
        ToggleSelectAllText = "全选";
        QueryCardHeader = "查询结果";

        RefreshModeStatus();
    }

    partial void OnIsBusyChanged(bool value)
    {
        UpdateWriteSelectionSummary();
    }

    public void RefreshModeStatus()
    {
        _suppressOfflineToggle = true;
        try
        {
            PreferOfflineMode = _aiService.PreferOfflineAiParser;
            ActiveModeText = _aiService.GetActiveModeSummary();
            IsOnlineModeActive = _aiService.IsOnlineModeActive;
            ActiveModeTone = IsOnlineModeActive ? "Success" : "Warning";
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
        if (string.IsNullOrWhiteSpace(pending))
        {
            return;
        }

        _aiService.PendingHandoffInput = null;
        InputText = pending;
        await ParseInputAsync();
    }

    partial void OnPreferOfflineModeChanged(bool value)
    {
        if (_suppressOfflineToggle)
        {
            return;
        }

        _aiService.PreferOfflineAiParser = value;
        RefreshModeStatus();
    }

    public void ApplyExamplePrompt(string prompt)
    {
        InputText = prompt;
    }

    [RelayCommand]
    public async Task ParseInputAsync()
    {
        string text = InputText?.Trim() ?? string.Empty;
        if (string.IsNullOrEmpty(text))
        {
            MainWindow.ShowGlobalBanner("请先输入自然语言指令，或点击「语音输入」说话。", title: "提示");
            return;
        }

        IsBusy = true;
        BusyStatusText = _aiService.IsOnlineModeActive ? "正在调用在线模型解析指令..." : "正在使用离线规则解析指令...";

        try
        {
            AiPlanResult plan = await _aiService.PlanAsync(text).ConfigureAwait(false);

            var queryOps = plan.Operations.Where(o => o.Kind == AiOperationKind.QueryTasks).ToList();
            var writeOps = plan.Operations.Where(o => o.IsWriteOperation).ToList();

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

            _diagnostics.RunOnUi(() =>
            {
                AssistantReply = plan.AssistantReply;
                HasAssistantReply = !string.IsNullOrWhiteSpace(plan.AssistantReply);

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

                RefreshModeStatus();
            });
        }
        catch (Exception ex)
        {
            _diagnostics.RunOnUi(() =>
                MainWindow.ShowGlobalBanner(ex.Message, title: "解析失败", severity: InfoBarSeverity.Error));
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
    }

    [RelayCommand]
    public void ToggleSelectAll()
    {
        if (PendingWriteOperations.Count == 0)
        {
            return;
        }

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
        BusyStatusText = "正在执行已确认的操作...";
        try
        {
            AiExecutionSummary summary = await _aiService.ExecuteOperationsAsync(selected).ConfigureAwait(false);
            string detailText = string.Join("；", summary.Items.Select(r =>
                $"{(r.Success ? "✓" : "✗")} {r.Message}"));

            _diagnostics.RunOnUi(() =>
            {
                // S-30: Remove ONLY items that were BOTH checked AND succeeded (preserve unchecked & failed items).
                var succeededOps = new HashSet<AiOperation>(
                    summary.Items.Where(i => i.Success).Select(i => i.Operation));

                for (int i = PendingWriteOperations.Count - 1; i >= 0; i--)
                {
                    AiOperationPreviewItem preview = PendingWriteOperations[i];
                    if (preview.IsSelected && succeededOps.Contains(preview.Operation))
                    {
                        preview.PropertyChanged -= OnPreviewItemPropertyChanged;
                        PendingWriteOperations.RemoveAt(i);
                    }
                }

                UpdateWriteSelectionSummary();

                if (summary.AllSucceeded)
                {
                    MainWindow.ShowGlobalBanner(
                        detailText,
                        title: $"执行完成（成功 {summary.SuccessCount} 项）",
                        severity: InfoBarSeverity.Success);
                }
                else
                {
                    MainWindow.ShowGlobalBanner(
                        detailText,
                        title: $"部分执行失败（成功 {summary.SuccessCount} 项，失败 {summary.FailureCount} 项）",
                        severity: InfoBarSeverity.Error);
                }
            });
        }
        catch (Exception ex)
        {
            _diagnostics.RunOnUi(() =>
                MainWindow.ShowGlobalBanner(ex.Message, title: "执行异常", severity: InfoBarSeverity.Error));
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
        HasQueryResults = false;
        HasEmptyQueryResult = false;
        AssistantReply = string.Empty;
        HasAssistantReply = false;
        FallbackNotice = string.Empty;
        HasFallbackNotice = false;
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
        BusyStatusText = "正在进行语音转文字...";

        try
        {
            var flow = new AiVoiceFlowCoordinator(_diagnostics);
            await flow.TranscribeAndParseAsync(
                wavBytes,
                (bytes, ct) => _aiService.TranscribeAudioAsync(bytes, ct),
                setInputTextOnUi: text =>
                {
                    _diagnostics.AssertUiThread();
                    InputText = text;
                },
                parseInputOnUiAsync: async () =>
                {
                    _diagnostics.AssertUiThread();
                    await ParseInputAsync();
                },
                showWarningOnUi: (title, msg) =>
                    MainWindow.ShowGlobalBanner(msg, title: title, severity: InfoBarSeverity.Warning))
                .ConfigureAwait(false);
        }
        catch (Exception ex)
        {
            _diagnostics.RunOnUi(() =>
                MainWindow.ShowGlobalBanner(ex.Message, title: "语音识别失败", severity: InfoBarSeverity.Error));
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
