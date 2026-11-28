namespace TodoAssistant.Core.Scheduling;

/// <summary>
/// In-process reminder scheduler backed by a single adaptive timer loop using TimeProvider.
/// Wakes up immediately when a closer reminder is scheduled or when TriggerDueCheck() is called
/// (e.g. after system resume from sleep).
/// </summary>
public sealed class InAppReminderScheduler : IReminderScheduler
{
    private readonly TimeProvider _timeProvider;
    private readonly TimeSpan _maxWaitSlice;
    private readonly Lock _sync = new();
    private readonly Dictionary<string, ScheduledReminder> _pending = new(StringComparer.Ordinal);

    private CancellationTokenSource? _runCts;
    private CancellationTokenSource? _wakeCts;
    private Task? _loopTask;
    private bool _disposed;

    public event EventHandler<ReminderDueEventArgs>? ReminderDue;

    public InAppReminderScheduler(TimeProvider? timeProvider = null, TimeSpan? maxWaitSlice = null)
    {
        _timeProvider = timeProvider ?? TimeProvider.System;
        _maxWaitSlice = maxWaitSlice ?? TimeSpan.FromSeconds(30);
    }

    public void Start()
    {
        ObjectDisposedException.ThrowIf(_disposed, this);

        lock (_sync)
        {
            if (_loopTask is not null)
            {
                return;
            }

            _runCts = new CancellationTokenSource();
            _wakeCts = CancellationTokenSource.CreateLinkedTokenSource(_runCts.Token);
            _loopTask = Task.Run(() => RunLoopAsync(_runCts.Token));
        }
    }

    public async Task StopAsync(CancellationToken cancellationToken = default)
    {
        Task? loopTask;
        CancellationTokenSource? runCts;
        CancellationTokenSource? wakeCts;

        lock (_sync)
        {
            loopTask = _loopTask;
            runCts = _runCts;
            wakeCts = _wakeCts;
            _loopTask = null;
            _runCts = null;
            _wakeCts = null;
        }

        if (runCts is not null)
        {
            await runCts.CancelAsync().ConfigureAwait(false);
        }

        if (loopTask is not null)
        {
            try
            {
                await loopTask.WaitAsync(cancellationToken).ConfigureAwait(false);
            }
            catch (OperationCanceledException)
            {
                // Expected on shutdown.
            }
        }

        wakeCts?.Dispose();
        runCts?.Dispose();
    }

    public void Schedule(ScheduledReminder reminder)
    {
        ArgumentNullException.ThrowIfNull(reminder);
        if (string.IsNullOrWhiteSpace(reminder.Id))
        {
            throw new ArgumentException("Reminder Id cannot be empty.", nameof(reminder));
        }

        lock (_sync)
        {
            _pending[reminder.Id] = reminder;
            SignalWakeUnsafe();
        }
    }

    public bool Cancel(string reminderId)
    {
        if (string.IsNullOrWhiteSpace(reminderId))
        {
            return false;
        }

        lock (_sync)
        {
            bool removed = _pending.Remove(reminderId);
            if (removed)
            {
                SignalWakeUnsafe();
            }

            return removed;
        }
    }

    public IReadOnlyList<ScheduledReminder> GetPending()
    {
        lock (_sync)
        {
            return _pending.Values
                .OrderBy(r => r.DueAtUtc)
                .ThenBy(r => r.Id, StringComparer.Ordinal)
                .ToArray();
        }
    }

    public void TriggerDueCheck()
    {
        lock (_sync)
        {
            SignalWakeUnsafe();
        }
    }

    private void SignalWakeUnsafe()
    {
        if (_runCts is null || _runCts.IsCancellationRequested)
        {
            return;
        }

        var oldWake = _wakeCts;
        _wakeCts = CancellationTokenSource.CreateLinkedTokenSource(_runCts.Token);
        try
        {
            oldWake?.Cancel();
        }
        finally
        {
            oldWake?.Dispose();
        }
    }

    private async Task RunLoopAsync(CancellationToken runToken)
    {
        while (!runToken.IsCancellationRequested)
        {
            List<ScheduledReminder>? dueItems = null;
            TimeSpan delay;
            CancellationToken wakeToken;
            DateTimeOffset now = _timeProvider.GetUtcNow();

            lock (_sync)
            {
                if (_runCts is null || _wakeCts is null || runToken.IsCancellationRequested)
                {
                    break;
                }

                DateTimeOffset? nextDue = null;

                foreach (var item in _pending.Values)
                {
                    if (item.DueAtUtc <= now)
                    {
                        dueItems ??= new List<ScheduledReminder>();
                        dueItems.Add(item);
                    }
                    else if (nextDue is null || item.DueAtUtc < nextDue.Value)
                    {
                        nextDue = item.DueAtUtc;
                    }
                }

                if (dueItems is not null)
                {
                    dueItems.Sort((a, b) => a.DueAtUtc.CompareTo(b.DueAtUtc));
                    foreach (var item in dueItems)
                    {
                        _pending.Remove(item.Id);
                    }
                }

                delay = nextDue is null
                    ? _maxWaitSlice
                    : nextDue.Value - now;

                if (delay > _maxWaitSlice)
                {
                    delay = _maxWaitSlice;
                }
                else if (delay < TimeSpan.Zero)
                {
                    delay = TimeSpan.Zero;
                }

                wakeToken = _wakeCts.Token;
            }

            if (dueItems is not null)
            {
                foreach (var item in dueItems)
                {
                    try
                    {
                        ReminderDue?.Invoke(this, new ReminderDueEventArgs(item, _timeProvider.GetUtcNow()));
                    }
                    catch (Exception)
                    {
                        // Swallow subscriber errors so the scheduler loop stays alive.
                    }
                }

                continue;
            }

            try
            {
                await Task.Delay(delay, _timeProvider, wakeToken).ConfigureAwait(false);
            }
            catch (OperationCanceledException) when (!runToken.IsCancellationRequested)
            {
                // Woken up to inspect newly scheduled/cancelled items or after sleep resume.
            }
            catch (OperationCanceledException)
            {
                break;
            }
        }
    }

    public async ValueTask DisposeAsync()
    {
        if (_disposed)
        {
            return;
        }

        _disposed = true;
        await StopAsync().ConfigureAwait(false);
    }
}
