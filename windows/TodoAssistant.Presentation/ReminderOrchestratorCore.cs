using TodoAssistant.Core.Data;
using TodoAssistant.Core.Models;
using TodoAssistant.Core.Recurrence;
using TodoAssistant.Core.Scheduling;
using TodoAssistant.Core.Settings;

namespace TodoAssistant.Presentation;

/// <summary>
/// Pure .NET reminder orchestration engine (no WinUI dependencies) covering:
/// - S-01 cold-start toast action handling & confirmation toast
/// - S-02 spec v1.1 D5 quiet hours (onFire + silent delivery + deferred nextFireAtMs + deferred digest)
/// - S-04 single-summary catch-up on sleep resume / startup / quiet-hours end with _catchUpInProgress gate
/// - N-17 local & remote DataChanged toast removal
/// - N-08 midnight DayChanged rollover detection
/// </summary>
public sealed class ReminderOrchestratorCore : IDisposable
{
    public const string OccurrenceSchedulerPrefix = "occ:";
    private const long DayMs = 86_400_000L;
    private const int ScheduleHorizonDays = 7;

    private readonly TodoRepository _repository;
    private readonly IReminderScheduler _scheduler;
    private readonly INotificationSink _notifications;
    private readonly IPowerEvents _powerEvents;
    private readonly AppSettings _settings;
    private readonly SettingsStore _settingsStore;
    private readonly IClock _clock;
    private readonly Func<string> _timezoneProvider;
    private readonly Func<string, string, string, string?, string?, Task> _logEventAsync;
    private readonly Action<int>? _onPendingCountChanged;
    private readonly Action<Exception, string>? _onError;

    private readonly SemaphoreSlim _gate = new(1, 1);
    private readonly Lock _digestTimerLock = new();
    private readonly HashSet<string> _deferredDuringCatchUp = new(StringComparer.Ordinal);

    private Timer? _rollingExpandTimer;
    private Timer? _digestTimer;
    private Timer? _midnightTimer;
    private DateTimeOffset _lastSleepCatchUpUtc = DateTimeOffset.MinValue;
    private string _lastKnownLocalDateIso = string.Empty;
    private volatile bool _catchUpInProgress;
    private bool _started;
    private bool _disposed;

    public event EventHandler? RemindersUpdated;
    public event EventHandler? DayChanged;

    public ReminderOrchestratorCore(
        TodoRepository repository,
        IReminderScheduler scheduler,
        INotificationSink notifications,
        IPowerEvents powerEvents,
        AppSettings settings,
        SettingsStore settingsStore,
        IClock? clock = null,
        Func<string>? timezoneProvider = null,
        Func<string, string, string, string?, string?, Task>? logEventAsync = null,
        Action<int>? onPendingCountChanged = null,
        Action<Exception, string>? onError = null)
    {
        _repository = repository ?? throw new ArgumentNullException(nameof(repository));
        _scheduler = scheduler ?? throw new ArgumentNullException(nameof(scheduler));
        _notifications = notifications ?? throw new ArgumentNullException(nameof(notifications));
        _powerEvents = powerEvents ?? throw new ArgumentNullException(nameof(powerEvents));
        _settings = settings ?? throw new ArgumentNullException(nameof(settings));
        _settingsStore = settingsStore ?? throw new ArgumentNullException(nameof(settingsStore));
        _clock = clock ?? SystemClock.Instance;
        _timezoneProvider = timezoneProvider ?? TimeZoneHelper.GetDefaultIanaTimeZoneId;
        _logEventAsync = logEventAsync ?? ((_, _, _, _, _) => Task.CompletedTask);
        _onPendingCountChanged = onPendingCountChanged;
        _onError = onError;
    }

    public async Task StartAsync(bool enableBackgroundTimers = true, CancellationToken cancellationToken = default)
    {
        if (_started || _disposed)
        {
            return;
        }

        _started = true;
        _lastKnownLocalDateIso = QuietHoursEngine.FormatLocalDateIso(
            _clock.UtcNow.ToUnixTimeMilliseconds(),
            _timezoneProvider());

        // P2-17: Bind handler & replay any cold-start Toast activations BEFORE HandleCatchUpAsync runs,
        // so an occurrence completed/snoozed from a cold-start Toast is never misreported as missed.
        await _notifications.BindOccurrenceActionHandlerAndReplayAsync(HandleToastOccurrenceActionAsync).ConfigureAwait(false);
        _scheduler.ReminderDue += OnReminderDue;
        _powerEvents.SystemResumed += OnSystemResumed;
        _repository.DataChanged += OnRepositoryDataChanged;
        _settingsStore.SettingsSaved += OnSettingsSaved;

        await _repository.ExpandRecurringWindowAsync(
            nowMs: _clock.UtcNow.ToUnixTimeMilliseconds(),
            cancellationToken: cancellationToken).ConfigureAwait(false);
        await HandleCatchUpAsync(CatchUpReason.AppNotRunning, cancellationToken).ConfigureAwait(false);
        await SyncSchedulerAsync(cancellationToken).ConfigureAwait(false);
        await CheckAndSendDailyDigestIfDueAsync(cancellationToken).ConfigureAwait(false);

        if (enableBackgroundTimers)
        {
            RefreshDigestSchedule();
            StartMidnightRolloverTimer();

            _rollingExpandTimer = new Timer(
                _ => _ = Task.Run(async () =>
                {
                    try
                    {
                        await _repository.ExpandRecurringWindowAsync(
                            nowMs: _clock.UtcNow.ToUnixTimeMilliseconds()).ConfigureAwait(false);
                        await SyncSchedulerAsync().ConfigureAwait(false);
                    }
                    catch (Exception ex)
                    {
                        _onError?.Invoke(ex, "Periodic recurrence window expansion failed.");
                    }
                }),
                state: null,
                dueTime: TimeSpan.FromHours(6),
                period: TimeSpan.FromHours(6));
        }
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

            long nowMs = _clock.UtcNow.ToUnixTimeMilliseconds();
            string localTz = _timezoneProvider();
            long nextFireMs = ComputeEffectiveNextDigestFireMs(nowMs, localTz);

            long maxDelayMs = (long)TimeSpan.FromDays(2).TotalMilliseconds;
            long delayMs = Math.Clamp(nextFireMs - nowMs + 500L, 500L, maxDelayMs);

            _digestTimer = new Timer(
                _ => OnDigestTimerElapsed(),
                state: null,
                dueTime: TimeSpan.FromMilliseconds(delayMs),
                period: Timeout.InfiniteTimeSpan);
        }
    }

    /// <summary>
    /// S-02 / D5: If the scheduled daily digest falls inside Quiet Hours, defer it to Quiet Hours end.
    /// </summary>
    public long ComputeEffectiveNextDigestFireMs(long nowMs, string localTz)
    {
        QuietHoursPolicy quiet = _settings.GetQuietHoursPolicy();

        // P1-3: If today's digest time has already passed (not yet sent today) and we are currently
        // inside Quiet Hours (or today's target fell inside Quiet Hours whose end is still in the future),
        // schedule today's deferred digest at Quiet Hours end instead of skipping straight to tomorrow.
        string todayIso = QuietHoursEngine.FormatLocalDateIso(nowMs, localTz);
        if (!string.Equals(_settings.LastDigestDateIso, todayIso, StringComparison.Ordinal))
        {
            TimeZoneInfo tz = TimeZoneHelper.ResolveTimeZone(localTz);
            DateOnly todayDate = DateOnly.FromDateTime(TimeZoneHelper.UtcMsToZoned(nowMs, tz).DateTime);
            long todayTargetMs = TimeZoneHelper.LocalDateTimeToUtcMs(todayDate, _settings.MissedSummaryTimeMinutes, tz);
            if (nowMs >= todayTargetMs && QuietHoursEngine.IsInQuietHours(todayTargetMs, localTz, quiet))
            {
                long quietEndMs = QuietHoursEngine.ComputeQuietHoursEndMs(todayTargetMs, localTz, quiet);
                if (quietEndMs > nowMs)
                {
                    return quietEndMs;
                }
            }
        }

        long candidate = QuietHoursEngine.ComputeNextDigestFireMs(
            nowMs,
            localTz,
            _settings.MissedSummaryTimeMinutes,
            _settings.LastDigestDateIso);

        if (QuietHoursEngine.IsInQuietHours(candidate, localTz, quiet))
        {
            candidate = QuietHoursEngine.ComputeQuietHoursEndMs(candidate, localTz, quiet);
        }

        return candidate;
    }

    public async Task<(int Count, bool Sent, string Message)> TriggerMissedSummaryNowAsync(
        bool allowEmptyTest = true,
        CancellationToken cancellationToken = default)
    {
        if (_disposed)
        {
            return (0, false, "提醒服务已停止。");
        }

        long nowMs = _clock.UtcNow.ToUnixTimeMilliseconds();
        string localTz = _timezoneProvider();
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

    public Task HandleCatchUpAsync(bool isSleepResume, CancellationToken cancellationToken = default) =>
        HandleCatchUpAsync(isSleepResume ? CatchUpReason.SleepResume : CatchUpReason.AppNotRunning, cancellationToken);

    public async Task HandleCatchUpAsync(CatchUpReason reason, CancellationToken cancellationToken = default)
    {
        if (_disposed)
        {
            return;
        }

        await _gate.WaitAsync(cancellationToken).ConfigureAwait(false);
        _catchUpInProgress = true;
        try
        {
            if (reason == CatchUpReason.SleepResume)
            {
                DateTimeOffset nowUtc = _clock.UtcNow;
                if (nowUtc - _lastSleepCatchUpUtc < TimeSpan.FromSeconds(3))
                {
                    bool hadDeferred;
                    lock (_deferredDuringCatchUp)
                    {
                        hadDeferred = _deferredDuringCatchUp.Count > 0;
                        _deferredDuringCatchUp.Clear();
                    }

                    if (hadDeferred)
                    {
                        await SyncSchedulerLockedAsync(cancellationToken).ConfigureAwait(false);
                    }

                    return;
                }

                _lastSleepCatchUpUtc = nowUtc;
                await _repository.ExpandRecurringWindowAsync(
                    nowMs: nowUtc.ToUnixTimeMilliseconds(),
                    cancellationToken: cancellationToken).ConfigureAwait(false);
            }

            long nowMs = _clock.UtcNow.ToUnixTimeMilliseconds();
            string localTz = _timezoneProvider();
            QuietHoursPolicy quietPolicy = _settings.GetQuietHoursPolicy();

            IReadOnlyList<OccurrenceWithTask> dueItems = await _repository
                .GetDueForFireAsync(nowMs, cancellationToken)
                .ConfigureAwait(false);

            lock (_deferredDuringCatchUp)
            {
                _deferredDuringCatchUp.Clear();
            }

            if (dueItems.Count == 0)
            {
                await SyncSchedulerLockedAsync(cancellationToken).ConfigureAwait(false);
                return;
            }

            if (dueItems.Count == 1)
            {
                OccurrenceWithTask single = dueItems[0];
                FireTransitionResult? res = await _repository
                    .ProcessFireAsync(single.Occurrence.Id, nowMs, quietPolicy, localTz, cancellationToken)
                    .ConfigureAwait(false);

                if (res is not null && res.ShouldNotify)
                {
                    if (res.SuppressedByQuietHours)
                    {
                        // S-02 / D5: Deliver silent non-popup notification + log suppression.
                        await _notifications.SendOccurrenceNotificationAsync(
                            res.Updated,
                            single.Task,
                            res.IsLeadReminder,
                            res.LeadMinutesFired,
                            silent: true).ConfigureAwait(false);
                        await _logEventAsync(
                            "quiet_hours",
                            "quiet_hours_suppressed",
                            $"夜间静默时段已静默补提醒：{single.Task.Title}",
                            single.Occurrence.Id,
                            $"ack={single.Task.AckMode.ToWireString()}, lead={res.IsLeadReminder}, nextFire={res.Updated.NextFireAtMs}")
                            .ConfigureAwait(false);
                    }
                    else
                    {
                        await _notifications.SendOccurrenceNotificationAsync(
                            res.Updated,
                            single.Task,
                            res.IsLeadReminder,
                            res.LeadMinutesFired,
                            silent: false).ConfigureAwait(false);
                    }
                }
            }
            else
            {
                var notifiableItems = new List<(OccurrenceWithTask Item, FireTransitionResult Res)>();
                var suppressedItems = new List<(OccurrenceWithTask Item, FireTransitionResult Res)>();
                var summaryTitles = new List<string>();
                var suppressedTitles = new List<string>();
                int missedNotifiableCount = 0;

                foreach (OccurrenceWithTask item in dueItems)
                {
                    FireTransitionResult? res = await _repository
                        .ProcessFireAsync(item.Occurrence.Id, nowMs, quietPolicy, localTz, cancellationToken)
                        .ConfigureAwait(false);

                    if (res is null)
                    {
                        continue;
                    }

                    if (res.ShouldNotify)
                    {
                        if (res.SuppressedByQuietHours)
                        {
                            suppressedItems.Add((item, res));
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

                // S-02 / D5: Deliver silent non-popup notifications for quiet-hours suppressed fires.
                foreach ((OccurrenceWithTask item, FireTransitionResult res) in suppressedItems)
                {
                    await _notifications.SendOccurrenceNotificationAsync(
                        res.Updated,
                        item.Task,
                        res.IsLeadReminder,
                        res.LeadMinutesFired,
                        silent: true).ConfigureAwait(false);
                }

                if (suppressedItems.Count > 0 || suppressedTitles.Count > 0)
                {
                    await _logEventAsync(
                        "quiet_hours",
                        "quiet_hours_suppressed",
                        $"夜间静默时段已静默 {Math.Max(suppressedItems.Count, suppressedTitles.Count)} 条补提醒",
                        null,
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
                        singleRes.LeadMinutesFired,
                        silent: false).ConfigureAwait(false);
                }
                else if (totalNotifiable >= 2)
                {
                    await _notifications.SendCatchUpSummaryNotificationAsync(totalNotifiable, summaryTitles, reason).ConfigureAwait(false);
                    string actionTag = reason switch
                    {
                        CatchUpReason.SleepResume => "sleep_resume_summary",
                        CatchUpReason.QuietHoursEnded => "quiet_hours_resume_summary",
                        _ => "startup_summary"
                    };
                    await _logEventAsync(
                        "catchup",
                        actionTag,
                        $"补提醒汇总：{totalNotifiable} 条到期/错过待办",
                        null,
                        string.Join("、", summaryTitles.Take(5))).ConfigureAwait(false);
                }
            }

            await SyncSchedulerLockedAsync(cancellationToken).ConfigureAwait(false);
            RaiseRemindersUpdated();
        }
        catch (Exception ex)
        {
            _onError?.Invoke(ex, "Catch-up sweep failed.");
        }
        finally
        {
            _catchUpInProgress = false;
            _gate.Release();
        }
    }

    public async Task ProcessDueOccurrenceAsync(string occurrenceId, long firedAtMs, CancellationToken cancellationToken = default)
    {
        if (_disposed)
        {
            return;
        }

        // S-04: If catch-up is actively running, record occurrence ID and let HandleCatchUpAsync coalesce it.
        if (_catchUpInProgress)
        {
            lock (_deferredDuringCatchUp)
            {
                _deferredDuringCatchUp.Add(occurrenceId);
            }

            return;
        }

        await _gate.WaitAsync(cancellationToken).ConfigureAwait(false);
        try
        {
            OccurrenceWithTask? before = await _repository.GetOccurrenceWithTaskAsync(occurrenceId, cancellationToken).ConfigureAwait(false);
            if (before is null || before.Occurrence.Deleted || before.Task.Deleted || before.Task.Archived)
            {
                UpdatePendingCount();
                return;
            }

            string localTz = _timezoneProvider();
            QuietHoursPolicy quietPolicy = _settings.GetQuietHoursPolicy();

            // S-02 (4): If multiple occurrences are due simultaneously (e.g., right at quiet-hours end),
            // coalesce them into a single summary toast instead of bursting N popups!
            IReadOnlyList<OccurrenceWithTask> dueNow = await _repository
                .GetDueForFireAsync(firedAtMs, cancellationToken)
                .ConfigureAwait(false);
            if (dueNow.Count >= 2 && !QuietHoursEngine.IsInQuietHours(firedAtMs, localTz, quietPolicy))
            {
                // Release gate and delegate to HandleCatchUpAsync with QuietHoursEnded reason
                // so all concurrently due deferred reminders collapse into 1 summary toast.
                // P1-11: Simultaneous normal Pending fires while app is running should NOT be mislabeled as "AppNotRunning".
                bool anyPreviouslyFired = dueNow.Any(d => d.Occurrence.State == OccurrenceState.Fired);
                CatchUpReason burstReason = anyPreviouslyFired
                    ? CatchUpReason.QuietHoursEnded
                    : CatchUpReason.SimultaneousDue;

                await ProcessCoalescedBurstLockedAsync(dueNow, firedAtMs, quietPolicy, localTz, burstReason, cancellationToken)
                    .ConfigureAwait(false);
                await SyncSchedulerLockedAsync(cancellationToken).ConfigureAwait(false);
                RaiseRemindersUpdated();
                return;
            }

            FireTransitionResult? result = await _repository
                .ProcessFireAsync(occurrenceId, firedAtMs, quietPolicy, localTz, cancellationToken)
                .ConfigureAwait(false);

            if (result is not null && result.ShouldNotify)
            {
                if (result.SuppressedByQuietHours)
                {
                    await _notifications.SendOccurrenceNotificationAsync(
                        result.Updated,
                        before.Task,
                        result.IsLeadReminder,
                        result.LeadMinutesFired,
                        silent: true).ConfigureAwait(false);

                    await _logEventAsync(
                        "quiet_hours",
                        "quiet_hours_suppressed",
                        $"夜间静默时段已静默提醒：{before.Task.Title}",
                        occurrenceId,
                        $"ack={before.Task.AckMode.ToWireString()}, lead={result.IsLeadReminder}, nextFire={result.Updated.NextFireAtMs}")
                        .ConfigureAwait(false);
                }
                else
                {
                    await _notifications.SendOccurrenceNotificationAsync(
                        result.Updated,
                        before.Task,
                        result.IsLeadReminder,
                        result.LeadMinutesFired,
                        silent: false).ConfigureAwait(false);
                }
            }
            else if (result is not null && result.Updated.State == OccurrenceState.Missed)
            {
                await _logEventAsync(
                    "scheduler",
                    "occ_missed",
                    $"待办超过提醒次数已标记错过：{before.Task.Title}",
                    occurrenceId,
                    null).ConfigureAwait(false);
            }

            await SyncSchedulerLockedAsync(cancellationToken).ConfigureAwait(false);
            RaiseRemindersUpdated();
        }
        catch (Exception ex)
        {
            _onError?.Invoke(ex, $"Error firing occurrence {occurrenceId}.");
        }
        finally
        {
            _gate.Release();
        }
    }

    private async Task ProcessCoalescedBurstLockedAsync(
        IReadOnlyList<OccurrenceWithTask> dueItems,
        long nowMs,
        QuietHoursPolicy quietPolicy,
        string localTz,
        CatchUpReason reason,
        CancellationToken cancellationToken)
    {
        var notifiable = new List<(OccurrenceWithTask Item, FireTransitionResult Res)>();
        var titles = new List<string>();
        int missedCount = 0;

        foreach (OccurrenceWithTask item in dueItems)
        {
            FireTransitionResult? res = await _repository
                .ProcessFireAsync(item.Occurrence.Id, nowMs, quietPolicy, localTz, cancellationToken)
                .ConfigureAwait(false);

            if (res is null)
            {
                continue;
            }

            if (res.ShouldNotify)
            {
                if (res.SuppressedByQuietHours)
                {
                    await _notifications.SendOccurrenceNotificationAsync(
                        res.Updated, item.Task, res.IsLeadReminder, res.LeadMinutesFired, silent: true).ConfigureAwait(false);
                }
                else
                {
                    notifiable.Add((item, res));
                    if (!titles.Contains(item.Task.Title, StringComparer.Ordinal))
                    {
                        titles.Add(item.Task.Title);
                    }
                }
            }
            else if (res.Updated.State == OccurrenceState.Missed)
            {
                missedCount++;
                if (!titles.Contains(item.Task.Title, StringComparer.Ordinal))
                {
                    titles.Add(item.Task.Title);
                }
            }
        }

        int total = notifiable.Count + missedCount;
        if (notifiable.Count == 1 && missedCount == 0)
        {
            var (item, res) = notifiable[0];
            await _notifications.SendOccurrenceNotificationAsync(
                res.Updated, item.Task, res.IsLeadReminder, res.LeadMinutesFired, silent: false).ConfigureAwait(false);
        }
        else if (total >= 2)
        {
            await _notifications.SendCatchUpSummaryNotificationAsync(total, titles, reason).ConfigureAwait(false);
        }
    }

    public async Task CheckAndSendDailyDigestIfDueAsync(CancellationToken cancellationToken = default)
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

            long nowMs = _clock.UtcNow.ToUnixTimeMilliseconds();
            string localTz = _timezoneProvider();

            // S-02 / D5: Do not send daily digest while inside Quiet Hours; defer until quiet hours end.
            if (QuietHoursEngine.IsInQuietHours(nowMs, localTz, _settings.GetQuietHoursPolicy()))
            {
                return;
            }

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

                await _logEventAsync(
                    "digest",
                    "daily_digest_sent",
                    $"已推送每日错过汇总：{items.Count} 项未确认/错过待办",
                    null,
                    string.Join("、", topTitles.Take(5))).ConfigureAwait(false);
            }
        }
        catch (Exception ex)
        {
            _onError?.Invoke(ex, "Daily missed summary digest check failed.");
        }
        finally
        {
            _gate.Release();
        }
    }

    public async Task<bool> HandleToastOccurrenceActionAsync(string action, string occurrenceId, bool isColdStart)
    {
        string sourceTag = isColdStart ? "冷启动唤起" : "运行中回调";

        if (string.Equals(action, "occ_open", StringComparison.OrdinalIgnoreCase))
        {
            await _logEventAsync("notification", "occ_open", $"用户点击待办通知主体 ({sourceTag})", occurrenceId, null).ConfigureAwait(false);
            return true;
        }

        try
        {
            _notifications.RemoveOccurrenceToast(occurrenceId);

            OccurrenceWithTask? target = await _repository.GetOccurrenceWithTaskAsync(occurrenceId).ConfigureAwait(false);
            string taskTitle = target?.Task.Title ?? "该待办";

            switch (action)
            {
                case "occ_ack":
                    // N-23: Deadline lead reminder "知道了" button simply dismisses toast without completing deadline task.
                    await _logEventAsync("notification", "occ_ack", $"已确认提前提醒：{taskTitle} ({sourceTag})", occurrenceId, null).ConfigureAwait(false);
                    return false;

                case "occ_done":
                {
                    _scheduler.Cancel(ToSchedulerId(occurrenceId));
                    await _repository.MarkDoneAsync(occurrenceId, nowMs: _clock.UtcNow.ToUnixTimeMilliseconds()).ConfigureAwait(false);
                    await _logEventAsync("notification", "occ_done", $"通过通知完成待办 ({sourceTag})", occurrenceId, null).ConfigureAwait(false);
                    if (isColdStart)
                    {
                        await _notifications.SendActionConfirmationToastAsync("已完成待办", $"已完成「{taskTitle}」").ConfigureAwait(false);
                    }

                    return false;
                }

                case "occ_snooze10":
                {
                    long nowMs = _clock.UtcNow.ToUnixTimeMilliseconds();
                    long untilMs = nowMs + 10 * 60_000L;
                    Occurrence updated = await _repository.SnoozeOccurrenceAsync(occurrenceId, untilMs, nowMs: nowMs, snoozeMinutes: 10).ConfigureAwait(false);
                    await _logEventAsync("notification", "occ_snooze10", $"通过通知推迟 10 分钟 ({sourceTag})", occurrenceId, null).ConfigureAwait(false);
                    if (isColdStart && updated.State is not (OccurrenceState.Done or OccurrenceState.Skipped))
                    {
                        DateTimeOffset untilLocal = DateTimeOffset.FromUnixTimeMilliseconds(untilMs).ToLocalTime();
                        await _notifications.SendActionConfirmationToastAsync("已推迟待办", $"「{taskTitle}」已推迟至 {untilLocal:HH:mm}").ConfigureAwait(false);
                    }

                    return false;
                }

                case "occ_snooze60":
                {
                    long nowMs = _clock.UtcNow.ToUnixTimeMilliseconds();
                    long untilMs = nowMs + 60 * 60_000L;
                    Occurrence updated = await _repository.SnoozeOccurrenceAsync(occurrenceId, untilMs, nowMs: nowMs, snoozeMinutes: 60).ConfigureAwait(false);
                    await _logEventAsync("notification", "occ_snooze60", $"通过通知推迟 1 小时 ({sourceTag})", occurrenceId, null).ConfigureAwait(false);
                    if (isColdStart && updated.State is not (OccurrenceState.Done or OccurrenceState.Skipped))
                    {
                        await _notifications.SendActionConfirmationToastAsync("已推迟待办", $"「{taskTitle}」已推迟至 {RelativeTimeFormatter.FormatClockTime(untilMs)}").ConfigureAwait(false);
                    }

                    return false;
                }

                case "occ_snooze_tonight":
                {
                    long nowMs = _clock.UtcNow.ToUnixTimeMilliseconds();
                    string localTz = _timezoneProvider();
                    long untilMs = ReminderStateMachine.ComputeSnoozeTonightMs(nowMs, localTz);
                    Occurrence updated = await _repository.SnoozeOccurrenceAsync(occurrenceId, untilMs, nowMs: nowMs).ConfigureAwait(false);
                    await _logEventAsync("notification", "occ_snooze_tonight", $"通过通知推迟至今晚 ({sourceTag})", occurrenceId, null).ConfigureAwait(false);
                    if (isColdStart && updated.State is not (OccurrenceState.Done or OccurrenceState.Skipped))
                    {
                        await _notifications.SendActionConfirmationToastAsync("已推迟待办", $"「{taskTitle}」已推迟至 {RelativeTimeFormatter.FormatRelativeDateTime(untilMs)}").ConfigureAwait(false);
                    }

                    return false;
                }

                case "occ_extend5":
                case "occ_extend10":
                {
                    int extendMin = string.Equals(action, "occ_extend5", StringComparison.OrdinalIgnoreCase) ? 5 : 10;
                    long nowMs = _clock.UtcNow.ToUnixTimeMilliseconds();
                    Occurrence updated = await _repository.ExtendOccurrenceMinutesAsync(occurrenceId, extendMin, nowMs: nowMs).ConfigureAwait(false);
                    await _logEventAsync("notification", action, $"通过通知延长计时 {extendMin} 分钟 ({sourceTag})", occurrenceId, null).ConfigureAwait(false);
                    if (isColdStart && updated.State is not (OccurrenceState.Done or OccurrenceState.Skipped))
                    {
                        long targetMs = updated.SnoozeUntilMs ?? updated.ScheduledAtMs ?? (nowMs + extendMin * 60_000L);
                        await _notifications.SendActionConfirmationToastAsync("已延长计时", $"「{taskTitle}」已延长 {extendMin} 分钟至 {RelativeTimeFormatter.FormatClockTime(targetMs)}").ConfigureAwait(false);
                    }

                    return false;
                }

                case "occ_skip":
                {
                    _scheduler.Cancel(ToSchedulerId(occurrenceId));
                    await _repository.MarkSkippedAsync(occurrenceId, nowMs: _clock.UtcNow.ToUnixTimeMilliseconds()).ConfigureAwait(false);
                    await _logEventAsync("notification", "occ_skip", $"通过通知跳过本次待办 ({sourceTag})", occurrenceId, null).ConfigureAwait(false);
                    if (isColdStart)
                    {
                        await _notifications.SendActionConfirmationToastAsync("已跳过待办", $"已跳过「{taskTitle}」本次提醒").ConfigureAwait(false);
                    }

                    return false;
                }

                default:
                    return true;
            }
        }
        catch (KeyNotFoundException)
        {
            return false;
        }
        catch (Exception ex)
        {
            _onError?.Invoke(ex, $"Toast action '{action}' failed for occurrence '{occurrenceId}'.");
            return false;
        }
    }

    public bool CheckDayRolloverNow()
    {
        if (_disposed)
        {
            return false;
        }

        string currentIso = QuietHoursEngine.FormatLocalDateIso(
            _clock.UtcNow.ToUnixTimeMilliseconds(),
            _timezoneProvider());

        if (!string.Equals(currentIso, _lastKnownLocalDateIso, StringComparison.Ordinal))
        {
            _lastKnownLocalDateIso = currentIso;
            DayChanged?.Invoke(this, EventArgs.Empty);
            RaiseRemindersUpdated();
            return true;
        }

        return false;
    }

    private void StartMidnightRolloverTimer()
    {
        _midnightTimer?.Dispose();
        DateTimeOffset now = _clock.UtcNow.ToLocalTime();
        DateTimeOffset nextMinute = new DateTimeOffset(
            now.Year, now.Month, now.Day, now.Hour, now.Minute, 0, now.Offset).AddMinutes(1).AddMilliseconds(500);
        TimeSpan initialDelay = nextMinute - now;
        if (initialDelay < TimeSpan.FromSeconds(1))
        {
            initialDelay = TimeSpan.FromSeconds(1);
        }

        _midnightTimer = new Timer(
            _ => CheckDayRolloverNow(),
            state: null,
            dueTime: initialDelay,
            period: TimeSpan.FromMinutes(1));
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
                _onError?.Invoke(ex, "Daily missed summary digest timer callback failed.");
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
        long horizonMs = _clock.UtcNow.ToUnixTimeMilliseconds() + ScheduleHorizonDays * DayMs;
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
            if (!existing.Id.StartsWith(OccurrenceSchedulerPrefix, StringComparison.Ordinal))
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
        if (_disposed || !e.Reminder.Id.StartsWith(OccurrenceSchedulerPrefix, StringComparison.Ordinal))
        {
            return;
        }

        string occurrenceId = e.Reminder.Id[OccurrenceSchedulerPrefix.Length..];
        long firedAtMs = e.FiredAtUtc.ToUnixTimeMilliseconds();
        _ = Task.Run(() => ProcessDueOccurrenceAsync(occurrenceId, firedAtMs));
    }

    private void OnSystemResumed(object? sender, EventArgs e)
    {
        if (_disposed)
        {
            return;
        }

        _ = Task.Run(async () =>
        {
            CheckDayRolloverNow();
            await HandleCatchUpAsync(CatchUpReason.SleepResume).ConfigureAwait(false);
            // S-04: Trigger scheduler due check ONLY AFTER HandleCatchUpAsync finishes so due items do not burst!
            _scheduler.TriggerDueCheck();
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

        // N-17: Remove local Toasts & cancel scheduled timers on BOTH local AND remote resolution/snooze/delete/archive!
        if (e is DataChangedEventArgs dce && dce.CancelledOccurrenceIds.Count > 0)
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
                _onError?.Invoke(ex, "Failed to sync scheduler after repository change.");
            }
        });
    }

    private void UpdatePendingCount()
    {
        _onPendingCountChanged?.Invoke(_scheduler.GetPending().Count);
    }

    private void RaiseRemindersUpdated()
    {
        RemindersUpdated?.Invoke(this, EventArgs.Empty);
    }

    public static string ToSchedulerId(string occurrenceId) =>
        OccurrenceSchedulerPrefix + occurrenceId;

    public void Dispose()
    {
        if (_disposed)
        {
            return;
        }

        _disposed = true;

        _scheduler.ReminderDue -= OnReminderDue;
        _powerEvents.SystemResumed -= OnSystemResumed;
        _repository.DataChanged -= OnRepositoryDataChanged;
        _settingsStore.SettingsSaved -= OnSettingsSaved;

        _rollingExpandTimer?.Dispose();
        _rollingExpandTimer = null;

        _midnightTimer?.Dispose();
        _midnightTimer = null;

        lock (_digestTimerLock)
        {
            _digestTimer?.Dispose();
            _digestTimer = null;
        }

        _gate.Dispose();
    }
}
