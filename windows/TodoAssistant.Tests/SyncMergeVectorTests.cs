using System.Globalization;
using System.Text;
using System.Text.Json;
using TodoAssistant.Core.Clock;
using TodoAssistant.Core.Data;
using TodoAssistant.Core.Identity;
using TodoAssistant.Core.Models;
using TodoAssistant.Core.Recurrence;
using TodoAssistant.Core.Sync;
using Xunit;

namespace TodoAssistant.Tests;

public sealed class SyncMergeVectorTests : IDisposable
{
    private const string ServerDeviceId = "0192f0c4-6f1e-7c3a-9b2d-4a5e6f708192";
    private const string ClientDeviceId = "0192f0c4-6f1e-7c3a-9b2d-4a5e6f708199";

    private readonly string _tempDir;

    public SyncMergeVectorTests()
    {
        _tempDir = Path.Combine(Path.GetTempPath(), $"TodoAssistantSyncTests_{Guid.NewGuid():N}");
        Directory.CreateDirectory(_tempDir);
    }

    private static JsonDocument LoadMergeVectors()
    {
        string path = TestVectorPaths.GetVectorFilePath("sync_merge_vectors.json");
        return JsonDocument.Parse(File.ReadAllText(path));
    }

    private async Task<(AppDatabase Db, TodoRepository Repo, HlcClock Clock)> CreateNodeAsync(string name, string deviceId)
    {
        var db = new AppDatabase(Path.Combine(_tempDir, $"{name}.db"));
        var hlc = new HlcClock(deviceId);
        var repo = new TodoRepository(db, hlc, new UuidV7Generator(), HolidayCalendar.Default);
        await repo.InitializeAsync();
        return (db, repo, hlc);
    }

    [Fact]
    public void CanonicalDigest_MatchesAllGoldenVectors()
    {
        using JsonDocument doc = LoadMergeVectors();
        JsonElement cases = doc.RootElement.GetProperty("digestCases");
        Assert.True(cases.GetArrayLength() >= 2);

        foreach (JsonElement tc in cases.EnumerateArray())
        {
            var tasks = tc.GetProperty("tasks").EnumerateArray()
                .Select(x => new DigestTaskEntry(
                    x.GetProperty("id").GetString()!,
                    x.GetProperty("hlc").GetString()!,
                    x.GetProperty("deleted").GetBoolean()))
                .ToList();

            var occs = tc.GetProperty("occurrences").EnumerateArray()
                .Select(x => new DigestOccurrenceEntry(
                    x.GetProperty("id").GetString()!,
                    x.GetProperty("hlc").GetString()!,
                    x.GetProperty("deleted").GetBoolean()))
                .ToList();

            var tags = tc.GetProperty("tags").EnumerateArray()
                .Select(x => new DigestTagEntry(
                    x.GetProperty("id").GetString()!,
                    x.GetProperty("hlc").GetString()!,
                    x.GetProperty("deleted").GetBoolean()))
                .ToList();

            var taskTags = tc.GetProperty("taskTags").EnumerateArray()
                .Select(x => new DigestTaskTagEntry(
                    x.GetProperty("taskId").GetString()!,
                    x.GetProperty("tagId").GetString()!,
                    x.GetProperty("hlc").GetString()!,
                    x.GetProperty("deleted").GetBoolean()))
                .ToList();

            var actionLogs = tc.GetProperty("actionLogs").EnumerateArray()
                .Select(x => new DigestActionLogEntry(x.GetProperty("id").GetString()!))
                .ToList();

            string expectedCanonical = tc.GetProperty("expectedCanonical").GetString()!;
            string expectedDigest = tc.GetProperty("expectedDigestHex").GetString()!;

            string actualCanonical = SyncMergeEngine.BuildCanonicalDigestInput(tasks, occs, tags, taskTags, actionLogs);
            Assert.Equal(expectedCanonical, actualCanonical);

            string actualDigest = SyncMergeEngine.ComputeCanonicalDigest(tasks, occs, tags, taskTags, actionLogs);
            Assert.Equal(expectedDigest, actualDigest);
        }
    }

    [Fact]
    public void LwwDecision_MatchesAllGoldenVectors()
    {
        using JsonDocument doc = LoadMergeVectors();
        JsonElement cases = doc.RootElement.GetProperty("lwwDecisionCases");
        Assert.True(cases.GetArrayLength() >= 7);

        foreach (JsonElement tc in cases.EnumerateArray())
        {
            JsonElement localEl = tc.GetProperty("localHlc");
            string? localHlc = localEl.ValueKind == JsonValueKind.Null ? null : localEl.GetString();
            string remoteHlc = tc.GetProperty("remoteHlc").GetString()!;
            string expectedAction = tc.GetProperty("expectedAction").GetString()!;

            bool shouldApply = SyncMergeEngine.ShouldApplyLww(localHlc, remoteHlc);
            Assert.Equal(expectedAction == "apply", shouldApply);
        }
    }

    [Fact]
    public async Task SqliteMerge_Tombstones_Revive_Idempotence_AndCancelledOccurrences()
    {
        var (_, repo, _) = await CreateNodeAsync("tombstone", ServerDeviceId);
        long t0 = 1764316800000L;

        // Empty DB matches golden empty digest
        var (emptySeq, emptyDigest) = await repo.ComputeDigestAsync();
        Assert.Equal(0L, emptySeq);
        Assert.Equal("e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855", emptyDigest);

        string taskId = "0192f0c4-0001-7000-8000-000000000001";
        string occId = $"{taskId}@1796086800000";

        string hlc1 = HlcClock.Format(t0, 0, ClientDeviceId);
        string hlc2 = HlcClock.Format(t0 + 1000, 0, ClientDeviceId);
        string hlc3 = HlcClock.Format(t0 + 2000, 0, ServerDeviceId);

        var initialBatch = new SyncChangeset
        {
            Tasks =
            [
                new SyncTaskDto
                {
                    Id = taskId,
                    Title = "倒垃圾",
                    Notes = "",
                    TriggerType = "once",
                    DueAtMs = 1796086800000L,
                    Timezone = "Asia/Shanghai",
                    AckMode = "confirm",
                    NagPolicyJson = NagPolicy.Default.ToJson(),
                    CalendarMode = "display",
                    CreatedAtMs = t0,
                    UpdatedAtMs = t0,
                    Hlc = hlc1,
                    Deleted = false
                }
            ],
            Occurrences =
            [
                new SyncOccurrenceDto
                {
                    Id = occId,
                    TaskId = taskId,
                    ScheduledAtMs = 1796086800000L,
                    State = "pending",
                    NextFireAtMs = 1796086800000L,
                    UpdatedAtMs = t0,
                    Hlc = hlc1,
                    Deleted = false
                }
            ]
        };

        MergeRemoteResult r1 = await repo.MergeRemoteChangesAsync(initialBatch, ClientDeviceId, nowMs: t0);
        Assert.Equal(0L, r1.PreMergeSeq);
        Assert.Equal(2, r1.AppliedCount);
        Assert.Equal(2L, r1.PostMergeSeq);
        Assert.Empty(r1.CancelledOccurrenceIds);

        // Idempotent re-merge: 0 applied, local_seq unchanged!
        MergeRemoteResult r1Dup = await repo.MergeRemoteChangesAsync(initialBatch, ClientDeviceId, nowMs: t0 + 10);
        Assert.Equal(2L, r1Dup.PreMergeSeq);
        Assert.Equal(2L, r1Dup.PostMergeSeq);
        Assert.Equal(0, r1Dup.AppliedCount);
        Assert.Equal(r1.PostMergeDigest, r1Dup.PostMergeDigest);

        // Remote soft-deletes the task -> wins via HLC2, cancels its occurrence!
        var deleteTaskBatch = new SyncChangeset
        {
            Tasks = [initialBatch.Tasks[0] with { Deleted = true, UpdatedAtMs = t0 + 1000, Hlc = hlc2 }]
        };
        MergeRemoteResult r2 = await repo.MergeRemoteChangesAsync(deleteTaskBatch, ClientDeviceId, nowMs: t0 + 1000);
        Assert.Equal(1, r2.AppliedCount);
        Assert.Contains(occId, r2.CancelledOccurrenceIds);
        Assert.Null(await repo.GetTaskByIdAsync(taskId, includeDeleted: false));
        Assert.True((await repo.GetTaskByIdAsync(taskId, includeDeleted: true))!.Deleted);

        // Revive task with HLC3 > HLC2 -> becomes active again!
        var reviveBatch = new SyncChangeset
        {
            Tasks = [initialBatch.Tasks[0] with { Deleted = false, Title = "倒垃圾（恢复）", UpdatedAtMs = t0 + 2000, Hlc = hlc3 }]
        };
        MergeRemoteResult r3 = await repo.MergeRemoteChangesAsync(reviveBatch, ServerDeviceId, nowMs: t0 + 2000);
        Assert.Equal(1, r3.AppliedCount);
        TaskItem? revived = await repo.GetTaskByIdAsync(taskId, includeDeleted: false);
        Assert.NotNull(revived);
        Assert.Equal("倒垃圾（恢复）", revived!.Title);
        Assert.Equal(hlc3, revived.Hlc);

        // Re-applying stale tombstone (HLC2 < HLC3) is strictly NO-OP
        MergeRemoteResult rStale = await repo.MergeRemoteChangesAsync(deleteTaskBatch, ClientDeviceId, nowMs: t0 + 3000);
        Assert.Equal(0, rStale.AppliedCount);
        Assert.Equal(r3.PostMergeSeq, rStale.PostMergeSeq);
        Assert.Equal(r3.PostMergeDigest, rStale.PostMergeDigest);

        // Completing occurrence remotely triggers CancelledOccurrenceIds
        string hlc4 = HlcClock.Format(t0 + 4000, 0, ClientDeviceId);
        var doneOccBatch = new SyncChangeset
        {
            Occurrences =
            [
                initialBatch.Occurrences[0] with
                {
                    State = "done",
                    NextFireAtMs = null,
                    CompletedAtMs = t0 + 4000,
                    UpdatedAtMs = t0 + 4000,
                    Hlc = hlc4
                }
            ]
        };
        MergeRemoteResult rDone = await repo.MergeRemoteChangesAsync(doneOccBatch, ClientDeviceId, nowMs: t0 + 4000);
        Assert.Equal(1, rDone.AppliedCount);
        Assert.Contains(occId, rDone.CancelledOccurrenceIds);
    }

    [Fact]
    public async Task SqliteMerge_SameNameOfflineTags_AndActionLogsDedup_ConvergeIdentically()
    {
        var (_, nodeA, _) = await CreateNodeAsync("nodeA", ServerDeviceId);
        var (_, nodeB, _) = await CreateNodeAsync("nodeB", ClientDeviceId);
        long t0 = 1764316800000L;

        // Both devices offline-create a tag with identical name "家务" and distinct UUIDv7 IDs!
        TagItem tagA = await nodeA.CreateOrGetTagAsync("家务", "#2563EB", nowMs: t0);
        TagItem tagB = await nodeB.CreateOrGetTagAsync("家务", "#059669", nowMs: t0 + 50);
        Assert.NotEqual(tagA.Id, tagB.Id);

        TaskItem taskA = await nodeA.CreateTaskAsync(new TaskItem
        {
            Title = "A端创建-擦桌子",
            TriggerType = TriggerType.Once,
            DueAtMs = t0 + 3_600_000L,
            Timezone = "Asia/Shanghai"
        }, tagIds: [tagA.Id], nowMs: t0 + 100);

        TaskItem taskB = await nodeB.CreateTaskAsync(new TaskItem
        {
            Title = "B端创建-洗碗",
            TriggerType = TriggerType.Timer,
            TimerMinutes = 30,
            Timezone = "Asia/Shanghai"
        }, tagIds: [tagB.Id], nowMs: t0 + 150);

        // Start timer on B (creates occurrence + action_log)
        Occurrence timerOccB = await nodeB.StartTimerAsync(taskB.Id, nowMs: t0 + 200);

        // Bidirectional sync A <-> B
        var (_, _, changesFromA) = await nodeA.ExportChangesSinceAsync(0, full: true);
        var (_, _, changesFromB) = await nodeB.ExportChangesSinceAsync(0, full: true);

        MergeRemoteResult mergeIntoB = await nodeB.MergeRemoteChangesAsync(changesFromA, ServerDeviceId, nowMs: t0 + 500);
        MergeRemoteResult mergeIntoA = await nodeA.MergeRemoteChangesAsync(changesFromB, ClientDeviceId, nowMs: t0 + 500);

        Assert.True(mergeIntoB.AppliedCount > 0);
        Assert.True(mergeIntoA.AppliedCount > 0);

        // Both same-name tags survive cleanly on both nodes
        IReadOnlyList<TagItem> tagsOnA = await nodeA.GetTagsAsync();
        IReadOnlyList<TagItem> tagsOnB = await nodeB.GetTagsAsync();
        Assert.Equal(2, tagsOnA.Count);
        Assert.Equal(2, tagsOnB.Count);

        // Both databases converge to the EXACT same canonical SHA-256 digest!
        var (_, digestA) = await nodeA.ComputeDigestAsync();
        var (_, digestB) = await nodeB.ComputeDigestAsync();
        Assert.Equal(digestA, digestB);

        // Re-merging action_logs again is strictly idempotent and does NOT bump local_seq!
        long seqBeforeDup = await nodeA.Database.GetCurrentLocalSeqAsync();
        MergeRemoteResult dupLogs = await nodeA.MergeRemoteChangesAsync(
            new SyncChangeset { ActionLogs = changesFromB.ActionLogs },
            ClientDeviceId,
            nowMs: t0 + 600);
        Assert.Equal(0, dupLogs.AppliedCount);
        Assert.Equal(seqBeforeDup, dupLogs.PostMergeSeq);

        // Verify action_log for timerOccB exists on A
        IReadOnlyList<ActionLog> logsOnA = await nodeA.GetActionLogsForOccurrenceAsync(timerOccB.Id);
        Assert.Single(logsOnA);
        Assert.Equal(ActionLogType.StartTimer, logsOnA[0].Action);

        // Concurrent edit on same task: A edits at t0+700, B completes occurrence at t0+800 -> converge again
        taskA.Title = "A端修改-擦桌子与拖地";
        await nodeA.UpdateTaskAsync(taskA, nowMs: t0 + 700);
        await nodeB.MarkDoneAsync(timerOccB.Id, nowMs: t0 + 800);

        var (seqA1, _, deltaA) = await nodeA.ExportChangesSinceAsync(mergeIntoA.PostMergeSeq, full: false);
        var (seqB1, _, deltaB) = await nodeB.ExportChangesSinceAsync(mergeIntoB.PostMergeSeq, full: false);
        Assert.True(seqA1 > mergeIntoA.PostMergeSeq);
        Assert.True(seqB1 > mergeIntoB.PostMergeSeq);

        await nodeB.MergeRemoteChangesAsync(deltaA, ServerDeviceId, nowMs: t0 + 900);
        await nodeA.MergeRemoteChangesAsync(deltaB, ClientDeviceId, nowMs: t0 + 900);

        var (_, finalDigestA) = await nodeA.ComputeDigestAsync();
        var (_, finalDigestB) = await nodeB.ComputeDigestAsync();
        Assert.Equal(finalDigestA, finalDigestB);
    }

    [Fact]
    public async Task SyncProtocolProcessor_EncryptedPairPullPushAndWsAuth_RoundTrip()
    {
        var clock = new SyncCryptoVectorTests.FakeTimeProvider(DateTimeOffset.FromUnixTimeMilliseconds(1764316800000L));
        var (serverDb, serverRepo, _) = await CreateNodeAsync("proto_server", ServerDeviceId);
        var (_, clientRepo, _) = await CreateNodeAsync("proto_client", ClientDeviceId);

        var pairingManager = new PairingSessionManager(clock);
        var processor = new SyncProtocolProcessor(
            serverDb,
            serverRepo,
            pairingManager,
            ServerDeviceId,
            "DESKTOP-WIN",
            clock);

        SyncPeerRecord? pairedEventPeer = null;
        RemoteSyncMergedEventArgs? mergedEvent = null;
        processor.PeerPaired += (_, e) => pairedEventPeer = e.Peer;
        processor.RemoteSyncMerged += (_, e) => mergedEvent = e;

        long t0 = clock.GetUtcNow().ToUnixTimeMilliseconds();

        // Seed 1 task on server and 1 task on client
        await serverRepo.CreateTaskAsync(new TaskItem
        {
            Title = "PC 端待办",
            TriggerType = TriggerType.Inbox,
            Timezone = "Asia/Shanghai"
        }, nowMs: t0);

        await clientRepo.CreateTaskAsync(new TaskItem
        {
            Title = "手机端待办",
            TriggerType = TriggerType.Once,
            DueAtMs = t0 + 3_600_000L,
            Timezone = "Asia/Shanghai"
        }, nowMs: t0 + 10);

        // 1. Create pairing session & execute encrypted + signed POST /api/v1/pair
        PairingSession session = pairingManager.CreateSession(ServerDeviceId, "DESKTOP-WIN", ["192.168.50.118"], 52817);
        (byte[] hmacKey, byte[] encKey) = SyncCrypto.DeriveKeys(session.SecretBytes);

        var pairReq = new PairRequest
        {
            PairingToken = session.Token,
            DeviceId = ClientDeviceId,
            DeviceName = "Xiaomi-15",
            Platform = "android"
        };
        SyncHttpRequest signedPairReq = BuildSignedEncryptedRequest(
            "POST", "/api/v1/pair", ClientDeviceId, t0, hmacKey, encKey, pairReq, SyncJsonContext.Default.PairRequest);

        // Clock skew rejected with 401 clock_skew + serverTime
        SyncHttpRequest skewedReq = BuildSignedEncryptedRequest(
            "POST", "/api/v1/pair", ClientDeviceId, t0 - 400_000L, hmacKey, encKey, pairReq, SyncJsonContext.Default.PairRequest);
        SyncHttpResponse skewedResp = await processor.HandlePairAsync(skewedReq);
        Assert.Equal(401, skewedResp.StatusCode);
        ErrorResponse? skewErr = JsonSerializer.Deserialize(skewedResp.Body, SyncJsonContext.Default.ErrorResponse);
        Assert.Equal("clock_skew", skewErr?.Error);
        Assert.Equal(t0, skewErr?.ServerTime);

        // Valid pair succeeds
        SyncHttpResponse pairResp = await processor.HandlePairAsync(signedPairReq);
        Assert.Equal(200, pairResp.StatusCode);
        Assert.NotNull(pairedEventPeer);
        Assert.Equal(ClientDeviceId, pairedEventPeer!.DeviceId);

        PairResponse decryptedPairResp = VerifyAndDecryptResponse(
            "/api/v1/pair", hmacKey, encKey, pairResp, SyncJsonContext.Default.PairResponse);
        Assert.True(decryptedPairResp.Paired);
        Assert.Equal(ServerDeviceId, decryptedPairResp.ServerDeviceId);
        Assert.Equal("DESKTOP-WIN", decryptedPairResp.ServerDeviceName);

        // Replaying the same pairing token fails (single-use)
        SyncHttpResponse replayPairResp = await processor.HandlePairAsync(signedPairReq);
        Assert.Equal(401, replayPairResp.StatusCode);

        // 2. Client PULLs from server
        var (_, clientDigest0) = await clientRepo.ComputeDigestAsync();
        var pullReq = new SyncPullRequest { SinceSeq = 0, ClientDigest = clientDigest0, Full = false };
        SyncHttpRequest signedPullReq = BuildSignedEncryptedRequest(
            "POST", "/api/v1/sync/pull", ClientDeviceId, t0 + 1000, hmacKey, encKey, pullReq, SyncJsonContext.Default.SyncPullRequest);
        SyncHttpResponse pullResp = await processor.HandlePullAsync(signedPullReq);
        Assert.Equal(200, pullResp.StatusCode);

        SyncPullResponse decryptedPull = VerifyAndDecryptResponse(
            "/api/v1/sync/pull", hmacKey, encKey, pullResp, SyncJsonContext.Default.SyncPullResponse);
        Assert.Single(decryptedPull.Changes.Tasks);
        Assert.Equal("PC 端待办", decryptedPull.Changes.Tasks[0].Title);

        // Merge pulled changes into client
        await clientRepo.MergeRemoteChangesAsync(decryptedPull.Changes, ServerDeviceId, nowMs: t0 + 1100);
        long lastPulledServerSeq = decryptedPull.ServerSeq;

        // 3. Client PUSHes its local changes to server
        var (clientSeq, clientDigest1, clientChanges) = await clientRepo.ExportChangesSinceAsync(0, full: true);
        var pushReq = new SyncPushRequest
        {
            ClientSeq = clientSeq,
            ClientDigest = clientDigest1,
            Changes = clientChanges
        };
        SyncHttpRequest signedPushReq = BuildSignedEncryptedRequest(
            "POST", "/api/v1/sync/push", ClientDeviceId, t0 + 2000, hmacKey, encKey, pushReq, SyncJsonContext.Default.SyncPushRequest);
        SyncHttpResponse pushResp = await processor.HandlePushAsync(signedPushReq);
        Assert.Equal(200, pushResp.StatusCode);
        Assert.NotNull(mergedEvent);
        Assert.True(mergedEvent!.AppliedCount >= 2);
        Assert.True(mergedEvent.DigestMatched);

        SyncPushResponse decryptedPush = VerifyAndDecryptResponse(
            "/api/v1/sync/push", hmacKey, encKey, pushResp, SyncJsonContext.Default.SyncPushResponse);
        Assert.True(decryptedPush.Accepted);
        Assert.Equal(lastPulledServerSeq, decryptedPush.PrePushServerSeq);
        Assert.True(decryptedPush.ServerSeq > decryptedPush.PrePushServerSeq);
        Assert.True(decryptedPush.DigestMatched);

        // 4. Fast-path PULL when converged returns empty changes immediately
        var fastPullReq = new SyncPullRequest
        {
            SinceSeq = decryptedPush.ServerSeq,
            ClientDigest = clientDigest1,
            Full = false
        };
        SyncHttpRequest signedFastPull = BuildSignedEncryptedRequest(
            "POST", "/api/v1/sync/pull", ClientDeviceId, t0 + 3000, hmacKey, encKey, fastPullReq, SyncJsonContext.Default.SyncPullRequest);
        SyncHttpResponse fastPullResp = await processor.HandlePullAsync(signedFastPull);
        Assert.Equal(200, fastPullResp.StatusCode);
        SyncPullResponse decryptedFastPull = VerifyAndDecryptResponse(
            "/api/v1/sync/pull", hmacKey, encKey, fastPullResp, SyncJsonContext.Default.SyncPullResponse);
        Assert.True(decryptedFastPull.Changes.IsEmpty);
        Assert.Equal(clientDigest1, decryptedFastPull.ServerDigest);

        // 5. WebSocket upgrade auth succeeds with valid empty-body HMAC and fails when peer is revoked
        long wsTs = t0 + 4000;
        string wsSig = SyncCrypto.Sign(hmacKey, "GET", "/api/v1/ws", ClientDeviceId, wsTs, ReadOnlySpan<byte>.Empty);
        WsAuthResult wsOk = await processor.VerifyWebSocketUpgradeAsync(
            "/api/v1/ws", ClientDeviceId, wsTs.ToString(CultureInfo.InvariantCulture), wsSig);
        Assert.True(wsOk.IsAuthenticated);
        Assert.Equal(ClientDeviceId, wsOk.Peer!.DeviceId);

        WsAuthResult wsBadSig = await processor.VerifyWebSocketUpgradeAsync(
            "/api/v1/ws", ClientDeviceId, wsTs.ToString(CultureInfo.InvariantCulture), new string('0', 64));
        Assert.False(wsBadSig.IsAuthenticated);
        Assert.Equal(401, wsBadSig.FailureStatusCode);

        // Revoke peer -> subsequent WS and Pull fail with 401
        await serverDb.RevokeSyncPeerAsync(ClientDeviceId);
        WsAuthResult wsRevoked = await processor.VerifyWebSocketUpgradeAsync(
            "/api/v1/ws", ClientDeviceId, wsTs.ToString(CultureInfo.InvariantCulture), wsSig);
        Assert.False(wsRevoked.IsAuthenticated);

        SyncHttpResponse revokedPull = await processor.HandlePullAsync(signedFastPull);
        Assert.Equal(401, revokedPull.StatusCode);
    }

    private static SyncHttpRequest BuildSignedEncryptedRequest<T>(
        string method,
        string pathAndQuery,
        string deviceId,
        long tsMs,
        byte[] hmacKey,
        byte[] encKey,
        T payload,
        System.Text.Json.Serialization.Metadata.JsonTypeInfo<T> typeInfo)
    {
        byte[] plain = JsonSerializer.SerializeToUtf8Bytes(payload, typeInfo);
        EncryptedEnvelope env = SyncCrypto.EncryptEnvelope(encKey, deviceId, tsMs, plain);
        byte[] rawBody = JsonSerializer.SerializeToUtf8Bytes(env, SyncJsonContext.Default.EncryptedEnvelope);
        string sig = SyncCrypto.Sign(hmacKey, method, pathAndQuery, deviceId, tsMs, rawBody);
        return new SyncHttpRequest(method, pathAndQuery, deviceId, tsMs.ToString(CultureInfo.InvariantCulture), sig, rawBody);
    }

    private static T VerifyAndDecryptResponse<T>(
        string requestPathAndQuery,
        byte[] hmacKey,
        byte[] encKey,
        SyncHttpResponse response,
        System.Text.Json.Serialization.Metadata.JsonTypeInfo<T> typeInfo)
    {
        string serverDevice = response.Headers[SyncCrypto.HeaderDevice];
        long serverTs = long.Parse(response.Headers[SyncCrypto.HeaderTimestamp], CultureInfo.InvariantCulture);
        string serverSig = response.Headers[SyncCrypto.HeaderSignature];

        Assert.True(SyncCrypto.VerifySignature(hmacKey, "RESP", requestPathAndQuery, serverDevice, serverTs, response.Body, serverSig));
        EncryptedEnvelope? env = JsonSerializer.Deserialize(response.Body, SyncJsonContext.Default.EncryptedEnvelope);
        Assert.NotNull(env);

        byte[] plaintext = SyncCrypto.DecryptEnvelope(encKey, serverDevice, serverTs, env!);
        T? dto = JsonSerializer.Deserialize(plaintext, typeInfo);
        Assert.NotNull(dto);
        return dto!;
    }

    public void Dispose()
    {
        Microsoft.Data.Sqlite.SqliteConnection.ClearAllPools();
        try
        {
            if (Directory.Exists(_tempDir))
            {
                Directory.Delete(_tempDir, recursive: true);
            }
        }
        catch (IOException)
        {
            // Ignore transient file lock cleanup in temp dir.
        }
    }
}
