using System.Security;
using TodoAssistant.Core.Models;
using TodoAssistant.Core.Recurrence;

namespace TodoAssistant.Presentation;

/// <summary>
/// F-10 / N-11 / F-30 / F-32: Pure .NET WinRT Toast XML payload builder supporting
/// type-differentiated action buttons, alarm looping audio, and lockscreen/Toast privacy mode.
/// </summary>
public static class ToastPayloadBuilder
{
    public static readonly (string Key, string DisplayName)[] AlarmLoopSoundOptions =
    [
        ("Alarm", "经典闹钟（Looping.Alarm）"),
        ("Alarm2", "清脆铃声（Looping.Alarm2）"),
        ("Alarm3", "柔和提示（Looping.Alarm3）"),
        ("Alarm4", "渐强脉冲（Looping.Alarm4）"),
        ("Alarm5", "数字闹铃（Looping.Alarm5）"),
        ("Alarm6", "双音节拍（Looping.Alarm6）"),
        ("Alarm7", "和弦铃音（Looping.Alarm7）"),
        ("Alarm8", "明快节律（Looping.Alarm8）"),
        ("Alarm9", "清亮钟声（Looping.Alarm9）"),
        ("Alarm10", "活力提示（Looping.Alarm10）"),
        ("Default", "系统默认单次提示音")
    ];

    public static bool ShouldEnforceAlarmRingDuration(
        bool silent,
        bool isLeadReminder,
        AckMode ackMode,
        string? alarmLoopSound) =>
        !silent &&
        !isLeadReminder &&
        ackMode == AckMode.Alarm &&
        !string.Equals(alarmLoopSound?.Trim(), "Default", StringComparison.Ordinal);

    public static TimeSpan ResolveAlarmRingDuration(int configuredSeconds) =>
        TimeSpan.FromSeconds(Math.Clamp(configuredSeconds, 5, 180));

    public static string ResolveAudioNode(bool silent, bool isLeadReminder, AckMode ackMode, string? alarmLoopSound)
    {
        if (silent)
        {
            return "\n  <audio silent=\"true\" />";
        }

        if (!isLeadReminder && ackMode == AckMode.Alarm)
        {
            string sound = (alarmLoopSound?.Trim()) switch
            {
                "Default" => "Default",
                "Alarm" => "Alarm",
                "Alarm2" => "Alarm2",
                "Alarm3" => "Alarm3",
                "Alarm4" => "Alarm4",
                "Alarm5" => "Alarm5",
                "Alarm6" => "Alarm6",
                "Alarm7" => "Alarm7",
                "Alarm8" => "Alarm8",
                "Alarm9" => "Alarm9",
                "Alarm10" => "Alarm10",
                _ => "Alarm"
            };

            if (string.Equals(sound, "Default", StringComparison.Ordinal))
            {
                return "\n  <audio src=\"ms-winsoundevent:Notification.Default\" />";
            }

            return $"\n  <audio src=\"ms-winsoundevent:Notification.Looping.{sound}\" loop=\"true\" />";
        }

        return string.Empty;
    }

    public static string BuildOccurrenceToastXml(
        Occurrence occurrence,
        TaskItem task,
        bool isLeadReminder,
        string subtitle,
        string? notesPreview,
        bool silent,
        string? alarmLoopSound,
        bool privacyHideTitle,
        long nowMs,
        string timezone)
    {
        string encodedId = Uri.EscapeDataString(occurrence.Id);
        string escapedIdArg = SecurityElement.Escape(encodedId) ?? encodedId;

        string rawTitle;
        string rawSubtitle;
        string? rawNotes;

        if (privacyHideTitle)
        {
            // F-32: Privacy mode hides task title and notes from Toast banner & lockscreen.
            rawTitle = "待办助手提醒";
            rawSubtitle = "有 1 条待办提醒，打开应用查看";
            rawNotes = null;
        }
        else
        {
            rawTitle = task.TriggerType == TriggerType.Timer && !isLeadReminder
                ? $"计时结束 · {task.Title}"
                : task.Title;
            rawSubtitle = subtitle;
            rawNotes = notesPreview;
        }

        string escapedTitle = SecurityElement.Escape(ToastTextHelper.SanitizeXmlText(rawTitle)) ?? rawTitle;
        string escapedSubtitle = SecurityElement.Escape(ToastTextHelper.SanitizeXmlText(rawSubtitle)) ?? rawSubtitle;
        string notesNode = string.IsNullOrWhiteSpace(rawNotes)
            ? string.Empty
            : $"\n      <text>{SecurityElement.Escape(ToastTextHelper.SanitizeXmlText(rawNotes))}</text>";

        string scenario = silent
            ? "default"
            : isLeadReminder
                ? "reminder"
                : task.AckMode switch
                {
                    AckMode.Alarm => "alarm",
                    AckMode.Confirm => "reminder",
                    _ => "default"
                };
        string scenarioAttr = scenario == "default" ? string.Empty : $" scenario=\"{scenario}\"";
        string audioNode = ResolveAudioNode(silent, isLeadReminder, task.AckMode, alarmLoopSound);

        string actionsXml = BuildActionsXml(task, isLeadReminder, escapedIdArg, nowMs, timezone);

        return
            $"""
            <toast launch="action=occ_open;id={escapedIdArg}"{scenarioAttr}>
              <visual>
                <binding template="ToastGeneric">
                  <text>{escapedTitle}</text>
                  <text>{escapedSubtitle}</text>{notesNode}
                </binding>
              </visual>{audioNode}
              <actions>
            {actionsXml}
              </actions>
            </toast>
            """;
    }

    private static string BuildActionsXml(
        TaskItem task,
        bool isLeadReminder,
        string escapedIdArg,
        long nowMs,
        string timezone)
    {
        if (isLeadReminder)
        {
            return
                $"""
                    <action content="知道了" arguments="action=occ_ack;id={escapedIdArg}" activationType="foreground" />
                    <action content="已完成" arguments="action=occ_done;id={escapedIdArg}" activationType="foreground" />
                """;
        }

        if (task.TriggerType == TriggerType.Timer)
        {
            // Decision D3: Notify-mode timers auto-complete on fire; omit no-op +5/+10 extend buttons.
            if (task.AckMode == AckMode.Notify)
            {
                return
                    $"""
                        <action content="知道了" arguments="action=occ_ack;id={escapedIdArg}" activationType="foreground" />
                    """;
            }

            return
                $"""
                    <action content="完成" arguments="action=occ_done;id={escapedIdArg}" activationType="foreground" />
                    <action content="+5 分钟" arguments="action=occ_extend5;id={escapedIdArg}" activationType="foreground" />
                    <action content="+10 分钟" arguments="action=occ_extend10;id={escapedIdArg}" activationType="foreground" />
                """;
        }

        if (task.AckMode == AckMode.Notify)
        {
            return
                $"""
                    <action content="完成" arguments="action=occ_done;id={escapedIdArg}" activationType="foreground" />
                    <action content="1 小时后" arguments="action=occ_snooze60;id={escapedIdArg}" activationType="foreground" />
                    <action content="跳过本次" arguments="action=occ_skip;id={escapedIdArg}" placement="contextMenu" activationType="foreground" />
                """;
        }

        // Confirm / Alarm: 完成 · 10 分钟后 · 今晚（按 N-21 动态计算标签）+ 上下文菜单「跳过本次」
        string tonightLabel = SecurityElement.Escape(ReminderStateMachine.GetSnoozeTonightLabel(nowMs, timezone)) ?? "今晚";
        return
            $"""
                <action content="完成" arguments="action=occ_done;id={escapedIdArg}" activationType="foreground" />
                <action content="10 分钟后" arguments="action=occ_snooze10;id={escapedIdArg}" activationType="foreground" />
                <action content="{tonightLabel}" arguments="action=occ_snooze_tonight;id={escapedIdArg}" activationType="foreground" />
                <action content="跳过本次" arguments="action=occ_skip;id={escapedIdArg}" placement="contextMenu" activationType="foreground" />
            """;
    }
}
