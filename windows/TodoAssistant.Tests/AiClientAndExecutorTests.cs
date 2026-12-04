using System.Net;
using System.Text;
using System.Text.Json;
using TodoAssistant.Core.Ai;
using TodoAssistant.Core.Clock;
using TodoAssistant.Core.Data;
using TodoAssistant.Core.Models;
using TodoAssistant.Core.Recurrence;
using TodoAssistant.Core.Settings;
using Xunit;

namespace TodoAssistant.Tests;

public sealed class AiClientAndExecutorTests : IDisposable
{
    private readonly string _tempDir;

    public AiClientAndExecutorTests()
    {
        _tempDir = Path.Combine(Path.GetTempPath(), $"TodoAssistant_M4Tests_{Guid.NewGuid():N}");
        Directory.CreateDirectory(_tempDir);
    }

    public void Dispose()
    {
        try
        {
            if (Directory.Exists(_tempDir))
            {
                Directory.Delete(_tempDir, recursive: true);
            }
        }
        catch
        {
            // Ignore temp cleanup races on Windows.
        }
    }

    // =========================================================================
    // LlmTodoClient Tests
    // =========================================================================

    [Fact]
    public async Task LlmTodoClient_ParsesToolCalls_NormalizesRRule_AndInjectsRichSystemPrompt()
    {
        // Use 2026-04-28 (within 14 days of Labor Day 2026-05-01..05-05 & makeup workday 2026-05-09 in holidays_cn.json)
        long nowMs = TestVectorPaths.ParseIsoToUtcMs("2026-04-28T10:00:00+08:00");
        HttpRequestMessage? capturedReq = null;
        string? capturedBody = null;

        var handler = new StubHttpMessageHandler(async (req, ct) =>
        {
            capturedReq = req;
            capturedBody = req.Content is null ? null : await req.Content.ReadAsStringAsync(ct);

            string responseJson = """
            {
              "id": "chatcmpl-test-1",
              "choices": [
                {
                  "index": 0,
                  "message": {
                    "role": "assistant",
                    "content": "已为您规划每周三倒垃圾和删除旧任务。",
                    "tool_calls": [
                      {
                        "id": "call_1",
                        "type": "function",
                        "function": {
                          "name": "create_task",
                          "arguments": "{\"title\":\"倒垃圾\",\"triggerType\":\"rrule\",\"rrule\":\"RRULE:FREQ=WEEKLY;BYDAY=WE\",\"dueAtIso\":\"2026-04-29T20:00:00+08:00\",\"ackMode\":\"confirm\",\"tags\":[\"家务\"]}"
                        }
                      },
                      {
                        "id": "call_2",
                        "type": "function",
                        "function": {
                          "name": "delete_task",
                          "arguments": "{\"taskTitleHint\":\"旧测试任务\",\"reason\":\"不再需要\"}"
                        }
                      }
                    ]
                  }
                }
              ]
            }
            """;

            return new HttpResponseMessage(HttpStatusCode.OK)
            {
                Content = new StringContent(responseJson, Encoding.UTF8, "application/json")
            };
        });

        using var httpClient = new HttpClient(handler);
        var client = new LlmTodoClient(httpClient, HolidayCalendar.Default);

        var context = new AiContextSnapshot(
            NowMs: nowMs,
            Timezone: "Asia/Shanghai",
            ActiveTasks: [new AiTaskSummary("task-1", "旧测试任务", TriggerType.Once, null, nowMs + 3_600_000L, AckMode.Notify)],
            ActiveOccurrences: [new AiOccurrenceSummary("occ-1", "task-1", "旧测试任务", OccurrenceState.Pending, nowMs + 3_600_000L, null)],
            ExistingTimerTitles: ["洗衣服"]);

        var config = new AiRuntimeConfig(
            LlmBaseUrl: "https://api.deepseek.com/v1/",
            LlmModel: "deepseek-flash",
            PreferOfflineAiParser: false);

        AiPlanResult plan = await client.PlanAsync("每周三晚上8点倒垃圾，要确认，顺便删掉旧测试任务", context, config, "sk-test-token-value");

        Assert.NotNull(capturedReq);
        Assert.Equal("https://api.deepseek.com/v1/chat/completions", capturedReq!.RequestUri!.ToString());
        Assert.Equal("Bearer", capturedReq.Headers.Authorization?.Scheme);
        Assert.Equal("sk-test-token-value", capturedReq.Headers.Authorization?.Parameter);

        Assert.NotNull(capturedBody);
        using (JsonDocument reqDoc = JsonDocument.Parse(capturedBody!))
        {
            Assert.Equal("deepseek-flash", reqDoc.RootElement.GetProperty("model").GetString());
            Assert.Equal(7, reqDoc.RootElement.GetProperty("tools").GetArrayLength());

            string sysPrompt = reqDoc.RootElement.GetProperty("messages")[0].GetProperty("content").GetString()!;
            Assert.Contains("2026-04-28T10:00:00+08:00", sysPrompt);
            Assert.Contains("星期二", sysPrompt);
            Assert.Contains("农历", sysPrompt);
            Assert.Contains("2026-05-01", sysPrompt); // Labor day holiday in upcoming 14 days
            Assert.Contains("2026-05-09", sysPrompt); // Makeup workday in upcoming 14 days
            Assert.Contains("旧测试任务", sysPrompt);
            Assert.Contains("洗衣服", sysPrompt);
        }

        Assert.False(plan.UsedOfflineFallback);
        Assert.Equal("deepseek-flash", plan.ModelUsed);
        Assert.Equal(2, plan.Operations.Count);

        AiOperation op0 = plan.Operations[0];
        Assert.Equal(AiOperationKind.CreateTask, op0.Kind);
        Assert.Equal(AiActionRisk.Normal, op0.Risk);
        Assert.Equal("FREQ=WEEKLY;BYDAY=WE", op0.RRule); // RRULE: prefix stripped!
        Assert.Equal(AckMode.Confirm, op0.AckMode);
        Assert.Equal(["家务"], op0.Tags);

        AiOperation op1 = plan.Operations[1];
        Assert.Equal(AiOperationKind.DeleteTask, op1.Kind);
        Assert.Equal(AiActionRisk.Destructive, op1.Risk);
        Assert.Equal("旧测试任务", op1.TaskTitleHint);
    }

    [Fact]
    public async Task LlmTodoClient_FallsBackToOffline_OnHttpError_AndNetworkError_AndBlankKey()
    {
        long nowMs = TestVectorPaths.ParseIsoToUtcMs("2026-11-29T10:00:00+08:00");
        var context = new AiContextSnapshot(nowMs, "Asia/Shanghai", [], [], ["洗衣服"]);
        var config = new AiRuntimeConfig(LlmBaseUrl: "https://api.deepseek.com", LlmModel: "deepseek-flash");

        // 1. Blank API key -> offline fallback without calling network
        int callCount = 0;
        var countingHandler = new StubHttpMessageHandler((_, _) =>
        {
            callCount++;
            return Task.FromResult(new HttpResponseMessage(HttpStatusCode.InternalServerError));
        });
        using var http1 = new HttpClient(countingHandler);
        var client1 = new LlmTodoClient(http1);

        AiPlanResult blankKeyPlan = await client1.PlanAsync("明天下午3点开会", context, config, apiKey: "");
        Assert.Equal(0, callCount);
        Assert.True(blankKeyPlan.UsedOfflineFallback);
        Assert.False(string.IsNullOrWhiteSpace(blankKeyPlan.FallbackReason));
        Assert.Single(blankKeyPlan.Operations);
        Assert.Equal("开会", blankKeyPlan.Operations[0].Title);

        // 2. HTTP 500 -> automatic fallback
        AiPlanResult httpErrorPlan = await client1.PlanAsync("明天下午3点开会", context, config, apiKey: "sk-dummy");
        Assert.Equal(1, callCount);
        Assert.True(httpErrorPlan.UsedOfflineFallback);
        Assert.Contains("500", httpErrorPlan.FallbackReason);
        Assert.Single(httpErrorPlan.Operations);
        Assert.Equal("2026-11-30T15:00:00+08:00", httpErrorPlan.Operations[0].DueAtIso);

        // 3. Network exception -> automatic fallback
        var throwingHandler = new StubHttpMessageHandler((_, _) => throw new HttpRequestException("Simulated DNS failure"));
        using var http2 = new HttpClient(throwingHandler);
        var client2 = new LlmTodoClient(http2);

        AiPlanResult netErrorPlan = await client2.PlanAsync("10分钟后关火，强提醒", context, config, apiKey: "sk-dummy");
        Assert.True(netErrorPlan.UsedOfflineFallback);
        Assert.Contains("Simulated DNS failure", netErrorPlan.FallbackReason);
        Assert.Single(netErrorPlan.Operations);
        Assert.Equal(AckMode.Alarm, netErrorPlan.Operations[0].AckMode);

        // 4. PreferOfflineAiParser = true -> skips network even with key
        int callCountOffline = 0;
        var offlineHandler = new StubHttpMessageHandler((_, _) =>
        {
            callCountOffline++;
            return Task.FromResult(new HttpResponseMessage(HttpStatusCode.OK));
        });
        using var http3 = new HttpClient(offlineHandler);
        var client3 = new LlmTodoClient(http3);
        AiPlanResult preferOfflinePlan = await client3.PlanAsync(
            "今天有什么待办",
            context,
            config with { PreferOfflineAiParser = true },
            apiKey: "sk-dummy");
        Assert.Equal(0, callCountOffline);
        Assert.True(preferOfflinePlan.UsedOfflineFallback);
        Assert.Single(preferOfflinePlan.Operations);
        Assert.Equal(AiOperationKind.QueryTasks, preferOfflinePlan.Operations[0].Kind);
    }

    [Fact]
    public async Task LlmTodoClient_TestConnectionAsync_CallsModelsEndpointAndParsesModels()
    {
        HttpRequestMessage? captured = null;
        var handler = new StubHttpMessageHandler((req, _) =>
        {
            captured = req;
            return Task.FromResult(new HttpResponseMessage(HttpStatusCode.OK)
            {
                Content = new StringContent(
                    """{"object":"list","data":[{"id":"deepseek-flash"},{"id":"deepseek-v4-pro"}]}""",
                    Encoding.UTF8,
                    "application/json")
            });
        });

        using var http = new HttpClient(handler);
        var client = new LlmTodoClient(http);
        var config = new AiRuntimeConfig(LlmBaseUrl: "https://api.deepseek.com");

        LlmConnectionTestResult res = await client.TestConnectionAsync(config, "sk-verify-123");
        Assert.True(res.Success);
        Assert.NotNull(captured);
        Assert.Equal(HttpMethod.Get, captured!.Method);
        Assert.Equal("https://api.deepseek.com/v1/models", captured.RequestUri!.ToString());
        Assert.Equal("Bearer", captured.Headers.Authorization?.Scheme);
        Assert.Equal("sk-verify-123", captured.Headers.Authorization?.Parameter);
        Assert.NotNull(res.AvailableModels);
        Assert.Contains("deepseek-flash", res.AvailableModels!);
    }

    // =========================================================================
    // AsrClient Tests
    // =========================================================================

    [Theory]
    [InlineData("https://api.deepseek.com", "https://api.deepseek.com/v1/tools/asr")]
    [InlineData("https://api.deepseek.com/", "https://api.deepseek.com/v1/tools/asr")]
    [InlineData("https://api.deepseek.com/v1", "https://api.deepseek.com/v1/tools/asr")]
    [InlineData("https://api.deepseek.com/v1/", "https://api.deepseek.com/v1/tools/asr")]
    public void AsrClient_BuildDeepSeekAsrUrl_NormalizesTrailingSlashAndV1(string input, string expected)
    {
        Assert.Equal(expected, AsrClient.BuildDeepSeekAsrUrl(input));
    }

    [Fact]
    public async Task AsrClient_DeepSeekNative_PostsMultipartWavToToolsAsrAndParsesText()
    {
        byte[] fakeWav = Encoding.ASCII.GetBytes("RIFF____WAVEfmt data1234567890");
        string? capturedUrl = null;
        string? capturedAuth = null;
        string? capturedMultipartText = null;

        var handler = new StubHttpMessageHandler(async (req, ct) =>
        {
            capturedUrl = req.RequestUri?.ToString();
            capturedAuth = $"{req.Headers.Authorization?.Scheme} {req.Headers.Authorization?.Parameter}";
            capturedMultipartText = req.Content is null ? null : await req.Content.ReadAsStringAsync(ct);

            return new HttpResponseMessage(HttpStatusCode.OK)
            {
                Content = new StringContent(
                    """{"request_id":"req-99","text":"每周三晚上八点倒垃圾，需要确认","duration_ms":3200}""",
                    Encoding.UTF8,
                    "application/json")
            };
        });

        using var http = new HttpClient(handler);
        var client = new AsrClient(http);
        var config = new AiRuntimeConfig(
            LlmBaseUrl: "https://api.deepseek.com/v1",
            AsrProvider: AsrProvider.DeepSeek);

        AsrTranscriptionResult res = await client.TranscribeAsync(fakeWav, config, llmApiKey: "sk-ds-voice");

        Assert.Equal("https://api.deepseek.com/v1/tools/asr", capturedUrl);
        Assert.Equal("Bearer sk-ds-voice", capturedAuth);
        Assert.NotNull(capturedMultipartText);
        Assert.Contains("name=file", capturedMultipartText!.Replace("\"", string.Empty));
        Assert.Contains("speech.wav", capturedMultipartText);
        Assert.Contains("audio/wav", capturedMultipartText);
        Assert.Contains("RIFF____WAVEfmt data1234567890", capturedMultipartText);

        Assert.Equal("每周三晚上八点倒垃圾，需要确认", res.Text);
        Assert.Equal(3200, res.DurationMs);
        Assert.Equal("req-99", res.RequestId);
    }

    [Fact]
    public async Task AsrClient_OpenAiCompatible_PostsFileAndModelToAudioTranscriptions()
    {
        byte[] fakeWav = Encoding.ASCII.GetBytes("RIFFxxxxWAVEdata");
        string? capturedUrl = null;
        string? capturedAuth = null;
        string? capturedMultipartText = null;

        var handler = new StubHttpMessageHandler(async (req, ct) =>
        {
            capturedUrl = req.RequestUri?.ToString();
            capturedAuth = $"{req.Headers.Authorization?.Scheme} {req.Headers.Authorization?.Parameter}";
            capturedMultipartText = req.Content is null ? null : await req.Content.ReadAsStringAsync(ct);

            return new HttpResponseMessage(HttpStatusCode.OK)
            {
                Content = new StringContent("""{"text":"倒计时20分钟敷面膜"}""", Encoding.UTF8, "application/json")
            };
        });

        using var http = new HttpClient(handler);
        var client = new AsrClient(http);
        var config = new AiRuntimeConfig(
            AsrProvider: AsrProvider.OpenAiCompatible,
            AsrBaseUrl: "https://api.siliconflow.cn/v1/",
            AsrModel: "FunAudioLLM/SenseVoiceSmall");

        AsrTranscriptionResult res = await client.TranscribeAsync(
            fakeWav,
            config,
            llmApiKey: "sk-llm-unused",
            asrApiKey: "sk-asr-dedicated");

        Assert.Equal("https://api.siliconflow.cn/v1/audio/transcriptions", capturedUrl);
        Assert.Equal("Bearer sk-asr-dedicated", capturedAuth);
        Assert.NotNull(capturedMultipartText);
        Assert.Contains("speech.wav", capturedMultipartText!);
        Assert.Contains("FunAudioLLM/SenseVoiceSmall", capturedMultipartText);
        Assert.Equal("倒计时20分钟敷面膜", res.Text);
    }

    // =========================================================================
    // AiOperationExecutor Tests (Real SQLite WAL DB)
    // =========================================================================

    [Fact]
    public async Task Executor_CoversAllSevenOperationsAgainstSqliteRepository()
    {
        string dbPath = Path.Combine(_tempDir, "executor_test.db");
        var db = new AppDatabase(dbPath);
        var hlc = new HlcClock("01937480-0000-7000-8000-000000000042");
        var repo = new TodoRepository(db, hlc);
        await repo.InitializeAsync();

        var executor = new AiOperationExecutor(repo);
        var config = new AiRuntimeConfig();
        long nowMs = TestVectorPaths.ParseIsoToUtcMs("2026-11-29T10:00:00+08:00");
        const string tz = "Asia/Shanghai";

        // 1. create_task (with tags, subtasks, deadline + leads, interval, and timer template)
        AiExecutionSummary createSummary = await executor.ExecuteAsync(
            [
                new AiOperation(
                    Kind: AiOperationKind.CreateTask,
                    Risk: AiActionRisk.Normal,
                    Summary: "新建待办「交房租」",
                    Title: "交房租",
                    Notes: "转账给房东",
                    TriggerType: TriggerType.Deadline,
                    DueAtIso: "2026-11-29T18:00:00+08:00",
                    LeadReminders: [1440, 120],
                    AckMode: AckMode.Confirm,
                    Tags: ["财务", "重要"],
                    Subtasks: ["核对水电费", "保留转账截图"]),
                new AiOperation(
                    Kind: AiOperationKind.CreateTask,
                    Risk: AiActionRisk.Normal,
                    Summary: "新建间隔任务「换床单」",
                    Title: "换床单",
                    TriggerType: TriggerType.Interval,
                    DueAtIso: "2026-11-29T09:00:00+08:00",
                    IntervalDays: 7,
                    TimeOfDayMinutes: 540,
                    AckMode: AckMode.Notify),
                new AiOperation(
                    Kind: AiOperationKind.CreateTask,
                    Risk: AiActionRisk.Normal,
                    Summary: "新建逾期测试",
                    Title: "昨天未完成的报告",
                    TriggerType: TriggerType.Once,
                    DueAtIso: "2026-11-28T15:00:00+08:00",
                    AckMode: AckMode.Confirm),
                new AiOperation(
                    Kind: AiOperationKind.CreateTask,
                    Risk: AiActionRisk.Normal,
                    Summary: "新建计时模板「洗衣服」",
                    Title: "洗衣服",
                    TriggerType: TriggerType.Timer,
                    TimerMinutes: 45,
                    AckMode: AckMode.Confirm,
                    CalendarMode: CalendarMode.Off)
            ],
            config,
            nowMs: nowMs,
            timezone: tz);

        Assert.True(createSummary.AllSucceeded);
        Assert.Equal(4, createSummary.SuccessCount);

        string rentTaskId = createSummary.Items[0].AffectedTaskId!;
        TaskItem? rentTask = await repo.GetTaskByIdAsync(rentTaskId);
        Assert.NotNull(rentTask);
        Assert.Equal(TriggerType.Deadline, rentTask!.TriggerType);
        Assert.Equal([1440, 120], rentTask.GetLeadReminders());
        Assert.Equal(2, rentTask.GetSubtasks().Count);
        IReadOnlyList<TagItem> rentTags = await repo.GetTagsForTaskAsync(rentTaskId);
        Assert.Equal(2, rentTags.Count);
        Assert.Contains(rentTags, t => t.Name == "财务");
        Assert.Contains(rentTags, t => t.Name == "重要");

        // 2. update_task (match by title hint)
        AiExecutionSummary updateSummary = await executor.ExecuteAsync(
            [
                new AiOperation(
                    Kind: AiOperationKind.UpdateTask,
                    Risk: AiActionRisk.Normal,
                    Summary: "修改交房租",
                    TaskTitleHint: "交房租",
                    NewTitle: "交12月房租",
                    AckMode: AckMode.Alarm)
            ],
            config,
            nowMs: nowMs,
            timezone: tz);

        Assert.True(updateSummary.AllSucceeded);
        TaskItem? updatedRent = await repo.GetTaskByIdAsync(rentTaskId);
        Assert.Equal("交12月房租", updatedRent!.Title);
        Assert.Equal(AckMode.Alarm, updatedRent.AckMode);

        // 3. start_timer (existing template + ad-hoc template creation)
        AiExecutionSummary timerSummary = await executor.ExecuteAsync(
            [
                new AiOperation(
                    Kind: AiOperationKind.StartTimer,
                    Risk: AiActionRisk.Normal,
                    Summary: "启动洗衣服计时",
                    TaskTitleHint: "洗衣服"),
                new AiOperation(
                    Kind: AiOperationKind.StartTimer,
                    Risk: AiActionRisk.Normal,
                    Summary: "启动敷面膜20分钟",
                    TaskTitleHint: "敷面膜",
                    TimerMinutes: 20)
            ],
            config,
            nowMs: nowMs,
            timezone: tz);

        Assert.True(timerSummary.AllSucceeded);
        string washOccId = timerSummary.Items[0].AffectedOccurrenceId!;
        string maskTaskId = timerSummary.Items[1].AffectedTaskId!;
        TaskItem? maskTemplate = await repo.GetTaskByIdAsync(maskTaskId);
        Assert.NotNull(maskTemplate);
        Assert.Equal(TriggerType.Timer, maskTemplate!.TriggerType);
        Assert.Equal(20, maskTemplate.TimerMinutes);
        Assert.Equal(AckMode.Confirm, maskTemplate.AckMode);
        Assert.Equal(CalendarMode.Off, maskTemplate.CalendarMode);

        // 4. snooze_occurrence: extending active timer by +15 min extends from scheduledAtMs (45m + 15m = 60m!)
        OccurrenceWithTask? beforeExtend = await repo.GetOccurrenceWithTaskAsync(washOccId);
        long originalWashDue = beforeExtend!.Occurrence.ScheduledAtMs!.Value;

        AiExecutionSummary snoozeSummary = await executor.ExecuteAsync(
            [
                new AiOperation(
                    Kind: AiOperationKind.SnoozeOccurrence,
                    Risk: AiActionRisk.Normal,
                    Summary: "洗衣服延长15分钟",
                    TaskTitleHint: "洗衣服",
                    SnoozeMinutes: 15),
                new AiOperation(
                    Kind: AiOperationKind.SnoozeOccurrence,
                    Risk: AiActionRisk.Normal,
                    Summary: "房租推到明天",
                    TaskTitleHint: "交12月房租",
                    Preset: "tomorrow_morning")
            ],
            config,
            nowMs: nowMs,
            timezone: tz);

        Assert.True(snoozeSummary.AllSucceeded);
        OccurrenceWithTask? afterExtend = await repo.GetOccurrenceWithTaskAsync(washOccId);
        Assert.Equal(OccurrenceState.Snoozed, afterExtend!.Occurrence.State);
        Assert.Equal(originalWashDue + 15 * 60_000L, afterExtend.Occurrence.SnoozeUntilMs);

        // 5. complete_occurrence (done advances interval task; skip marks skipped)
        AiExecutionSummary completeSummary = await executor.ExecuteAsync(
            [
                new AiOperation(
                    Kind: AiOperationKind.CompleteOccurrence,
                    Risk: AiActionRisk.Normal,
                    Summary: "完成换床单",
                    TaskTitleHint: "换床单",
                    Action: "done"),
                new AiOperation(
                    Kind: AiOperationKind.CompleteOccurrence,
                    Risk: AiActionRisk.Normal,
                    Summary: "跳过敷面膜",
                    TaskTitleHint: "敷面膜",
                    Action: "skip")
            ],
            config,
            nowMs: nowMs,
            timezone: tz);

        Assert.True(completeSummary.AllSucceeded);
        string bedSheetTaskId = createSummary.Items[1].AffectedTaskId!;
        IReadOnlyList<Occurrence> bedSheetOccs = await repo.GetOccurrencesForTaskAsync(bedSheetTaskId);
        Assert.Equal(2, bedSheetOccs.Count); // Original Done + auto-generated +7d Pending
        Assert.Contains(bedSheetOccs, o => o.State == OccurrenceState.Done);
        Occurrence nextBedSheet = Assert.Single(bedSheetOccs, o => o.State == OccurrenceState.Pending);
        Assert.Equal(TestVectorPaths.ParseIsoToUtcMs("2026-12-06T09:00:00+08:00"), nextBedSheet.ScheduledAtMs);

        // 6. query_tasks (read-only: local_seq must NOT advance)
        (long seqBeforeQuery, _) = await repo.ComputeDigestAsync();
        AiExecutionSummary querySummary = await executor.ExecuteAsync(
            [
                new AiOperation(AiOperationKind.QueryTasks, AiActionRisk.Read, "查逾期", Scope: "overdue"),
                new AiOperation(AiOperationKind.QueryTasks, AiActionRisk.Read, "查今日", Scope: "today"),
                new AiOperation(AiOperationKind.QueryTasks, AiActionRisk.Read, "查计时", Scope: "timers"),
                new AiOperation(AiOperationKind.QueryTasks, AiActionRisk.Read, "搜索财务", Scope: "search", Keyword: "财务")
            ],
            config,
            nowMs: nowMs,
            timezone: tz);
        (long seqAfterQuery, _) = await repo.ComputeDigestAsync();

        Assert.True(querySummary.AllSucceeded);
        Assert.Equal(seqBeforeQuery, seqAfterQuery); // Strictly read-only!
        Assert.Contains(querySummary.Items[0].QueryMatches!, m => m.Title == "昨天未完成的报告");
        Assert.Contains(querySummary.Items[1].QueryMatches!, m => m.Title == "洗衣服");
        Assert.Contains(querySummary.Items[2].QueryMatches!, m => m.Title == "洗衣服");
        Assert.Contains(querySummary.Items[3].QueryMatches!, m => m.Title == "交12月房租");

        // 7. delete_task (soft-delete tombstone)
        AiExecutionSummary deleteSummary = await executor.ExecuteAsync(
            [
                new AiOperation(
                    Kind: AiOperationKind.DeleteTask,
                    Risk: AiActionRisk.Destructive,
                    Summary: "删除昨天未完成的报告",
                    TaskTitleHint: "昨天未完成的报告",
                    Reason: "测试清理")
            ],
            config,
            nowMs: nowMs,
            timezone: tz);

        Assert.True(deleteSummary.AllSucceeded);
        string deletedTaskId = createSummary.Items[2].AffectedTaskId!;
        Assert.Null(await repo.GetTaskByIdAsync(deletedTaskId, includeDeleted: false));
        TaskItem? tombstone = await repo.GetTaskByIdAsync(deletedTaskId, includeDeleted: true);
        Assert.NotNull(tombstone);
        Assert.True(tombstone!.Deleted);
    }

    // =========================================================================
    // AiSecretStore & SettingsStore Security Tests
    // =========================================================================

    [Fact]
    public void AiSecretStore_EncryptsKeysOnDisk_AndNeverWritesPlaintext()
    {
        const string fakeLlmKey = "sk-fake-deepseek-secret-key-9876543210";
        const string fakeAsrKey = "sk-fake-asr-secret-key-0123456789";

        var protector = new XorTestSecretProtector();
        var store = new AiSecretStore(protector, _tempDir);

        Assert.False(store.HasLlmApiKey());
        Assert.False(store.HasAsrApiKey());
        Assert.Equal(string.Empty, store.GetLlmApiKey());

        store.SaveLlmApiKey(fakeLlmKey);
        store.SaveAsrApiKey(fakeAsrKey);

        Assert.True(store.HasLlmApiKey());
        Assert.True(store.HasAsrApiKey());
        Assert.Equal(fakeLlmKey, store.GetLlmApiKey());
        Assert.Equal(fakeAsrKey, store.GetAsrApiKey());

        // Critical security check: raw on-disk file MUST NOT contain plaintext API keys!
        string rawDiskContent = File.ReadAllText(store.SecretsFilePath);
        Assert.DoesNotContain(fakeLlmKey, rawDiskContent, StringComparison.Ordinal);
        Assert.DoesNotContain(fakeAsrKey, rawDiskContent, StringComparison.Ordinal);
        Assert.DoesNotContain("sk-fake-", rawDiskContent, StringComparison.Ordinal);

        // Clear LLM key preserves ASR key
        store.ClearLlmApiKey();
        Assert.False(store.HasLlmApiKey());
        Assert.Equal(string.Empty, store.GetLlmApiKey());
        Assert.True(store.HasAsrApiKey());
        Assert.Equal(fakeAsrKey, store.GetAsrApiKey());

        // SettingsStore persists non-secret AI settings cleanly without any key field
        var settingsStore = new SettingsStore(_tempDir);
        AppSettings settings = settingsStore.LoadOrCreate();
        Assert.Equal("https://api.deepseek.com", settings.LlmBaseUrl);
        Assert.Equal("deepseek-flash", settings.LlmModel);
        Assert.Equal("deepseek", settings.AsrProvider);
        Assert.False(settings.PreferOfflineAiParser);

        settings.LlmModel = "deepseek-v4-pro";
        settings.AsrProvider = "openai_compatible";
        settings.AsrBaseUrl = "https://api.example.com/v1";
        settings.AsrModel = "FunAudioLLM/SenseVoiceSmall";
        settings.PreferOfflineAiParser = true;
        settingsStore.Save(settings);

        AppSettings reloaded = settingsStore.LoadOrCreate();
        Assert.Equal("deepseek-v4-pro", reloaded.LlmModel);
        Assert.Equal("openai_compatible", reloaded.AsrProvider);
        Assert.Equal("https://api.example.com/v1", reloaded.AsrBaseUrl);
        Assert.Equal("FunAudioLLM/SenseVoiceSmall", reloaded.AsrModel);
        Assert.True(reloaded.PreferOfflineAiParser);

        string rawSettingsJson = File.ReadAllText(settingsStore.SettingsFilePath);
        Assert.DoesNotContain("apiKey", rawSettingsJson, StringComparison.OrdinalIgnoreCase);
    }

    private sealed class StubHttpMessageHandler(
        Func<HttpRequestMessage, CancellationToken, Task<HttpResponseMessage>> responder) : HttpMessageHandler
    {
        protected override Task<HttpResponseMessage> SendAsync(HttpRequestMessage request, CancellationToken cancellationToken) =>
            responder(request, cancellationToken);
    }

    private sealed class XorTestSecretProtector : ISecretProtector
    {
        private const byte Mask = 0x5A;

        public byte[] Protect(byte[] plaintext)
        {
            byte[] output = new byte[plaintext.Length + 4];
            output[0] = 0xDE;
            output[1] = 0xAD;
            output[2] = 0xBE;
            output[3] = 0xEF;
            for (int i = 0; i < plaintext.Length; i++)
            {
                output[i + 4] = (byte)(plaintext[i] ^ Mask);
            }
            return output;
        }

        public byte[] Unprotect(byte[] ciphertext)
        {
            if (ciphertext.Length < 4)
            {
                throw new InvalidOperationException("Invalid test ciphertext.");
            }

            byte[] output = new byte[ciphertext.Length - 4];
            for (int i = 0; i < output.Length; i++)
            {
                output[i] = (byte)(ciphertext[i + 4] ^ Mask);
            }
            return output;
        }
    }
}
