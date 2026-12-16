namespace TodoAssistant.Presentation;

public enum BannerSeverity
{
    Informational,
    Success,
    Warning,
    Error
}

public sealed record BannerMessage(
    Guid Id,
    string Message,
    string? Title = null,
    BannerSeverity Severity = BannerSeverity.Informational,
    string? ActionLabel = null,
    Func<Task>? ActionCallback = null,
    bool IsUndo = false,
    string? TechnicalDetails = null,
    int? OverrideAutoDismissMs = null)
{
    /// <summary>
    /// I-18 / N-31: Warning and Error banners NEVER auto-dismiss (0).
    /// Undo banners stay 8s; Success/Info stay 4.5s.
    /// </summary>
    public int EffectiveAutoDismissMs
    {
        get
        {
            if (Severity is BannerSeverity.Warning or BannerSeverity.Error)
            {
                return 0;
            }

            if (OverrideAutoDismissMs.HasValue)
            {
                return OverrideAutoDismissMs.Value;
            }

            if (IsUndo || ActionCallback is not null)
            {
                return 8000;
            }

            return 4500;
        }
    }
}

/// <summary>
/// I-18 / N-30 / N-31: Pure .NET global banner queue manager.
/// Guarantees one visible banner at a time, prioritizes Undo notifications, and enforces
/// non-auto-dismissing behavior for Warning and Error severities.
/// </summary>
public sealed class BannerQueueService
{
    private readonly Lock _lock = new();
    private readonly List<BannerMessage> _queue = [];
    private BannerMessage? _active;

    public event EventHandler<BannerMessage?>? ActiveBannerChanged;

    public BannerMessage? ActiveBanner
    {
        get
        {
            lock (_lock)
            {
                return _active;
            }
        }
    }

    public int QueuedCount
    {
        get
        {
            lock (_lock)
            {
                return _queue.Count;
            }
        }
    }

    public void Enqueue(BannerMessage banner)
    {
        ArgumentNullException.ThrowIfNull(banner);
        BannerMessage? nextToShow = null;

        lock (_lock)
        {
            if (_active is null)
            {
                _active = banner;
                nextToShow = banner;
            }
            else if (banner.IsUndo)
            {
                // Undo takes immediate priority; if current banner is non-error info/success, replace it cleanly;
                // if current banner is Error/Warning, re-queue it behind the undo banner.
                if (_active.Severity is BannerSeverity.Error or BannerSeverity.Warning)
                {
                    _queue.Insert(0, _active);
                }

                _active = banner;
                nextToShow = banner;
            }
            else if (banner.Severity is BannerSeverity.Error or BannerSeverity.Warning &&
                     _active.Severity is BannerSeverity.Informational or BannerSeverity.Success &&
                     !_active.IsUndo)
            {
                // Escalate Error/Warning above transient informational status.
                _active = banner;
                nextToShow = banner;
            }
            else
            {
                // Avoid unbounded queue buildup for repetitive transient messages.
                if (_queue.Count >= 5)
                {
                    _queue.RemoveAt(0);
                }

                _queue.Add(banner);
            }
        }

        if (nextToShow is not null)
        {
            ActiveBannerChanged?.Invoke(this, nextToShow);
        }
    }

    public void DismissCurrent(Guid? onlyIfIdMatches = null)
    {
        BannerMessage? next = null;
        bool changed = false;

        lock (_lock)
        {
            if (_active is null)
            {
                return;
            }

            if (onlyIfIdMatches.HasValue && _active.Id != onlyIfIdMatches.Value)
            {
                return;
            }

            changed = true;
            if (_queue.Count > 0)
            {
                _active = _queue[0];
                _queue.RemoveAt(0);
                next = _active;
            }
            else
            {
                _active = null;
                next = null;
            }
        }

        if (changed)
        {
            ActiveBannerChanged?.Invoke(this, next);
        }
    }

    public void ClearAll()
    {
        bool hadActive;
        lock (_lock)
        {
            hadActive = _active is not null;
            _active = null;
            _queue.Clear();
        }

        if (hadActive)
        {
            ActiveBannerChanged?.Invoke(this, null);
        }
    }
}
