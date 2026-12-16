using TodoAssistant.Core.Models;
using TodoAssistant.Core.Recurrence;
using TodoAssistant.Presentation;
using Xunit;

namespace TodoAssistant.Presentation.Tests;

public sealed class M3PresentationTests : IDisposable
{
    private readonly string _tempDir;

    public M3PresentationTests()
    {
        _tempDir = Path.Combine(Path.GetTempPath(), $"todoassistant-m3-pres-{Guid.NewGuid():N}");
        Directory.CreateDirectory(_tempDir);
    }

    public void Dispose()
    {
        try
        {
            if (Directory.Exists(_tempDir)) Directory.Delete(_tempDir, recursive: true);
        }
        catch { }
    }

    private sealed class FakeClock(DateTimeOffset initial) : IClock
    {
        public DateTimeOffset UtcNow { get; set; } = initial;
    }

    [Fact]
    public void RelativeTimeFormatter_FormatsTodayTomorrowYesterdayAndDiagnosticDates()
    {
        var nowLocal = new DateTimeOffset(2026, 6, 15, 14, 0, 0, TimeSpan.FromHours(8));
        long today18 = new DateTimeOffset(2026, 6, 15, 18, 30, 0, TimeSpan.FromHours(8)).ToUnixTimeMilliseconds();
        long tomorrow09 = new DateTimeOffset(2026, 6, 16, 9, 0, 0, TimeSpan.FromHours(8)).ToUnixTimeMilliseconds();
        long yesterday20 = new DateTimeOffset(2026, 6, 14, 20, 15, 0, TimeSpan.FromHours(8)).ToUnixTimeMilliseconds();
        long nextYear = new DateTimeOffset(2027, 1, 5, 10, 0, 0, TimeSpan.FromHours(8)).ToUnixTimeMilliseconds();

        Assert.Equal("今天 18:30", RelativeTimeFormatter.FormatRelativeDateTime(today18, nowLocal));
        Assert.Equal("明天 09:00", RelativeTimeFormatter.FormatRelativeDateTime(tomorrow09, nowLocal));
        Assert.Equal("昨天 20:15", RelativeTimeFormatter.FormatRelativeDateTime(yesterday20, nowLocal));
        Assert.Contains("2027年1月5日", RelativeTimeFormatter.FormatRelativeDateTime(nextYear, nowLocal));

        // Timer formatting
        Assert.Equal("05:09", RelativeTimeFormatter.FormatTimerSeconds(309));
        Assert.Equal("1:05:09", RelativeTimeFormatter.FormatTimerSeconds(3909));

        // Overdue duration
        long nowMs = nowLocal.ToUnixTimeMilliseconds();
        Assert.Equal("逾期 45 分钟", RelativeTimeFormatter.FormatOverdueDuration(nowMs - 45 * 60_000L, nowMs));
        Assert.Equal("逾期 2 天", RelativeTimeFormatter.FormatOverdueDuration(nowMs - 2 * 86_400_000L, nowMs));

        // N-52: Diagnostic log time shows date for non-today rows and HH:mm:ss for today
        Assert.Equal("18:30:00", RelativeTimeFormatter.FormatDiagnosticLogTime(today18, nowLocal));
        Assert.Equal("06/14 20:15:00", RelativeTimeFormatter.FormatDiagnosticLogTime(yesterday20, nowLocal));
    }

    [Fact]
    public void TaskSummaryFormatter_FixesWeeklySundayMultiDayUntilCountAndNullDue()
    {
        // N-51: Never produce "每周周日"
        Assert.Equal("每周日", TaskSummaryFormatter.FormatRRuleSummary("FREQ=WEEKLY;BYDAY=SU"));
        Assert.Equal("每周一、三、五", TaskSummaryFormatter.FormatRRuleSummary("FREQ=WEEKLY;BYDAY=MO,WE,FR"));
        Assert.Equal("每月 1 日和 15 日", TaskSummaryFormatter.FormatRRuleSummary("FREQ=MONTHLY;BYMONTHDAY=1,15"));
        Assert.Equal("每月最后一天", TaskSummaryFormatter.FormatRRuleSummary("FREQ=MONTHLY;BYMONTHDAY=-1"));
        Assert.Contains("共 5 次", TaskSummaryFormatter.FormatRRuleSummary("FREQ=DAILY;COUNT=5"));
        Assert.Contains("12月31日", TaskSummaryFormatter.FormatRRuleSummary("FREQ=WEEKLY;BYDAY=MO;UNTIL=20261231T235959Z"));
        Assert.Contains("2030年12月31日", TaskSummaryFormatter.FormatRRuleSummary("FREQ=WEEKLY;BYDAY=MO;UNTIL=20301231T235959Z"));
        Assert.Equal("自定义规则", TaskSummaryFormatter.FormatRRuleSummary("INVALID_EXPR"));

        // Null DueAtMs / TimeOfDayMinutes must NOT fabricate "09:00"
        var rruleNoTime = new TaskItem { TriggerType = TriggerType.RRule, RRule = "FREQ=DAILY", DueAtMs = null, TimeOfDayMinutes = null };
        Assert.Equal("每天", TaskSummaryFormatter.FormatScheduleSummary(rruleNoTime));
    }

    [Fact]
    public void DefaultScheduleCalculator_SmartDefaultAvoidsNightAndQuietHours()
    {
        string tz = "Asia/Shanghai";
        // 14:07 -> ceil(15:07, 15m) = 15:15, no night roll
        long at1407 = DateTimeOffset.Parse("2026-06-15T14:07:00+08:00").ToUnixTimeMilliseconds();
        SmartDefaultTimeResult dayRes = DefaultScheduleCalculator.ComputeSmartDefaultOnceDueMs(at1407, tz);
        Assert.False(dayRes.AvoidedNight);
        Assert.Equal(DateTimeOffset.Parse("2026-06-15T15:15:00+08:00").ToUnixTimeMilliseconds(), dayRes.DueAtMs);

        // 21:30 -> +1h = 22:30 (night!) -> rolls to next 09:00 with AvoidedNight = true
        long at2130 = DateTimeOffset.Parse("2026-06-15T21:30:00+08:00").ToUnixTimeMilliseconds();
        SmartDefaultTimeResult nightRes = DefaultScheduleCalculator.ComputeSmartDefaultOnceDueMs(at2130, tz);
        Assert.True(nightRes.AvoidedNight);
        Assert.Equal("已避开夜间", nightRes.Annotation);
        Assert.Equal(DateTimeOffset.Parse("2026-06-16T09:00:00+08:00").ToUnixTimeMilliseconds(), nightRes.DueAtMs);

        // Weekend preset on Wednesday 2026-06-17 -> Saturday 2026-06-20 09:00
        long wed = DateTimeOffset.Parse("2026-06-17T10:00:00+08:00").ToUnixTimeMilliseconds();
        var (trigger, weekendMs, label) = DefaultScheduleCalculator.ComputeQuickAddPreset(DefaultScheduleCalculator.PresetWeekend, wed, tz);
        Assert.Equal(TriggerType.Once, trigger);
        Assert.Equal("周末 09:00", label);
        Assert.Equal(DateTimeOffset.Parse("2026-06-20T09:00:00+08:00").ToUnixTimeMilliseconds(), weekendMs);
    }

    [Fact]
    public void UserFacingError_MapsExceptionsToFriendlyChineseMessages()
    {
        UserFacingErrorInfo netErr = UserFacingError.From(new HttpRequestException("socket reset"), "调用助手");
        Assert.DoesNotContain("socket reset", netErr.FriendlyMessage);
        Assert.Contains("网络", netErr.FriendlyMessage);
        Assert.Contains("socket reset", netErr.TechnicalDetails);

        UserFacingErrorInfo timeoutErr = UserFacingError.From(new TimeoutException("timed out"), "测试连通");
        Assert.Contains("超时", timeoutErr.FriendlyMessage);
    }

    [Fact]
    public async Task UndoService_ExecutesOnceAndHonorsExpiration()
    {
        var clock = new FakeClock(new DateTimeOffset(2026, 6, 15, 10, 0, 0, TimeSpan.Zero));
        var undo = new UndoService(clock);
        int ran = 0;

        undo.Push("已完成「测试」", () => { ran++; return Task.CompletedTask; }, ttlMs: 8000);
        Assert.True(undo.CanUndo);
        Assert.True(await undo.TryUndoLatestAsync());
        Assert.Equal(1, ran);
        Assert.False(undo.CanUndo);

        // Expired entry cannot execute
        undo.Push("过期操作", () => { ran++; return Task.CompletedTask; }, ttlMs: 5000);
        clock.UtcNow = clock.UtcNow.AddSeconds(6);
        Assert.False(undo.CanUndo);
        Assert.False(await undo.TryUndoLatestAsync());
        Assert.Equal(1, ran);
    }

    [Fact]
    public void BannerQueueService_WarningErrorNeverAutoDismiss_AndUndoPreemptsInfo()
    {
        var queue = new BannerQueueService();
        var info = new BannerMessage(Guid.NewGuid(), "已保存", null, BannerSeverity.Informational);
        var warn = new BannerMessage(Guid.NewGuid(), "防火墙缺失", null, BannerSeverity.Warning);
        var err = new BannerMessage(Guid.NewGuid(), "保存失败", null, BannerSeverity.Error);
        var undo = new BannerMessage(Guid.NewGuid(), "已完成", null, BannerSeverity.Success, "撤销", () => Task.CompletedTask, IsUndo: true);

        Assert.Equal(0, warn.EffectiveAutoDismissMs);
        Assert.Equal(0, err.EffectiveAutoDismissMs);
        Assert.True(info.EffectiveAutoDismissMs > 0);
        Assert.Equal(8000, undo.EffectiveAutoDismissMs);

        queue.Enqueue(info);
        Assert.Equal(info.Id, queue.ActiveBanner?.Id);

        // Undo preempts informational message immediately
        queue.Enqueue(undo);
        Assert.Equal(undo.Id, queue.ActiveBanner?.Id);
    }

    [Fact]
    public void HotkeySpec_ParsesValidSpecsAndRejectsBareKeys()
    {
        Assert.True(HotkeySpec.TryParse("Alt+Shift+Space", out HotkeySpec spec));
        Assert.Equal("Alt + Shift + Space", spec.ToDisplayString());
        Assert.Equal("Alt+Shift+Space", spec.ToCanonicalString());

        Assert.True(HotkeySpec.TryParse("Ctrl+Alt+K", out HotkeySpec kSpec));
        Assert.Equal("Ctrl + Alt + K", kSpec.ToDisplayString());

        // Bare key without modifier must be rejected
        Assert.False(HotkeySpec.TryParse("Space", out _));
        Assert.False(HotkeySpec.TryFromVirtualKey(false, false, false, false, 0x41, out _));
    }

    [Fact]
    public void RecurringAttentionMerger_CollapsesSameRecurringTaskIntoSingleMergedRow()
    {
        var recurringTask = new TaskItem { Id = "t-rec", Title = "喝水", TriggerType = TriggerType.RRule, RRule = "FREQ=DAILY" };
        var onceTask = new TaskItem { Id = "t-once", Title = "交报告", TriggerType = TriggerType.Once };

        var list = new List<OccurrenceWithTask>
        {
            new(new Occurrence { Id = "o1", TaskId = "t-rec", ScheduledAtMs = 1000, State = OccurrenceState.Missed }, recurringTask, []),
            new(new Occurrence { Id = "o2", TaskId = "t-once", ScheduledAtMs = 2000, State = OccurrenceState.Missed }, onceTask, []),
            new(new Occurrence { Id = "o3", TaskId = "t-rec", ScheduledAtMs = 3000, State = OccurrenceState.Missed }, recurringTask, []),
            new(new Occurrence { Id = "o4", TaskId = "t-rec", ScheduledAtMs = 2500, State = OccurrenceState.Missed }, recurringTask, [])
        };

        IReadOnlyList<MergedAttentionEntry> merged = RecurringAttentionMerger.Merge(list);
        Assert.Equal(2, merged.Count);
        Assert.Equal("t-rec", merged[0].Primary.Task.Id);
        Assert.Equal("o3", merged[0].Primary.Occurrence.Id); // Latest representative
        Assert.Equal(3, merged[0].MergedCount);
        Assert.Equal("已错过 3 次", merged[0].MergedBadgeText);
        Assert.Equal(3, merged[0].AllOccurrenceIds.Count);

        Assert.Equal("t-once", merged[1].Primary.Task.Id);
        Assert.Equal(1, merged[1].MergedCount);
    }

    [Fact]
    public void ActionCopyCatalog_HonestAiProviderSummaryAndPlanFilterState()
    {
        Assert.Equal("离线", ActionCopyCatalog.DescribeAiProviderMode(true, true, "https://api.deepseek.com", "deepseek-flash"));
        Assert.Equal("离线（未配置密钥）", ActionCopyCatalog.DescribeAiProviderMode(false, false, "https://api.deepseek.com", "deepseek-flash"));
        Assert.Equal("DeepSeek · deepseek-flash", ActionCopyCatalog.DescribeAiProviderMode(false, true, "https://api.deepseek.com", "deepseek-flash"));
        Assert.Equal("OpenAI 兼容 · gpt-4o-mini", ActionCopyCatalog.DescribeAiProviderMode(false, true, "https://api.openai.com/v1", "gpt-4o-mini"));

        // N-39: ShowArchived must count as active filter
        var filter = new PlanFilterState();
        Assert.False(filter.HasActiveFilters);
        filter.ShowArchived = true;
        Assert.True(filter.HasActiveFilters);
        filter.Clear();
        Assert.False(filter.HasActiveFilters);
    }

    [Fact]
    public void AiConversationStore_PersistsLast20TurnsAndRetainsAudioFor60Seconds()
    {
        string path = Path.Combine(_tempDir, "ai_turns.json");
        var clock = new FakeClock(new DateTimeOffset(2026, 6, 15, 10, 0, 0, TimeSpan.Zero));
        var store = new AiConversationStore(path, clock);

        for (int i = 1; i <= 25; i++)
        {
            store.AddOrUpdateTurn(new AiConversationTurn($"id-{i}", i * 1000L, $"input {i}", $"reply {i}", "离线", false, null, []));
        }

        Assert.Equal(20, store.GetTurns().Count);
        Assert.Equal("id-6", store.GetTurns()[0].Id);
        Assert.Equal("id-25", store.GetTurns()[^1].Id);

        // Reload from disk preserves all 20 turns
        var reloaded = new AiConversationStore(path, clock);
        Assert.Equal(20, reloaded.GetTurns().Count);

        // Audio retention TTL = 60s
        byte[] fakeWav = new byte[128];
        store.RetainFailedAudio(fakeWav);
        Assert.NotNull(store.TryGetRetainedAudio());
        clock.UtcNow = clock.UtcNow.AddSeconds(61);
        Assert.Null(store.TryGetRetainedAudio());
    }
}
