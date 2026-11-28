using System.Collections.Concurrent;
using System.Security;
using Microsoft.Extensions.Logging;
using TodoAssistant.Core.Data;
using TodoAssistant.Core.Identity;
using TodoAssistant.Core.Scheduling;
using Windows.Data.Xml.Dom;
using Windows.UI.Notifications;

namespace TodoAssistant.App.Services;

/// <summary>
/// Spike A: Native Windows Toast notifications with action buttons ("完成", "10分钟后")
/// backed by WinRT ToastNotificationManager + explicit short AUMID ("TodoAssistant.App")
/// + in-process COM INotificationActivationCallback so notifications and cold-start
/// activations work reliably for unpackaged WinUI 3 apps (including elevated / EnableLUA=0).
/// </summary>
public sealed class NotificationService : IDisposable
{
    private const string ReminderGroup = "todoassistant-reminders";

    private readonly IReminderScheduler _scheduler;
    private readonly AppDatabase _database;
    private readonly DiagnosticsState _diagnostics;
    private readonly ILogger<NotificationService> _logger;
    private readonly ToastComActivator _comActivator = new();
    private readonly ConcurrentDictionary<string, DateTimeOffset> _recentActivations = new(StringComparer.Ordinal);

    private ToastNotifier? _notifier;
    private Action? _showMainWindowCallback;
    private bool _initialized;
    private bool _pendingColdStartFromToast;

    public bool IsRegistered { get; private set; }

    public NotificationService(
        IReminderScheduler scheduler,
        AppDatabase database,
        DiagnosticsState diagnostics,
        ILogger<NotificationService> logger)
    {
        _scheduler = scheduler;
        _database = database;
        _diagnostics = diagnostics;
        _logger = logger;

        _scheduler.ReminderDue += OnReminderDue;
    }

    public void SetShowMainWindowCallback(Action showMainWindowCallback)
    {
        _showMainWindowCallback = showMainWindowCallback;
    }

    public void MarkColdStartFromToast(bool startedFromToast)
    {
        _pendingColdStartFromToast = startedFromToast;
    }

    public void Initialize()
    {
        if (_initialized)
        {
            return;
        }

        _initialized = true;

        try
        {
            string iconPath = Path.Combine(AppContext.BaseDirectory, "Assets", "app.png");
            ToastComActivator.RegisterComRegistry("待办助手", File.Exists(iconPath) ? iconPath : null);
            _comActivator.RegisterClassObject(OnComNotificationActivated);

            _notifier = ToastNotificationManager.CreateToastNotifier(ToastComActivator.AppUserModelId);
            NotificationSetting setting = _notifier.Setting;

            IsRegistered = true;
            string statusText = setting == NotificationSetting.Enabled
                ? $"已注册 (WinRT Toast · {ToastComActivator.AppUserModelId})"
                : $"已注册，但系统通知受限：{DescribeSetting(setting)}";

            _diagnostics.RunOnUi(() =>
            {
                _diagnostics.ToastRegistered = true;
                _diagnostics.ToastStatusText = statusText;
            });

            _ = LogEventAsync(
                category: "notification",
                action: "registered",
                summary: $"WinRT Toast 注册成功 ({ToastComActivator.AppUserModelId})",
                details: $"setting={setting}, clsid={ToastComActivator.ActivatorClsid:B}");
        }
        catch (Exception ex)
        {
            IsRegistered = false;
            _logger.LogError(ex, "Failed to register WinRT Toast notification service.");
            _diagnostics.RunOnUi(() =>
            {
                _diagnostics.ToastRegistered = false;
                _diagnostics.ToastStatusText = $"注册失败: {ex.Message}";
            });

            _ = LogEventAsync("notification", "register_failed", "WinRT Toast 注册失败", details: ex.Message);
        }
    }

    public async Task<(bool Ok, string ReminderId, string Message)> SendTestReminderAsync(
        string? title = null,
        string? body = null,
        string? reminderId = null)
    {
        string id = string.IsNullOrWhiteSpace(reminderId)
            ? UuidV7Generator.Shared.NextString()
            : reminderId;

        string finalTitle = string.IsNullOrWhiteSpace(title)
            ? "待办助手 · 测试提醒"
            : title;

        string finalBody = string.IsNullOrWhiteSpace(body)
            ? $"触发时间：{DateTimeOffset.Now:HH:mm:ss}（可点击下方“完成”或“10分钟后”）"
            : body;

        if (!IsRegistered || _notifier is null)
        {
            string msg = "通知服务未注册，无法发送 Toast。";
            await LogEventAsync("notification", "send_failed", msg, id).ConfigureAwait(false);
            return (false, id, msg);
        }

        try
        {
            NotificationSetting setting = _notifier.Setting;
            if (setting != NotificationSetting.Enabled)
            {
                string blockedMsg = $"系统当前阻止了本应用通知：{DescribeSetting(setting)}";
                _diagnostics.RunOnUi(() => _diagnostics.ToastStatusText = blockedMsg);
                await LogEventAsync("notification", "blocked", blockedMsg, id, $"setting={setting}").ConfigureAwait(false);
                return (false, id, blockedMsg);
            }

            string xmlPayload = BuildReminderToastXml(id, finalTitle, finalBody);
            var xmlDoc = new XmlDocument();
            xmlDoc.LoadXml(xmlPayload);

            var toast = new ToastNotification(xmlDoc)
            {
                Tag = ToToastTag(id),
                Group = ReminderGroup
            };

            toast.Activated += OnToastObjectActivated;
            toast.Failed += OnToastFailed;

            _notifier.Show(toast);

            await LogEventAsync(
                category: "notification",
                action: "sent",
                summary: $"已发送 Toast：{finalTitle}",
                reminderId: id,
                details: finalBody).ConfigureAwait(false);

            return (true, id, "已发送测试提醒");
        }
        catch (Exception ex)
        {
            _logger.LogError(ex, "Failed to show toast notification.");
            await LogEventAsync(
                category: "notification",
                action: "send_failed",
                summary: $"发送 Toast 失败：{ex.Message}",
                reminderId: id).ConfigureAwait(false);
            return (false, id, ex.Message);
        }
    }

    public async Task<ScheduledReminder> ScheduleTestReminderInSecondsAsync(int seconds)
    {
        string id = UuidV7Generator.Shared.NextString();
        DateTimeOffset dueAtUtc = DateTimeOffset.UtcNow.AddSeconds(seconds);

        var reminder = new ScheduledReminder(
            Id: id,
            Title: $"待办助手 · {seconds} 秒定时测试提醒",
            Body: $"计划于 {dueAtUtc.ToLocalTime():HH:mm:ss} 触发（来自内置调度器）",
            DueAtUtc: dueAtUtc);

        _scheduler.Schedule(reminder);
        UpdatePendingCount();

        await LogEventAsync(
            category: "scheduler",
            action: "scheduled",
            summary: $"已排程 {seconds} 秒后提醒（{dueAtUtc.ToLocalTime():HH:mm:ss}）",
            reminderId: id).ConfigureAwait(false);

        return reminder;
    }

    /// <summary>
    /// Handles a toast activation (either in-process Activated/COM callback or cold-launch COM activation).
    /// Returns true if the main window should be shown/activated.
    /// </summary>
    public async Task<bool> HandleToastActivationAsync(string rawArgument, bool isColdStart)
    {
        Dictionary<string, string> parsed = ParseArguments(rawArgument);

        string action = parsed.TryGetValue("action", out string? a) ? a : "open";
        string reminderId = parsed.TryGetValue("id", out string? id) ? id : "unknown";

        string dedupKey = $"{action}|{reminderId}|{rawArgument}";
        DateTimeOffset now = DateTimeOffset.UtcNow;
        if (_recentActivations.TryGetValue(dedupKey, out DateTimeOffset previous) &&
            (now - previous) < TimeSpan.FromSeconds(2))
        {
            return false;
        }

        _recentActivations[dedupKey] = now;
        PruneOldActivations(now);

        string sourceTag = isColdStart ? "冷启动唤起" : "运行中回调";

        if (string.Equals(action, "done", StringComparison.OrdinalIgnoreCase))
        {
            _scheduler.Cancel(reminderId);
            RemoveFromActionCenter(reminderId);
            UpdatePendingCount();

            await LogEventAsync(
                category: "notification",
                action: "done",
                summary: $"用户点击【完成】({sourceTag})",
                reminderId: reminderId,
                details: rawArgument).ConfigureAwait(false);

            // Background action stays unobtrusively in tray.
            return false;
        }

        if (string.Equals(action, "snooze", StringComparison.OrdinalIgnoreCase))
        {
            RemoveFromActionCenter(reminderId);
            DateTimeOffset snoozeDueUtc = DateTimeOffset.UtcNow.AddMinutes(10);
            var snoozed = new ScheduledReminder(
                Id: reminderId,
                Title: "待办助手 · 推迟后的提醒",
                Body: $"已推迟 10 分钟，计划于 {snoozeDueUtc.ToLocalTime():HH:mm:ss} 再次提醒",
                DueAtUtc: snoozeDueUtc);

            _scheduler.Schedule(snoozed);
            UpdatePendingCount();

            await LogEventAsync(
                category: "notification",
                action: "snooze",
                summary: $"用户点击【10分钟后】({sourceTag})，已重新排程至 {snoozeDueUtc.ToLocalTime():HH:mm:ss}",
                reminderId: reminderId,
                details: rawArgument).ConfigureAwait(false);

            return false;
        }

        await LogEventAsync(
            category: "notification",
            action: "open",
            summary: $"用户点击通知主体 ({sourceTag})",
            reminderId: reminderId,
            details: rawArgument).ConfigureAwait(false);

        return true;
    }

    private void OnComNotificationActivated(string appUserModelId, string invokedArgs)
    {
        bool isColdStart = _pendingColdStartFromToast;
        _pendingColdStartFromToast = false;
        DispatchActivation(invokedArgs, isColdStart);
    }

    private void OnToastObjectActivated(ToastNotification sender, object args)
    {
        string rawArgs = args is ToastActivatedEventArgs toastArgs ? toastArgs.Arguments : string.Empty;
        DispatchActivation(rawArgs, isColdStart: false);
    }

    private void OnToastFailed(ToastNotification sender, ToastFailedEventArgs args)
    {
        string err = args.ErrorCode?.Message ?? "Unknown WinRT Toast failure";
        _logger.LogError(args.ErrorCode, "WinRT Toast delivery failed for tag {Tag}.", sender.Tag);
        _ = LogEventAsync(
            category: "notification",
            action: "delivery_failed",
            summary: $"系统通知投递失败：{err}",
            reminderId: sender.Tag,
            details: args.ErrorCode?.HResult.ToString("X8"));
    }

    private void DispatchActivation(string rawArgs, bool isColdStart)
    {
        _ = Task.Run(async () =>
        {
            bool shouldShowWindow = await HandleToastActivationAsync(rawArgs, isColdStart).ConfigureAwait(false);
            if (shouldShowWindow)
            {
                _diagnostics.RunOnUi(() => _showMainWindowCallback?.Invoke());
            }
        });
    }

    private void OnReminderDue(object? sender, ReminderDueEventArgs e)
    {
        UpdatePendingCount();

        _ = Task.Run(async () =>
        {
            await LogEventAsync(
                category: "scheduler",
                action: "fired",
                summary: $"调度器到点触发：{e.Reminder.Title}",
                reminderId: e.Reminder.Id,
                details: $"due={e.Reminder.DueAtUtc.ToLocalTime():HH:mm:ss}, fired={e.FiredAtUtc.ToLocalTime():HH:mm:ss}")
                .ConfigureAwait(false);

            await SendTestReminderAsync(
                title: e.Reminder.Title,
                body: e.Reminder.Body,
                reminderId: e.Reminder.Id).ConfigureAwait(false);
        });
    }

    private void UpdatePendingCount()
    {
        int count = _scheduler.GetPending().Count;
        _diagnostics.RunOnUi(() => _diagnostics.PendingReminderCount = count);
    }

    private static void RemoveFromActionCenter(string reminderId)
    {
        if (string.IsNullOrWhiteSpace(reminderId) || reminderId == "unknown")
        {
            return;
        }

        try
        {
            ToastNotificationManager.History.Remove(
                ToToastTag(reminderId),
                ReminderGroup,
                ToastComActivator.AppUserModelId);
        }
        catch
        {
            // Non-fatal cleanup.
        }
    }

    private static string BuildReminderToastXml(string id, string title, string body)
    {
        string escapedId = SecurityElement.Escape(id) ?? id;
        string escapedTitle = SecurityElement.Escape(title) ?? title;
        string escapedBody = SecurityElement.Escape(body) ?? body;

        return
            $"""
            <toast launch="action=open;id={escapedId}" scenario="reminder">
              <visual>
                <binding template="ToastGeneric">
                  <text>{escapedTitle}</text>
                  <text>{escapedBody}</text>
                </binding>
              </visual>
              <actions>
                <action content="完成" arguments="action=done;id={escapedId}" activationType="foreground" />
                <action content="10分钟后" arguments="action=snooze;id={escapedId}" activationType="foreground" />
              </actions>
            </toast>
            """;
    }

    private static string ToToastTag(string id) => id.Length > 16 ? id[^16..] : id;

    private static string DescribeSetting(NotificationSetting setting) => setting switch
    {
        NotificationSetting.Enabled => "正常启用",
        NotificationSetting.DisabledForApplication => "Windows 通知设置中已关闭本应用通知",
        NotificationSetting.DisabledForUser => "Windows 系统通知总开关已关闭",
        NotificationSetting.DisabledByGroupPolicy => "已被组策略禁用",
        NotificationSetting.DisabledByManifest => "清单配置禁用",
        _ => setting.ToString()
    };

    private async Task LogEventAsync(
        string category,
        string action,
        string summary,
        string? reminderId = null,
        string? details = null)
    {
        try
        {
            SpikeEventRecord rec = await _database.InsertSpikeEventAsync(
                category: category,
                action: action,
                summary: summary,
                reminderId: reminderId,
                details: details).ConfigureAwait(false);
            _diagnostics.AddSpikeEvent(rec);
        }
        catch (Exception ex)
        {
            _logger.LogDebug(ex, "Failed to persist notification spike event.");
        }
    }

    private static Dictionary<string, string> ParseArguments(string rawArgument)
    {
        var result = new Dictionary<string, string>(StringComparer.OrdinalIgnoreCase);

        if (!string.IsNullOrWhiteSpace(rawArgument))
        {
            foreach (string segment in rawArgument.Split(';', StringSplitOptions.RemoveEmptyEntries | StringSplitOptions.TrimEntries))
            {
                int idx = segment.IndexOf('=');
                if (idx > 0)
                {
                    string k = Uri.UnescapeDataString(segment[..idx]);
                    string v = Uri.UnescapeDataString(segment[(idx + 1)..]);
                    result.TryAdd(k, v);
                }
            }
        }

        return result;
    }

    private void PruneOldActivations(DateTimeOffset now)
    {
        foreach (KeyValuePair<string, DateTimeOffset> item in _recentActivations)
        {
            if (now - item.Value > TimeSpan.FromSeconds(10))
            {
                _recentActivations.TryRemove(item.Key, out _);
            }
        }
    }

    public void Dispose()
    {
        _scheduler.ReminderDue -= OnReminderDue;
        _comActivator.Dispose();
    }
}
