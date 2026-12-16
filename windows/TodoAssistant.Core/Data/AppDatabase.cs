using System.Globalization;
using System.Text;
using Microsoft.Data.Sqlite;
using TodoAssistant.Core.Ai;
using TodoAssistant.Core.Models;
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

public sealed record PendingSpikeEvent(
    long CreatedAtMs,
    string Category,
    string Action,
    string Summary,
    string? ReminderId = null,
    string? Details = null);

public sealed record DatabaseMaintenanceResult(
    int PrunedEvents,
    bool RanIncrementalVacuum,
    long DatabaseSizeBytes);

/// <summary>
/// SQLite bootstrap, schema migration (E-03), DPAPI peer secret protection (S-29),
/// and WAL persistence engine (S-14/S-15/S-18).
/// </summary>
public sealed class AppDatabase
{
    public const int LatestSchemaVersion = 5;
    private const int MaxSpikeEventRows = 2000;
    private const long MaxSpikeEventAgeMs = 30L * 24 * 60 * 60 * 1000;
    private const long VacuumIntervalMs = 7L * 24 * 60 * 60 * 1000;

    private readonly SemaphoreSlim _writeGate = new(1, 1);
    private readonly ISecretProtector? _secretProtector;
    private string _connectionString;

    public string DatabasePath { get; }
    public string ConnectionString => _connectionString;
    public int CurrentSchemaVersion { get; private set; }
    public bool IsReadOnlyFallback { get; private set; }
    public string? MigrationErrorMessage { get; private set; }
    public string? LastPreMigrationBackupPath { get; private set; }

    public AppDatabase(string? databasePath = null, ISecretProtector? secretProtector = null)
    {
        DatabasePath = databasePath ?? AppPaths.GetDatabasePath();
        _secretProtector = secretProtector;
        _connectionString = BuildConnectionString(DatabasePath, readOnly: false);
    }

    private static string BuildConnectionString(string path, bool readOnly) =>
        new SqliteConnectionStringBuilder
        {
            DataSource = path,
            Mode = readOnly ? SqliteOpenMode.ReadOnly : SqliteOpenMode.ReadWriteCreate,
            // S-18: Private cache avoids shared-cache lock contention & stale PRAGMA state across pooled connections.
            Cache = SqliteCacheMode.Private,
            Pooling = true
        }.ToString();

    /// <summary>
    /// S-18: Unified connection opener applying identical connection-level PRAGMAs to every DB helper.
    /// </summary>
    private async Task<SqliteConnection> OpenConfiguredConnectionAsync(CancellationToken cancellationToken)
    {
        var conn = new SqliteConnection(_connectionString);
        try
        {
            await conn.OpenAsync(cancellationToken).ConfigureAwait(false);
            await using var pragmaCmd = conn.CreateCommand();
            pragmaCmd.CommandText = IsReadOnlyFallback
                ? "PRAGMA foreign_keys = ON; PRAGMA busy_timeout = 5000;"
                : "PRAGMA foreign_keys = ON; PRAGMA busy_timeout = 5000; PRAGMA synchronous = NORMAL;";
            await pragmaCmd.ExecuteNonQueryAsync(cancellationToken).ConfigureAwait(false);
            return conn;
        }
        catch
        {
            await conn.DisposeAsync().ConfigureAwait(false);
            throw;
        }
    }

    public async Task InitializeAsync(CancellationToken cancellationToken = default)
    {
        string? dir = Path.GetDirectoryName(DatabasePath);
        if (!string.IsNullOrEmpty(dir))
        {
            Directory.CreateDirectory(dir);
        }

        bool existedBeforeInit = File.Exists(DatabasePath) && new FileInfo(DatabasePath).Length > 0;

        await _writeGate.WaitAsync(cancellationToken).ConfigureAwait(false);
        try
        {
            await using SqliteConnection conn = await OpenConfiguredConnectionAsync(cancellationToken).ConfigureAwait(false);

            await using (var walCmd = conn.CreateCommand())
            {
                walCmd.CommandText = "PRAGMA journal_mode = WAL;";
                await walCmd.ExecuteNonQueryAsync(cancellationToken).ConfigureAwait(false);
            }

            // Bootstrap base v1 schema if new database (idempotent CREATE IF NOT EXISTS).
            await BootstrapBaseSchemaAsync(conn, cancellationToken).ConfigureAwait(false);

            int currentVersion = await ReadSchemaVersionAsync(conn, null, cancellationToken).ConfigureAwait(false);
            CurrentSchemaVersion = currentVersion;

            if (currentVersion < LatestSchemaVersion)
            {
                // E-03: Automatically back up existing DB before executing pending migrations.
                if (existedBeforeInit)
                {
                    await CreatePreMigrationBackupAsync(conn, currentVersion, cancellationToken).ConfigureAwait(false);
                }

                try
                {
                    await RunPendingMigrationsAsync(conn, currentVersion, cancellationToken).ConfigureAwait(false);
                    CurrentSchemaVersion = await ReadSchemaVersionAsync(conn, null, cancellationToken).ConfigureAwait(false);
                }
                catch (Exception ex)
                {
                    // E-03: On migration failure, never crash silently; switch to safe read-only fallback mode.
                    IsReadOnlyFallback = true;
                    MigrationErrorMessage = ex.Message;
                    _connectionString = BuildConnectionString(DatabasePath, readOnly: true);
                }
            }
        }
        finally
        {
            _writeGate.Release();
        }
    }

    private static async Task BootstrapBaseSchemaAsync(SqliteConnection conn, CancellationToken cancellationToken)
    {
        await using var cmd = conn.CreateCommand();
        cmd.CommandText = """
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

    private async Task CreatePreMigrationBackupAsync(
        SqliteConnection conn,
        int currentVersion,
        CancellationToken cancellationToken)
    {
        string? dataDir = Path.GetDirectoryName(DatabasePath);
        if (string.IsNullOrEmpty(dataDir))
        {
            return;
        }

        string backupsDir = AppPaths.GetBackupsDirectory(dataDir);
        Directory.CreateDirectory(backupsDir);

        string backupFile = Path.Combine(backupsDir, $"pre-migrate-v{currentVersion}.db");
        if (File.Exists(backupFile))
        {
            string stamp = DateTimeOffset.UtcNow.ToString("yyyyMMddHHmmss", CultureInfo.InvariantCulture);
            backupFile = Path.Combine(backupsDir, $"pre-migrate-v{currentVersion}-{stamp}.db");
        }

        string escapedPath = backupFile.Replace("'", "''", StringComparison.Ordinal);
        await using var cmd = conn.CreateCommand();
        cmd.CommandText = $"VACUUM INTO '{escapedPath}';";
        await cmd.ExecuteNonQueryAsync(cancellationToken).ConfigureAwait(false);
        LastPreMigrationBackupPath = backupFile;
    }

    private static async Task RunPendingMigrationsAsync(
        SqliteConnection conn,
        int currentVersion,
        CancellationToken cancellationToken)
    {
        // v2 (S-29): sync_peers.shared_secret_enc for DPAPI-protected shared secrets.
        if (currentVersion < 2)
        {
            await RunTransactionalMigrationAsync(conn, 2, async (c, tx, ct) =>
            {
                if (!await ColumnExistsAsync(c, tx, "sync_peers", "shared_secret_enc", ct).ConfigureAwait(false))
                {
                    await using var alter = c.CreateCommand();
                    alter.Transaction = tx;
                    alter.CommandText = "ALTER TABLE sync_peers ADD COLUMN shared_secret_enc TEXT NULL;";
                    await alter.ExecuteNonQueryAsync(ct).ConfigureAwait(false);
                }
            }, cancellationToken).ConfigureAwait(false);
            currentVersion = 2;
        }

        // v3 (S-14): Enable INCREMENTAL auto_vacuum (requires VACUUM outside transaction).
        if (currentVersion < 3)
        {
            await using (var vacCmd = conn.CreateCommand())
            {
                vacCmd.CommandText = "PRAGMA auto_vacuum = INCREMENTAL; VACUUM;";
                await vacCmd.ExecuteNonQueryAsync(cancellationToken).ConfigureAwait(false);
            }

            await RunTransactionalMigrationAsync(conn, 3, static (_, _, _) => Task.CompletedTask, cancellationToken)
                .ConfigureAwait(false);
            currentVersion = 3;
        }

        // v4 (F-23): Local table tracking ad-hoc quick timers (never pollutes templates or sync).
        if (currentVersion < 4)
        {
            await RunTransactionalMigrationAsync(conn, 4, async (c, tx, ct) =>
            {
                await using var cmd = c.CreateCommand();
                cmd.Transaction = tx;
                cmd.CommandText = """
                    CREATE TABLE IF NOT EXISTS adhoc_timer_tasks (
                        task_id TEXT PRIMARY KEY,
                        created_at_ms INTEGER NOT NULL
                    );
                    """;
                await cmd.ExecuteNonQueryAsync(ct).ConfigureAwait(false);
            }, cancellationToken).ConfigureAwait(false);
            currentVersion = 4;
        }

        // v5 (F-25): Local table for timer template emoji & sort order (aligned with Android Room v6).
        if (currentVersion < 5)
        {
            await RunTransactionalMigrationAsync(conn, 5, async (c, tx, ct) =>
            {
                await using var cmd = c.CreateCommand();
                cmd.Transaction = tx;
                cmd.CommandText = """
                    CREATE TABLE IF NOT EXISTS timer_template_meta (
                        task_id TEXT PRIMARY KEY,
                        emoji TEXT NULL,
                        sort_order INTEGER NOT NULL DEFAULT 0
                    );
                    """;
                await cmd.ExecuteNonQueryAsync(ct).ConfigureAwait(false);
            }, cancellationToken).ConfigureAwait(false);
        }
    }

    private static async Task RunTransactionalMigrationAsync(
        SqliteConnection conn,
        int targetVersion,
        Func<SqliteConnection, SqliteTransaction, CancellationToken, Task> upAction,
        CancellationToken cancellationToken)
    {
        await using var tx = (SqliteTransaction)await conn.BeginTransactionAsync(cancellationToken).ConfigureAwait(false);
        try
        {
            await upAction(conn, tx, cancellationToken).ConfigureAwait(false);

            await using var verCmd = conn.CreateCommand();
            verCmd.Transaction = tx;
            verCmd.CommandText = """
                INSERT INTO meta (key, value) VALUES ('schema_version', $ver)
                ON CONFLICT(key) DO UPDATE SET value = excluded.value;
                """;
            verCmd.Parameters.AddWithValue("$ver", targetVersion.ToString(CultureInfo.InvariantCulture));
            await verCmd.ExecuteNonQueryAsync(cancellationToken).ConfigureAwait(false);

            await tx.CommitAsync(cancellationToken).ConfigureAwait(false);
        }
        catch
        {
            try
            {
                await tx.RollbackAsync(CancellationToken.None).ConfigureAwait(false);
            }
            catch
            {
                // Ignore rollback failure.
            }

            throw;
        }
    }

    private static async Task<int> ReadSchemaVersionAsync(
        SqliteConnection conn,
        SqliteTransaction? tx,
        CancellationToken cancellationToken)
    {
        await using var cmd = conn.CreateCommand();
        cmd.Transaction = tx;
        cmd.CommandText = "SELECT value FROM meta WHERE key = 'schema_version' LIMIT 1;";
        object? scalar = await cmd.ExecuteScalarAsync(cancellationToken).ConfigureAwait(false);
        return int.TryParse(Convert.ToString(scalar), NumberStyles.Integer, CultureInfo.InvariantCulture, out int ver)
            ? ver
            : 1;
    }

    private static async Task<bool> ColumnExistsAsync(
        SqliteConnection conn,
        SqliteTransaction tx,
        string tableName,
        string columnName,
        CancellationToken cancellationToken)
    {
        await using var cmd = conn.CreateCommand();
        cmd.Transaction = tx;
        cmd.CommandText = $"PRAGMA table_info({tableName});";
        await using var reader = await cmd.ExecuteReaderAsync(cancellationToken).ConfigureAwait(false);
        while (await reader.ReadAsync(cancellationToken).ConfigureAwait(false))
        {
            if (string.Equals(reader.GetString(1), columnName, StringComparison.OrdinalIgnoreCase))
            {
                return true;
            }
        }

        return false;
    }

    public async Task<T> ExecuteWriteAsync<T>(
        Func<SqliteConnection, SqliteTransaction, Task<T>> action,
        CancellationToken cancellationToken = default)
    {
        ArgumentNullException.ThrowIfNull(action);
        if (IsReadOnlyFallback)
        {
            throw new InvalidOperationException(
                $"数据库处于只读保护模式（迁移失败：{MigrationErrorMessage}）。");
        }

        await _writeGate.WaitAsync(cancellationToken).ConfigureAwait(false);
        try
        {
            await using SqliteConnection conn = await OpenConfiguredConnectionAsync(cancellationToken).ConfigureAwait(false);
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

        await using SqliteConnection conn = await OpenConfiguredConnectionAsync(cancellationToken).ConfigureAwait(false);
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

    public async Task<int> GetSchemaVersionAsync(CancellationToken cancellationToken = default)
    {
        return await ExecuteReadAsync(
            conn => ReadSchemaVersionAsync(conn, null, cancellationToken),
            cancellationToken).ConfigureAwait(false);
    }

    // =========================================================================
    // S-14: Periodic Database Maintenance (Prune + WAL Checkpoint + Incremental Vacuum)
    // =========================================================================

    public async Task<DatabaseMaintenanceResult> MaintainDatabaseAsync(
        long? nowMs = null,
        bool forceIncrementalVacuum = false,
        CancellationToken cancellationToken = default)
    {
        if (IsReadOnlyFallback)
        {
            long roSize = File.Exists(DatabasePath) ? new FileInfo(DatabasePath).Length : 0;
            return new DatabaseMaintenanceResult(0, false, roSize);
        }

        long now = nowMs ?? DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
        long cutoffMs = now - MaxSpikeEventAgeMs;

        await _writeGate.WaitAsync(cancellationToken).ConfigureAwait(false);
        try
        {
            await using SqliteConnection conn = await OpenConfiguredConnectionAsync(cancellationToken).ConfigureAwait(false);

            int pruned;
            bool shouldVacuum;
            await using (var tx = (SqliteTransaction)await conn.BeginTransactionAsync(cancellationToken).ConfigureAwait(false))
            {
                await using (var pruneCmd = conn.CreateCommand())
                {
                    pruneCmd.Transaction = tx;
                    pruneCmd.CommandText = """
                        DELETE FROM spike_event_log
                        WHERE created_at_ms < $cutoffMs
                           OR id NOT IN (
                               SELECT id FROM spike_event_log ORDER BY id DESC LIMIT $maxRows
                           );
                        """;
                    pruneCmd.Parameters.AddWithValue("$cutoffMs", cutoffMs);
                    pruneCmd.Parameters.AddWithValue("$maxRows", MaxSpikeEventRows);
                    pruned = await pruneCmd.ExecuteNonQueryAsync(cancellationToken).ConfigureAwait(false);
                }

                long lastVacuumMs = 0;
                await using (var metaCmd = conn.CreateCommand())
                {
                    metaCmd.Transaction = tx;
                    metaCmd.CommandText = "SELECT value FROM meta WHERE key = 'last_vacuum_ms' LIMIT 1;";
                    object? scalar = await metaCmd.ExecuteScalarAsync(cancellationToken).ConfigureAwait(false);
                    if (scalar is not null && scalar is not DBNull)
                    {
                        long.TryParse(Convert.ToString(scalar), NumberStyles.Integer, CultureInfo.InvariantCulture, out lastVacuumMs);
                    }
                }

                shouldVacuum = forceIncrementalVacuum || lastVacuumMs <= 0 || (now - lastVacuumMs >= VacuumIntervalMs);
                if (shouldVacuum)
                {
                    await using var updCmd = conn.CreateCommand();
                    updCmd.Transaction = tx;
                    updCmd.CommandText = """
                        INSERT INTO meta (key, value) VALUES ('last_vacuum_ms', $now)
                        ON CONFLICT(key) DO UPDATE SET value = excluded.value;
                        """;
                    updCmd.Parameters.AddWithValue("$now", now.ToString(CultureInfo.InvariantCulture));
                    await updCmd.ExecuteNonQueryAsync(cancellationToken).ConfigureAwait(false);
                }

                await tx.CommitAsync(cancellationToken).ConfigureAwait(false);
            }

            if (shouldVacuum)
            {
                await using var incVacCmd = conn.CreateCommand();
                incVacCmd.CommandText = "PRAGMA incremental_vacuum;";
                await incVacCmd.ExecuteNonQueryAsync(cancellationToken).ConfigureAwait(false);
            }

            await using (var cpCmd = conn.CreateCommand())
            {
                cpCmd.CommandText = "PRAGMA wal_checkpoint(PASSIVE);";
                await cpCmd.ExecuteNonQueryAsync(cancellationToken).ConfigureAwait(false);
            }

            long dbSize = File.Exists(DatabasePath) ? new FileInfo(DatabasePath).Length : 0;
            return new DatabaseMaintenanceResult(pruned, shouldVacuum, dbSize);
        }
        finally
        {
            _writeGate.Release();
        }
    }

    // =========================================================================
    // Sync Peers Persistence (M2 + S-29 DPAPI Protection)
    // =========================================================================

    public async Task UpsertSyncPeerAsync(SyncPeerRecord peer, CancellationToken cancellationToken = default)
    {
        ArgumentNullException.ThrowIfNull(peer);
        ArgumentException.ThrowIfNullOrWhiteSpace(peer.DeviceId);

        (string storedPlain, string? storedEnc) = ProtectPeerSecret(peer.SharedSecretB64);

        await ExecuteWriteAsync(async (conn, tx) =>
        {
            await using var cmd = conn.CreateCommand();
            cmd.Transaction = tx;
            cmd.CommandText = """
                INSERT INTO sync_peers (
                    device_id, device_name, platform, shared_secret_b64, shared_secret_enc,
                    paired_at_ms, last_sync_at_ms, last_client_seq, revoked
                ) VALUES (
                    $device_id, $device_name, $platform, $shared_secret_b64, $shared_secret_enc,
                    $paired_at_ms, $last_sync_at_ms, $last_client_seq, $revoked
                )
                ON CONFLICT(device_id) DO UPDATE SET
                    device_name = excluded.device_name,
                    platform = excluded.platform,
                    shared_secret_b64 = excluded.shared_secret_b64,
                    shared_secret_enc = excluded.shared_secret_enc,
                    paired_at_ms = excluded.paired_at_ms,
                    last_sync_at_ms = excluded.last_sync_at_ms,
                    last_client_seq = excluded.last_client_seq,
                    revoked = excluded.revoked;
                """;
            cmd.Parameters.AddWithValue("$device_id", peer.DeviceId);
            cmd.Parameters.AddWithValue("$device_name", peer.DeviceName);
            cmd.Parameters.AddWithValue("$platform", peer.Platform);
            cmd.Parameters.AddWithValue("$shared_secret_b64", storedPlain);
            cmd.Parameters.AddWithValue("$shared_secret_enc", (object?)storedEnc ?? DBNull.Value);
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

        (SyncPeerRecord? peer, bool needsSecretMigration) = await ExecuteReadAsync(async conn =>
        {
            await using var cmd = conn.CreateCommand();
            cmd.CommandText = """
                SELECT device_id, device_name, platform, shared_secret_b64, shared_secret_enc,
                       paired_at_ms, last_sync_at_ms, last_client_seq, revoked
                FROM sync_peers
                WHERE device_id = $device_id
                LIMIT 1;
                """;
            cmd.Parameters.AddWithValue("$device_id", deviceId);
            await using var reader = await cmd.ExecuteReaderAsync(cancellationToken).ConfigureAwait(false);
            return await reader.ReadAsync(cancellationToken).ConfigureAwait(false)
                ? ReadSyncPeer(reader)
                : ((SyncPeerRecord?)null, false);
        }, cancellationToken).ConfigureAwait(false);

        if (peer is not null && needsSecretMigration && !IsReadOnlyFallback)
        {
            await MigrateLegacyPeerSecretAsync(peer, cancellationToken).ConfigureAwait(false);
        }

        return peer;
    }

    public async Task<IReadOnlyList<SyncPeerRecord>> GetActiveSyncPeersAsync(CancellationToken cancellationToken = default)
    {
        var toMigrate = new List<SyncPeerRecord>();
        IReadOnlyList<SyncPeerRecord> peers = await ExecuteReadAsync(async conn =>
        {
            var list = new List<SyncPeerRecord>();
            await using var cmd = conn.CreateCommand();
            cmd.CommandText = """
                SELECT device_id, device_name, platform, shared_secret_b64, shared_secret_enc,
                       paired_at_ms, last_sync_at_ms, last_client_seq, revoked
                FROM sync_peers
                WHERE revoked = 0
                ORDER BY paired_at_ms DESC;
                """;
            await using var reader = await cmd.ExecuteReaderAsync(cancellationToken).ConfigureAwait(false);
            while (await reader.ReadAsync(cancellationToken).ConfigureAwait(false))
            {
                (SyncPeerRecord record, bool needsMigration) = ReadSyncPeer(reader);
                list.Add(record);
                if (needsMigration)
                {
                    toMigrate.Add(record);
                }
            }

            return (IReadOnlyList<SyncPeerRecord>)list;
        }, cancellationToken).ConfigureAwait(false);

        if (!IsReadOnlyFallback)
        {
            foreach (SyncPeerRecord legacy in toMigrate)
            {
                await MigrateLegacyPeerSecretAsync(legacy, cancellationToken).ConfigureAwait(false);
            }
        }

        return peers;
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

    private (string StoredPlain, string? StoredEnc) ProtectPeerSecret(string secretB64)
    {
        if (_secretProtector is null || string.IsNullOrEmpty(secretB64))
        {
            return (secretB64, null);
        }

        byte[] plainBytes = Encoding.UTF8.GetBytes(secretB64);
        try
        {
            byte[] cipherBytes = _secretProtector.Protect(plainBytes);
            return (string.Empty, Convert.ToBase64String(cipherBytes));
        }
        finally
        {
            Array.Clear(plainBytes);
        }
    }

    private (string SecretB64, bool NeedsMigration) UnprotectPeerSecret(string plainCol, string? encCol)
    {
        if (!string.IsNullOrWhiteSpace(encCol) && _secretProtector is not null)
        {
            try
            {
                byte[] cipherBytes = Convert.FromBase64String(encCol);
                byte[] plainBytes = _secretProtector.Unprotect(cipherBytes);
                try
                {
                    return (Encoding.UTF8.GetString(plainBytes), false);
                }
                finally
                {
                    Array.Clear(plainBytes);
                }
            }
            catch
            {
                // Fall back to legacy column if DPAPI decrypt fails (e.g., profile move).
            }
        }

        bool needsMigration = _secretProtector is not null &&
                              string.IsNullOrWhiteSpace(encCol) &&
                              !string.IsNullOrWhiteSpace(plainCol);
        return (plainCol, needsMigration);
    }

    private async Task MigrateLegacyPeerSecretAsync(SyncPeerRecord peer, CancellationToken cancellationToken)
    {
        (string storedPlain, string? storedEnc) = ProtectPeerSecret(peer.SharedSecretB64);
        if (string.IsNullOrEmpty(storedEnc))
        {
            return;
        }

        await ExecuteWriteAsync(async (conn, tx) =>
        {
            await using var cmd = conn.CreateCommand();
            cmd.Transaction = tx;
            cmd.CommandText = """
                UPDATE sync_peers
                SET shared_secret_b64 = $plain,
                    shared_secret_enc = $enc
                WHERE device_id = $device_id;
                """;
            cmd.Parameters.AddWithValue("$plain", storedPlain);
            cmd.Parameters.AddWithValue("$enc", storedEnc);
            cmd.Parameters.AddWithValue("$device_id", peer.DeviceId);
            await cmd.ExecuteNonQueryAsync(cancellationToken).ConfigureAwait(false);
        }, cancellationToken).ConfigureAwait(false);
    }

    private (SyncPeerRecord Record, bool NeedsSecretMigration) ReadSyncPeer(SqliteDataReader reader)
    {
        string plainCol = reader.IsDBNull(3) ? string.Empty : reader.GetString(3);
        string? encCol = reader.IsDBNull(4) ? null : reader.GetString(4);
        (string resolvedSecret, bool needsMigration) = UnprotectPeerSecret(plainCol, encCol);

        var record = new SyncPeerRecord(
            DeviceId: reader.GetString(0),
            DeviceName: reader.GetString(1),
            Platform: reader.GetString(2),
            SharedSecretB64: resolvedSecret,
            PairedAtMs: reader.GetInt64(5),
            LastSyncAtMs: reader.IsDBNull(6) ? null : reader.GetInt64(6),
            LastClientSeq: reader.GetInt64(7),
            Revoked: reader.GetInt64(8) != 0);

        return (record, needsMigration);
    }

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
        return await ExecuteReadAsync(async conn =>
        {
            await using var cmd = conn.CreateCommand();
            cmd.CommandText = "PRAGMA journal_mode;";
            object? result = await cmd.ExecuteScalarAsync(cancellationToken).ConfigureAwait(false);
            return result?.ToString() ?? string.Empty;
        }, cancellationToken).ConfigureAwait(false);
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

        return await ExecuteWriteAsync(async (conn, tx) =>
        {
            await using var cmd = conn.CreateCommand();
            cmd.Transaction = tx;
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
        }, cancellationToken).ConfigureAwait(false);
    }

    /// <summary>
    /// S-15: Inserts a batch of buffered diagnostic/sync events in a single SQLite write transaction.
    /// </summary>
    public async Task<int> InsertSpikeEventsBatchAsync(
        IReadOnlyList<PendingSpikeEvent> events,
        CancellationToken cancellationToken = default)
    {
        ArgumentNullException.ThrowIfNull(events);
        if (events.Count == 0 || IsReadOnlyFallback)
        {
            return 0;
        }

        return await ExecuteWriteAsync(async (conn, tx) =>
        {
            await using var cmd = conn.CreateCommand();
            cmd.Transaction = tx;
            cmd.CommandText = """
                INSERT INTO spike_event_log (created_at_ms, category, action, reminder_id, summary, details)
                VALUES ($created_at_ms, $category, $action, $reminder_id, $summary, $details);
                """;
            SqliteParameter pTime = cmd.Parameters.Add("$created_at_ms", SqliteType.Integer);
            SqliteParameter pCat = cmd.Parameters.Add("$category", SqliteType.Text);
            SqliteParameter pAct = cmd.Parameters.Add("$action", SqliteType.Text);
            SqliteParameter pRem = cmd.Parameters.Add("$reminder_id", SqliteType.Text);
            SqliteParameter pSum = cmd.Parameters.Add("$summary", SqliteType.Text);
            SqliteParameter pDet = cmd.Parameters.Add("$details", SqliteType.Text);

            int count = 0;
            foreach (PendingSpikeEvent ev in events)
            {
                pTime.Value = ev.CreatedAtMs;
                pCat.Value = ev.Category;
                pAct.Value = ev.Action;
                pRem.Value = (object?)ev.ReminderId ?? DBNull.Value;
                pSum.Value = ev.Summary;
                pDet.Value = (object?)ev.Details ?? DBNull.Value;
                await cmd.ExecuteNonQueryAsync(cancellationToken).ConfigureAwait(false);
                count++;
            }

            return count;
        }, cancellationToken).ConfigureAwait(false);
    }

    public async Task<IReadOnlyList<SpikeEventRecord>> GetRecentSpikeEventsAsync(
        int limit = 200,
        CancellationToken cancellationToken = default)
    {
        return await ExecuteReadAsync(async conn =>
        {
            var results = new List<SpikeEventRecord>();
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

            return (IReadOnlyList<SpikeEventRecord>)results;
        }, cancellationToken).ConfigureAwait(false);
    }

    public async Task ClearSpikeEventsAsync(CancellationToken cancellationToken = default)
    {
        await ExecuteWriteAsync(async (conn, tx) =>
        {
            await using var cmd = conn.CreateCommand();
            cmd.Transaction = tx;
            cmd.CommandText = "DELETE FROM spike_event_log;";
            await cmd.ExecuteNonQueryAsync(cancellationToken).ConfigureAwait(false);
        }, cancellationToken).ConfigureAwait(false);
    }

    // =========================================================================
    // F-14: Daily Automatic SQLite Snapshots (VACUUM INTO, 7-day retention) & Restore
    // =========================================================================

    public async Task<string?> CreateDailySnapshotAsync(
        DateOnly localDate,
        int maxRetention = 7,
        CancellationToken cancellationToken = default)
    {
        if (IsReadOnlyFallback)
        {
            return null;
        }

        string? dataDir = Path.GetDirectoryName(DatabasePath);
        if (string.IsNullOrEmpty(dataDir))
        {
            return null;
        }

        string backupsDir = AppPaths.GetBackupsDirectory(dataDir);
        Directory.CreateDirectory(backupsDir);

        string fileName = $"todoassistant-{localDate.ToString("yyyyMMdd", CultureInfo.InvariantCulture)}.db";
        string targetPath = Path.Combine(backupsDir, fileName);
        string tempPath = Path.Combine(backupsDir, $".{fileName}.{Guid.NewGuid():N}.tmp");

        await _writeGate.WaitAsync(cancellationToken).ConfigureAwait(false);
        try
        {
            await using SqliteConnection conn = await OpenConfiguredConnectionAsync(cancellationToken).ConfigureAwait(false);
            string escapedTemp = tempPath.Replace("'", "''", StringComparison.Ordinal);
            await using var cmd = conn.CreateCommand();
            cmd.CommandText = $"VACUUM INTO '{escapedTemp}';";
            await cmd.ExecuteNonQueryAsync(cancellationToken).ConfigureAwait(false);
        }
        finally
        {
            _writeGate.Release();
        }

        File.Move(tempPath, targetPath, overwrite: true);
        PruneDailySnapshots(backupsDir, Math.Max(1, maxRetention));
        return targetPath;
    }

    public IReadOnlyList<DatabaseSnapshotInfo> ListDatabaseSnapshots()
    {
        string? dataDir = Path.GetDirectoryName(DatabasePath);
        if (string.IsNullOrEmpty(dataDir))
        {
            return [];
        }

        string backupsDir = AppPaths.GetBackupsDirectory(dataDir);
        if (!Directory.Exists(backupsDir))
        {
            return [];
        }

        var files = new DirectoryInfo(backupsDir)
            .GetFiles("*.db", SearchOption.TopDirectoryOnly)
            .Where(f => !f.Name.StartsWith(".", StringComparison.Ordinal))
            .OrderByDescending(f => f.LastWriteTimeUtc)
            .Select(f => new DatabaseSnapshotInfo(
                FilePath: f.FullName,
                FileName: f.Name,
                CreatedUtc: new DateTimeOffset(f.LastWriteTimeUtc, TimeSpan.Zero),
                SizeBytes: f.Length))
            .ToList();

        return files;
    }

    public async Task<string> RestoreFromSnapshotAsync(
        string snapshotPath,
        CancellationToken cancellationToken = default)
    {
        ArgumentException.ThrowIfNullOrWhiteSpace(snapshotPath);
        if (!File.Exists(snapshotPath))
        {
            throw new FileNotFoundException("找不到所选的数据库快照文件。", snapshotPath);
        }

        // Verify SQLite magic header before touching live DB.
        byte[] header = new byte[16];
        await using (var fs = File.OpenRead(snapshotPath))
        {
            int read = await fs.ReadAsync(header.AsMemory(0, 16), cancellationToken).ConfigureAwait(false);
            if (read < 16 || !Encoding.ASCII.GetString(header, 0, 15).Equals("SQLite format 3", StringComparison.Ordinal))
            {
                throw new InvalidDataException("所选文件不是有效的 SQLite 数据库快照。");
            }
        }

        await _writeGate.WaitAsync(cancellationToken).ConfigureAwait(false);
        try
        {
            // P1-17: Flush WAL into main DB file before moving it to .pre-restore so recent commits are preserved.
            if (File.Exists(DatabasePath))
            {
                try
                {
                    await using SqliteConnection flushConn = await OpenConfiguredConnectionAsync(cancellationToken).ConfigureAwait(false);
                    await using var ckptCmd = flushConn.CreateCommand();
                    ckptCmd.CommandText = "PRAGMA wal_checkpoint(TRUNCATE);";
                    await ckptCmd.ExecuteNonQueryAsync(cancellationToken).ConfigureAwait(false);
                }
                catch
                {
                    // Best-effort checkpoint; continue restore even if live DB is degraded.
                }
            }

            SqliteConnection.ClearAllPools();

            string stamp = DateTimeOffset.UtcNow.ToString("yyyyMMddHHmmss", CultureInfo.InvariantCulture);
            string preRestorePath = $"{DatabasePath}.pre-restore-{stamp}";

            bool movedLive = false;
            if (File.Exists(DatabasePath))
            {
                File.Move(DatabasePath, preRestorePath, overwrite: true);
                movedLive = true;
            }

            TryDeleteFile(DatabasePath + "-wal");
            TryDeleteFile(DatabasePath + "-shm");

            try
            {
                File.Copy(snapshotPath, DatabasePath, overwrite: true);
            }
            catch
            {
                if (movedLive && File.Exists(preRestorePath) && !File.Exists(DatabasePath))
                {
                    try { File.Move(preRestorePath, DatabasePath, overwrite: true); } catch { }
                }

                throw;
            }

            return preRestorePath;
        }
        finally
        {
            _writeGate.Release();
        }
    }

    private static void PruneDailySnapshots(string backupsDir, int maxRetention)
    {
        try
        {
            var daily = new DirectoryInfo(backupsDir)
                .GetFiles("todoassistant-*.db", SearchOption.TopDirectoryOnly)
                .Where(f => f.Name.Length == "todoassistant-YYYYMMDD.db".Length)
                .OrderByDescending(f => f.Name, StringComparer.Ordinal)
                .Skip(maxRetention)
                .ToList();

            foreach (FileInfo old in daily)
            {
                TryDeleteFile(old.FullName);
            }
        }
        catch
        {
            // Best-effort snapshot pruning.
        }
    }

    private static void TryDeleteFile(string path)
    {
        try
        {
            if (File.Exists(path))
            {
                File.Delete(path);
            }
        }
        catch
        {
            // Ignore locked temp/WAL cleanup failure.
        }
    }
}
