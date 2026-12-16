using TodoAssistant.Core.Models;
using TodoAssistant.Core.Recurrence;

namespace TodoAssistant.Presentation;

/// <summary>
/// I-19 / U-17 / N-47 / N-54: Canonical UI terminology, action icon+label table, and unified feedback sentence builders.
/// Guarantees zero terminology drift across pages, menus, dialogs, and banners.
/// </summary>
public static class ActionCopyCatalog
{
    // Canonical action definitions (icon glyph + unified label)
    public const string QuickAddLabel = "速记";
    public const string NeedsAttentionSectionTitle = "需要处理";
    public const string MissedStateLabel = "已错过";
    public const string OfflineToggleLabel = "仅使用离线解析";

    public const string GlyphAdd = "\uE710";
    public const string GlyphQuickAdd = "\uE945";
    public const string GlyphEdit = "\uE70F";
    public const string GlyphDelete = "\uE74D";
    public const string GlyphArchive = "\uE7B8";
    public const string GlyphUnarchive = "\uE777";
    public const string GlyphStartTimer = "\uE768";
    public const string GlyphSnooze = "\uE823";
    public const string GlyphSkip = "\uE893";
    public const string GlyphMore = "\uE712";
    public const string GlyphSchedule = "\uE787";

    public static string FormatCompleted(string title, long? nextIntervalMs = null, DateTimeOffset? nowLocal = null)
    {
        return nextIntervalMs.HasValue
            ? $"已完成「{title}」，下次提醒 {RelativeTimeFormatter.FormatRelativeDateTime(nextIntervalMs.Value, nowLocal)}"
            : $"已完成「{title}」";
    }

    public static string FormatBatchCompleted(int count) => $"已完成 {count} 项";

    public static string FormatSkipped(string title, long? nextIntervalMs = null, DateTimeOffset? nowLocal = null)
    {
        return nextIntervalMs.HasValue
            ? $"已跳过「{title}」，下次提醒 {RelativeTimeFormatter.FormatRelativeDateTime(nextIntervalMs.Value, nowLocal)}"
            : $"已跳过「{title}」";
    }

    public static string FormatSnoozedTo(long targetMs, DateTimeOffset? nowLocal = null) =>
        $"已推迟到 {RelativeTimeFormatter.FormatRelativeDateTime(targetMs, nowLocal)}";

    public static string FormatSnoozedBatch(int count, long targetMs, DateTimeOffset? nowLocal = null) =>
        $"已将 {count} 项推迟到 {RelativeTimeFormatter.FormatRelativeDateTime(targetMs, nowLocal)}";

    public static string FormatExtendedTimer(int minutes) =>
        $"倒计时已延长 {minutes} 分钟";

    public static string FormatTimerStarted(string title, long dueAtMs, DateTimeOffset? nowLocal = null) =>
        $"已开始「{title}」，预计 {RelativeTimeFormatter.FormatClockTime(dueAtMs)} 结束";

    public static string FormatTimerCancelled(string title) => $"已取消计时「{title}」";

    public static string FormatDeleted(string title) => $"已删除「{title}」";

    public static string FormatArchived(string title, bool archived) =>
        archived ? $"已归档「{title}」" : $"已恢复「{title}」";

    public static string FormatScheduledInbox(string title, long dueAtMs, DateTimeOffset? nowLocal = null) =>
        $"已安排「{title}」到 {RelativeTimeFormatter.FormatRelativeDateTime(dueAtMs, nowLocal)}";

    public static string FormatSaved(string title, TriggerType trigger, bool isEdit)
    {
        if (isEdit)
        {
            return $"已更新「{title}」";
        }

        return trigger switch
        {
            TriggerType.Inbox => $"已添加到收件箱「{title}」",
            TriggerType.Timer => $"已新建计时模板「{title}」",
            _ => $"已创建「{title}」"
        };
    }

    public static string FormatReopened(string title) => $"已恢复「{title}」";

    public static string FormatDeleteConfirmDescription(string title, bool hasPairedDevices) =>
        hasPairedDevices
            ? $"将删除「{title}」并同步到已配对设备。"
            : $"将删除「{title}」及其后续提醒。";

    /// <summary>
    /// N-41: Shared snooze preset resolver used identically by AI preview cards and AiOperationExecutor.
    /// </summary>
    public static string DescribeSnoozePreset(string? preset, long nowMs, string timezone)
    {
        return (preset?.Trim().ToLowerInvariant()) switch
        {
            "10m" => $"10 分钟后（{RelativeTimeFormatter.FormatClockTime(nowMs + 10 * 60_000L)}）",
            "1h" => $"1 小时后（{RelativeTimeFormatter.FormatClockTime(nowMs + 60 * 60_000L)}）",
            "tonight" => RelativeTimeFormatter.FormatRelativeDateTime(ReminderStateMachine.ComputeSnoozeTonightMs(nowMs, timezone)),
            "tomorrow_morning" => RelativeTimeFormatter.FormatRelativeDateTime(ReminderStateMachine.ComputeSnoozeTomorrowMorningMs(nowMs, timezone)),
            _ => preset ?? "稍后"
        };
    }

    /// <summary>
    /// U-11 / N-54: Honest provider summary based on actual configured BaseUrl (never hardcoding "DeepSeek 在线").
    /// </summary>
    public static string DescribeAiProviderMode(bool preferOffline, bool hasLlmApiKey, string? llmBaseUrl, string? llmModel)
    {
        if (preferOffline)
        {
            return "离线";
        }

        if (!hasLlmApiKey)
        {
            return "离线（未配置密钥）";
        }

        string providerName = string.IsNullOrWhiteSpace(llmBaseUrl) ||
                              llmBaseUrl.Contains("deepseek.com", StringComparison.OrdinalIgnoreCase)
            ? "DeepSeek"
            : "OpenAI 兼容";

        string model = string.IsNullOrWhiteSpace(llmModel) ? "默认模型" : llmModel.Trim();
        return $"{providerName} · {model}";
    }

    public static string FormatAckTooltip(AckMode mode) => mode switch
    {
        AckMode.Notify => "仅通知：到点提醒一次，不重复催办",
        AckMode.Confirm => "需确认：未处理将按间隔重复提醒，直到确认完成或跳过",
        AckMode.Alarm => "强提醒：闹钟级循环提示，支持在允许时穿透夜间静默",
        _ => mode.ToDisplayName()
    };
}
