namespace TodoAssistant.Presentation;

public sealed record UndoEntry(
    Guid Id,
    string Message,
    Func<Task> UndoAction,
    DateTimeOffset CreatedAtUtc,
    int TtlMs);

/// <summary>
/// I-09a / I-17: Singleton application-wide undo coordinator shared across MainWindow,
/// QuickAddWindow, and all pages. Supports Ctrl+Z global undo and TTL expiration.
/// </summary>
public sealed class UndoService
{
    private readonly Lock _lock = new();
    private readonly IClock _clock;
    private UndoEntry? _current;
    private bool _isExecuting;

    public event EventHandler<UndoEntry?>? EntryChanged;
    public event EventHandler<string>? UndoCompleted;
    public event EventHandler<Exception>? UndoFailed;

    public UndoService(IClock? clock = null)
    {
        _clock = clock ?? SystemClock.Instance;
    }

    public UndoEntry? CurrentEntry
    {
        get
        {
            lock (_lock)
            {
                if (_current is null)
                {
                    return null;
                }

                if ((_clock.UtcNow - _current.CreatedAtUtc).TotalMilliseconds > _current.TtlMs)
                {
                    _current = null;
                }

                return _current;
            }
        }
    }

    public bool CanUndo => CurrentEntry is not null;

    public UndoEntry Push(string message, Func<Task> undoAction, int ttlMs = 8000)
    {
        ArgumentException.ThrowIfNullOrWhiteSpace(message);
        ArgumentNullException.ThrowIfNull(undoAction);

        var entry = new UndoEntry(
            Id: Guid.NewGuid(),
            Message: message,
            UndoAction: undoAction,
            CreatedAtUtc: _clock.UtcNow,
            TtlMs: Math.Clamp(ttlMs, 1000, 60_000));

        lock (_lock)
        {
            _current = entry;
        }

        EntryChanged?.Invoke(this, entry);
        return entry;
    }

    public void Clear(Guid? onlyIfIdMatches = null)
    {
        bool cleared = false;
        lock (_lock)
        {
            if (_current is not null && (onlyIfIdMatches is null || _current.Id == onlyIfIdMatches.Value))
            {
                _current = null;
                cleared = true;
            }
        }

        if (cleared)
        {
            EntryChanged?.Invoke(this, null);
        }
    }

    public async Task<bool> TryUndoLatestAsync()
    {
        UndoEntry? entry;
        lock (_lock)
        {
            if (_isExecuting || _current is null)
            {
                return false;
            }

            if ((_clock.UtcNow - _current.CreatedAtUtc).TotalMilliseconds > _current.TtlMs)
            {
                _current = null;
                return false;
            }

            entry = _current;
            _current = null;
            _isExecuting = true;
        }

        EntryChanged?.Invoke(this, null);
        try
        {
            await entry.UndoAction().ConfigureAwait(false);
            UndoCompleted?.Invoke(this, entry.Message);
            return true;
        }
        catch (Exception ex)
        {
            UndoFailed?.Invoke(this, ex);
            return false;
        }
        finally
        {
            lock (_lock)
            {
                _isExecuting = false;
            }
        }
    }
}
