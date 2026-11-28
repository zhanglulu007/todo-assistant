using Microsoft.Data.Sqlite;
using TodoAssistant.Core.Settings;

namespace TodoAssistant.Core.Data;

public sealed record SpikeEventRecord(
    long Id,
    long CreatedAtMs,
    string Category,
    string Action,
    string? ReminderId,
    string Summary,
    string? Details)
{
    public DateTimeOffset CreatedAtLocal => DateTimeOffset.FromUnixTimeMilliseconds(CreatedAtMs).ToLocalTime();
}

/// <summary>
/// SQLite bootstrap and M0 spike event persistence using WAL mode.
/// </summary>
public sealed class AppDatabase
{
    private readonly SemaphoreSlim _writeGate = new(1, 1);

    public string DatabasePath { get; }
    public string ConnectionString { get; }

    public AppDatabase(string? databasePath = null)
    {
        DatabasePath = databasePath ?? AppPaths.GetDatabasePath();
        ConnectionString = new SqliteConnectionStringBuilder
        {
            DataSource = DatabasePath,
            Mode = SqliteOpenMode.ReadWriteCreate,
            Cache = SqliteCacheMode.Shared,
            Pooling = true
        }.ToString();
    }

    public async Task InitializeAsync(CancellationToken cancellationToken = default)
    {
        string? dir = Path.GetDirectoryName(DatabasePath);
        if (!string.IsNullOrEmpty(dir))
        {
            Directory.CreateDirectory(dir);
        }

        await _writeGate.WaitAsync(cancellationToken).ConfigureAwait(false);
        try
        {
            await using var conn = new SqliteConnection(ConnectionString);
            await conn.OpenAsync(cancellationToken).ConfigureAwait(false);

            await using var cmd = conn.CreateCommand();
            cmd.CommandText = """
                PRAGMA journal_mode = WAL;
                PRAGMA synchronous = NORMAL;
                PRAGMA busy_timeout = 5000;
                PRAGMA foreign_keys = ON;

                CREATE TABLE IF NOT EXISTS spike_event_log (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    created_at_ms INTEGER NOT NULL,
                    category TEXT NOT NULL,
                    action TEXT NOT NULL,
                    reminder_id TEXT NULL,
                    summary TEXT NOT NULL,
                    details TEXT NULL
                );

                CREATE INDEX IF NOT EXISTS idx_spike_event_log_created_at
                    ON spike_event_log (created_at_ms DESC, id DESC);
                """;
            await cmd.ExecuteNonQueryAsync(cancellationToken).ConfigureAwait(false);
        }
        finally
        {
            _writeGate.Release();
        }
    }

    public async Task<string> GetJournalModeAsync(CancellationToken cancellationToken = default)
    {
        await using var conn = new SqliteConnection(ConnectionString);
        await conn.OpenAsync(cancellationToken).ConfigureAwait(false);

        await using var cmd = conn.CreateCommand();
        cmd.CommandText = "PRAGMA journal_mode;";
        object? result = await cmd.ExecuteScalarAsync(cancellationToken).ConfigureAwait(false);
        return result?.ToString() ?? string.Empty;
    }

    public async Task<SpikeEventRecord> InsertSpikeEventAsync(
        string category,
        string action,
        string summary,
        string? reminderId = null,
        string? details = null,
        DateTimeOffset? createdAt = null,
        CancellationToken cancellationToken = default)
    {
        long createdAtMs = (createdAt ?? DateTimeOffset.UtcNow).ToUnixTimeMilliseconds();

        await _writeGate.WaitAsync(cancellationToken).ConfigureAwait(false);
        try
        {
            await using var conn = new SqliteConnection(ConnectionString);
            await conn.OpenAsync(cancellationToken).ConfigureAwait(false);

            await using var cmd = conn.CreateCommand();
            cmd.CommandText = """
                INSERT INTO spike_event_log (created_at_ms, category, action, reminder_id, summary, details)
                VALUES ($created_at_ms, $category, $action, $reminder_id, $summary, $details);
                SELECT last_insert_rowid();
                """;
            cmd.Parameters.AddWithValue("$created_at_ms", createdAtMs);
            cmd.Parameters.AddWithValue("$category", category);
            cmd.Parameters.AddWithValue("$action", action);
            cmd.Parameters.AddWithValue("$reminder_id", (object?)reminderId ?? DBNull.Value);
            cmd.Parameters.AddWithValue("$summary", summary);
            cmd.Parameters.AddWithValue("$details", (object?)details ?? DBNull.Value);

            long id = Convert.ToInt64(await cmd.ExecuteScalarAsync(cancellationToken).ConfigureAwait(false));
            return new SpikeEventRecord(id, createdAtMs, category, action, reminderId, summary, details);
        }
        finally
        {
            _writeGate.Release();
        }
    }

    public async Task<IReadOnlyList<SpikeEventRecord>> GetRecentSpikeEventsAsync(
        int limit = 200,
        CancellationToken cancellationToken = default)
    {
        var results = new List<SpikeEventRecord>();

        await using var conn = new SqliteConnection(ConnectionString);
        await conn.OpenAsync(cancellationToken).ConfigureAwait(false);

        await using var cmd = conn.CreateCommand();
        cmd.CommandText = """
            SELECT id, created_at_ms, category, action, reminder_id, summary, details
            FROM spike_event_log
            ORDER BY id DESC
            LIMIT $limit;
            """;
        cmd.Parameters.AddWithValue("$limit", limit);

        await using var reader = await cmd.ExecuteReaderAsync(cancellationToken).ConfigureAwait(false);
        while (await reader.ReadAsync(cancellationToken).ConfigureAwait(false))
        {
            results.Add(new SpikeEventRecord(
                Id: reader.GetInt64(0),
                CreatedAtMs: reader.GetInt64(1),
                Category: reader.GetString(2),
                Action: reader.GetString(3),
                ReminderId: reader.IsDBNull(4) ? null : reader.GetString(4),
                Summary: reader.GetString(5),
                Details: reader.IsDBNull(6) ? null : reader.GetString(6)));
        }

        return results;
    }

    public async Task ClearSpikeEventsAsync(CancellationToken cancellationToken = default)
    {
        await _writeGate.WaitAsync(cancellationToken).ConfigureAwait(false);
        try
        {
            await using var conn = new SqliteConnection(ConnectionString);
            await conn.OpenAsync(cancellationToken).ConfigureAwait(false);

            await using var cmd = conn.CreateCommand();
            cmd.CommandText = "DELETE FROM spike_event_log;";
            await cmd.ExecuteNonQueryAsync(cancellationToken).ConfigureAwait(false);
        }
        finally
        {
            _writeGate.Release();
        }
    }
}
