using System.Collections.Concurrent;
using System.Globalization;
using System.Net;
using System.Net.WebSockets;
using System.Text;
using System.Text.Json;
using System.Text.Json.Serialization.Metadata;
using Microsoft.AspNetCore.Builder;
using Microsoft.AspNetCore.Hosting;
using Microsoft.AspNetCore.Hosting.Server;
using Microsoft.AspNetCore.Hosting.Server.Features;
using Microsoft.AspNetCore.Http;
using Microsoft.Data.Sqlite;
using Microsoft.Extensions.DependencyInjection;
using Microsoft.Extensions.Logging;
using TodoAssistant.Core.Clock;
using TodoAssistant.Core.Data;
using TodoAssistant.Core.Identity;
using TodoAssistant.Core.Models;
using TodoAssistant.Core.Protocol;
using TodoAssistant.Core.Sync;

namespace TodoAssistant.SyncFuzzer;

/// <summary>
/// Real HTTP + WebSocket + SQLite WAL cross-peer randomized consistency fuzzer for
/// TodoAssistant LAN Sync Protocol v1 (spec/protocol.md).
///
/// Spins up a real Kestrel sync server and N simulated peers with independent SQLite DBs
/// and simulated clock skews, runs random concurrent offline/online mutations across all 5
/// synced tables (tasks, occurrences, tags, task_tags, action_logs), injects cursor drift
/// to exercise full-sync digest fallback, and asserts 100% bit-for-bit digest, row-level
/// convergence, and strict sync idempotence.
/// </summary>
public static class Program
{
    public static async Task<int> Main(string[] args)
    {
        int seed = 20261128;
        int rounds = 250;
        int clientCount = 2;
        bool interopServerMode = false;
        int interopSeconds = 60;

        for (int i = 0; i < args.Length; i++)
        {
            if (args[i] == "--interop-server")
            {
                interopServerMode = true;
                if (i + 1 < args.Length && int.TryParse(args[i + 1], out int sec) && sec > 0)
                {
                    interopSeconds = sec;
                    i++;
                }
            }
            else if (args[i] == "--seed" && i + 1 < args.Length && int.TryParse(args[i + 1], out int s))
            {
                seed = s;
                i++;
            }
            else if (args[i] == "--rounds" && i + 1 < args.Length && int.TryParse(args[i + 1], out int r) && r > 0)
            {
                rounds = r;
                i++;
            }
            else if (args[i] == "--clients" && i + 1 < args.Length && int.TryParse(args[i + 1], out int c) && c >= 1)
            {
                clientCount = c;
                i++;
            }
        }

        string tempRoot = Path.Combine(Path.GetTempPath(), $"todoassistant-fuzzer-{Guid.NewGuid():N}");
        Directory.CreateDirectory(tempRoot);

        try
        {
            if (interopServerMode)
            {
                await RunInteropServerAsync(tempRoot, interopSeconds);
                return 0;
            }

            Console.WriteLine($"[sync-fuzzer] Starting M2 consistency fuzzer: seed={seed}, rounds={rounds}, clients={clientCount}");
            await RunFuzzAsync(tempRoot, seed, rounds, clientCount);
            Console.WriteLine("[sync-fuzzer] PASS — All peers converged bit-for-bit with identical digests, identical rows, and zero-drift idempotence.");
            return 0;
        }
        catch (Exception ex)
        {
            Console.Error.WriteLine($"[sync-fuzzer] FAIL — {ex}");
            return 1;
        }
        finally
        {
            SqliteConnection.ClearAllPools();
            try
            {
                Directory.Delete(tempRoot, recursive: true);
            }
            catch
            {
                // Best-effort cleanup on Windows.
            }
        }
    }

    private static async Task RunInteropServerAsync(string tempRoot, int maxSeconds)
    {
        var uuid = new UuidV7Generator();
        string serverId = uuid.NextString();
        string serverName = "INTEROP-PC 电脑";
        var serverDb = new AppDatabase(Path.Combine(tempRoot, "interop-server.db"));
        var serverHlc = new HlcClock(serverId);
        var serverRepo = new TodoRepository(serverDb, serverHlc, uuid);
        await serverRepo.InitializeAsync();

        // Seed a realistic Chinese recurring task & tag on C# server side for Kotlin client to pull.
        TagItem tag = await serverRepo.CreateOrGetTagAsync("家务", "#16A34A");
        await serverRepo.CreateTaskAsync(
            new TaskItem
            {
                Title = "洗衣服 45 分钟",
                Notes = "C# 服务端预设的计时模板",
                TriggerType = TriggerType.Timer,
                TimerMinutes = 45,
                AckMode = AckMode.Confirm,
                Timezone = "Asia/Shanghai"
            },
            tagIds: [tag.Id]);

        var pairingManager = new PairingSessionManager();
        var processor = new SyncProtocolProcessor(serverDb, serverRepo, pairingManager, serverId, serverName);
        var wsClients = new ConcurrentDictionary<string, WebSocket>(StringComparer.Ordinal);

        await using WebApplication app = BuildKestrelServer(serverId, serverName, processor, serverDb, wsClients);
        await app.StartAsync();

        int boundPort = ExtractBoundPort(app);
        PairingSession session = pairingManager.CreateSession(serverId, serverName, ["127.0.0.1"], boundPort);
        Console.WriteLine($"INTEROP_PAIR_URI={session.Uri}");
        await Console.Out.FlushAsync();

        await Task.Delay(TimeSpan.FromSeconds(maxSeconds));
        await app.StopAsync();
    }

    private static async Task RunFuzzAsync(string tempRoot, int seed, int rounds, int clientCount)
    {
        var rng = new Random(seed);
        var uuid = new UuidV7Generator();

        // 1. Create server peer (PC) + Kestrel HTTP/WS server
        string serverId = uuid.NextString();
        string serverName = "FUZZ-PC";
        var serverDb = new AppDatabase(Path.Combine(tempRoot, "server.db"));
        var serverHlc = new HlcClock(serverId);
        var serverRepo = new TodoRepository(serverDb, serverHlc, uuid);
        await serverRepo.InitializeAsync();

        var pairingManager = new PairingSessionManager();
        var processor = new SyncProtocolProcessor(serverDb, serverRepo, pairingManager, serverId, serverName);

        var wsClients = new ConcurrentDictionary<string, WebSocket>(StringComparer.Ordinal);
        serverRepo.SyncDataChanged += (_, args) =>
        {
            _ = Task.Run(async () =>
            {
                long seq = await serverDb.GetCurrentLocalSeqAsync();
                var msg = new WsServerMessage
                {
                    Type = "data_changed",
                    ServerSeq = seq,
                    ServerTime = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds(),
                    OriginDeviceId = args.OriginDeviceId ?? serverId
                };
                byte[] bytes = JsonSerializer.SerializeToUtf8Bytes(msg, SyncJsonContext.Default.WsServerMessage);
                foreach (var kv in wsClients)
                {
                    if (kv.Value.State == WebSocketState.Open)
                    {
                        try
                        {
                            await kv.Value.SendAsync(bytes, WebSocketMessageType.Text, true, CancellationToken.None);
                        }
                        catch
                        {
                            // Ignore disconnect race.
                        }
                    }
                }
            });
        };

        await using WebApplication app = BuildKestrelServer(serverId, serverName, processor, serverDb, wsClients);
        await app.StartAsync();

        int boundPort = ExtractBoundPort(app);
        string baseUrl = $"http://127.0.0.1:{boundPort}";
        Console.WriteLine($"[sync-fuzzer] Kestrel sync server listening at {baseUrl} (deviceId={serverId})");

        using var http = new HttpClient { BaseAddress = new Uri(baseUrl), Timeout = TimeSpan.FromSeconds(15) };

        // 2. Verify /api/v1/ping
        string pingJson = await http.GetStringAsync("/api/v1/ping");
        PingResponse? ping = JsonSerializer.Deserialize(pingJson, ProtocolJsonContext.Default.PingResponse);
        Assert(ping is not null && ping.DeviceId == serverId && ping.Protocol == 1, "Invalid /api/v1/ping response");

        // 3. Create & pair N simulated clients with distinct clock skews (within replay window, stressing HLC!)
        long[] skewsMs = [-45_000L, 35_000L, -18_000L, 22_000L];
        var clients = new List<SimulatedClientPeer>();

        for (int i = 0; i < clientCount; i++)
        {
            string clientId = uuid.NextString();
            string clientName = $"SimPhone-{i + 1}";
            long skewMs = skewsMs[i % skewsMs.Length];

            var db = new AppDatabase(Path.Combine(tempRoot, $"client-{i + 1}.db"));
            var hlc = new HlcClock(clientId);
            var repo = new TodoRepository(db, hlc, uuid);
            await repo.InitializeAsync();

            PairingSession session = pairingManager.CreateSession(serverId, serverName, ["127.0.0.1"], boundPort);
            Assert(PairingUri.TryParse(session.Uri, out PairingUri? parsedUri) && parsedUri is not null, "Failed to parse generated PairingUri");

            var peer = new SimulatedClientPeer(clientId, clientName, skewMs, db, repo, http);
            await peer.PairAsync(parsedUri!);

            // Verify single-use pairing token replay is rejected with 401
            int replayStatus = await peer.TryPairReplayAsync(parsedUri!);
            Assert(replayStatus == 401, $"Expected 401 on pairing token replay, got {replayStatus}");

            clients.Add(peer);
        }

        // 4. Verify live WebSocket authentication + hello + data_changed push
        await VerifyWebSocketLiveNotificationAsync(clients[0], serverRepo, boundPort);

        // 5. Randomized multi-peer fuzzing rounds
        var stats = new FuzzStats();
        var knownTagNames = new[] { "工作", "家务", "健康", "财务", "学习" };
        long baseNowMs = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();

        // Seed some initial shared tasks so concurrent edits/completions hit real collisions early
        var initialTask = new TaskItem
        {
            Title = "每周倒垃圾",
            Notes = "厨房和客厅垃圾袋",
            TriggerType = TriggerType.RRule,
            RRule = "FREQ=WEEKLY;BYDAY=WE,SA",
            DueAtMs = baseNowMs + 3_600_000L,
            AckMode = AckMode.Confirm,
            Timezone = "Asia/Shanghai"
        };
        await serverRepo.CreateTaskAsync(initialTask, nowMs: baseNowMs);
        await serverRepo.CreateOrGetTagAsync("家务", "#16A34A", nowMs: baseNowMs);
        await clients[0].SyncAsync(stats);

        for (int round = 1; round <= rounds; round++)
        {
            // Advance simulated wall clock slightly each round
            long wallNow = baseNowMs + round * 1_500L;

            // Pick a random peer (0 = server, 1..N = client)
            int actorIdx = rng.Next(clientCount + 1);
            TodoRepository targetRepo = actorIdx == 0 ? serverRepo : clients[actorIdx - 1].Repository;
            long actorNow = actorIdx == 0 ? wallNow : wallNow + clients[actorIdx - 1].ClockSkewMs;

            await ExecuteRandomMutationAsync(targetRepo, rng, actorNow, knownTagNames, stats);

            // Occasionally perform a second concurrent offline mutation on a different peer
            if (rng.NextDouble() < 0.45)
            {
                int otherIdx = (actorIdx + 1 + rng.Next(clientCount)) % (clientCount + 1);
                TodoRepository otherRepo = otherIdx == 0 ? serverRepo : clients[otherIdx - 1].Repository;
                long otherNow = otherIdx == 0 ? wallNow + 200L : wallNow + 200L + clients[otherIdx - 1].ClockSkewMs;
                await ExecuteRandomMutationAsync(otherRepo, rng, otherNow, knownTagNames, stats);
            }

            // Occasionally inject cursor drift on a client to force digest mismatch -> full-sync fallback
            if (round % 45 == 0)
            {
                SimulatedClientPeer victim = clients[rng.Next(clients.Count)];
                victim.InjectCursorDrift();
                stats.InjectedDrifts++;
            }

            // Intermittently sync a random subset of clients
            if (rng.NextDouble() < 0.35)
            {
                SimulatedClientPeer syncClient = clients[rng.Next(clients.Count)];
                await syncClient.SyncAsync(stats);
            }

            // Periodic convergence checkpoint across ALL peers
            if (round % 50 == 0)
            {
                await ConvergeAndAssertAllPeersAsync(serverRepo, clients, stats, $"round-{round}");
            }
        }

        // 6. Final full convergence & strict row-by-row + idempotence verification
        await ConvergeAndAssertAllPeersAsync(serverRepo, clients, stats, "final");

        // 7. Strict idempotence check: syncing again transfers 0 rows & does not bump local_seq
        long serverSeqBefore = await serverDb.GetCurrentLocalSeqAsync();
        foreach (SimulatedClientPeer client in clients)
        {
            long clientSeqBefore = await client.Database.GetCurrentLocalSeqAsync();
            SyncRunReport report = await client.SyncAsync(stats);
            long clientSeqAfter = await client.Database.GetCurrentLocalSeqAsync();
            Assert(report.PulledRows == 0 && report.PushedRows == 0 && !report.UsedFullFallback,
                $"Idempotence violated for {client.DeviceName}: pulled={report.PulledRows}, pushed={report.PushedRows}, full={report.UsedFullFallback}");
            Assert(clientSeqBefore == clientSeqAfter,
                $"Client {client.DeviceName} local_seq drifted on no-op sync: {clientSeqBefore} -> {clientSeqAfter}");
        }

        long serverSeqAfter = await serverDb.GetCurrentLocalSeqAsync();
        Assert(serverSeqBefore == serverSeqAfter,
            $"Server local_seq drifted on no-op sync: {serverSeqBefore} -> {serverSeqAfter}");

        (long finalSeq, string finalDigest) = await serverRepo.ComputeDigestAsync();
        Console.WriteLine(
            $"[sync-fuzzer] Stats: mutations={stats.Mutations}, syncCycles={stats.SyncCycles}, " +
            $"fullFallbacks={stats.FullFallbacks} (driftsInjected={stats.InjectedDrifts}), " +
            $"finalServerSeq={finalSeq}, digest={finalDigest[..16]}...");

        await app.StopAsync();
    }

    private static async Task VerifyWebSocketLiveNotificationAsync(
        SimulatedClientPeer client,
        TodoRepository serverRepo,
        int port)
    {
        using var ws = new ClientWebSocket();
        long ts = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
        string sig = SyncCrypto.Sign(client.HmacKey, "GET", "/api/v1/ws", client.DeviceId, ts, ReadOnlySpan<byte>.Empty);
        ws.Options.SetRequestHeader(SyncCrypto.HeaderDevice, client.DeviceId);
        ws.Options.SetRequestHeader(SyncCrypto.HeaderTimestamp, ts.ToString(CultureInfo.InvariantCulture));
        ws.Options.SetRequestHeader(SyncCrypto.HeaderSignature, sig);

        using var cts = new CancellationTokenSource(TimeSpan.FromSeconds(5));
        await ws.ConnectAsync(new Uri($"ws://127.0.0.1:{port}/api/v1/ws"), cts.Token);

        WsServerMessage? hello = await ReceiveWsMessageAsync(ws, cts.Token);
        Assert(hello is not null && hello.Type == "hello", $"Expected WS hello, got {hello?.Type}");

        // Send ping and verify pong
        byte[] pingBytes = JsonSerializer.SerializeToUtf8Bytes(
            new WsClientMessage { Type = "ping", AtMs = ts },
            SyncJsonContext.Default.WsClientMessage);
        await ws.SendAsync(pingBytes, WebSocketMessageType.Text, true, cts.Token);
        WsServerMessage? pong = await ReceiveWsMessageAsync(ws, cts.Token);
        Assert(pong is not null && pong.Type == "pong", $"Expected WS pong, got {pong?.Type}");

        // Trigger a server-side write and assert data_changed arrives live over WS
        await serverRepo.CreateTaskAsync(new TaskItem
        {
            Title = "WS实时推送验证任务",
            TriggerType = TriggerType.Inbox
        });

        WsServerMessage? changed = await ReceiveWsMessageAsync(ws, cts.Token);
        Assert(changed is not null && changed.Type == "data_changed", $"Expected WS data_changed, got {changed?.Type}");

        await ws.CloseAsync(WebSocketCloseStatus.NormalClosure, "verified", cts.Token);
        Console.WriteLine("[sync-fuzzer] Verified /api/v1/ws auth, hello, ping/pong, and live data_changed push.");
    }

    private static async Task<WsServerMessage?> ReceiveWsMessageAsync(ClientWebSocket ws, CancellationToken ct)
    {
        byte[] buffer = new byte[4096];
        using var ms = new MemoryStream();
        while (true)
        {
            WebSocketReceiveResult result = await ws.ReceiveAsync(buffer, ct);
            if (result.MessageType == WebSocketMessageType.Close)
            {
                return null;
            }

            ms.Write(buffer, 0, result.Count);
            if (result.EndOfMessage)
            {
                break;
            }
        }

        return JsonSerializer.Deserialize(ms.ToArray(), SyncJsonContext.Default.WsServerMessage);
    }

    private static async Task ExecuteRandomMutationAsync(
        TodoRepository repo,
        Random rng,
        long nowMs,
        string[] tagNames,
        FuzzStats stats)
    {
        stats.Mutations++;
        int op = rng.Next(100);

        IReadOnlyList<TaskWithTags> allTasks = await repo.GetTasksAsync(includeArchived: true);
        IReadOnlyList<TagItem> allTags = await repo.GetTagsAsync();

        if (op < 22 || allTasks.Count == 0)
        {
            // Create random task across all 8 trigger types
            TriggerType tt = (TriggerType)rng.Next(8);
            var task = new TaskItem
            {
                Title = $"任务-{tt.ToWireString()}-{rng.Next(10000)}",
                Notes = rng.NextDouble() < 0.5 ? $"备注内容 {rng.Next(999)}" : string.Empty,
                TriggerType = tt,
                AckMode = (AckMode)rng.Next(3),
                CalendarMode = (CalendarMode)rng.Next(3),
                Timezone = "Asia/Shanghai"
            };

            switch (tt)
            {
                case TriggerType.Once:
                    task.DueAtMs = nowMs + (rng.Next(1, 72) * 3_600_000L);
                    break;
                case TriggerType.RRule:
                    task.DueAtMs = nowMs + 3_600_000L;
                    task.RRule = rng.Next(2) == 0 ? "FREQ=DAILY;COUNT=4" : "FREQ=WEEKLY;BYDAY=MO,WE,FR;COUNT=4";
                    break;
                case TriggerType.Interval:
                    task.IntervalDays = rng.Next(1, 14);
                    task.TimeOfDayMinutes = 540;
                    task.DueAtMs = nowMs + 7_200_000L;
                    break;
                case TriggerType.Timer:
                    task.TimerMinutes = rng.Next(1, 60);
                    task.AckMode = AckMode.Confirm;
                    break;
                case TriggerType.Deadline:
                    task.DueAtMs = nowMs + 5 * 86_400_000L;
                    task.SetLeadReminders([1440, 120]);
                    break;
                case TriggerType.Lunar:
                    task.LunarMonth = rng.Next(1, 13);
                    task.LunarDay = rng.Next(1, 29);
                    task.TimeOfDayMinutes = 600;
                    break;
                case TriggerType.Workday:
                    task.TimeOfDayMinutes = 510;
                    break;
                case TriggerType.Inbox:
                    break;
            }

            if (rng.NextDouble() < 0.4)
            {
                task.SetSubtasks([
                    new SubtaskItem(UuidV7Generator.Shared.NextString(), "子步骤A", false, 0),
                    new SubtaskItem(UuidV7Generator.Shared.NextString(), "子步骤B", false, 1)
                ]);
            }

            List<string>? attachTags = allTags.Count > 0 && rng.NextDouble() < 0.5
                ? [allTags[rng.Next(allTags.Count)].Id]
                : null;

            await repo.CreateTaskAsync(task, attachTags, nowMs: nowMs);
            return;
        }

        if (op < 38)
        {
            // Edit title / notes / subtasks / tags on an existing task
            TaskWithTags picked = allTasks[rng.Next(allTasks.Count)];
            TaskItem task = picked.Task;
            task.Title = $"{task.Title.Split('#')[0]}#v{rng.Next(100)}";
            task.Notes = $"更新于 {nowMs}";
            List<string>? newTagIds = allTags.Count > 0 && rng.NextDouble() < 0.6
                ? [allTags[rng.Next(allTags.Count)].Id]
                : [];
            await repo.UpdateTaskAsync(task, newTagIds, nowMs: nowMs);
            return;
        }

        if (op < 48)
        {
            // Create a tag (deliberately reusing shared Chinese names across offline peers!)
            string name = tagNames[rng.Next(tagNames.Length)];
            string color = rng.Next(3) switch { 0 => "#2563EB", 1 => "#16A34A", _ => "#EA580C" };
            await repo.CreateOrGetTagAsync(name, color, nowMs: nowMs);
            return;
        }

        if (op < 55 && allTags.Count > 0)
        {
            // Soft-delete a tag
            TagItem tag = allTags[rng.Next(allTags.Count)];
            await repo.SoftDeleteTagAsync(tag.Id, nowMs: nowMs);
            return;
        }

        if (op < 63)
        {
            // Start a timer template if any exists
            TaskWithTags? timerTask = allTasks.FirstOrDefault(t => t.Task.TriggerType == TriggerType.Timer && !t.Task.Archived);
            if (timerTask is not null)
            {
                await repo.StartTimerAsync(timerTask.Task.Id, nowMs: nowMs);
                return;
            }
        }

        if (op < 84)
        {
            // Mutate an occurrence (done / skip / snooze / fire / reopen)
            TaskWithTags? withOcc = allTasks
                .Where(t => t.NextActiveOccurrence is not null)
                .OrderBy(_ => rng.Next())
                .FirstOrDefault();

            if (withOcc?.NextActiveOccurrence is not null)
            {
                string occId = withOcc.NextActiveOccurrence.Id;
                int occOp = rng.Next(5);
                switch (occOp)
                {
                    case 0:
                        await repo.MarkDoneAsync(occId, nowMs: nowMs);
                        break;
                    case 1:
                        await repo.MarkSkippedAsync(occId, nowMs: nowMs);
                        break;
                    case 2:
                        await repo.SnoozeOccurrenceAsync(occId, nowMs + 600_000L, nowMs: nowMs, snoozeMinutes: 10);
                        break;
                    case 3:
                        await repo.ProcessFireAsync(occId, firedAtMs: nowMs);
                        break;
                    default:
                        await repo.MarkDoneAsync(occId, nowMs: nowMs);
                        await repo.ReopenOccurrenceAsync(occId, nowMs: nowMs + 50L);
                        break;
                }

                return;
            }
        }

        if (op < 92)
        {
            // S-03 fuzzing: reschedule A -> B -> A tombstone resurrection, or toggle subtask / archive-unarchive
            TaskWithTags picked = allTasks[rng.Next(allTasks.Count)];
            if (picked.Task.TriggerType is TriggerType.Once or TriggerType.Deadline &&
                picked.Task.DueAtMs.HasValue && !picked.Task.Archived && rng.Next(2) == 0)
            {
                long originalDue = picked.Task.DueAtMs.Value;
                long altDue = originalDue + 7_200_000L;
                picked.Task.DueAtMs = altDue;
                await repo.UpdateTaskAsync(picked.Task, nowMs: nowMs);
                picked.Task.DueAtMs = originalDue;
                await repo.UpdateTaskAsync(picked.Task, nowMs: nowMs + 100L);
                return;
            }

            IReadOnlyList<SubtaskItem> subtasks = picked.Task.GetSubtasks();
            if (subtasks.Count > 0)
            {
                await repo.ToggleSubtaskAsync(picked.Task.Id, subtasks[0].Id, nowMs: nowMs);
            }
            else
            {
                await repo.SetTaskArchivedAsync(picked.Task.Id, !picked.Task.Archived, nowMs: nowMs);
            }

            return;
        }

        // Soft-delete task tombstone
        TaskWithTags toDelete = allTasks[rng.Next(allTasks.Count)];
        await repo.SoftDeleteTaskAsync(toDelete.Task.Id, nowMs: nowMs);
    }

    private static async Task ConvergeAndAssertAllPeersAsync(
        TodoRepository serverRepo,
        List<SimulatedClientPeer> clients,
        FuzzStats stats,
        string label)
    {
        // Two passes ensure changes pushed by client #N propagate back to clients #1..#(N-1)
        for (int pass = 0; pass < 2; pass++)
        {
            foreach (SimulatedClientPeer client in clients)
            {
                await client.SyncAsync(stats);
            }
        }

        (_, string serverDigest, SyncChangeset serverDump) = await serverRepo.ExportChangesSinceAsync(0, full: true);

        foreach (SimulatedClientPeer client in clients)
        {
            (_, string clientDigest, SyncChangeset clientDump) = await client.Repository.ExportChangesSinceAsync(0, full: true);
            Assert(
                string.Equals(serverDigest, clientDigest, StringComparison.Ordinal),
                $"[{label}] Digest mismatch! server={serverDigest}, {client.DeviceName}={clientDigest}");

            AssertChangesetEqual(serverDump, clientDump, $"{label}:{client.DeviceName}");
        }

        Console.WriteLine(
            $"  [checkpoint {label}] All {clients.Count + 1} peers converged — " +
            $"tasks={serverDump.Tasks.Count}, occs={serverDump.Occurrences.Count}, " +
            $"tags={serverDump.Tags.Count}, links={serverDump.TaskTags.Count}, logs={serverDump.ActionLogs.Count}, " +
            $"digest={serverDigest[..12]}...");
    }

    private static void AssertChangesetEqual(SyncChangeset expected, SyncChangeset actual, string context)
    {
        var expTasks = expected.Tasks.OrderBy(t => t.Id, StringComparer.Ordinal).ToList();
        var actTasks = actual.Tasks.OrderBy(t => t.Id, StringComparer.Ordinal).ToList();
        Assert(expTasks.SequenceEqual(actTasks), $"[{context}] Tasks mismatch: expected {expTasks.Count}, actual {actTasks.Count}");

        var expOccs = expected.Occurrences.OrderBy(o => o.Id, StringComparer.Ordinal).ToList();
        var actOccs = actual.Occurrences.OrderBy(o => o.Id, StringComparer.Ordinal).ToList();
        Assert(expOccs.SequenceEqual(actOccs), $"[{context}] Occurrences mismatch: expected {expOccs.Count}, actual {actOccs.Count}");

        var expTags = expected.Tags.OrderBy(t => t.Id, StringComparer.Ordinal).ToList();
        var actTags = actual.Tags.OrderBy(t => t.Id, StringComparer.Ordinal).ToList();
        Assert(expTags.SequenceEqual(actTags), $"[{context}] Tags mismatch: expected {expTags.Count}, actual {actTags.Count}");

        var expLinks = expected.TaskTags.OrderBy(l => l.TaskId, StringComparer.Ordinal).ThenBy(l => l.TagId, StringComparer.Ordinal).ToList();
        var actLinks = actual.TaskTags.OrderBy(l => l.TaskId, StringComparer.Ordinal).ThenBy(l => l.TagId, StringComparer.Ordinal).ToList();
        Assert(expLinks.SequenceEqual(actLinks), $"[{context}] TaskTags mismatch: expected {expLinks.Count}, actual {actLinks.Count}");

        var expLogs = expected.ActionLogs.OrderBy(a => a.Id, StringComparer.Ordinal).ToList();
        var actLogs = actual.ActionLogs.OrderBy(a => a.Id, StringComparer.Ordinal).ToList();
        Assert(expLogs.SequenceEqual(actLogs), $"[{context}] ActionLogs mismatch: expected {expLogs.Count}, actual {actLogs.Count}");
    }

    private static WebApplication BuildKestrelServer(
        string serverId,
        string serverName,
        SyncProtocolProcessor processor,
        AppDatabase serverDb,
        ConcurrentDictionary<string, WebSocket> wsClients)
    {
        WebApplicationBuilder builder = WebApplication.CreateSlimBuilder();
        builder.Logging.ClearProviders();
        builder.WebHost.ConfigureKestrel(options =>
        {
            options.AddServerHeader = false;
            options.Listen(IPAddress.Loopback, 0);
        });

        WebApplication app = builder.Build();
        app.UseWebSockets();

        app.MapGet("/api/v1/ping", (HttpContext ctx) =>
        {
            var payload = new PingResponse
            {
                App = ProtocolConstants.AppId,
                Protocol = ProtocolConstants.ProtocolVersion,
                DeviceId = serverId,
                DeviceName = serverName,
                Platform = ProtocolConstants.PlatformWindows,
                ServerTime = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds()
            };
            ctx.Response.ContentType = "application/json; charset=utf-8";
            return ctx.Response.WriteAsync(JsonSerializer.Serialize(payload, ProtocolJsonContext.Default.PingResponse));
        });

        app.MapPost("/api/v1/pair", ctx => DispatchAsync(ctx, processor.HandlePairAsync));
        app.MapPost("/api/v1/sync/pull", ctx => DispatchAsync(ctx, processor.HandlePullAsync));
        app.MapPost("/api/v1/sync/push", ctx => DispatchAsync(ctx, processor.HandlePushAsync));

        app.Map("/api/v1/ws", async ctx =>
        {
            if (!ctx.WebSockets.IsWebSocketRequest)
            {
                ctx.Response.StatusCode = 400;
                return;
            }

            string pathAndQuery = (ctx.Request.Path.Value ?? "/api/v1/ws") + ctx.Request.QueryString.Value;
            WsAuthResult auth = await processor.VerifyWebSocketUpgradeAsync(
                pathAndQuery,
                ctx.Request.Headers[SyncCrypto.HeaderDevice].FirstOrDefault(),
                ctx.Request.Headers[SyncCrypto.HeaderTimestamp].FirstOrDefault(),
                ctx.Request.Headers[SyncCrypto.HeaderSignature].FirstOrDefault(),
                ctx.RequestAborted);

            if (!auth.IsAuthenticated || auth.Peer is null)
            {
                ctx.Response.StatusCode = auth.FailureStatusCode;
                if (auth.FailureBody is not null)
                {
                    await ctx.Response.Body.WriteAsync(auth.FailureBody, ctx.RequestAborted);
                }

                return;
            }

            using WebSocket socket = await ctx.WebSockets.AcceptWebSocketAsync();
            string peerId = auth.Peer.DeviceId;
            wsClients[peerId] = socket;
            try
            {
                long seq = await serverDb.GetCurrentLocalSeqAsync(ctx.RequestAborted);
                var hello = new WsServerMessage
                {
                    Type = "hello",
                    ServerDeviceId = serverId,
                    ServerSeq = seq,
                    ServerTime = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds()
                };
                await socket.SendAsync(
                    JsonSerializer.SerializeToUtf8Bytes(hello, SyncJsonContext.Default.WsServerMessage),
                    WebSocketMessageType.Text,
                    true,
                    ctx.RequestAborted);

                byte[] buf = new byte[2048];
                while (socket.State == WebSocketState.Open && !ctx.RequestAborted.IsCancellationRequested)
                {
                    WebSocketReceiveResult recv = await socket.ReceiveAsync(buf, ctx.RequestAborted);
                    if (recv.MessageType == WebSocketMessageType.Close)
                    {
                        if (socket.State == WebSocketState.CloseReceived)
                        {
                            await socket.CloseOutputAsync(WebSocketCloseStatus.NormalClosure, "closed", ctx.RequestAborted);
                        }

                        break;
                    }

                    WsClientMessage? clientMsg = JsonSerializer.Deserialize(
                        buf.AsSpan(0, recv.Count),
                        SyncJsonContext.Default.WsClientMessage);
                    if (clientMsg?.Type == "ping")
                    {
                        var pong = new WsServerMessage
                        {
                            Type = "pong",
                            ServerTime = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds()
                        };
                        await socket.SendAsync(
                            JsonSerializer.SerializeToUtf8Bytes(pong, SyncJsonContext.Default.WsServerMessage),
                            WebSocketMessageType.Text,
                            true,
                            ctx.RequestAborted);
                    }
                }
            }
            finally
            {
                wsClients.TryRemove(peerId, out _);
            }
        });

        return app;
    }

    private static async Task DispatchAsync(
        HttpContext ctx,
        Func<SyncHttpRequest, CancellationToken, Task<SyncHttpResponse>> handler)
    {
        using var ms = new MemoryStream();
        await ctx.Request.Body.CopyToAsync(ms, ctx.RequestAborted);
        string pathAndQuery = (ctx.Request.Path.Value ?? "/") + ctx.Request.QueryString.Value;
        var req = new SyncHttpRequest(
            Method: ctx.Request.Method,
            PathAndQuery: pathAndQuery,
            DeviceIdHeader: ctx.Request.Headers[SyncCrypto.HeaderDevice].FirstOrDefault(),
            TimestampHeader: ctx.Request.Headers[SyncCrypto.HeaderTimestamp].FirstOrDefault(),
            SignatureHeader: ctx.Request.Headers[SyncCrypto.HeaderSignature].FirstOrDefault(),
            RawBody: ms.ToArray());

        SyncHttpResponse resp = await handler(req, ctx.RequestAborted);
        ctx.Response.StatusCode = resp.StatusCode;
        ctx.Response.ContentType = "application/json; charset=utf-8";
        foreach (var (k, v) in resp.Headers)
        {
            ctx.Response.Headers[k] = v;
        }

        await ctx.Response.Body.WriteAsync(resp.Body, ctx.RequestAborted);
    }

    private static int ExtractBoundPort(WebApplication app)
    {
        IServerAddressesFeature? feat = app.Services.GetRequiredService<IServer>().Features.Get<IServerAddressesFeature>();
        foreach (string addr in feat!.Addresses)
        {
            if (Uri.TryCreate(addr, UriKind.Absolute, out Uri? uri) && uri.Port > 0)
            {
                return uri.Port;
            }
        }

        throw new InvalidOperationException("Unable to determine bound Kestrel port.");
    }

    private static void Assert(bool condition, string message)
    {
        if (!condition)
        {
            throw new InvalidOperationException($"ASSERTION FAILED: {message}");
        }
    }

    private sealed class FuzzStats
    {
        public int Mutations { get; set; }
        public int SyncCycles { get; set; }
        public int FullFallbacks { get; set; }
        public int InjectedDrifts { get; set; }
    }

    private sealed record SyncRunReport(int PulledRows, int PushedRows, bool UsedFullFallback);

    private sealed class SimulatedClientPeer
    {
        private readonly HttpClient _http;
        private long _lastPulledServerSeq;
        private long _lastPushedLocalSeq;

        public string DeviceId { get; }
        public string DeviceName { get; }
        public long ClockSkewMs { get; }
        public AppDatabase Database { get; }
        public TodoRepository Repository { get; }
        public byte[] HmacKey { get; private set; } = [];
        public byte[] EncKey { get; private set; } = [];
        public string ServerDeviceId { get; private set; } = string.Empty;

        public SimulatedClientPeer(
            string deviceId,
            string deviceName,
            long clockSkewMs,
            AppDatabase database,
            TodoRepository repository,
            HttpClient http)
        {
            DeviceId = deviceId;
            DeviceName = deviceName;
            ClockSkewMs = clockSkewMs;
            Database = database;
            Repository = repository;
            _http = http;
        }

        public async Task PairAsync(PairingUri uri)
        {
            byte[] secret = uri.GetSecretBytes();
            (HmacKey, EncKey) = SyncCrypto.DeriveKeys(secret);

            var req = new PairRequest
            {
                PairingToken = uri.Token,
                DeviceId = DeviceId,
                DeviceName = DeviceName,
                Platform = ProtocolConstants.PlatformAndroid
            };

            PairResponse resp = await SendEncryptedPostAsync(
                "/api/v1/pair",
                req,
                SyncJsonContext.Default.PairRequest,
                SyncJsonContext.Default.PairResponse);

            Assert(resp.Paired && resp.ServerDeviceId == uri.ServerDeviceId, "Pair response mismatch");
            ServerDeviceId = resp.ServerDeviceId;
        }

        public async Task<int> TryPairReplayAsync(PairingUri uri)
        {
            var req = new PairRequest
            {
                PairingToken = uri.Token,
                DeviceId = DeviceId,
                DeviceName = DeviceName,
                Platform = ProtocolConstants.PlatformAndroid
            };

            long ts = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds() + ClockSkewMs;
            byte[] pt = JsonSerializer.SerializeToUtf8Bytes(req, SyncJsonContext.Default.PairRequest);
            EncryptedEnvelope env = SyncCrypto.EncryptEnvelope(EncKey, DeviceId, ts, pt);
            byte[] envBytes = JsonSerializer.SerializeToUtf8Bytes(env, SyncJsonContext.Default.EncryptedEnvelope);
            string sig = SyncCrypto.Sign(HmacKey, "POST", "/api/v1/pair", DeviceId, ts, envBytes);

            using var msg = new HttpRequestMessage(HttpMethod.Post, "/api/v1/pair");
            msg.Headers.Add(SyncCrypto.HeaderDevice, DeviceId);
            msg.Headers.Add(SyncCrypto.HeaderTimestamp, ts.ToString(CultureInfo.InvariantCulture));
            msg.Headers.Add(SyncCrypto.HeaderSignature, sig);
            msg.Content = new ByteArrayContent(envBytes);
            msg.Content.Headers.ContentType = new System.Net.Http.Headers.MediaTypeHeaderValue("application/json");

            using HttpResponseMessage resp = await _http.SendAsync(msg);
            return (int)resp.StatusCode;
        }

        public void InjectCursorDrift()
        {
            // Simulate stale/over-advanced cursors to verify digest check triggers full-sync fallback.
            _lastPulledServerSeq += 500;
            _lastPushedLocalSeq += 500;
        }

        public async Task<SyncRunReport> SyncAsync(FuzzStats stats)
        {
            stats.SyncCycles++;
            int pulledTotal = 0;
            int pushedTotal = 0;
            bool usedFull = false;

            // 1. Incremental pull
            (_, string localDigestBefore) = await Repository.ComputeDigestAsync();
            SyncPullResponse pullResp = await SendEncryptedPostAsync(
                "/api/v1/sync/pull",
                new SyncPullRequest
                {
                    SinceSeq = _lastPulledServerSeq,
                    ClientDigest = localDigestBefore,
                    Full = false
                },
                SyncJsonContext.Default.SyncPullRequest,
                SyncJsonContext.Default.SyncPullResponse);

            pulledTotal += pullResp.Changes.TotalCount;
            if (!pullResp.Changes.IsEmpty)
            {
                await Repository.MergeRemoteChangesAsync(pullResp.Changes, originDeviceId: ServerDeviceId);
            }

            _lastPulledServerSeq = pullResp.ServerSeq;
            string latestServerDigest = pullResp.ServerDigest;

            // 2. Push local changes if any (or if digest differs)
            (long currentLocalSeq, string localDigestAfterPull, SyncChangeset localChanges) =
                await Repository.ExportChangesSinceAsync(_lastPushedLocalSeq, full: false);

            if (!localChanges.IsEmpty)
            {
                pushedTotal += localChanges.TotalCount;
                SyncPushResponse pushResp = await SendEncryptedPostAsync(
                    "/api/v1/sync/push",
                    new SyncPushRequest
                    {
                        ClientSeq = currentLocalSeq,
                        ClientDigest = localDigestAfterPull,
                        Changes = localChanges
                    },
                    SyncJsonContext.Default.SyncPushRequest,
                    SyncJsonContext.Default.SyncPushResponse);

                _lastPushedLocalSeq = currentLocalSeq;
                if (pushResp.PrePushServerSeq == _lastPulledServerSeq)
                {
                    _lastPulledServerSeq = pushResp.ServerSeq;
                }

                latestServerDigest = pushResp.ServerDigest;
            }

            // 3. Digest verification -> Full-sync fallback if still mismatched
            (_, string digestNow) = await Repository.ComputeDigestAsync();
            if (!string.Equals(digestNow, latestServerDigest, StringComparison.OrdinalIgnoreCase))
            {
                usedFull = true;
                stats.FullFallbacks++;

                SyncPullResponse fullPull = await SendEncryptedPostAsync(
                    "/api/v1/sync/pull",
                    new SyncPullRequest { SinceSeq = 0, ClientDigest = digestNow, Full = true },
                    SyncJsonContext.Default.SyncPullRequest,
                    SyncJsonContext.Default.SyncPullResponse);

                pulledTotal += fullPull.Changes.TotalCount;
                if (!fullPull.Changes.IsEmpty)
                {
                    await Repository.MergeRemoteChangesAsync(fullPull.Changes, originDeviceId: ServerDeviceId);
                }

                _lastPulledServerSeq = fullPull.ServerSeq;

                (long fullLocalSeq, string fullLocalDigest, SyncChangeset allLocal) =
                    await Repository.ExportChangesSinceAsync(0, full: true);

                pushedTotal += allLocal.TotalCount;
                SyncPushResponse fullPush = await SendEncryptedPostAsync(
                    "/api/v1/sync/push",
                    new SyncPushRequest
                    {
                        ClientSeq = fullLocalSeq,
                        ClientDigest = fullLocalDigest,
                        Changes = allLocal
                    },
                    SyncJsonContext.Default.SyncPushRequest,
                    SyncJsonContext.Default.SyncPushResponse);

                _lastPushedLocalSeq = fullLocalSeq;
                if (fullPush.PrePushServerSeq == _lastPulledServerSeq)
                {
                    _lastPulledServerSeq = fullPush.ServerSeq;
                }
            }

            return new SyncRunReport(pulledTotal, pushedTotal, usedFull);
        }

        private async Task<TResp> SendEncryptedPostAsync<TReq, TResp>(
            string path,
            TReq payload,
            JsonTypeInfo<TReq> reqType,
            JsonTypeInfo<TResp> respType)
        {
            long ts = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds() + ClockSkewMs;
            byte[] pt = JsonSerializer.SerializeToUtf8Bytes(payload, reqType);
            EncryptedEnvelope env = SyncCrypto.EncryptEnvelope(EncKey, DeviceId, ts, pt);
            byte[] envBytes = JsonSerializer.SerializeToUtf8Bytes(env, SyncJsonContext.Default.EncryptedEnvelope);
            string sig = SyncCrypto.Sign(HmacKey, "POST", path, DeviceId, ts, envBytes);

            using var msg = new HttpRequestMessage(HttpMethod.Post, path);
            msg.Headers.Add(SyncCrypto.HeaderDevice, DeviceId);
            msg.Headers.Add(SyncCrypto.HeaderTimestamp, ts.ToString(CultureInfo.InvariantCulture));
            msg.Headers.Add(SyncCrypto.HeaderSignature, sig);
            msg.Content = new ByteArrayContent(envBytes);
            msg.Content.Headers.ContentType = new System.Net.Http.Headers.MediaTypeHeaderValue("application/json");

            using HttpResponseMessage resp = await _http.SendAsync(msg);
            byte[] rawResp = await resp.Content.ReadAsByteArrayAsync();
            Assert((int)resp.StatusCode == 200, $"HTTP {(int)resp.StatusCode} on {path}: {Encoding.UTF8.GetString(rawResp)}");

            string respDevice = resp.Headers.GetValues(SyncCrypto.HeaderDevice).First();
            long respTs = long.Parse(resp.Headers.GetValues(SyncCrypto.HeaderTimestamp).First(), CultureInfo.InvariantCulture);
            string respSig = resp.Headers.GetValues(SyncCrypto.HeaderSignature).First();

            Assert(
                SyncCrypto.VerifySignature(HmacKey, "RESP", path, respDevice, respTs, rawResp, respSig),
                $"Response HMAC verification failed on {path}");

            EncryptedEnvelope? respEnv = JsonSerializer.Deserialize(rawResp, SyncJsonContext.Default.EncryptedEnvelope);
            Assert(respEnv is not null, $"Invalid EncryptedEnvelope on {path}");

            byte[] respPlain = SyncCrypto.DecryptEnvelope(EncKey, respDevice, respTs, respEnv!);
            TResp? decoded = JsonSerializer.Deserialize(respPlain, respType);
            Assert(decoded is not null, $"Failed to decode response DTO on {path}");
            return decoded!;
        }
    }
}
