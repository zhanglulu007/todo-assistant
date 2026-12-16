using System.Collections.Concurrent;

namespace TodoAssistant.Presentation;

public sealed record PendingToastActivation(
    string Action,
    string OccurrenceId,
    bool IsColdStart,
    DateTimeOffset EnqueuedUtc);

/// <summary>
/// S-01 + S-05: Lock-free atomic toast activation deduplication and cold-start deferral queue
/// so COM activations arriving before ReminderOrchestrator binds its handler are never dropped.
/// </summary>
public sealed class ToastActivationCoordinator
{
    public static readonly TimeSpan DefaultActivationExpiry = TimeSpan.FromSeconds(30);
    public static readonly TimeSpan DefaultDedupWindow = TimeSpan.FromSeconds(2);

    private readonly IClock _clock;
    private readonly TimeSpan _expiry;
    private readonly ConcurrentQueue<PendingToastActivation> _pending = new();
    private readonly ConcurrentDictionary<string, long> _recentTicks = new(StringComparer.Ordinal);
    private readonly object _handlerGate = new();
    private Func<string, string, bool, Task<bool>>? _handler;

    public int PendingCount => _pending.Count;

    public ToastActivationCoordinator(IClock? clock = null, TimeSpan? activationExpiry = null)
    {
        _clock = clock ?? SystemClock.Instance;
        _expiry = activationExpiry ?? DefaultActivationExpiry;
    }

    /// <summary>
    /// S-05: Atomic check-and-record deduplication with zero read/write race window.
    /// Returns true if this activation is fresh and should be processed; false if duplicate.
    /// </summary>
    public bool TryAcquireDedupSlot(string dedupKey, TimeSpan? window = null)
    {
        TimeSpan effectiveWindow = window ?? DefaultDedupWindow;
        long nowTicks = _clock.UtcNow.UtcTicks;
        long windowTicks = effectiveWindow.Ticks;

        while (true)
        {
            if (_recentTicks.TryAdd(dedupKey, nowTicks))
            {
                PruneIfLarge(nowTicks);
                return true;
            }

            if (!_recentTicks.TryGetValue(dedupKey, out long existingTicks))
            {
                continue;
            }

            if (nowTicks - existingTicks < windowTicks)
            {
                return false;
            }

            if (_recentTicks.TryUpdate(dedupKey, nowTicks, existingTicks))
            {
                PruneIfLarge(nowTicks);
                return true;
            }
        }
    }

    public async Task<(bool Dispatched, bool ShouldShowMainWindow, bool Deferred)> DispatchOrEnqueueAsync(
        string action,
        string occurrenceId,
        bool isColdStart,
        Func<PendingToastActivation, Task>? onDeferred = null)
    {
        Func<string, string, bool, Task<bool>>? handler;
        PendingToastActivation? queued = null;

        lock (_handlerGate)
        {
            handler = _handler;
            if (handler is null)
            {
                queued = new PendingToastActivation(action, occurrenceId, isColdStart, _clock.UtcNow);
                _pending.Enqueue(queued);
            }
        }

        if (handler is not null)
        {
            bool show = await handler(action, occurrenceId, isColdStart).ConfigureAwait(false);
            return (true, show, false);
        }

        if (queued is not null && onDeferred is not null)
        {
            await onDeferred(queued).ConfigureAwait(false);
        }

        return (false, false, true);
    }

    public async Task<IReadOnlyList<(PendingToastActivation Activation, bool ShouldShowMainWindow)>> BindHandlerAndReplayAsync(
        Func<string, string, bool, Task<bool>> handler,
        Func<PendingToastActivation, Task>? onExpired = null)
    {
        ArgumentNullException.ThrowIfNull(handler);

        var toReplay = new List<PendingToastActivation>();
        lock (_handlerGate)
        {
            _handler = handler;
            while (_pending.TryDequeue(out PendingToastActivation? item))
            {
                toReplay.Add(item);
            }
        }

        var results = new List<(PendingToastActivation, bool)>(toReplay.Count);
        foreach (PendingToastActivation item in toReplay)
        {
            if (_clock.UtcNow - item.EnqueuedUtc > _expiry)
            {
                if (onExpired is not null)
                {
                    await onExpired(item).ConfigureAwait(false);
                }

                continue;
            }

            bool show = await handler(item.Action, item.OccurrenceId, item.IsColdStart).ConfigureAwait(false);
            results.Add((item, show));
        }

        return results;
    }

    private void PruneIfLarge(long nowTicks)
    {
        if (_recentTicks.Count <= 64)
        {
            return;
        }

        long cutoffTicks = nowTicks - TimeSpan.FromSeconds(15).Ticks;
        foreach (KeyValuePair<string, long> kvp in _recentTicks)
        {
            if (kvp.Value < cutoffTicks)
            {
                _recentTicks.TryRemove(kvp.Key, out _);
            }
        }
    }
}
