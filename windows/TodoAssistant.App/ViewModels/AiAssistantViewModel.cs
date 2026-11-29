using System.Collections.ObjectModel;
using System.Globalization;
using CommunityToolkit.Mvvm.ComponentModel;
using CommunityToolkit.Mvvm.Input;
using Microsoft.UI.Xaml.Media;
using TodoAssistant.App.Services;
using TodoAssistant.Core.Ai;
using TodoAssistant.Core.Models;
using Windows.UI;

namespace TodoAssistant.App.ViewModels;

public sealed partial class AiOperationPreviewItem : ObservableObject
{
    public AiOperation Operation { get; }

    [ObservableProperty]
    public partial bool IsSelected { get; set; }

    public string BadgeText { get; }
    public SolidColorBrush BadgeBackgroundBrush { get; }
    public SolidColorBrush BadgeForegroundBrush { get; }
    public SolidColorBrush CardBorderBrush { get; }
    public SolidColorBrush CardBackgroundBrush { get; }
    public bool IsDestructive => Operation.IsDestructive;
    public string Summary => Operation.Summary;
    public string DetailLines { get; }
    public bool HasDetails => !string.IsNullOrWhiteSpace(DetailLines);

    public AiOperationPreviewItem(AiOperation operation)
    {
        Operation = operation;
        IsSelected = true;
        BadgeText = operation.Kind.ToDisplayBadge();

        Color accent = operation.Kind switch
        {
            AiOperationKind.CreateTask => Color.FromArgb(255, 37, 99, 235),       // Blue
            AiOperationKind.UpdateTask => Color.FromArgb(255, 124, 58, 237),      // Purple
            AiOperationKind.CompleteOccurrence => Color.FromArgb(255, 22, 163, 74), // Green
            AiOperationKind.SnoozeOccurrence => Color.FromArgb(255, 217, 119, 6),  // Amber
            AiOperationKind.StartTimer => Color.FromArgb(255, 13, 148, 136),      // Teal
            AiOperationKind.DeleteTask => Color.FromArgb(255, 220, 38, 38),       // Red
            _ => Color.FromArgb(255, 100, 116, 139)                               // Slate
        };

        BadgeBackgroundBrush = new SolidColorBrush(Color.FromArgb(36, accent.R, accent.G, accent.B));
        BadgeForegroundBrush = new SolidColorBrush(accent);

        if (operation.IsDestructive)
        {
            CardBorderBrush = new SolidColorBrush(Color.FromArgb(170, 220, 38, 38));
            CardBackgroundBrush = new SolidColorBrush(Color.FromArgb(22, 220, 38, 38));
        }
        else
        {
            CardBorderBrush = new SolidColorBrush(Color.FromArgb(40, 128, 128, 128));
            CardBackgroundBrush = new SolidColorBrush(Color.FromArgb(10, 128, 128, 128));
        }

        DetailLines = BuildDetailLines(operation);
    }

    private static string BuildDetailLines(AiOperation op)
    {
        var lines = new List<string>();

        switch (op.Kind)
        {
            case AiOperationKind.CreateTask:
                if (op.TriggerType.HasValue)
                {
                    lines.Add($"类型：{op.TriggerType.Value.ToDisplayName()}");
                }
                if (!string.IsNullOrWhiteSpace(op.DueAtIso))
                {
                    lines.Add($"时间：{FormatIsoDisplay(op.DueAtIso)}");
                }
                if (!string.IsNullOrWhiteSpace(op.RRule))
                {
                    lines.Add($"规则：{op.RRule}");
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
                    lines.Add($"提前提醒：{string.Join("、", op.LeadReminders.Select(FormatLeadMinutes))}");
                }
                if (op.AckMode.HasValue)
                {
                    lines.Add($"确认模式：{op.AckMode.Value.ToDisplayName()}");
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
                if (!string.IsNullOrWhiteSpace(op.RRule)) lines.Add($"新规则：{op.RRule}");
                if (op.AckMode.HasValue) lines.Add($"新确认模式：{op.AckMode.Value.ToDisplayName()}");
                if (op.Archived.HasValue) lines.Add($"归档状态：{(op.Archived.Value ? "归档" : "取消归档")}");
                break;

            case AiOperationKind.CompleteOccurrence:
                if (!string.IsNullOrWhiteSpace(op.TaskTitleHint)) lines.Add($"目标：{op.TaskTitleHint}");
                lines.Add($"动作：{(op.Action == "skip" ? "跳过本次" : "标记已完成")}");
                break;

            case AiOperationKind.SnoozeOccurrence:
                if (!string.IsNullOrWhiteSpace(op.TaskTitleHint)) lines.Add($"目标：{op.TaskTitleHint}");
                if (op.SnoozeMinutes.HasValue)
                {
                    lines.Add($"延长/推迟：{op.SnoozeMinutes.Value} 分钟");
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
                    lines.Add($"推迟预设：{presetZh}");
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
                lines.Add("危险操作：执行前将弹出二次确认对话框，删除后进入同步墓碑。");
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

    private static string FormatLeadMinutes(int min)
    {
        if (min >= 1440 && min % 1440 == 0) return $"{min / 1440}天";
        if (min >= 60 && min % 60 == 0) return $"{min / 60}小时";
        return $"{min}分钟";
    }
}

public sealed class AiQueryMatchDisplayItem
{
    public string Title { get; }
    public string ScheduleSummary { get; }
    public string AckBadgeText { get; }
    public bool HasAckBadge { get; }
    public string TagsText { get; }
    public bool HasTags { get; }

    public AiQueryMatchDisplayItem(AiQueryMatch match)
    {
        Title = match.Title;
        ScheduleSummary = match.ScheduleSummary;
        AckBadgeText = match.AckMode.ToDisplayName();
        HasAckBadge = match.AckMode != AckMode.Notify;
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
    public partial double AudioLevelPercent { get; set; }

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
    public partial bool HasQueryResults { get; set; }

    [ObservableProperty]
    public partial bool HasEmptyQueryResult { get; set; }

    [ObservableProperty]
    public partial string QueryCardHeader { get; set; }

    [ObservableProperty]
    public partial string ExecutionBannerTitle { get; set; }

    [ObservableProperty]
    public partial string ExecutionBannerMessage { get; set; }

    [ObservableProperty]
    public partial bool IsExecutionBannerOpen { get; set; }

    [ObservableProperty]
    public partial bool IsExecutionError { get; set; }

    public AiAssistantViewModel(AiAssistantService aiService, DiagnosticsState diagnostics)
    {
        _aiService = aiService;
        _diagnostics = diagnostics;

        InputText = string.Empty;
        ActiveModeText = string.Empty;
        BusyStatusText = string.Empty;
        RecordingDurationText = "00:00 / 02:00";
        VoiceButtonText = "语音输入";
        AssistantReply = string.Empty;
        FallbackNotice = string.Empty;
        QueryCardHeader = "查询结果";
        ExecutionBannerTitle = string.Empty;
        ExecutionBannerMessage = string.Empty;

        RefreshModeStatus();
    }

    public void RefreshModeStatus()
    {
        _suppressOfflineToggle = true;
        try
        {
            PreferOfflineMode = _aiService.PreferOfflineAiParser;
            ActiveModeText = _aiService.GetActiveModeSummary();
            IsOnlineModeActive = _aiService.IsOnlineModeActive;
        }
        finally
        {
            _suppressOfflineToggle = false;
        }
    }

    public void UpdateRecordingMetrics(double normalizedLevel, TimeSpan elapsed)
    {
        AudioLevelPercent = Math.Clamp(normalizedLevel * 100.0, 0.0, 100.0);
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
            ShowBanner("提示", "请先输入自然语言指令，或点击「语音输入」说话。", isError: false);
            return;
        }

        IsBusy = true;
        BusyStatusText = _aiService.IsOnlineModeActive ? "正在调用在线模型解析指令..." : "正在使用离线规则解析指令...";
        IsExecutionBannerOpen = false;

        try
        {
            AiPlanResult plan = await _aiService.PlanAsync(text).ConfigureAwait(false);

            // Execute read-only query_tasks immediately without requiring write confirmation.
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

                PendingWriteOperations.Clear();
                foreach (AiOperation wOp in writeOps)
                {
                    PendingWriteOperations.Add(new AiOperationPreviewItem(wOp));
                }
                HasPendingWrites = PendingWriteOperations.Count > 0;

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
            _diagnostics.RunOnUi(() => ShowBanner("解析失败", ex.Message, isError: true));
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
            ShowBanner("未勾选操作", "请至少勾选一项待确认操作后再点击确认执行。", isError: false);
            return;
        }

        IsBusy = true;
        BusyStatusText = "正在执行已确认的操作...";
        try
        {
            AiExecutionSummary summary = await _aiService.ExecuteOperationsAsync(selected).ConfigureAwait(false);
            string detailText = string.Join("\n", summary.Items.Select(r =>
                $"{(r.Success ? "✓" : "✗")} {r.Message}"));

            _diagnostics.RunOnUi(() =>
            {
                if (summary.AllSucceeded)
                {
                    PendingWriteOperations.Clear();
                    HasPendingWrites = false;
                    ShowBanner(
                        $"执行完成（成功 {summary.SuccessCount} 项）",
                        detailText,
                        isError: false);
                }
                else
                {
                    // Remove only succeeded items so user can inspect failed ones
                    var failedOps = new HashSet<AiOperation>(summary.Items.Where(i => !i.Success).Select(i => i.Operation));
                    for (int i = PendingWriteOperations.Count - 1; i >= 0; i--)
                    {
                        if (!failedOps.Contains(PendingWriteOperations[i].Operation))
                        {
                            PendingWriteOperations.RemoveAt(i);
                        }
                    }

                    HasPendingWrites = PendingWriteOperations.Count > 0;
                    ShowBanner(
                        $"部分执行失败（成功 {summary.SuccessCount} 项，失败 {summary.FailureCount} 项）",
                        detailText,
                        isError: true);
                }
            });
        }
        catch (Exception ex)
        {
            _diagnostics.RunOnUi(() => ShowBanner("执行异常", ex.Message, isError: true));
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
        PendingWriteOperations.Clear();
        HasPendingWrites = false;
        QueryMatches.Clear();
        HasQueryResults = false;
        HasEmptyQueryResult = false;
        AssistantReply = string.Empty;
        HasAssistantReply = false;
        FallbackNotice = string.Empty;
        HasFallbackNotice = false;
        IsExecutionBannerOpen = false;
    }

    public async Task TranscribeAndParseAudioAsync(byte[] wavBytes)
    {
        if (wavBytes.Length <= 44)
        {
            ShowBanner("语音识别", "录音时间过短，未捕获到有效声音，请重试。", isError: true);
            return;
        }

        IsBusy = true;
        BusyStatusText = "正在进行语音转文字...";
        IsExecutionBannerOpen = false;

        try
        {
            AsrTranscriptionResult asr = await _aiService.TranscribeAudioAsync(wavBytes).ConfigureAwait(false);
            if (string.IsNullOrWhiteSpace(asr.Text))
            {
                _diagnostics.RunOnUi(() => ShowBanner("语音识别", "未识别出有效文字内容，请靠近麦克风重试。", isError: true));
                return;
            }

            _diagnostics.RunOnUi(() => InputText = asr.Text);
            await ParseInputAsync().ConfigureAwait(false);
        }
        catch (Exception ex)
        {
            _diagnostics.RunOnUi(() => ShowBanner("语音识别失败", ex.Message, isError: true));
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

    public void SetRecordingState(bool recording)
    {
        IsRecording = recording;
        VoiceButtonText = recording ? "停止录音 00:00" : "语音输入";
        if (!recording)
        {
            AudioLevelPercent = 0;
            RecordingDurationText = "00:00 / 02:00";
        }
    }

    public void ShowBanner(string title, string message, bool isError)
    {
        ExecutionBannerTitle = title;
        ExecutionBannerMessage = message;
        IsExecutionError = isError;
        IsExecutionBannerOpen = true;
    }
}
