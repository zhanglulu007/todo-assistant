using System.Net;
using System.Text;
using System.Text.Json;
using Microsoft.Data.Sqlite;
using TodoAssistant.Core.Ai;
using TodoAssistant.Core.Clock;
using TodoAssistant.Core.Data;
using TodoAssistant.Core.Identity;
using TodoAssistant.Core.Models;
using TodoAssistant.Core.Recurrence;
using TodoAssistant.Core.Settings;
using TodoAssistant.Core.Sync;
using Xunit;

namespace TodoAssistant.Tests;

public sealed class M2CoreRegressionTests : IDisposable
{
    private readonly string _tempDir;

    public M2CoreRegressionTests()
    {
        _tempDir = Path.Combine(Path.GetTempPath(), $"todoassistant-m2-tests-{Guid.NewGuid():N}");
        Directory.CreateDirectory(_tempDir);
    }

    public void Dispose()
    {
        SqliteConnection.ClearAllPools();
        try
        {
            if (Directory.Exists(_tempDir))
            {
                Directory.Delete(_tempDir, recursive: true);
            }
        }
        catch
        {
            // Best-effort temp cleanup.
        }
    }

    private sealed class ReversibleXorProtector : ISecretProtector
    {
        public byte[] Protect(byte[] plaintext) => plaintext.Select(b => (byte)(b ^ 0x5A)).ToArray();
        public byte[] Unprotect(byte[] ciphertext) => ciphertext.Select(b => (byte)(b ^ 0x5A)).ToArray();
    }

    private sealed class CapturingHttpMessageHandler(Func<HttpRequestMessage, HttpResponseMessage> responder) : HttpMessageHandler
    {
        public HttpRequestMessage? LastRequest { get; private set; }
        protected override Task<HttpResponseMessage> SendAsync(HttpRequestMessage request, CancellationToken cancellationToken)
        {
            LastRequest = request;
            return Task.FromResult(responder(request));
        }
    }

    [Fact]
    public async Task E03_MigrateV1BaselineToV5_PreservesDigestCreatesBackupAndNewTables()
    {
        // Locate authentic v1 fixture generated in M0.
        string fixturePath = Path.GetFullPath(Path.Combine(AppContext.BaseDirectory, "..", "..", "..", "Fixtures", "v1_baseline.db"));
        Assert.True(File.Exists(fixturePath), $"Missing v1_baseline.db at {fixturePath}");

        string workDir = Path.Combine(_tempDir, "migrate-v1");
        Directory.CreateDirectory(workDir);
        string dbPath = Path.Combine(workDir, "todoassistant.db");
        File.Copy(fixturePath, dbPath);

        // P2-20: Compute pre-migration canonical sync digest directly from the UN-MIGRATED v1 SQLite file (read-only).
        string preDigest;
        {
            var roConnStr = new SqliteConnectionStringBuilder { DataSource = dbPath, Mode = SqliteOpenMode.ReadOnly }.ToString();
            await using var conn = new SqliteConnection(roConnStr);
            await conn.OpenAsync();
            await using var verCmd = conn.CreateCommand();
            verCmd.CommandText = "SELECT value FROM meta WHERE key = 'schema_version';";
            Assert.Equal("1", Convert.ToString(await verCmd.ExecuteScalarAsync()));

            preDigest = await ComputeRawCanonicalDigestAsync(conn);
        }

        // Open v1 via AppDatabase -> should backup, migrate v1 -> v5 cleanly.
        var protector = new ReversibleXorProtector();
        var db = new AppDatabase(dbPath, protector);
        await db.InitializeAsync();

        Assert.False(db.IsReadOnlyFallback);
        Assert.Equal(AppDatabase.LatestSchemaVersion, db.CurrentSchemaVersion);
        Assert.Equal(5, await db.GetSchemaVersionAsync());
        Assert.NotNull(db.LastPreMigrationBackupPath);
        Assert.True(File.Exists(db.LastPreMigrationBackupPath!));

        IReadOnlyList<string> tables = await db.GetTableNamesAsync();
        Assert.Contains("adhoc_timer_tasks", tables);
        Assert.Contains("timer_template_meta", tables);

        // Verify PRAGMA auto_vacuum = INCREMENTAL (2).
        long autoVacuum = await db.ExecuteReadAsync(async conn =>
        {
            await using var cmd = conn.CreateCommand();
            cmd.CommandText = "PRAGMA auto_vacuum;";
            return Convert.ToInt64(await cmd.ExecuteScalarAsync());
        });
        Assert.Equal(2L, autoVacuum);

        // Compare migrated sync digest against original UN-MIGRATED v1 digest AND verify backup copy stayed untouched at v1.
        var repoMigrated = new TodoRepository(db, new HlcClock(UuidV7Generator.Shared.NextString()));
        var (_, migratedDigest, _) = await repoMigrated.ExportChangesSinceAsync(0, full: true);

        string backupDigest;
        {
            var backupConnStr = new SqliteConnectionStringBuilder
            {
                DataSource = db.LastPreMigrationBackupPath!,
                Mode = SqliteOpenMode.ReadOnly
            }.ToString();
            await using var backupConn = new SqliteConnection(backupConnStr);
            await backupConn.OpenAsync();
            await using var verCmd = backupConn.CreateCommand();
            verCmd.CommandText = "SELECT value FROM meta WHERE key = 'schema_version';";
            Assert.Equal("1", Convert.ToString(await verCmd.ExecuteScalarAsync()));
            backupDigest = await ComputeRawCanonicalDigestAsync(backupConn);
        }

        Assert.Equal(preDigest, migratedDigest);
        Assert.Equal(preDigest, backupDigest);
        Assert.Equal(64, migratedDigest.Length);
    }

    private static async Task<string> ComputeRawCanonicalDigestAsync(SqliteConnection conn)
    {
        var tasks = new List<DigestTaskEntry>();
        await using (var cmd = conn.CreateCommand())
        {
            cmd.CommandText = "SELECT id, hlc, deleted FROM tasks;";
            await using var r = await cmd.ExecuteReaderAsync();
            while (await r.ReadAsync())
                tasks.Add(new DigestTaskEntry(r.GetString(0), r.GetString(1), r.GetInt64(2) != 0));
        }

        var occurrences = new List<DigestOccurrenceEntry>();
        await using (var cmd = conn.CreateCommand())
        {
            cmd.CommandText = "SELECT id, hlc, deleted FROM occurrences;";
            await using var r = await cmd.ExecuteReaderAsync();
            while (await r.ReadAsync())
                occurrences.Add(new DigestOccurrenceEntry(r.GetString(0), r.GetString(1), r.GetInt64(2) != 0));
        }

        var tags = new List<DigestTagEntry>();
        await using (var cmd = conn.CreateCommand())
        {
            cmd.CommandText = "SELECT id, hlc, deleted FROM tags;";
            await using var r = await cmd.ExecuteReaderAsync();
            while (await r.ReadAsync())
                tags.Add(new DigestTagEntry(r.GetString(0), r.GetString(1), r.GetInt64(2) != 0));
        }

        var taskTags = new List<DigestTaskTagEntry>();
        await using (var cmd = conn.CreateCommand())
        {
            cmd.CommandText = "SELECT task_id, tag_id, hlc, deleted FROM task_tags;";
            await using var r = await cmd.ExecuteReaderAsync();
            while (await r.ReadAsync())
                taskTags.Add(new DigestTaskTagEntry(r.GetString(0), r.GetString(1), r.GetString(2), r.GetInt64(3) != 0));
        }

        var actionLogs = new List<DigestActionLogEntry>();
        await using (var cmd = conn.CreateCommand())
        {
            cmd.CommandText = "SELECT id FROM action_logs;";
            await using var r = await cmd.ExecuteReaderAsync();
            while (await r.ReadAsync())
                actionLogs.Add(new DigestActionLogEntry(r.GetString(0)));
        }

        return SyncMergeEngine.ComputeCanonicalDigest(tasks, occurrences, tags, taskTags, actionLogs);
    }

    [Fact]
    public async Task S29_SyncPeerSecret_EncryptedOnWriteAndMigratedFromLegacyPlaintextOnRead()
    {
        string dbPath = Path.Combine(_tempDir, "s29.db");
        var protector = new ReversibleXorProtector();
        var db = new AppDatabase(dbPath, protector);
        await db.InitializeAsync();

        string secretB64 = Convert.ToBase64String(new byte[32] { 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16, 17, 18, 19, 20, 21, 22, 23, 24, 25, 26, 27, 28, 29, 30, 31, 32 });
        var peer = new SyncPeerRecord(
            DeviceId: "peer-new",
            DeviceName: "Pixel 9",
            Platform: "android",
            SharedSecretB64: secretB64,
            PairedAtMs: 1_760_000_000_000L,
            LastSyncAtMs: null,
            LastClientSeq: 0,
            Revoked: false);

        await db.UpsertSyncPeerAsync(peer);

        // Raw DB row MUST have empty plaintext column and non-empty encrypted column!
        (string rawPlain, string? rawEnc) = await db.ExecuteReadAsync(async conn =>
        {
            await using var cmd = conn.CreateCommand();
            cmd.CommandText = "SELECT shared_secret_b64, shared_secret_enc FROM sync_peers WHERE device_id = 'peer-new';";
            await using var reader = await cmd.ExecuteReaderAsync();
            Assert.True(await reader.ReadAsync());
            return (reader.GetString(0), reader.IsDBNull(1) ? null : reader.GetString(1));
        });
        Assert.Equal(string.Empty, rawPlain);
        Assert.False(string.IsNullOrWhiteSpace(rawEnc));

        SyncPeerRecord? loaded = await db.GetSyncPeerAsync("peer-new");
        Assert.NotNull(loaded);
        Assert.Equal(secretB64, loaded!.SharedSecretB64);

        // Insert a legacy plaintext peer directly -> reading it auto-migrates to encrypted column & clears plaintext.
        await db.ExecuteWriteAsync(async (conn, tx) =>
        {
            await using var cmd = conn.CreateCommand();
            cmd.Transaction = tx;
            cmd.CommandText = """
                INSERT INTO sync_peers (device_id, device_name, platform, shared_secret_b64, shared_secret_enc, paired_at_ms, last_client_seq, revoked)
                VALUES ('peer-legacy', 'Old Phone', 'android', $plain, NULL, 1760000000000, 0, 0);
                """;
            cmd.Parameters.AddWithValue("$plain", secretB64);
            await cmd.ExecuteNonQueryAsync();
        });

        SyncPeerRecord? migratedPeer = await db.GetSyncPeerAsync("peer-legacy");
        Assert.NotNull(migratedPeer);
        Assert.Equal(secretB64, migratedPeer!.SharedSecretB64);

        (string afterPlain, string? afterEnc) = await db.ExecuteReadAsync(async conn =>
        {
            await using var cmd = conn.CreateCommand();
            cmd.CommandText = "SELECT shared_secret_b64, shared_secret_enc FROM sync_peers WHERE device_id = 'peer-legacy';";
            await using var reader = await cmd.ExecuteReaderAsync();
            Assert.True(await reader.ReadAsync());
            return (reader.GetString(0), reader.IsDBNull(1) ? null : reader.GetString(1));
        });
        Assert.Equal(string.Empty, afterPlain);
        Assert.False(string.IsNullOrWhiteSpace(afterEnc));
    }

    [Fact]
    public async Task S14_S15_BatchInsertAndMaintenance_PrunesEventsOver2000AndOlderThan30Days()
    {
        string dbPath = Path.Combine(_tempDir, "s14.db");
        var db = new AppDatabase(dbPath);
        await db.InitializeAsync();

        long nowMs = 1_770_000_000_000L;
        long oldMs = nowMs - 40L * 24 * 60 * 60 * 1000;

        var batch = new List<PendingSpikeEvent>(2105);
        for (int i = 0; i < 5; i++)
        {
            batch.Add(new PendingSpikeEvent(oldMs + i, "sync", "old", $"Old #{i}"));
        }

        for (int i = 0; i < 2100; i++)
        {
            batch.Add(new PendingSpikeEvent(nowMs - (2100 - i) * 1000L, "sync", "pull", $"Recent #{i}"));
        }

        int inserted = await db.InsertSpikeEventsBatchAsync(batch);
        Assert.Equal(2105, inserted);

        DatabaseMaintenanceResult maint = await db.MaintainDatabaseAsync(nowMs, forceIncrementalVacuum: true);
        Assert.True(maint.PrunedEvents >= 105);
        Assert.True(maint.RanIncrementalVacuum);

        IReadOnlyList<SpikeEventRecord> remaining = await db.GetRecentSpikeEventsAsync(5000);
        Assert.Equal(2000, remaining.Count);
        Assert.All(remaining, ev => Assert.True(ev.CreatedAtMs >= nowMs - 30L * 24 * 60 * 60 * 1000));
    }

    [Fact]
    public void S19_SettingsStore_CorruptJsonBacksUpFileAndPreservesDeviceId()
    {
        string dir = Path.Combine(_tempDir, "s19");
        Directory.CreateDirectory(dir);
        string expectedId = UuidV7Generator.Shared.NextString();
        string settingsPath = AppPaths.GetSettingsPath(dir);

        // Truncated corrupt JSON still containing deviceId
        File.WriteAllText(settingsPath, $"{{\n  \"deviceId\": \"{expectedId}\",\n  \"syncPort\": ");

        var store = new SettingsStore(dir);
        AppSettings recovered = store.LoadOrCreate();

        Assert.Equal(expectedId, recovered.DeviceId);
        Assert.NotNull(store.LastCorruptBackupPath);
        Assert.True(File.Exists(store.LastCorruptBackupPath!));
    }

    [Fact]
    public async Task S20_S26_OrphanFkReturns400WithoutPollutingHlc_AndWsReplayReturns401()
    {
        string dbPath = Path.Combine(_tempDir, "s20-s26.db");
        var db = new AppDatabase(dbPath);
        await db.InitializeAsync();

        string serverDevId = UuidV7Generator.Shared.NextString();
        var hlc = new HlcClock(serverDevId);
        hlc.SeedFromExisting("001760000000000-0000-00000000-0000-0000-0000-000000000000");
        var repo = new TodoRepository(db, hlc);
        var pairing = new PairingSessionManager();

        long nowMs = 1_760_000_010_000L;
        var processor = new SyncProtocolProcessor(db, repo, pairing, serverDevId, "WinPC");

        byte[] secret = new byte[32];
        for (int i = 0; i < 32; i++) secret[i] = (byte)(i + 11);
        string peerId = UuidV7Generator.Shared.NextString();
        await db.UpsertSyncPeerAsync(new SyncPeerRecord(
            peerId, "Android", "android", Convert.ToBase64String(secret), nowMs, null, 0, false));

        (byte[] hmacKey, byte[] encKey) = SyncCrypto.DeriveKeys(secret);

        // S-20: Push an occurrence referencing a NON-EXISTENT task with a far-future HLC.
        string farFutureHlc = $"009999999999999-0005-{peerId}";
        var pushReq = new SyncPushRequest
        {
            ClientSeq = 1,
            Changes = new SyncChangeset
            {
                Occurrences =
                [
                    new SyncOccurrenceDto
                    {
                        Id = "missing-task@1760000010000",
                        TaskId = "missing-task",
                        ScheduledAtMs = nowMs,
                        State = "pending",
                        UpdatedAtMs = nowMs,
                        Hlc = farFutureHlc
                    }
                ]
            }
        };

        long reqTs = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
        byte[] plainBytes = JsonSerializer.SerializeToUtf8Bytes(pushReq, SyncJsonContext.Default.SyncPushRequest);
        EncryptedEnvelope env = SyncCrypto.EncryptEnvelope(encKey, peerId, reqTs, plainBytes);
        byte[] rawBody = JsonSerializer.SerializeToUtf8Bytes(env, SyncJsonContext.Default.EncryptedEnvelope);
        string sig = SyncCrypto.Sign(hmacKey, "POST", "/api/v1/sync/push", peerId, reqTs, rawBody);

        SyncHttpResponse pushResp = await processor.HandlePushAsync(new SyncHttpRequest(
            "POST", "/api/v1/sync/push", peerId, reqTs.ToString(), sig, rawBody));

        Assert.Equal(400, pushResp.StatusCode);
        string bodyText = Encoding.UTF8.GetString(pushResp.Body);
        Assert.Contains("orphan_reference", bodyText);

        // Verify local HLC was NOT polluted to 009999999999999!
        string nextLocalHlc = hlc.Tick(nowMs);
        Assert.DoesNotContain("009999999999999", nextLocalHlc);

        // S-26: First WS upgrade succeeds; exact replay is rejected with 401 replay_detected.
        string wsSig = SyncCrypto.Sign(hmacKey, "GET", "/api/v1/ws", peerId, reqTs, ReadOnlySpan<byte>.Empty);
        WsAuthResult first = await processor.VerifyWebSocketUpgradeAsync("/api/v1/ws", peerId, reqTs.ToString(), wsSig);
        Assert.True(first.IsAuthenticated);

        WsAuthResult replay = await processor.VerifyWebSocketUpgradeAsync("/api/v1/ws", peerId, reqTs.ToString(), wsSig);
        Assert.False(replay.IsAuthenticated);
        Assert.Equal(401, replay.FailureStatusCode);
        Assert.Contains("replay_detected", Encoding.UTF8.GetString(replay.FailureBody!));
    }

    [Fact]
    public async Task S21_S22_N20_F23_LikeEscape_ArchivedTimerGuard_ReopenNag_AndAdhocLifecycle()
    {
        string dbPath = Path.Combine(_tempDir, "s21-f23.db");
        var db = new AppDatabase(dbPath);
        await db.InitializeAsync();
        var repo = new TodoRepository(db, new HlcClock(UuidV7Generator.Shared.NextString()));
        long nowMs = 1_765_000_000_000L;

        // S-21: Search LIKE escapes '%' and '_'
        await repo.CreateTaskAsync(new TaskItem { Title = "完成 100%_测试 任务", TriggerType = TriggerType.Inbox }, nowMs: nowMs);
        await repo.CreateTaskAsync(new TaskItem { Title = "完成 1000X测试 任务", TriggerType = TriggerType.Inbox }, nowMs: nowMs);
        IReadOnlyList<TaskWithTags> escapedMatches = await repo.GetTasksAsync(searchQuery: "100%_");
        Assert.Single(escapedMatches);
        Assert.Equal("完成 100%_测试 任务", escapedMatches[0].Task.Title);

        // S-22: Archived timer template cannot be started
        TaskItem timerTpl = await repo.CreateTaskAsync(new TaskItem
        {
            Title = "炖汤",
            TriggerType = TriggerType.Timer,
            TimerMinutes = 30,
            AckMode = AckMode.Confirm
        }, nowMs: nowMs);
        await repo.SetTaskArchivedAsync(timerTpl.Id, true, nowMs: nowMs + 1000);
        await Assert.ThrowsAsync<InvalidOperationException>(() => repo.StartTimerAsync(timerTpl.Id, nowMs: nowMs + 2000));

        // N-20: Reopening an overdue confirm occurrence schedules NextFireAtMs = now + interval
        TaskItem confirmTask = await repo.CreateTaskAsync(new TaskItem
        {
            Title = "交报销单",
            TriggerType = TriggerType.Once,
            DueAtMs = nowMs - 30 * 60_000L,
            AckMode = AckMode.Confirm,
            NagPolicyJson = new NagPolicy(15, 6, 120).ToJson()
        }, nowMs: nowMs - 60 * 60_000L);
        IReadOnlyList<Occurrence> occs = await repo.GetOccurrencesForTaskAsync(confirmTask.Id);
        await repo.MarkDoneAsync(occs[0].Id, nowMs: nowMs - 60_000L);
        Occurrence reopened = await repo.ReopenOccurrenceAsync(occs[0].Id, nowMs: nowMs);
        Assert.Equal(OccurrenceState.Pending, reopened.State);
        Assert.Equal(nowMs + 15 * 60_000L, reopened.NextFireAtMs);

        // F-23 / N-28: Ad-hoc timer excluded from templates & All Tasks, auto soft-deleted on done, revived on reopen
        var (adhocTask, adhocOcc) = await repo.StartAdhocTimerAsync(10, title: "临时煮面", ackMode: AckMode.Confirm, nowMs: nowMs);
        IReadOnlyList<TaskWithTags> templates = await repo.GetTimerTemplatesAsync();
        Assert.DoesNotContain(templates, t => t.Task.Id == adhocTask.Id);
        IReadOnlyList<TaskWithTags> allTasks = await repo.GetTasksAsync(includeArchived: true);
        Assert.DoesNotContain(allTasks, t => t.Task.Id == adhocTask.Id);
        IReadOnlyList<OccurrenceWithTask> activeTimers = await repo.GetActiveTimersAsync();
        Assert.Contains(activeTimers, t => t.Occurrence.Id == adhocOcc.Id);

        await repo.MarkDoneAsync(adhocOcc.Id, nowMs: nowMs + 5000);
        TaskItem? afterDone = await repo.GetTaskByIdAsync(adhocTask.Id, includeDeleted: true);
        Assert.NotNull(afterDone);
        Assert.True(afterDone!.Deleted);

        // Reopen revives the adhoc task
        await repo.ReopenOccurrenceAsync(adhocOcc.Id, nowMs: nowMs + 6000);
        TaskItem? afterReopen = await repo.GetTaskByIdAsync(adhocTask.Id, includeDeleted: true);
        Assert.False(afterReopen!.Deleted);

        // Legacy quick timer cleanup only selects exact legacy quick-timer titles
        TaskItem legacy = await repo.CreateTaskAsync(new TaskItem
        {
            Title = "15分钟快速倒计时",
            TriggerType = TriggerType.Timer,
            TimerMinutes = 15,
            AckMode = AckMode.Confirm
        }, nowMs: nowMs);
        TaskItem userCustom = await repo.CreateTaskAsync(new TaskItem
        {
            Title = "我的自定义15分钟计时",
            TriggerType = TriggerType.Timer,
            TimerMinutes = 15,
            AckMode = AckMode.Confirm
        }, nowMs: nowMs);
        IReadOnlyList<TaskItem> legacyMatches = await repo.GetLegacyQuickTimerTemplatesAsync();
        Assert.Single(legacyMatches);
        Assert.Equal(legacy.Id, legacyMatches[0].Id);
        int cleaned = await repo.CleanupLegacyQuickTimerTemplatesAsync([legacy.Id], nowMs: nowMs + 7000);
        Assert.Equal(1, cleaned);
        Assert.True((await repo.GetTaskByIdAsync(legacy.Id, includeDeleted: true))!.Deleted);
        Assert.False((await repo.GetTaskByIdAsync(userCustom.Id, includeDeleted: true))!.Deleted);
    }

    [Fact]
    public async Task S27_S28_AsrClient_IsolatesDeepSeekUrlAndOpenAiApiKey()
    {
        var handler = new CapturingHttpMessageHandler(_ =>
            new HttpResponseMessage(HttpStatusCode.OK)
            {
                Content = new StringContent("{\"text\":\"测试转写\"}", Encoding.UTF8, "application/json")
            });
        using var http = new HttpClient(handler);
        var client = new AsrClient(http);

        // S-27: DeepSeek ASR MUST ignore stale AsrBaseUrl and use LlmBaseUrl.
        var dsConfig = new AiRuntimeConfig(
            LlmBaseUrl: "https://api.deepseek.com",
            LlmModel: "deepseek-flash",
            AsrProvider: AsrProvider.DeepSeek,
            AsrBaseUrl: "https://stale-openai.example.com/v1",
            AsrModel: "whisper-1",
            PreferOfflineAiParser: false,
            DefaultAckMode: AckMode.Notify,
            DefaultCalendarMode: CalendarMode.Display,
            DefaultNagIntervalMinutes: 10,
            DefaultNagMaxCount: 6);

        await client.TranscribeAsync([1, 2, 3, 4], dsConfig, llmApiKey: "ds-llm-key", asrApiKey: null);
        Assert.NotNull(handler.LastRequest);
        Assert.StartsWith("https://api.deepseek.com/", handler.LastRequest!.RequestUri!.ToString(), StringComparison.OrdinalIgnoreCase);

        // S-28: OpenAiCompatible ASR MUST NOT leak llmApiKey when asrApiKey is empty!
        var oaConfig = dsConfig with { AsrProvider = AsrProvider.OpenAiCompatible, AsrBaseUrl = "https://asr.example.com/v1" };
        await client.TranscribeAsync([1, 2, 3, 4], oaConfig, llmApiKey: "secret-llm-key-must-not-leak", asrApiKey: null);
        Assert.NotNull(handler.LastRequest);
        Assert.Null(handler.LastRequest!.Headers.Authorization);
    }

    [Fact]
    public async Task S33_AiStartTimer_ExplicitDurationOverridesRunWithoutMutatingTemplate()
    {
        string dbPath = Path.Combine(_tempDir, "s33.db");
        var db = new AppDatabase(dbPath);
        await db.InitializeAsync();
        var repo = new TodoRepository(db, new HlcClock(UuidV7Generator.Shared.NextString()));
        var executor = new AiOperationExecutor(repo);
        long nowMs = 1_765_000_000_000L;

        TaskItem wash = await repo.CreateTaskAsync(new TaskItem
        {
            Title = "洗衣服",
            TriggerType = TriggerType.Timer,
            TimerMinutes = 45,
            AckMode = AckMode.Confirm
        }, nowMs: nowMs);

        var config = new AiRuntimeConfig(
            "https://api.deepseek.com", "deepseek-flash", AsrProvider.None, "", "", true,
            AckMode.Notify, CalendarMode.Display, 10, 6);

        AiExecutionSummary summary = await executor.ExecuteAsync(
            [
                new AiOperation(
                    Kind: AiOperationKind.StartTimer,
                    Risk: AiActionRisk.Normal,
                    Summary: "洗衣服计时20分钟",
                    TaskTitleHint: "洗衣服",
                    TimerMinutes: 20)
            ],
            config,
            nowMs: nowMs,
            timezone: "Asia/Shanghai");

        Assert.True(summary.AllSucceeded);
        OccurrenceWithTask? running = await repo.GetOccurrenceWithTaskAsync(summary.Items[0].AffectedOccurrenceId!);
        Assert.NotNull(running);
        Assert.Equal(nowMs + 20 * 60_000L, running!.Occurrence.ScheduledAtMs);

        // Template remains 45 minutes!
        TaskItem? templateAfter = await repo.GetTaskByIdAsync(wash.Id);
        Assert.Equal(45, templateAfter!.TimerMinutes);
    }
}
