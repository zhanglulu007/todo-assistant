using Microsoft.Extensions.Logging;
using TodoAssistant.Core.Data;
using TodoAssistant.Core.Models;
using TodoAssistant.Core.Recurrence;
using TodoAssistant.Core.Scheduling;

namespace TodoAssistant.App.Services;

/// <summary>
/// Coordinates TodoRepository, InAppReminderScheduler, NotificationService, and PowerMonitorService:
/// - Expands rolling recurrence windows on launch and periodically every 6 hours
/// - Loads upcoming occurrence fire times into InAppReminderScheduler
/// - Fires due occurrences through ReminderStateMachine + WinRT Toast
/// - Routes Toast button callbacks (occ_done, occ_snooze10, occ_snooze60, occ_open)
/// - Handles sleep-resume catch-up (1 item fires normally; >=2 items post a single summary Toast)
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
    private readonly ILogger<ReminderOrchestratorService> _logger;

    private readonly SemaphoreSlim _gate = new(1, 1);
    private Timer? _rollingExpandTimer;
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
        ILogger<ReminderOrchestratorService> logger)
    {
        _repository = repository;
        _scheduler = scheduler;
        _notifications = notifications;
        _powerMonitor = powerMonitor;
        _database = database;
        _diagnostics = diagnostics;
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

        await _repository.ExpandRecurringWindowAsync(cancellationToken: cancellationToken).ConfigureAwait(false);
        await HandleCatchUpAsync(isSleepResume: false, cancellationToken).ConfigureAwait(false);
        await SyncSchedulerAsync(cancellationToken).ConfigureAwait(false);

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
                    await _notifications.SendOccurrenceNotificationAsync(
                        res.Updated,
                        single.Task,
                        res.IsLeadReminder,
                        res.LeadMinutesFired).ConfigureAwait(false);
                }
            }
            else
            {
                // Multiple due reminders while asleep/offline: advance states and send ONE clean summary Toast.
                var summaryTitles = new List<string>();
                int affectedCount = 0;

                foreach (OccurrenceWithTask item in dueItems)
                {
                    FireTransitionResult? res = await _repository
                        .ProcessFireAsync(item.Occurrence.Id, nowMs, cancellationToken)
                        .ConfigureAwait(false);

                    if (res is not null && (res.ShouldNotify || res.Updated.State == OccurrenceState.Missed))
                    {
                        affectedCount++;
                        if (!summaryTitles.Contains(item.Task.Title, StringComparer.Ordinal))
                        {
                            summaryTitles.Add(item.Task.Title);
                        }
                    }
                }

                if (affectedCount == 1)
                {
                    OccurrenceWithTask single = dueItems[0];
                    OccurrenceWithTask? latest = await _repository
                        .GetOccurrenceWithTaskAsync(single.Occurrence.Id, cancellationToken)
                        .ConfigureAwait(false);
                    if (latest is not null && latest.Occurrence.State != OccurrenceState.Missed)
                    {
                        await _notifications.SendOccurrenceNotificationAsync(
                            latest.Occurrence,
                            latest.Task,
                            isLeadReminder: false,
                            leadMinutesFired: null).ConfigureAwait(false);
                    }
                }
                else if (affectedCount >= 2)
                {
                    await _notifications.SendCatchUpSummaryNotificationAsync(affectedCount, summaryTitles).ConfigureAwait(false);
                    await LogSpikeEventAsync(
                        "catchup",
                        isSleepResume ? "sleep_resume_summary" : "startup_summary",
                        $"补提醒汇总：{affectedCount} 条到期/错过待办",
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
                    await _notifications.SendOccurrenceNotificationAsync(
                        result.Updated,
                        before.Task,
                        result.IsLeadReminder,
                        result.LeadMinutesFired).ConfigureAwait(false);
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

        _ = Task.Run(() => HandleCatchUpAsync(isSleepResume: true));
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

        _scheduler.ReminderDue -= OnReminderDue;
        _powerMonitor.SystemResumed -= OnSystemResumed;
        _repository.DataChanged -= OnRepositoryDataChanged;
    }
}
