using Microsoft.Data.Sqlite;
using TodoAssistant.Core.Settings;
using TodoAssistant.Core.Sync;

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
/// SQLite bootstrap and persistence engine using WAL mode.
/// Hosts both M0 spike_event_log and M1 domain tables (meta, tasks, occurrences, action_logs, tags, task_tags).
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

                CREATE TABLE IF NOT EXISTS meta (
                    key TEXT PRIMARY KEY,
                    value TEXT NOT NULL
                );

                INSERT OR IGNORE INTO meta (key, value) VALUES ('local_seq', '0');
                INSERT OR IGNORE INTO meta (key, value) VALUES ('schema_version', '1');

                CREATE TABLE IF NOT EXISTS tasks (
                    id TEXT PRIMARY KEY,
                    title TEXT NOT NULL,
                    notes TEXT NOT NULL DEFAULT '',
                    trigger_type TEXT NOT NULL,
                    rrule TEXT NULL,
                    interval_days INTEGER NULL,
                    timer_minutes INTEGER NULL,
                    due_at_ms INTEGER NULL,
                    time_of_day_minutes INTEGER NULL,
                    timezone TEXT NOT NULL,
                    lead_reminders_json TEXT NOT NULL DEFAULT '[]',
                    lunar_month INTEGER NULL,
                    lunar_day INTEGER NULL,
                    lunar_is_leap INTEGER NOT NULL DEFAULT 0,
                    ack_mode TEXT NOT NULL DEFAULT 'notify',
                    nag_policy_json TEXT NOT NULL,
                    calendar_mode TEXT NOT NULL DEFAULT 'display',
                    subtasks_json TEXT NOT NULL DEFAULT '[]',
                    archived INTEGER NOT NULL DEFAULT 0,
                    created_at_ms INTEGER NOT NULL,
                    updated_at_ms INTEGER NOT NULL,
                    hlc TEXT NOT NULL,
                    deleted INTEGER NOT NULL DEFAULT 0,
                    local_seq INTEGER NOT NULL
                );

                CREATE INDEX IF NOT EXISTS idx_tasks_active
                    ON tasks (deleted, archived, trigger_type);
                CREATE INDEX IF NOT EXISTS idx_tasks_local_seq
                    ON tasks (local_seq);

                CREATE TABLE IF NOT EXISTS occurrences (
                    id TEXT PRIMARY KEY,
                    task_id TEXT NOT NULL REFERENCES tasks(id),
                    scheduled_at_ms INTEGER NULL,
                    state TEXT NOT NULL,
                    snooze_until_ms INTEGER NULL,
                    nag_count INTEGER NOT NULL DEFAULT 0,
                    fired_lead_indices_json TEXT NOT NULL DEFAULT '[]',
                    next_fire_at_ms INTEGER NULL,
                    last_fired_at_ms INTEGER NULL,
                    completed_at_ms INTEGER NULL,
                    updated_at_ms INTEGER NOT NULL,
                    hlc TEXT NOT NULL,
                    deleted INTEGER NOT NULL DEFAULT 0,
                    local_seq INTEGER NOT NULL
                );

                CREATE INDEX IF NOT EXISTS idx_occurrences_task_id
                    ON occurrences (task_id);
                CREATE INDEX IF NOT EXISTS idx_occurrences_next_fire
                    ON occurrences (next_fire_at_ms);
                CREATE INDEX IF NOT EXISTS idx_occurrences_state_scheduled
                    ON occurrences (state, scheduled_at_ms);
                CREATE INDEX IF NOT EXISTS idx_occurrences_local_seq
                    ON occurrences (local_seq);

                CREATE TABLE IF NOT EXISTS action_logs (
                    id TEXT PRIMARY KEY,
                    occurrence_id TEXT NOT NULL,
                    task_id TEXT NOT NULL,
                    action TEXT NOT NULL,
                    device_id TEXT NOT NULL,
                    at_ms INTEGER NOT NULL,
                    payload_json TEXT NULL,
                    local_seq INTEGER NOT NULL
                );

                CREATE INDEX IF NOT EXISTS idx_action_logs_occurrence_id
                    ON action_logs (occurrence_id);
                CREATE INDEX IF NOT EXISTS idx_action_logs_local_seq
                    ON action_logs (local_seq);

                CREATE TABLE IF NOT EXISTS tags (
                    id TEXT PRIMARY KEY,
                    name TEXT NOT NULL,
                    color_hex TEXT NOT NULL,
                    hlc TEXT NOT NULL,
                    deleted INTEGER NOT NULL DEFAULT 0,
                    local_seq INTEGER NOT NULL
                );

                DROP INDEX IF EXISTS idx_tags_name_active;
                CREATE INDEX IF NOT EXISTS idx_tags_name
                    ON tags (name);
                CREATE INDEX IF NOT EXISTS idx_tags_local_seq
                    ON tags (local_seq);

                CREATE TABLE IF NOT EXISTS task_tags (
                    task_id TEXT NOT NULL REFERENCES tasks(id),
                    tag_id TEXT NOT NULL REFERENCES tags(id),
                    hlc TEXT NOT NULL,
                    deleted INTEGER NOT NULL DEFAULT 0,
                    local_seq INTEGER NOT NULL,
                    PRIMARY KEY (task_id, tag_id)
                );

                CREATE INDEX IF NOT EXISTS idx_task_tags_tag_id
                    ON task_tags (tag_id);
                CREATE INDEX IF NOT EXISTS idx_task_tags_local_seq
                    ON task_tags (local_seq);

                CREATE TABLE IF NOT EXISTS sync_peers (
                    device_id TEXT PRIMARY KEY,
                    device_name TEXT NOT NULL,
                    platform TEXT NOT NULL,
                    shared_secret_b64 TEXT NOT NULL,
                    paired_at_ms INTEGER NOT NULL,
                    last_sync_at_ms INTEGER NULL,
                    last_client_seq INTEGER NOT NULL DEFAULT 0,
                    revoked INTEGER NOT NULL DEFAULT 0
                );
                """;
            await cmd.ExecuteNonQueryAsync(cancellationToken).ConfigureAwait(false);
        }
        finally
        {
            _writeGate.Release();
        }
    }

    public async Task<T> ExecuteWriteAsync<T>(
        Func<SqliteConnection, SqliteTransaction, Task<T>> action,
        CancellationToken cancellationToken = default)
    {
        ArgumentNullException.ThrowIfNull(action);

        await _writeGate.WaitAsync(cancellationToken).ConfigureAwait(false);
        try
        {
            await using var conn = new SqliteConnection(ConnectionString);
            await conn.OpenAsync(cancellationToken).ConfigureAwait(false);

            await using (var pragmaCmd = conn.CreateCommand())
            {
                pragmaCmd.CommandText = "PRAGMA foreign_keys = ON; PRAGMA busy_timeout = 5000;";
                await pragmaCmd.ExecuteNonQueryAsync(cancellationToken).ConfigureAwait(false);
            }

            await using var tx = (SqliteTransaction)await conn.BeginTransactionAsync(cancellationToken).ConfigureAwait(false);
            try
            {
                T result = await action(conn, tx).ConfigureAwait(false);
                await tx.CommitAsync(cancellationToken).ConfigureAwait(false);
                return result;
            }
            catch
            {
                try
                {
                    await tx.RollbackAsync(CancellationToken.None).ConfigureAwait(false);
                }
                catch
                {
                    // Ignore rollback errors if connection already closed.
                }

                throw;
            }
        }
        finally
        {
            _writeGate.Release();
        }
    }

    public async Task ExecuteWriteAsync(
        Func<SqliteConnection, SqliteTransaction, Task> action,
        CancellationToken cancellationToken = default)
    {
        await ExecuteWriteAsync<bool>(async (conn, tx) =>
        {
            await action(conn, tx).ConfigureAwait(false);
            return true;
        }, cancellationToken).ConfigureAwait(false);
    }

    public async Task<T> ExecuteReadAsync<T>(
        Func<SqliteConnection, Task<T>> action,
        CancellationToken cancellationToken = default)
    {
        ArgumentNullException.ThrowIfNull(action);

        await using var conn = new SqliteConnection(ConnectionString);
        await conn.OpenAsync(cancellationToken).ConfigureAwait(false);

        await using (var pragmaCmd = conn.CreateCommand())
        {
            pragmaCmd.CommandText = "PRAGMA foreign_keys = ON; PRAGMA busy_timeout = 5000;";
            await pragmaCmd.ExecuteNonQueryAsync(cancellationToken).ConfigureAwait(false);
        }

        return await action(conn).ConfigureAwait(false);
    }

    public static async Task<long> NextLocalSeqAsync(
        SqliteConnection conn,
        SqliteTransaction tx,
        CancellationToken cancellationToken = default)
    {
        await using var cmd = conn.CreateCommand();
        cmd.Transaction = tx;
        cmd.CommandText = """
            INSERT INTO meta (key, value) VALUES ('local_seq', '1')
            ON CONFLICT(key) DO UPDATE SET value = CAST(CAST(value AS INTEGER) + 1 AS TEXT)
            RETURNING CAST(value AS INTEGER);
            """;
        object? scalar = await cmd.ExecuteScalarAsync(cancellationToken).ConfigureAwait(false);
        return Convert.ToInt64(scalar);
    }

    public static async Task<long> GetCurrentLocalSeqInTxAsync(
        SqliteConnection conn,
        SqliteTransaction? tx,
        CancellationToken cancellationToken = default)
    {
        await using var cmd = conn.CreateCommand();
        cmd.Transaction = tx;
        cmd.CommandText = "SELECT CAST(value AS INTEGER) FROM meta WHERE key = 'local_seq';";
        object? scalar = await cmd.ExecuteScalarAsync(cancellationToken).ConfigureAwait(false);
        return scalar is null || scalar is DBNull ? 0L : Convert.ToInt64(scalar);
    }

    public async Task<long> GetCurrentLocalSeqAsync(CancellationToken cancellationToken = default)
    {
        return await ExecuteReadAsync(
            conn => GetCurrentLocalSeqInTxAsync(conn, null, cancellationToken),
            cancellationToken).ConfigureAwait(false);
    }

    // =========================================================================
    // Sync Peers Persistence (M2)
    // =========================================================================

    public async Task UpsertSyncPeerAsync(SyncPeerRecord peer, CancellationToken cancellationToken = default)
    {
        ArgumentNullException.ThrowIfNull(peer);
        ArgumentException.ThrowIfNullOrWhiteSpace(peer.DeviceId);

        await ExecuteWriteAsync(async (conn, tx) =>
        {
            await using var cmd = conn.CreateCommand();
            cmd.Transaction = tx;
            cmd.CommandText = """
                INSERT INTO sync_peers (
                    device_id, device_name, platform, shared_secret_b64,
                    paired_at_ms, last_sync_at_ms, last_client_seq, revoked
                ) VALUES (
                    $device_id, $device_name, $platform, $shared_secret_b64,
                    $paired_at_ms, $last_sync_at_ms, $last_client_seq, $revoked
                )
                ON CONFLICT(device_id) DO UPDATE SET
                    device_name = excluded.device_name,
                    platform = excluded.platform,
                    shared_secret_b64 = excluded.shared_secret_b64,
                    paired_at_ms = excluded.paired_at_ms,
                    last_sync_at_ms = excluded.last_sync_at_ms,
                    last_client_seq = excluded.last_client_seq,
                    revoked = excluded.revoked;
                """;
            cmd.Parameters.AddWithValue("$device_id", peer.DeviceId);
            cmd.Parameters.AddWithValue("$device_name", peer.DeviceName);
            cmd.Parameters.AddWithValue("$platform", peer.Platform);
            cmd.Parameters.AddWithValue("$shared_secret_b64", peer.SharedSecretB64);
            cmd.Parameters.AddWithValue("$paired_at_ms", peer.PairedAtMs);
            cmd.Parameters.AddWithValue("$last_sync_at_ms", (object?)peer.LastSyncAtMs ?? DBNull.Value);
            cmd.Parameters.AddWithValue("$last_client_seq", peer.LastClientSeq);
            cmd.Parameters.AddWithValue("$revoked", peer.Revoked ? 1 : 0);
            await cmd.ExecuteNonQueryAsync(cancellationToken).ConfigureAwait(false);
        }, cancellationToken).ConfigureAwait(false);
    }

    public async Task<SyncPeerRecord?> GetSyncPeerAsync(string deviceId, CancellationToken cancellationToken = default)
    {
        if (string.IsNullOrWhiteSpace(deviceId))
        {
            return null;
        }

        return await ExecuteReadAsync(async conn =>
        {
            await using var cmd = conn.CreateCommand();
            cmd.CommandText = """
                SELECT device_id, device_name, platform, shared_secret_b64,
                       paired_at_ms, last_sync_at_ms, last_client_seq, revoked
                FROM sync_peers
                WHERE device_id = $device_id
                LIMIT 1;
                """;
            cmd.Parameters.AddWithValue("$device_id", deviceId);
            await using var reader = await cmd.ExecuteReaderAsync(cancellationToken).ConfigureAwait(false);
            return await reader.ReadAsync(cancellationToken).ConfigureAwait(false)
                ? ReadSyncPeer(reader)
                : null;
        }, cancellationToken).ConfigureAwait(false);
    }

    public async Task<IReadOnlyList<SyncPeerRecord>> GetActiveSyncPeersAsync(CancellationToken cancellationToken = default)
    {
        return await ExecuteReadAsync(async conn =>
        {
            var list = new List<SyncPeerRecord>();
            await using var cmd = conn.CreateCommand();
            cmd.CommandText = """
                SELECT device_id, device_name, platform, shared_secret_b64,
                       paired_at_ms, last_sync_at_ms, last_client_seq, revoked
                FROM sync_peers
                WHERE revoked = 0
                ORDER BY paired_at_ms DESC;
                """;
            await using var reader = await cmd.ExecuteReaderAsync(cancellationToken).ConfigureAwait(false);
            while (await reader.ReadAsync(cancellationToken).ConfigureAwait(false))
            {
                list.Add(ReadSyncPeer(reader));
            }

            return (IReadOnlyList<SyncPeerRecord>)list;
        }, cancellationToken).ConfigureAwait(false);
    }

    public async Task RevokeSyncPeerAsync(string deviceId, CancellationToken cancellationToken = default)
    {
        ArgumentException.ThrowIfNullOrWhiteSpace(deviceId);
        await ExecuteWriteAsync(async (conn, tx) =>
        {
            await using var cmd = conn.CreateCommand();
            cmd.Transaction = tx;
            cmd.CommandText = "UPDATE sync_peers SET revoked = 1 WHERE device_id = $device_id;";
            cmd.Parameters.AddWithValue("$device_id", deviceId);
            await cmd.ExecuteNonQueryAsync(cancellationToken).ConfigureAwait(false);
        }, cancellationToken).ConfigureAwait(false);
    }

    public async Task DeleteSyncPeerAsync(string deviceId, CancellationToken cancellationToken = default)
    {
        ArgumentException.ThrowIfNullOrWhiteSpace(deviceId);
        await ExecuteWriteAsync(async (conn, tx) =>
        {
            await using var cmd = conn.CreateCommand();
            cmd.Transaction = tx;
            cmd.CommandText = "DELETE FROM sync_peers WHERE device_id = $device_id;";
            cmd.Parameters.AddWithValue("$device_id", deviceId);
            await cmd.ExecuteNonQueryAsync(cancellationToken).ConfigureAwait(false);
        }, cancellationToken).ConfigureAwait(false);
    }

    public async Task UpdateSyncPeerLastSyncAsync(
        string deviceId,
        long lastSyncAtMs,
        long? lastClientSeq = null,
        CancellationToken cancellationToken = default)
    {
        ArgumentException.ThrowIfNullOrWhiteSpace(deviceId);
        await ExecuteWriteAsync(async (conn, tx) =>
        {
            await using var cmd = conn.CreateCommand();
            cmd.Transaction = tx;
            if (lastClientSeq.HasValue)
            {
                cmd.CommandText = """
                    UPDATE sync_peers
                    SET last_sync_at_ms = $last_sync_at_ms,
                        last_client_seq = CASE WHEN $last_client_seq > last_client_seq THEN $last_client_seq ELSE last_client_seq END
                    WHERE device_id = $device_id;
                    """;
                cmd.Parameters.AddWithValue("$last_client_seq", lastClientSeq.Value);
            }
            else
            {
                cmd.CommandText = """
                    UPDATE sync_peers
                    SET last_sync_at_ms = $last_sync_at_ms
                    WHERE device_id = $device_id;
                    """;
            }

            cmd.Parameters.AddWithValue("$last_sync_at_ms", lastSyncAtMs);
            cmd.Parameters.AddWithValue("$device_id", deviceId);
            await cmd.ExecuteNonQueryAsync(cancellationToken).ConfigureAwait(false);
        }, cancellationToken).ConfigureAwait(false);
    }

    private static SyncPeerRecord ReadSyncPeer(SqliteDataReader reader) => new(
        DeviceId: reader.GetString(0),
        DeviceName: reader.GetString(1),
        Platform: reader.GetString(2),
        SharedSecretB64: reader.GetString(3),
        PairedAtMs: reader.GetInt64(4),
        LastSyncAtMs: reader.IsDBNull(5) ? null : reader.GetInt64(5),
        LastClientSeq: reader.GetInt64(6),
        Revoked: reader.GetInt64(7) != 0);

    public async Task<string?> GetMaxHlcAsync(CancellationToken cancellationToken = default)
    {
        return await ExecuteReadAsync(async conn =>
        {
            await using var cmd = conn.CreateCommand();
            cmd.CommandText = """
                SELECT MAX(hlc) FROM (
                    SELECT MAX(hlc) AS hlc FROM tasks
                    UNION ALL
                    SELECT MAX(hlc) AS hlc FROM occurrences
                    UNION ALL
                    SELECT MAX(hlc) AS hlc FROM tags
                    UNION ALL
                    SELECT MAX(hlc) AS hlc FROM task_tags
                );
                """;
            object? scalar = await cmd.ExecuteScalarAsync(cancellationToken).ConfigureAwait(false);
            return scalar is null || scalar is DBNull ? null : Convert.ToString(scalar);
        }, cancellationToken).ConfigureAwait(false);
    }

    public async Task<IReadOnlyList<string>> GetTableNamesAsync(CancellationToken cancellationToken = default)
    {
        return await ExecuteReadAsync(async conn =>
        {
            var tables = new List<string>();
            await using var cmd = conn.CreateCommand();
            cmd.CommandText = "SELECT name FROM sqlite_master WHERE type = 'table' AND name NOT LIKE 'sqlite_%' ORDER BY name;";
            await using var reader = await cmd.ExecuteReaderAsync(cancellationToken).ConfigureAwait(false);
            while (await reader.ReadAsync(cancellationToken).ConfigureAwait(false))
            {
                tables.Add(reader.GetString(0));
            }

            return (IReadOnlyList<string>)tables;
        }, cancellationToken).ConfigureAwait(false);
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
