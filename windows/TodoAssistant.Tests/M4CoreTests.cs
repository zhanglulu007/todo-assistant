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

public sealed class M4CoreTests : IDisposable
{
    private readonly string _tempDir;
    private readonly AppDatabase _db;
    private readonly HlcClock _hlc;
    private readonly TodoRepository _repo;

    private const string DeviceId = "0192f0c4-6f1e-7c3a-9b2d-4a5e6f708199";

    public M4CoreTests()
    {
        _tempDir = Path.Combine(Path.GetTempPath(), $"TodoAssistantM4CoreTests_{Guid.NewGuid():N}");
        Directory.CreateDirectory(_tempDir);
        _db = new AppDatabase(Path.Combine(_tempDir, "todoassistant.db"));
        _hlc = new HlcClock(DeviceId);
        _repo = new TodoRepository(_db, _hlc, new UuidV7Generator(), HolidayCalendar.Default);
    }

    public void Dispose()
    {
        try
        {
            SqliteConnection.ClearAllPools();
            if (Directory.Exists(_tempDir))
            {
                Directory.Delete(_tempDir, recursive: true);
            }
        }
        catch
        {
            // Ignore temp cleanup failure.
        }
    }

    // =========================================================================
    // F-30: Multi-Window QuietHoursEngine & M4 Settings Persistence
    // =========================================================================

    [Fact]
    public void QuietHoursEngine_MultiWindow_HandlesExtraLunchAndChainedWindows()
    {
        var policy = new QuietHoursPolicy(
            Enabled: true,
            StartMinutes: 23 * 60,     // 23:00 - 07:00
            EndMinutes: 7 * 60,
            AllowAlarmBypass: true,
            ExtraWindows:
            [
                new QuietHoursWindow(12 * 60 + 30, 14 * 60), // 12:30 - 14:00 lunch
                new QuietHoursWindow(13 * 60 + 30, 15 * 60)  // 13:30 - 15:00 overlapping chain
            ]);

        string tz = "Asia/Shanghai";
        long at1300 = TestVectorPaths.ParseIsoToUtcMs("2026-12-16T13:00:00+08:00");
        long at1430 = TestVectorPaths.ParseIsoToUtcMs("2026-12-16T14:30:00+08:00");
        long at1500 = TestVectorPaths.ParseIsoToUtcMs("2026-12-16T15:00:00+08:00");
        long at1000 = TestVectorPaths.ParseIsoToUtcMs("2026-12-16T10:00:00+08:00");

        Assert.True(QuietHoursEngine.IsInQuietHours(at1300, tz, policy));
        Assert.True(QuietHoursEngine.IsInQuietHours(at1430, tz, policy));
        Assert.False(QuietHoursEngine.IsInQuietHours(at1500, tz, policy));
        Assert.False(QuietHoursEngine.IsInQuietHours(at1000, tz, policy));

        // Overlapping 12:30-14:00 + 13:30-15:00 chains continuously until 15:00!
        Assert.Equal(at1500, QuietHoursEngine.ComputeQuietHoursEndMs(at1300, tz, policy));
        // Alarm bypass still applies in extra window
        Assert.False(QuietHoursEngine.ShouldSuppressNotification(at1300, tz, AckMode.Alarm, isLeadReminder: false, policy));
        Assert.True(QuietHoursEngine.ShouldSuppressNotification(at1300, tz, AckMode.Confirm, isLeadReminder: false, policy));
    }

    [Fact]
    public void SettingsStore_PersistsM4SettingsAndExtraQuietWindows()
    {
        var store = new SettingsStore(_tempDir);
        AppSettings settings = store.LoadOrCreate();

        settings.PlanSortOrder = "title";
        settings.AlarmLoopSound = "Alarm4";
        settings.AlarmRingDurationSeconds = 90;
        settings.PrivacyHideToastTitle = true;
        settings.CheckUpdatesEnabled = false;
        settings.HasCompletedOnboarding = true;
        settings.ExperimentalTrayPanel = false;
        settings.SetQuietHoursExtraWindows([new QuietHoursWindow(750, 840)]);
        store.Save(settings);

        AppSettings reloaded = store.LoadOrCreate();
        Assert.Equal("title", reloaded.PlanSortOrder);
        Assert.Equal("Alarm4", reloaded.AlarmLoopSound);
        Assert.Equal(90, reloaded.AlarmRingDurationSeconds);
        Assert.True(reloaded.PrivacyHideToastTitle);
        Assert.False(reloaded.CheckUpdatesEnabled);
        Assert.True(reloaded.HasCompletedOnboarding);
        Assert.False(reloaded.ExperimentalTrayPanel);

        IReadOnlyList<QuietHoursWindow> extras = reloaded.GetQuietHoursExtraWindows();
        Assert.Single(extras);
        Assert.Equal(750, extras[0].StartMinutes);
        Assert.Equal(840, extras[0].EndMinutes);
    }

    // =========================================================================
    // F-25: TimerEmojiGuesser & timer_template_meta Reorder / Duplicate
    // =========================================================================

    [Fact]
    public void TimerEmojiGuesser_MatchesAndroidCategoriesAndRespectsExplicitOverride()
    {
        Assert.Equal("🍅", TimerEmojiGuesser.Guess("番茄专注 25分钟"));
        Assert.Equal("☕", TimerEmojiGuesser.Guess("泡茶"));
        Assert.Equal("☕", TimerEmojiGuesser.Guess("手冲咖啡"));
        Assert.Equal("🧺", TimerEmojiGuesser.Guess("洗衣服"));
        Assert.Equal("😴", TimerEmojiGuesser.Guess("午间小憩"));
        Assert.Equal("🏃", TimerEmojiGuesser.Guess("拉伸放松"));
        Assert.Equal("⏱", TimerEmojiGuesser.Guess("自定义神秘倒计时"));
        Assert.Equal("🍳", TimerEmojiGuesser.Guess("番茄专注", explicitEmoji: "🍳"));
        Assert.Equal(12, TimerEmojiGuesser.CandidateEmojis.Length);
    }

    [Fact]
    public async Task TimerTemplatesMeta_EmojiReorderAndDuplicate_WorkAtomically()
    {
        await _repo.InitializeAsync();
        long now = TestVectorPaths.ParseIsoToUtcMs("2026-12-16T09:00:00+08:00");

        TaskItem t1 = await _repo.CreateTaskAsync(new TaskItem { Title = "泡茶", TriggerType = TriggerType.Timer, TimerMinutes = 5 }, nowMs: now);
        TaskItem t2 = await _repo.CreateTaskAsync(new TaskItem { Title = "番茄专注", TriggerType = TriggerType.Timer, TimerMinutes = 25 }, nowMs: now + 1000);

        await _repo.SetTimerTemplateMetaAsync(t1.Id, emoji: "☕", sortOrder: 1);
        await _repo.ReorderTimerTemplatesAsync([t2.Id, t1.Id]);

        IReadOnlyList<TimerTemplateWithMeta> ordered = await _repo.GetTimerTemplatesWithMetaAsync();
        Assert.Equal(2, ordered.Count);
        Assert.Equal(t2.Id, ordered[0].Template.Task.Id);
        Assert.Equal("🍅", ordered[0].EffectiveEmoji);
        Assert.Equal(t1.Id, ordered[1].Template.Task.Id);
        Assert.Equal("☕", ordered[1].EffectiveEmoji);
        Assert.Equal("☕", ordered[1].ExplicitEmoji);

        TaskItem? dup = await _repo.DuplicateTimerTemplateAsync(t1.Id, nowMs: now + 2000);
        Assert.NotNull(dup);
        Assert.NotEqual(t1.Id, dup!.Id);
        Assert.Contains("泡茶", dup.Title);
        Assert.Equal(5, dup.TimerMinutes);
        IReadOnlyList<TimerTemplateWithMeta> afterDup = await _repo.GetTimerTemplatesWithMetaAsync();
        Assert.Equal(3, afterDup.Count);
        Assert.Equal("☕", afterDup.First(x => x.Template.Task.Id == dup.Id).ExplicitEmoji);
    }

    // =========================================================================
    // F-01 / F-07 / F-08: Plan 4 Segments, Sort Modes, Subtask/Tag Search & Global Search
    // =========================================================================

    [Fact]
    public async Task PlanQueries_UpcomingCompletedSortingAndRichSearch_WorkEndToEnd()
    {
        await _repo.InitializeAsync();
        string tz = "Asia/Shanghai";
        long now = TestVectorPaths.ParseIsoToUtcMs("2026-12-16T10:00:00+08:00");

        TagItem workTag = await _repo.CreateOrGetTagAsync("工作重要", "#007AFF", nowMs: now);

        TaskItem overdue = await _repo.CreateTaskAsync(new TaskItem
        {
            Title = "B_逾期报告",
            TriggerType = TriggerType.Once,
            AckMode = AckMode.Confirm,
            DueAtMs = TestVectorPaths.ParseIsoToUtcMs("2026-12-15T18:00:00+08:00"),
            Timezone = tz
        }, nowMs: now);

        var upcomingInput = new TaskItem
        {
            Title = "A_周会准备",
            TriggerType = TriggerType.Deadline,
            DueAtMs = TestVectorPaths.ParseIsoToUtcMs("2026-12-18T14:00:00+08:00"),
            Timezone = tz
        };
        upcomingInput.SetSubtasks([new SubtaskItem("s1", "整理100%_财务表格", false)]);
        TaskItem upcoming = await _repo.CreateTaskAsync(upcomingInput, tagIds: [workTag.Id], nowMs: now + 1000);

        TaskItem archived = await _repo.CreateTaskAsync(new TaskItem
        {
            Title = "000_已归档任务",
            TriggerType = TriggerType.Once,
            DueAtMs = TestVectorPaths.ParseIsoToUtcMs("2026-12-17T09:00:00+08:00"),
            Timezone = tz
        }, nowMs: now + 2000);
        await _repo.SetTaskArchivedAsync(archived.Id, true, nowMs: now + 3000);

        // Upcoming 14-day view: includes overdue + upcoming, excludes archived
        UpcomingViewData upcomingData = await _repo.GetUpcomingOccurrencesAsync(nowMs: now, daysAhead: 14);
        Assert.Contains(upcomingData.Overdue, o => o.Task.Id == overdue.Id);
        Assert.Contains(upcomingData.Upcoming, o => o.Task.Id == upcoming.Id);
        Assert.DoesNotContain(upcomingData.Upcoming, o => o.Task.Id == archived.Id);

        // Complete overdue task -> appears in 30-day Completed segment
        string overdueOccId = $"{overdue.Id}@{overdue.DueAtMs}";
        await _repo.MarkDoneAsync(overdueOccId, nowMs: now + 4000);
        IReadOnlyList<OccurrenceWithTask> completed = await _repo.GetCompletedOccurrencesAsync(
            sinceMs: now - 30L * 86_400_000L,
            limit: 20);
        Assert.Contains(completed, o => o.Occurrence.Id == overdueOccId);

        // F-07 Sorting: Title sort puts A_周会准备 before B_逾期报告, and archived ALWAYS last!
        IReadOnlyList<TaskWithTags> byTitle = await _repo.GetTasksAsync(includeArchived: true, sortOrder: PlanSortOrder.Title);
        Assert.Equal(upcoming.Id, byTitle[0].Task.Id);
        Assert.Equal(archived.Id, byTitle[^1].Task.Id);

        // archivedOnly filter returns only archived
        IReadOnlyList<TaskWithTags> onlyArch = await _repo.GetTasksAsync(archivedOnly: true);
        Assert.Single(onlyArch);
        Assert.Equal(archived.Id, onlyArch[0].Task.Id);

        // F-08 Search: matches subtask content AND escapes % / _ wildcards!
        IReadOnlyList<TaskWithTags> subSearch = await _repo.GetTasksAsync(searchQuery: "100%_财务");
        Assert.Single(subSearch);
        Assert.Equal(upcoming.Id, subSearch[0].Task.Id);

        // F-08 Search: matches tag name!
        IReadOnlyList<TaskWithTags> tagSearch = await _repo.GetTasksAsync(searchQuery: "工作重要");
        Assert.Single(tagSearch);
        Assert.Equal(upcoming.Id, tagSearch[0].Task.Id);

        // F-08 Global search groups into Today / Upcoming / Archived and respects maxResults
        IReadOnlyList<GlobalSearchHit> globalHits = await _repo.GlobalSearchAsync("准备", nowMs: now, maxResults: 8);
        Assert.Single(globalHits);
        Assert.Equal(GlobalSearchCategory.Upcoming, globalHits[0].Category);
    }

    // =========================================================================
    // F-03: RescheduleOccurrenceAsync & Offline NL Reschedule Parser
    // =========================================================================

    [Fact]
    public async Task RescheduleOccurrence_AndOfflineNlParser_UpdateOccurrenceAndOptionalTaskDueTime()
    {
        await _repo.InitializeAsync();
        string tz = "Asia/Shanghai";
        long now = TestVectorPaths.ParseIsoToUtcMs("2026-12-16T10:00:00+08:00");
        long origDue = TestVectorPaths.ParseIsoToUtcMs("2026-12-16T12:00:00+08:00");
        long snoozeTarget = TestVectorPaths.ParseIsoToUtcMs("2026-12-16T16:00:00+08:00");
        long newDue = TestVectorPaths.ParseIsoToUtcMs("2026-12-17T15:00:00+08:00");

        TaskItem task = await _repo.CreateTaskAsync(new TaskItem
        {
            Title = "提交报销单",
            TriggerType = TriggerType.Once,
            DueAtMs = origDue,
            Timezone = tz
        }, nowMs: now);

        string occId = $"{task.Id}@{origDue}";

        // 1) Instance-only reschedule snoozes occurrence without changing Task.DueAtMs
        await _repo.RescheduleOccurrenceAsync(occId, snoozeTarget, alsoUpdateTaskDueTime: false, nowMs: now + 500);
        OccurrenceWithTask? snoozed = await _repo.GetOccurrenceWithTaskAsync(occId);
        Assert.NotNull(snoozed);
        Assert.Equal(OccurrenceState.Snoozed, snoozed!.Occurrence.State);
        Assert.Equal(snoozeTarget, snoozed.Occurrence.SnoozeUntilMs);
        Assert.Equal(origDue, snoozed.Task.DueAtMs);

        // 2) Reschedule with alsoUpdateTaskDueTime updates Task.DueAtMs and spawns new occurrence
        await _repo.RescheduleOccurrenceAsync(occId, newDue, alsoUpdateTaskDueTime: true, nowMs: now + 1000);
        TaskItem? updatedTask = await _repo.GetTaskByIdAsync(task.Id);
        Assert.NotNull(updatedTask);
        Assert.Equal(newDue, updatedTask!.DueAtMs);

        // Offline NL reschedule parser
        long? parsedTomorrow3Pm = OfflineNaturalLanguageParser.ParseRescheduleTargetMs("明天下午3点", now, tz);
        Assert.Equal(newDue, parsedTomorrow3Pm);

        long? parsedTwoHours = OfflineNaturalLanguageParser.ParseRescheduleTargetMs("2小时后", now, tz);
        Assert.Equal(now + 2 * 3_600_000L, parsedTwoHours);
    }

    // =========================================================================
    // F-05 / N-15: Tag Management (Rename HLC, Merge, Reassign, Soft-Delete + Undo)
    // =========================================================================

    [Fact]
    public async Task TagManagement_RenameMergeReassignAndRestore_PreserveLwwSyncIntegrity()
    {
        await _repo.InitializeAsync();
        long now = TestVectorPaths.ParseIsoToUtcMs("2026-12-16T10:00:00+08:00");

        TagItem tagA = await _repo.CreateOrGetTagAsync("工作", "#007AFF", nowMs: now);
        TagItem tagB = await _repo.CreateOrGetTagAsync("办公", "#007AFF", nowMs: now + 10);

        await _repo.CreateTaskAsync(new TaskItem { Title = "T1", TriggerType = TriggerType.Inbox }, tagIds: [tagA.Id], nowMs: now + 20);
        await _repo.CreateTaskAsync(new TaskItem { Title = "T2", TriggerType = TriggerType.Inbox }, tagIds: [tagA.Id, tagB.Id], nowMs: now + 30);

        // Usage counts
        IReadOnlyList<TagUsageSummary> counts = await _repo.GetTagsWithUsageCountsAsync();
        Assert.Equal(2, counts.First(c => c.Tag.Id == tagA.Id).ActiveTaskCount);
        Assert.Equal(1, counts.First(c => c.Tag.Id == tagB.Id).ActiveTaskCount);

        // Rename & recolor advances HLC
        string oldHlc = tagA.Hlc;
        TagItem renamed = await _repo.UpdateTagAsync(tagA.Id, "核心工作", "#34C759", nowMs: now + 100);
        Assert.Equal("核心工作", renamed.Name);
        Assert.Equal("#34C759", renamed.ColorHex);
        Assert.True(string.CompareOrdinal(renamed.Hlc, oldHlc) > 0);

        // Merge tagB into tagA (t2 already had tagA, must not duplicate; tagB becomes deleted)
        await _repo.MergeTagIntoAsync(tagB.Id, tagA.Id, nowMs: now + 200);
        IReadOnlyList<TagUsageSummary> afterMerge = await _repo.GetTagsWithUsageCountsAsync();
        Assert.Single(afterMerge);
        Assert.Equal(tagA.Id, afterMerge[0].Tag.Id);
        Assert.Equal(2, afterMerge[0].ActiveTaskCount);

        // Soft-delete + restore tagA with its task associations
        IReadOnlyList<string> associatedTasks = await _repo.GetTaskIdsForTagAsync(tagA.Id);
        Assert.Equal(2, associatedTasks.Count);
        await _repo.SoftDeleteTagAsync(tagA.Id, nowMs: now + 300);
        Assert.Empty(await _repo.GetTagsWithUsageCountsAsync());

        await _repo.RestoreDeletedTagAsync(tagA.Id, associatedTasks, nowMs: now + 400);
        IReadOnlyList<TagUsageSummary> restored = await _repo.GetTagsWithUsageCountsAsync();
        Assert.Single(restored);
        Assert.Equal(2, restored[0].ActiveTaskCount);
    }

    // =========================================================================
    // F-04: Single-Transaction Batch Operations & Single DataChanged Notification
    // =========================================================================

    [Fact]
    public async Task BatchOperations_ExecuteInSingleTransactionAndSupportAtomicUndo()
    {
        await _repo.InitializeAsync();
        string tz = "Asia/Shanghai";
        long now = TestVectorPaths.ParseIsoToUtcMs("2026-12-16T10:00:00+08:00");
        long due = TestVectorPaths.ParseIsoToUtcMs("2026-12-16T11:00:00+08:00");

        TaskItem t1 = await _repo.CreateTaskAsync(new TaskItem { Title = "批量1", TriggerType = TriggerType.Once, DueAtMs = due, Timezone = tz }, nowMs: now);
        TaskItem t2 = await _repo.CreateTaskAsync(new TaskItem { Title = "批量2", TriggerType = TriggerType.Once, DueAtMs = due, Timezone = tz }, nowMs: now + 10);
        TagItem tag = await _repo.CreateOrGetTagAsync("批量标签", "#FF9500", nowMs: now + 20);

        int dataChangedCount = 0;
        _repo.DataChanged += (_, _) => dataChangedCount++;

        // Batch assign tag -> fires DataChanged ONCE
        dataChangedCount = 0;
        IReadOnlyList<string> tagged = await _repo.BatchAssignTagAsync([t1.Id, t2.Id], tag.Id, add: true, nowMs: now + 100);
        Assert.Equal(2, tagged.Count);
        Assert.Equal(1, dataChangedCount);

        // Batch snooze + undo
        dataChangedCount = 0;
        long snoozeUntil = due + 3_600_000L;
        IReadOnlyList<BatchSnoozeSnapshot> snoozeSnap = await _repo.BatchSnoozeTasksAsync([t1.Id, t2.Id], snoozeUntil, 60, nowMs: now + 200);
        Assert.Equal(2, snoozeSnap.Count);
        Assert.Equal(1, dataChangedCount);
        await _repo.BatchRestoreSnoozeAsync(snoozeSnap, nowMs: now + 300);
        OccurrenceWithTask? occ1 = await _repo.GetOccurrenceWithTaskAsync($"{t1.Id}@{due}");
        Assert.Equal(OccurrenceState.Pending, occ1!.Occurrence.State);

        // Batch complete -> fires DataChanged ONCE
        dataChangedCount = 0;
        IReadOnlyList<string> completedOccs = await _repo.BatchCompleteTasksAsync([t1.Id, t2.Id], nowMs: now + 400);
        Assert.Equal(2, completedOccs.Count);
        Assert.Equal(1, dataChangedCount);

        // Batch archive -> fires DataChanged ONCE
        dataChangedCount = 0;
        var prevArch = await _repo.BatchSetArchivedAsync([t1.Id, t2.Id], archived: true, nowMs: now + 500);
        Assert.Equal(2, prevArch.Count);
        Assert.Equal(1, dataChangedCount);

        // Batch soft-delete + restore
        dataChangedCount = 0;
        IReadOnlyList<BatchDeletedTaskSnapshot> delSnap = await _repo.BatchSoftDeleteTasksAsync([t1.Id, t2.Id], nowMs: now + 600);
        Assert.Equal(2, delSnap.Count);
        Assert.Equal(1, dataChangedCount);
        Assert.Empty(await _repo.GetTasksAsync(includeArchived: true));

        await _repo.BatchRestoreDeletedTasksAsync(delSnap, nowMs: now + 700);
        Assert.Equal(2, (await _repo.GetTasksAsync(includeArchived: true)).Count);
    }

    // =========================================================================
    // F-14: Android-Interoperable JSON Backup, CSV Export & SQLite Daily Snapshots
    // =========================================================================

    [Fact]
    public async Task BackupJson_MatchesAndroidLocalBackupBundleSchema_AndRoundTripsDigestIdentically()
    {
        await _repo.InitializeAsync();
        long now = TestVectorPaths.ParseIsoToUtcMs("2026-12-16T10:00:00+08:00");

        TagItem tag = await _repo.CreateOrGetTagAsync("家庭", "#FF3B30", nowMs: now);
        await _repo.CreateTaskAsync(new TaskItem
        {
            Title = "交水电费, 含“备注”",
            Notes = "一楼缴费窗口\n带银行卡",
            TriggerType = TriggerType.Once,
            DueAtMs = now + 3_600_000L,
            Timezone = "Asia/Shanghai"
        }, tagIds: [tag.Id], nowMs: now + 10);

        string json = await _repo.ExportFullBackupJsonAsync(nowMs: now + 100);

        // Verify exact Android LocalBackupBundle JSON contract
        using (JsonDocument doc = JsonDocument.Parse(json))
        {
            Assert.Equal(1, doc.RootElement.GetProperty("version").GetInt32());
            Assert.Equal(now + 100, doc.RootElement.GetProperty("exportedAtMs").GetInt64());
            JsonElement cs = doc.RootElement.GetProperty("changeset");
            Assert.Equal(1, cs.GetProperty("tasks").GetArrayLength());
            Assert.Equal(1, cs.GetProperty("occurrences").GetArrayLength());
            Assert.Equal(1, cs.GetProperty("tags").GetArrayLength());
            Assert.Equal(1, cs.GetProperty("taskTags").GetArrayLength());
        }

        (_, string sourceDigest) = await _repo.ComputeDigestAsync();

        // Import into a brand-new database -> canonical SHA-256 digest MUST match identically!
        var db2 = new AppDatabase(Path.Combine(_tempDir, "restored.db"));
        var repo2 = new TodoRepository(db2, new HlcClock("0192f0c4-6f1e-7c3a-9b2d-4a5e6f708200"));
        await repo2.InitializeAsync();

        MergeRemoteResult merged = await repo2.ImportBackupJsonAsync(json, nowMs: now + 200);
        Assert.True(merged.AppliedCount >= 4);
        (_, string restoredDigest) = await repo2.ComputeDigestAsync();
        Assert.Equal(sourceDigest, restoredDigest);

        // CSV export escapes commas, quotes, and newlines properly
        string csv = await _repo.ExportTasksCsvAsync();
        Assert.Contains("\"交水电费, 含“备注”\"", csv);
        Assert.Contains("一楼缴费窗口 带银行卡", csv);
    }

    [Fact]
    public async Task BackupJson_ImportsAndroidCraftedLocalBackupBundleCleanly()
    {
        await _repo.InitializeAsync();
        long now = TestVectorPaths.ParseIsoToUtcMs("2026-12-16T10:00:00+08:00");
        string androidDeviceId = "0192f0c4-1111-7000-8000-0000000000a1";
        var androidClock = new HlcClock(androidDeviceId);
        string hlc1 = androidClock.Tick(now);
        string hlc2 = androidClock.Tick(now);
        string hlc3 = androidClock.Tick(now);
        string hlc4 = androidClock.Tick(now);
        string androidJson = $$"""
            {
              "version": 1,
              "exportedAtMs": {{now}},
              "changeset": {
                "tasks": [
                  {
                    "id": "019b2640-0000-7000-8000-000000000001",
                    "title": "来自 Android 手机的备份任务",
                    "notes": "跨端导入验证",
                    "triggerType": "once",
                    "dueAtMs": {{now + 7_200_000L}},
                    "timezone": "Asia/Shanghai",
                    "leadRemindersJson": "[]",
                    "lunarIsLeap": false,
                    "ackMode": "confirm",
                    "nagPolicyJson": "{\"intervalMinutes\":10,\"maxCount\":0,\"ringDurationSec\":120}",
                    "calendarMode": "display",
                    "subtasksJson": "[{\"id\":\"s1\",\"title\":\"核对数据\",\"done\":false}]",
                    "archived": false,
                    "createdAtMs": {{now}},
                    "updatedAtMs": {{now}},
                    "hlc": "{{hlc1}}",
                    "deleted": false
                  }
                ],
                "occurrences": [
                  {
                    "id": "019b2640-0000-7000-8000-000000000001@{{now + 7_200_000L}}",
                    "taskId": "019b2640-0000-7000-8000-000000000001",
                    "scheduledAtMs": {{now + 7_200_000L}},
                    "state": "pending",
                    "nagCount": 0,
                    "firedLeadIndicesJson": "[]",
                    "nextFireAtMs": {{now + 7_200_000L}},
                    "updatedAtMs": {{now}},
                    "hlc": "{{hlc2}}",
                    "deleted": false
                  }
                ],
                "actionLogs": [],
                "tags": [
                  {
                    "id": "019b2640-0000-7000-8000-000000000099",
                    "name": "手机端标签",
                    "colorHex": "#5856D6",
                    "hlc": "{{hlc3}}",
                    "deleted": false
                  }
                ],
                "taskTags": [
                  {
                    "taskId": "019b2640-0000-7000-8000-000000000001",
                    "tagId": "019b2640-0000-7000-8000-000000000099",
                    "hlc": "{{hlc4}}",
                    "deleted": false
                  }
                ]
              }
            }
            """;

        MergeRemoteResult res = await _repo.ImportBackupJsonAsync(androidJson, nowMs: now + 100);
        Assert.Equal(4, res.AppliedCount);

        IReadOnlyList<TaskWithTags> tasks = await _repo.GetTasksAsync(searchQuery: "核对数据");
        Assert.Single(tasks);
        Assert.Equal("来自 Android 手机的备份任务", tasks[0].Task.Title);
        Assert.Single(tasks[0].Tags);
        Assert.Equal("手机端标签", tasks[0].Tags[0].Name);
    }

    [Fact]
    public async Task DailySnapshots_PruneBeyondRetentionAndRestoreSafelyWithPreRestoreBackup()
    {
        await _repo.InitializeAsync();
        long now = TestVectorPaths.ParseIsoToUtcMs("2026-12-16T10:00:00+08:00");

        TaskItem beforeSnap = await _repo.CreateTaskAsync(new TaskItem { Title = "快照前任务", TriggerType = TriggerType.Inbox }, nowMs: now);

        // Create 9 daily snapshots with maxRetention = 7 -> oldest 2 pruned
        string? latestSnap = null;
        for (int i = 0; i < 9; i++)
        {
            latestSnap = await _db.CreateDailySnapshotAsync(new DateOnly(2026, 12, 1 + i), maxRetention: 7);
        }

        Assert.NotNull(latestSnap);
        IReadOnlyList<DatabaseSnapshotInfo> listed = _db.ListDatabaseSnapshots();
        Assert.Equal(7, listed.Count);
        Assert.Contains(listed, s => s.FileName == "todoassistant-20261209.db");
        Assert.DoesNotContain(listed, s => s.FileName == "todoassistant-20261201.db");

        // Add another task AFTER snapshot, then restore from snapshot -> post-snapshot task disappears & .pre-restore exists!
        TaskItem afterSnap = await _repo.CreateTaskAsync(new TaskItem { Title = "快照后任务", TriggerType = TriggerType.Inbox }, nowMs: now + 5000);
        Assert.Equal(2, (await _repo.GetTasksAsync()).Count);

        string preRestorePath = await _db.RestoreFromSnapshotAsync(latestSnap!);
        Assert.True(File.Exists(preRestorePath));

        IReadOnlyList<TaskWithTags> restoredTasks = await _repo.GetTasksAsync();
        Assert.Single(restoredTasks);
        Assert.Equal(beforeSnap.Id, restoredTasks[0].Task.Id);
        Assert.DoesNotContain(restoredTasks, t => t.Task.Id == afterSnap.Id);
    }
}
