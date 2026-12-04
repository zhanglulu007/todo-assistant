using Microsoft.Extensions.Logging;
using TodoAssistant.Core.Data;
using TodoAssistant.Core.Models;
using TodoAssistant.Core.Recurrence;
using TodoAssistant.Core.Scheduling;
using TodoAssistant.Core.Settings;

namespace TodoAssistant.App.Services;

/// <summary>
/// Coordinates TodoRepository, InAppReminderScheduler, NotificationService, and PowerMonitorService:
/// - Expands rolling recurrence windows on launch and periodically every 6 hours
/// - Loads upcoming occurrence fire times into InAppReminderScheduler
/// - Fires due occurrences through ReminderStateMachine + WinRT Toast (honoring Quiet Hours / DND)
/// - Routes Toast button callbacks (occ_done, occ_snooze10, occ_snooze60, occ_open)
/// - Handles sleep-resume catch-up (1 item fires normally; >=2 items post a single summary Toast)
/// - Schedules and sends Daily Missed Summary Digest notifications (M3)
/// </summary>
public sealed class ReminderOrchestratorService : IDisposable
{
    private const long DayMs = 86_400_000L;
    private const int ScheduleHorizonDays = 7;

    private readonly TodoRepository _repository;
    private readonly IReminderScheduler _scheduler;
    private readonly NotificationService _notifications;
    private readonly PowerMonitorService _powerMonitor;
    private readonly AppDatabase _database;
    private readonly DiagnosticsState _diagnostics;
    private readonly AppSettings _settings;
    private readonly SettingsStore _settingsStore;
    private readonly ILogger<ReminderOrchestratorService> _logger;

    private readonly SemaphoreSlim _gate = new(1, 1);
    private readonly Lock _digestTimerLock = new();
    private Timer? _rollingExpandTimer;
    private Timer? _digestTimer;
    private DateTimeOffset _lastSleepCatchUpUtc = DateTimeOffset.MinValue;
    private bool _started;
    private bool _disposed;

    public event EventHandler? RemindersUpdated;

    public ReminderOrchestratorService(
        TodoRepository repository,
        IReminderScheduler scheduler,
        NotificationService notifications,
        PowerMonitorService powerMonitor,
        AppDatabase database,
        DiagnosticsState diagnostics,
        AppSettings settings,
        SettingsStore settingsStore,
        ILogger<ReminderOrchestratorService> logger)
    {
        _repository = repository;
        _scheduler = scheduler;
        _notifications = notifications;
        _powerMonitor = powerMonitor;
        _database = database;
        _diagnostics = diagnostics;
        _settings = settings;
        _settingsStore = settingsStore;
        _logger = logger;
    }

    public async Task StartAsync(CancellationToken cancellationToken = default)
    {
        if (_started || _disposed)
        {
            return;
        }

        _started = true;

        _notifications.SetOccurrenceActionHandler(HandleToastOccurrenceActionAsync);
        _scheduler.ReminderDue += OnReminderDue;
        _powerMonitor.SystemResumed += OnSystemResumed;
        _repository.DataChanged += OnRepositoryDataChanged;
        _settingsStore.SettingsSaved += OnSettingsSaved;

        await _repository.ExpandRecurringWindowAsync(cancellationToken: cancellationToken).ConfigureAwait(false);
        await HandleCatchUpAsync(isSleepResume: false, cancellationToken).ConfigureAwait(false);
        await SyncSchedulerAsync(cancellationToken).ConfigureAwait(false);
        await CheckAndSendDailyDigestIfDueAsync(cancellationToken).ConfigureAwait(false);
        RefreshDigestSchedule();

        // Rolling expansion every 6 hours for long-running background tray sessions.
        _rollingExpandTimer = new Timer(
            _ => _ = Task.Run(async () =>
            {
                try
                {
                    await _repository.ExpandRecurringWindowAsync().ConfigureAwait(false);
                    await SyncSchedulerAsync().ConfigureAwait(false);
                }
                catch (Exception ex)
                {
                    _logger.LogDebug(ex, "Periodic recurrence window expansion failed.");
                }
            }),
            state: null,
            dueTime: TimeSpan.FromHours(6),
            period: TimeSpan.FromHours(6));
    }

    public void RefreshDigestSchedule()
    {
        lock (_digestTimerLock)
        {
            _digestTimer?.Dispose();
            _digestTimer = null;

            if (_disposed || !_started || !_settings.MissedSummaryEnabled)
            {
                return;
            }

            long nowMs = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
            string localTz = TimeZoneHelper.GetDefaultIanaTimeZoneId();
            long nextFireMs = QuietHoursEngine.ComputeNextDigestFireMs(
                nowMs,
                localTz,
                _settings.MissedSummaryTimeMinutes,
                _settings.LastDigestDateIso);

            // Pad by 500ms so OS timer jitter does not wake up slightly before the minute boundary.
            long maxDelayMs = (long)TimeSpan.FromDays(2).TotalMilliseconds;
            long delayMs = Math.Clamp(nextFireMs - nowMs + 500L, 500L, maxDelayMs);

            _digestTimer = new Timer(
                _ => OnDigestTimerElapsed(),
                state: null,
                dueTime: TimeSpan.FromMilliseconds(delayMs),
                period: Timeout.InfiniteTimeSpan);
        }
    }

    public async Task<(int Count, bool Sent, string Message)> TriggerMissedSummaryNowAsync(
        bool allowEmptyTest = true,
        CancellationToken cancellationToken = default)
    {
        if (_disposed)
        {
            return (0, false, "提醒服务已停止。");
        }

        long nowMs = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
        string localTz = TimeZoneHelper.GetDefaultIanaTimeZoneId();
        IReadOnlyList<OccurrenceWithTask> items = await _repository
            .GetMissedSummaryItemsAsync(nowMs, localTz, cancellationToken)
            .ConfigureAwait(false);

        List<string> topTitles = items
            .Select(x => x.Task.Title)
            .Distinct(StringComparer.Ordinal)
            .Take(5)
            .ToList();

        if (items.Count == 0 && !allowEmptyTest)
        {
            return (0, false, "当前没有未确认或错过的待办提醒。");
        }

        bool sent = await _notifications
            .SendMissedDigestNotificationAsync(items.Count, topTitles, isTest: true)
            .ConfigureAwait(false);

        if (!sent)
        {
            return (items.Count, false, "汇总测试推送失败，请检查 Windows 系统通知设置是否已启用。");
        }

        string msg = items.Count > 0
            ? $"已推送每日汇总测试通知：共 {items.Count} 项未确认/错过待办（{string.Join("、", topTitles.Take(3))}）。"
            : "已推送每日汇总测试通知：当前无未确认或错过的待办提醒。";

        return (items.Count, true, msg);
    }

    public async Task SyncSchedulerAsync(CancellationToken cancellationToken = default)
    {
        if (_disposed)
        {
            return;
        }

        await _gate.WaitAsync(cancellationToken).ConfigureAwait(false);
        try
        {
            await SyncSchedulerLockedAsync(cancellationToken).ConfigureAwait(false);
        }
        finally
        {
            _gate.Release();
        }
    }

    public async Task HandleCatchUpAsync(bool isSleepResume, CancellationToken cancellationToken = default)
    {
        if (_disposed)
        {
            return;
        }

        await _gate.WaitAsync(cancellationToken).ConfigureAwait(false);
        try
        {
            if (isSleepResume)
            {
                DateTimeOffset nowUtc = DateTimeOffset.UtcNow;
                if (nowUtc - _lastSleepCatchUpUtc < TimeSpan.FromSeconds(3))
                {
                    return;
                }

                _lastSleepCatchUpUtc = nowUtc;
                await _repository.ExpandRecurringWindowAsync(cancellationToken: cancellationToken).ConfigureAwait(false);
            }

            long nowMs = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
            string localTz = TimeZoneHelper.GetDefaultIanaTimeZoneId();
            QuietHoursPolicy quietPolicy = _settings.GetQuietHoursPolicy();

            IReadOnlyList<OccurrenceWithTask> dueItems = await _repository
                .GetDueForFireAsync(nowMs, cancellationToken)
                .ConfigureAwait(false);

            if (dueItems.Count == 0)
            {
                await SyncSchedulerLockedAsync(cancellationToken).ConfigureAwait(false);
                return;
            }

            if (dueItems.Count == 1)
            {
                OccurrenceWithTask single = dueItems[0];
                FireTransitionResult? res = await _repository
                    .ProcessFireAsync(single.Occurrence.Id, nowMs, cancellationToken)
                    .ConfigureAwait(false);

                if (res is not null && res.ShouldNotify)
                {
                    bool suppressed = QuietHoursEngine.ShouldSuppressNotification(
                        nowMs,
                        localTz,
                        single.Task.AckMode,
                        res.IsLeadReminder,
                        quietPolicy);

                    if (suppressed)
                    {
                        await LogSpikeEventAsync(
                            "quiet_hours",
                            "quiet_hours_suppressed",
                            $"夜间静默时段已静默补提醒：{single.Task.Title}",
                            $"occ={single.Occurrence.Id}, ack={single.Task.AckMode.ToWireString()}, lead={res.IsLeadReminder}")
                            .ConfigureAwait(false);
                    }
                    else
                    {
                        await _notifications.SendOccurrenceNotificationAsync(
                            res.Updated,
                            single.Task,
                            res.IsLeadReminder,
                            res.LeadMinutesFired).ConfigureAwait(false);
                    }
                }
            }
            else
            {
                // Multiple due reminders while asleep/offline: advance all states, honor Quiet Hours per item,
                // and send at most ONE notification / summary Toast for non-suppressed items.
                var notifiableItems = new List<(OccurrenceWithTask Item, FireTransitionResult Res)>();
                var summaryTitles = new List<string>();
                var suppressedTitles = new List<string>();
                int missedNotifiableCount = 0;
                int suppressedCount = 0;

                foreach (OccurrenceWithTask item in dueItems)
                {
                    FireTransitionResult? res = await _repository
                        .ProcessFireAsync(item.Occurrence.Id, nowMs, cancellationToken)
                        .ConfigureAwait(false);

                    if (res is null)
                    {
                        continue;
                    }

                    if (res.ShouldNotify)
                    {
                        bool suppressed = QuietHoursEngine.ShouldSuppressNotification(
                            nowMs,
                            localTz,
                            item.Task.AckMode,
                            res.IsLeadReminder,
                            quietPolicy);

                        if (suppressed)
                        {
                            suppressedCount++;
                            if (!suppressedTitles.Contains(item.Task.Title, StringComparer.Ordinal))
                            {
                                suppressedTitles.Add(item.Task.Title);
                            }
                        }
                        else
                        {
                            notifiableItems.Add((item, res));
                            if (!summaryTitles.Contains(item.Task.Title, StringComparer.Ordinal))
                            {
                                summaryTitles.Add(item.Task.Title);
                            }
                        }
                    }
                    else if (res.Updated.State == OccurrenceState.Missed)
                    {
                        if (QuietHoursEngine.IsInQuietHours(nowMs, localTz, quietPolicy))
                        {
                            suppressedCount++;
                            if (!suppressedTitles.Contains(item.Task.Title, StringComparer.Ordinal))
                            {
                                suppressedTitles.Add(item.Task.Title);
                            }
                        }
                        else
                        {
                            missedNotifiableCount++;
                            if (!summaryTitles.Contains(item.Task.Title, StringComparer.Ordinal))
                            {
                                summaryTitles.Add(item.Task.Title);
                            }
                        }
                    }
                }

                if (suppressedCount > 0)
                {
                    await LogSpikeEventAsync(
                        "quiet_hours",
                        "quiet_hours_suppressed",
                        $"夜间静默时段已静默 {suppressedCount} 条补提醒",
                        string.Join("、", suppressedTitles.Take(5))).ConfigureAwait(false);
                }

                int totalNotifiable = notifiableItems.Count + missedNotifiableCount;
                if (notifiableItems.Count == 1 && missedNotifiableCount == 0)
                {
                    var (singleItem, singleRes) = notifiableItems[0];
                    await _notifications.SendOccurrenceNotificationAsync(
                        singleRes.Updated,
                        singleItem.Task,
                        singleRes.IsLeadReminder,
                        singleRes.LeadMinutesFired).ConfigureAwait(false);
                }
                else if (totalNotifiable >= 2)
                {
                    await _notifications.SendCatchUpSummaryNotificationAsync(totalNotifiable, summaryTitles).ConfigureAwait(false);
                    await LogSpikeEventAsync(
                        "catchup",
                        isSleepResume ? "sleep_resume_summary" : "startup_summary",
                        $"补提醒汇总：{totalNotifiable} 条到期/错过待办",
                        string.Join("、", summaryTitles.Take(5))).ConfigureAwait(false);
                }
            }

            await SyncSchedulerLockedAsync(cancellationToken).ConfigureAwait(false);
            RaiseRemindersUpdated();
        }
        catch (Exception ex)
        {
            _logger.LogError(ex, "Catch-up sweep failed.");
        }
        finally
        {
            _gate.Release();
        }
    }

    private async Task CheckAndSendDailyDigestIfDueAsync(CancellationToken cancellationToken = default)
    {
        if (_disposed || !_settings.MissedSummaryEnabled)
        {
            return;
        }

        await _gate.WaitAsync(cancellationToken).ConfigureAwait(false);
        try
        {
            if (_disposed || !_settings.MissedSummaryEnabled)
            {
                return;
            }

            long nowMs = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
            string localTz = TimeZoneHelper.GetDefaultIanaTimeZoneId();

            if (!QuietHoursEngine.IsDigestDueNow(
                    nowMs,
                    localTz,
                    _settings.MissedSummaryTimeMinutes,
                    _settings.LastDigestDateIso))
            {
                return;
            }

            IReadOnlyList<OccurrenceWithTask> items = await _repository
                .GetMissedSummaryItemsAsync(nowMs, localTz, cancellationToken)
                .ConfigureAwait(false);

            if (items.Count == 0)
            {
                return;
            }

            List<string> topTitles = items
                .Select(x => x.Task.Title)
                .Distinct(StringComparer.Ordinal)
                .Take(5)
                .ToList();

            bool sent = await _notifications
                .SendMissedDigestNotificationAsync(items.Count, topTitles, isTest: false)
                .ConfigureAwait(false);

            if (sent)
            {
                string todayIso = QuietHoursEngine.FormatLocalDateIso(nowMs, localTz);
                _settings.LastDigestDateIso = todayIso;
                _settingsStore.Save(_settings);

                await LogSpikeEventAsync(
                    "digest",
                    "daily_digest_sent",
                    $"已推送每日错过汇总：{items.Count} 项未确认/错过待办",
                    string.Join("、", topTitles.Take(5))).ConfigureAwait(false);
            }
        }
        catch (Exception ex)
        {
            _logger.LogError(ex, "Daily missed summary digest check failed.");
        }
        finally
        {
            _gate.Release();
        }
    }

    private void OnDigestTimerElapsed()
    {
        if (_disposed)
        {
            return;
        }

        _ = Task.Run(async () =>
        {
            try
            {
                await CheckAndSendDailyDigestIfDueAsync().ConfigureAwait(false);
            }
            catch (Exception ex)
            {
                _logger.LogError(ex, "Daily missed summary digest timer callback failed.");
            }
            finally
            {
                RefreshDigestSchedule();
            }
        });
    }

    private void OnSettingsSaved(object? sender, AppSettings settings)
    {
        if (_disposed)
        {
            return;
        }

        RefreshDigestSchedule();
    }

    private async Task SyncSchedulerLockedAsync(CancellationToken cancellationToken)
    {
        long horizonMs = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds() + ScheduleHorizonDays * DayMs;
        IReadOnlyList<OccurrenceWithTask> upcoming = await _repository
            .GetActiveUpcomingFiresAsync(horizonMs, cancellationToken)
            .ConfigureAwait(false);

        var desiredMap = new Dictionary<string, OccurrenceWithTask>(StringComparer.Ordinal);
        foreach (OccurrenceWithTask item in upcoming)
        {
            if (item.Occurrence.NextFireAtMs.HasValue)
            {
                desiredMap[ToSchedulerId(item.Occurrence.Id)] = item;
            }
        }

        IReadOnlyList<ScheduledReminder> currentPending = _scheduler.GetPending();
        var currentMap = new Dictionary<string, ScheduledReminder>(StringComparer.Ordinal);
        foreach (ScheduledReminder existing in currentPending)
        {
            if (!existing.Id.StartsWith(NotificationService.OccurrenceSchedulerPrefix, StringComparison.Ordinal))
            {
                continue;
            }

            currentMap[existing.Id] = existing;
            if (!desiredMap.ContainsKey(existing.Id))
            {
                _scheduler.Cancel(existing.Id);
            }
        }

        foreach (var (schedId, item) in desiredMap)
        {
            DateTimeOffset dueUtc = DateTimeOffset.FromUnixTimeMilliseconds(item.Occurrence.NextFireAtMs!.Value);
            if (currentMap.TryGetValue(schedId, out ScheduledReminder? existing) &&
                existing.DueAtUtc == dueUtc &&
                string.Equals(existing.Title, item.Task.Title, StringComparison.Ordinal))
            {
                continue;
            }

            _scheduler.Schedule(new ScheduledReminder(
                Id: schedId,
                Title: item.Task.Title,
                Body: item.Task.Notes,
                DueAtUtc: dueUtc));
        }

        UpdatePendingCount();
    }

    private void OnReminderDue(object? sender, ReminderDueEventArgs e)
    {
        if (_disposed || !e.Reminder.Id.StartsWith(NotificationService.OccurrenceSchedulerPrefix, StringComparison.Ordinal))
        {
            return;
        }

        string occurrenceId = e.Reminder.Id[NotificationService.OccurrenceSchedulerPrefix.Length..];
        long firedAtMs = e.FiredAtUtc.ToUnixTimeMilliseconds();

        _ = Task.Run(async () =>
        {
            await _gate.WaitAsync().ConfigureAwait(false);
            try
            {
                OccurrenceWithTask? before = await _repository.GetOccurrenceWithTaskAsync(occurrenceId).ConfigureAwait(false);
                if (before is null || before.Occurrence.Deleted || before.Task.Deleted || before.Task.Archived)
                {
                    UpdatePendingCount();
                    return;
                }

                FireTransitionResult? result = await _repository.ProcessFireAsync(occurrenceId, firedAtMs).ConfigureAwait(false);
                if (result is not null && result.ShouldNotify)
                {
                    string localTz = TimeZoneHelper.GetDefaultIanaTimeZoneId();
                    bool suppressed = QuietHoursEngine.ShouldSuppressNotification(
                        firedAtMs,
                        localTz,
                        before.Task.AckMode,
                        result.IsLeadReminder,
                        _settings.GetQuietHoursPolicy());

                    if (suppressed)
                    {
                        await LogSpikeEventAsync(
                            "quiet_hours",
                            "quiet_hours_suppressed",
                            $"夜间静默时段已静默提醒：{before.Task.Title}",
                            $"occ={occurrenceId}, ack={before.Task.AckMode.ToWireString()}, lead={result.IsLeadReminder}")
                            .ConfigureAwait(false);
                    }
                    else
                    {
                        await _notifications.SendOccurrenceNotificationAsync(
                            result.Updated,
                            before.Task,
                            result.IsLeadReminder,
                            result.LeadMinutesFired).ConfigureAwait(false);
                    }
                }
                else if (result is not null && result.Updated.State == OccurrenceState.Missed)
                {
                    await LogSpikeEventAsync(
                        "scheduler",
                        "occ_missed",
                        $"待办超过提醒次数已标记错过：{before.Task.Title}",
                        occurrenceId).ConfigureAwait(false);
                }

                await SyncSchedulerLockedAsync(CancellationToken.None).ConfigureAwait(false);
                RaiseRemindersUpdated();
            }
            catch (Exception ex)
            {
                _logger.LogError(ex, "Error firing occurrence {OccurrenceId}.", occurrenceId);
            }
            finally
            {
                _gate.Release();
            }
        });
    }

    private void OnSystemResumed(object? sender, EventArgs e)
    {
        if (_disposed)
        {
            return;
        }

        _ = Task.Run(async () =>
        {
            await HandleCatchUpAsync(isSleepResume: true).ConfigureAwait(false);
            await CheckAndSendDailyDigestIfDueAsync().ConfigureAwait(false);
            RefreshDigestSchedule();
        });
    }

    private void OnRepositoryDataChanged(object? sender, EventArgs e)
    {
        if (_disposed)
        {
            return;
        }

        // Immediately cancel local notifications & scheduled timers for any occurrences resolved/snoozed/deleted on another device.
        if (e is DataChangedEventArgs dce && dce.IsRemoteMerge && dce.CancelledOccurrenceIds.Count > 0)
        {
            foreach (string occId in dce.CancelledOccurrenceIds)
            {
                _notifications.RemoveOccurrenceToast(occId);
                _scheduler.Cancel(ToSchedulerId(occId));
            }
        }

        _ = Task.Run(async () =>
        {
            try
            {
                await SyncSchedulerAsync().ConfigureAwait(false);
                RaiseRemindersUpdated();
            }
            catch (Exception ex)
            {
                _logger.LogDebug(ex, "Failed to sync scheduler after repository change.");
            }
        });
    }

    private async Task<bool> HandleToastOccurrenceActionAsync(string action, string occurrenceId, bool isColdStart)
    {
        string sourceTag = isColdStart ? "冷启动唤起" : "运行中回调";

        if (string.Equals(action, "occ_open", StringComparison.OrdinalIgnoreCase))
        {
            await LogSpikeEventAsync("notification", "occ_open", $"用户点击待办通知主体 ({sourceTag})", occurrenceId).ConfigureAwait(false);
            return true;
        }

        try
        {
            _notifications.RemoveOccurrenceToast(occurrenceId);

            switch (action)
            {
                case "occ_done":
                    _scheduler.Cancel(ToSchedulerId(occurrenceId));
                    await _repository.MarkDoneAsync(occurrenceId).ConfigureAwait(false);
                    await LogSpikeEventAsync("notification", "occ_done", $"通过通知完成待办 ({sourceTag})", occurrenceId).ConfigureAwait(false);
                    return false;

                case "occ_snooze10":
                {
                    long untilMs = DateTimeOffset.UtcNow.AddMinutes(10).ToUnixTimeMilliseconds();
                    await _repository.SnoozeOccurrenceAsync(occurrenceId, untilMs, snoozeMinutes: 10).ConfigureAwait(false);
                    await LogSpikeEventAsync("notification", "occ_snooze10", $"通过通知推迟 10 分钟 ({sourceTag})", occurrenceId).ConfigureAwait(false);
                    return false;
                }

                case "occ_snooze60":
                {
                    long untilMs = DateTimeOffset.UtcNow.AddMinutes(60).ToUnixTimeMilliseconds();
                    await _repository.SnoozeOccurrenceAsync(occurrenceId, untilMs, snoozeMinutes: 60).ConfigureAwait(false);
                    await LogSpikeEventAsync("notification", "occ_snooze60", $"通过通知推迟 1 小时 ({sourceTag})", occurrenceId).ConfigureAwait(false);
                    return false;
                }

                default:
                    return true;
            }
        }
        catch (KeyNotFoundException)
        {
            _logger.LogWarning("Toast action '{Action}' targeted missing occurrence '{OccurrenceId}'.", action, occurrenceId);
            return false;
        }
        catch (Exception ex)
        {
            _logger.LogError(ex, "Toast action '{Action}' failed for occurrence '{OccurrenceId}'.", action, occurrenceId);
            return false;
        }
    }

    private void UpdatePendingCount()
    {
        int count = _scheduler.GetPending().Count;
        _diagnostics.RunOnUi(() => _diagnostics.PendingReminderCount = count);
    }

    private void RaiseRemindersUpdated()
    {
        RemindersUpdated?.Invoke(this, EventArgs.Empty);
    }

    private static string ToSchedulerId(string occurrenceId) =>
        NotificationService.OccurrenceSchedulerPrefix + occurrenceId;

    private async Task LogSpikeEventAsync(string category, string action, string summary, string? details = null)
    {
        try
        {
            SpikeEventRecord rec = await _database.InsertSpikeEventAsync(
                category: category,
                action: action,
                summary: summary,
                details: details).ConfigureAwait(false);
            _diagnostics.AddSpikeEvent(rec);
        }
        catch
        {
            // Non-fatal diagnostic log.
        }
    }

    public void Dispose()
    {
        if (_disposed)
        {
            return;
        }

        _disposed = true;
        _rollingExpandTimer?.Dispose();
        _rollingExpandTimer = null;

        lock (_digestTimerLock)
        {
            _digestTimer?.Dispose();
            _digestTimer = null;
        }

        _scheduler.ReminderDue -= OnReminderDue;
        _powerMonitor.SystemResumed -= OnSystemResumed;
        _repository.DataChanged -= OnRepositoryDataChanged;
        _settingsStore.SettingsSaved -= OnSettingsSaved;
    }
}
