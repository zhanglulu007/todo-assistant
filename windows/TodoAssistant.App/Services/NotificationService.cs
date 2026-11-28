using System.Collections.Concurrent;
using Microsoft.Extensions.Logging;
using Microsoft.Windows.AppNotifications;
using Microsoft.Windows.AppNotifications.Builder;
using TodoAssistant.Core.Data;
using TodoAssistant.Core.Identity;
using TodoAssistant.Core.Scheduling;

namespace TodoAssistant.App.Services;

/// <summary>
/// Spike A: Native Windows App SDK Toast notifications with action buttons ("完成", "10分钟后"),
/// handling both running-app invocation and cold-launch activation, wired to the in-app scheduler.
/// </summary>
public sealed class NotificationService
{
    private readonly IReminderScheduler _scheduler;
    private readonly AppDatabase _database;
    private readonly DiagnosticsState _diagnostics;
    private readonly ILogger<NotificationService> _logger;
    private readonly ConcurrentDictionary<string, DateTimeOffset> _recentActivations = new(StringComparer.Ordinal);

    private Action? _showMainWindowCallback;
    private bool _initialized;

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

    public void Initialize()
    {
        if (_initialized)
        {
            return;
        }

        _initialized = true;

        try
        {
            AppNotificationManager manager = AppNotificationManager.Default;
            manager.NotificationInvoked += OnNotificationInvoked;

            string iconPath = Path.Combine(AppContext.BaseDirectory, "Assets", "app.png");
            if (File.Exists(iconPath))
            {
                try
                {
                    manager.Register("待办助手", new Uri(iconPath));
                }
                catch
                {
                    // Fall back to parameterless Register() if displayName/icon overload fails.
                    manager.Register();
                }
            }
            else
            {
                manager.Register();
            }

            IsRegistered = true;
            _diagnostics.RunOnUi(() =>
            {
                _diagnostics.ToastRegistered = true;
                _diagnostics.ToastStatusText = "已注册 (AppNotificationManager)";
            });

            _ = LogEventAsync("notification", "registered", "AppNotificationManager 注册成功");
        }
        catch (Exception ex)
        {
            IsRegistered = false;
            _logger.LogError(ex, "Failed to register AppNotificationManager.");
            _diagnostics.RunOnUi(() =>
            {
                _diagnostics.ToastRegistered = false;
                _diagnostics.ToastStatusText = $"注册失败: {ex.Message}";
            });

            _ = LogEventAsync("notification", "register_failed", "AppNotificationManager 注册失败", details: ex.Message);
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

        if (!IsRegistered)
        {
            string msg = "通知服务未注册，无法发送 Toast。";
            await LogEventAsync("notification", "send_failed", msg, id).ConfigureAwait(false);
            return (false, id, msg);
        }

        try
        {
            AppNotification notification = new AppNotificationBuilder()
                .AddArgument("action", "open")
                .AddArgument("id", id)
                .AddText(finalTitle)
                .AddText(finalBody)
                .AddButton(new AppNotificationButton("完成")
                    .AddArgument("action", "done")
                    .AddArgument("id", id))
                .AddButton(new AppNotificationButton("10分钟后")
                    .AddArgument("action", "snooze")
                    .AddArgument("id", id))
                .BuildNotification();

            notification.Tag = id.Length > 16 ? id[^16..] : id;
            notification.Group = "todoassistant-reminders";

            AppNotificationManager.Default.Show(notification);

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
    /// Handles a toast activation (either running NotificationInvoked, redirected AppInstance activation,
    /// or cold launch). Returns true if the main window should be shown/activated.
    /// </summary>
    public async Task<bool> HandleToastActivationAsync(
        AppNotificationActivatedEventArgs args,
        bool isColdStart)
    {
        string rawArgument = args.Argument ?? string.Empty;
        Dictionary<string, string> parsed = ParseArguments(rawArgument, args.Arguments);

        string action = parsed.TryGetValue("action", out string? a) ? a : "open";
        string reminderId = parsed.TryGetValue("id", out string? id) ? id : "unknown";

        string dedupKey = $"{action}|{reminderId}|{rawArgument}";
        DateTimeOffset now = DateTimeOffset.UtcNow;
        if (_recentActivations.TryGetValue(dedupKey, out DateTimeOffset previous) &&
            (now - previous) < TimeSpan.FromSeconds(2))
        {
            return string.Equals(action, "open", StringComparison.OrdinalIgnoreCase);
        }

        _recentActivations[dedupKey] = now;
        PruneOldActivations(now);

        string sourceTag = isColdStart ? "冷启动唤起" : "运行中回调";

        if (string.Equals(action, "done", StringComparison.OrdinalIgnoreCase))
        {
            _scheduler.Cancel(reminderId);
            UpdatePendingCount();

            await LogEventAsync(
                category: "notification",
                action: "done",
                summary: $"用户点击【完成】({sourceTag})",
                reminderId: reminderId,
                details: rawArgument).ConfigureAwait(false);

            // Background action on cold start stays unobtrusively in tray.
            return false;
        }

        if (string.Equals(action, "snooze", StringComparison.OrdinalIgnoreCase))
        {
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

    private void OnNotificationInvoked(AppNotificationManager sender, AppNotificationActivatedEventArgs args)
    {
        _ = Task.Run(async () =>
        {
            bool shouldShowWindow = await HandleToastActivationAsync(args, isColdStart: false).ConfigureAwait(false);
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

    private static Dictionary<string, string> ParseArguments(
        string rawArgument,
        IDictionary<string, string>? parsedArgs)
    {
        var result = new Dictionary<string, string>(StringComparer.OrdinalIgnoreCase);

        if (parsedArgs is not null)
        {
            foreach (KeyValuePair<string, string> kv in parsedArgs)
            {
                result[kv.Key] = kv.Value;
            }
        }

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
}
