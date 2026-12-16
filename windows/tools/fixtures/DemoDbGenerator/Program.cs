using Microsoft.Data.Sqlite;
using TodoAssistant.Core.Clock;
using TodoAssistant.Core.Data;
using TodoAssistant.Core.Identity;
using TodoAssistant.Core.Models;
using TodoAssistant.Core.Recurrence;
using TodoAssistant.Core.Settings;

// Generates a sanitized, deterministic demo data directory (todoassistant.db + settings.json)
// for UI auditing, screenshots, performance baselines, and v1 schema migration fixtures.

string outputDir = Path.Combine(Path.GetTempPath(), "todoassistant-demo-data");
string themeMode = "light";
bool clean = true;
string? v1FixturePath = null;

for (int i = 0; i < args.Length; i++)
{
    switch (args[i])
    {
        case "--out" when i + 1 < args.Length:
            outputDir = Path.GetFullPath(args[++i]);
            break;
        case "--theme" when i + 1 < args.Length:
            themeMode = args[++i];
            break;
        case "--no-clean":
            clean = false;
            break;
        case "--save-v1-fixture" when i + 1 < args.Length:
            v1FixturePath = Path.GetFullPath(args[++i]);
            break;
    }
}

if (clean && Directory.Exists(outputDir))
{
    Directory.Delete(outputDir, recursive: true);
}

Directory.CreateDirectory(outputDir);

var settingsStore = new SettingsStore(outputDir);
AppSettings settings = settingsStore.LoadOrCreate();
settings.DeviceName = "DEMO-DESKTOP";
settings.ThemeMode = themeMode;
settings.StartWithWindows = false;
settings.QuickAddHotkeyEnabled = true;
settings.QuietHoursEnabled = true;
settings.QuietHoursStartMinutes = 23 * 60;
settings.QuietHoursEndMinutes = 7 * 60;
settings.MissedSummaryEnabled = true;
settings.MissedSummaryTimeMinutes = 8 * 60 + 30;
settingsStore.Save(settings);

string dbPath = AppPaths.GetDatabasePath(outputDir);
var db = new AppDatabase(dbPath);
var hlc = new HlcClock(settings.DeviceId);
var repo = new TodoRepository(db, hlc);
await repo.InitializeAsync();

long nowMs = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
string tz = TimeZoneHelper.GetDefaultIanaTimeZoneId();
DateTimeOffset nowLocal = DateTimeOffset.FromUnixTimeMilliseconds(nowMs).ToLocalTime();

long LocalTimeToday(int hour, int minute, int dayOffset = 0)
{
    var d = nowLocal.Date.AddDays(dayOffset).AddHours(hour).AddMinutes(minute);
    return new DateTimeOffset(d, TimeZoneInfo.Local.GetUtcOffset(d)).ToUnixTimeMilliseconds();
}

// 12 sanitized tags spanning all 8 iOS palette colors
(string Name, string Color)[] tagDefs =
[
    ("工作", "#007AFF"),
    ("学习", "#5856D6"),
    ("家务", "#34C759"),
    ("生活", "#FF9500"),
    ("健康", "#FF3B30"),
    ("财务", "#32ADE6"),
    ("家人", "#FF2D55"),
    ("灵感", "#8E8E93"),
    ("项目", "#007AFF"),
    ("效率", "#5856D6"),
    ("出行", "#34C759"),
    ("待跟进", "#FF9500"),
];

var tagMap = new Dictionary<string, string>(StringComparer.Ordinal);
foreach ((string name, string color) in tagDefs)
{
    TagItem tag = await repo.CreateOrGetTagAsync(name, color, nowMs);
    tagMap[name] = tag.Id;
}

// 14 tasks covering all 8 TriggerTypes
// 1. Once (overdue #1 - confirm)
TaskItem t1 = await repo.CreateTaskAsync(new TaskItem
{
    Title = "提交季度复盘文档",
    Notes = "汇总 Q4 关键指标与复盘结论，同步给团队评审。",
    TriggerType = TriggerType.Once,
    DueAtMs = nowMs - 2 * 3600_000L,
    Timezone = tz,
    AckMode = AckMode.Confirm,
    SubtasksJson = "[]"
}, [tagMap["工作"], tagMap["项目"]], nowMs - 86400_000L);
t1.SetSubtasks([
    new SubtaskItem(UuidV7Generator.Shared.NextString(), "核对核心指标数据", true, 0),
    new SubtaskItem(UuidV7Generator.Shared.NextString(), "补充风险与改进计划", false, 1),
    new SubtaskItem(UuidV7Generator.Shared.NextString(), "发送评审会议纪要", false, 2),
]);
await repo.UpdateSubtasksAsync(t1.Id, t1.GetSubtasks(), nowMs - 3600_000L);
await repo.ProcessFireAsync($"{t1.Id}@{t1.DueAtMs}", nowMs - 2 * 3600_000L);

// 2. Once (overdue #2 - alarm)
TaskItem t2 = await repo.CreateTaskAsync(new TaskItem
{
    Title = "确认信用卡自动还款余额",
    Notes = "检查主卡储蓄账户余额是否充足，避免逾期。",
    TriggerType = TriggerType.Once,
    DueAtMs = nowMs - 45 * 60_000L,
    Timezone = tz,
    AckMode = AckMode.Alarm
}, [tagMap["财务"], tagMap["待跟进"]], nowMs - 2 * 86400_000L);
await repo.ProcessFireAsync($"{t2.Id}@{t2.DueAtMs}", nowMs - 45 * 60_000L);

// 3. Deadline (overdue #3 - confirm with lead reminders)
TaskItem t3 = await repo.CreateTaskAsync(new TaskItem
{
    Title = "办理体检预约改期",
    Notes = "提前确认空腹检查项目与门诊时间。",
    TriggerType = TriggerType.Deadline,
    DueAtMs = nowMs - 90 * 60_000L,
    Timezone = tz,
    AckMode = AckMode.Confirm
}, [tagMap["健康"]], nowMs - 5 * 86400_000L);
await repo.ProcessFireAsync($"{t3.Id}@{t3.DueAtMs}", nowMs - 90 * 60_000L);

// 4. Once (today upcoming - confirm)
await repo.CreateTaskAsync(new TaskItem
{
    Title = "整理本周会议待办清单",
    Notes = "参考 https://example.com/notes 整理行动项。",
    TriggerType = TriggerType.Once,
    DueAtMs = nowMs + 2 * 3600_000L,
    Timezone = tz,
    AckMode = AckMode.Confirm
}, [tagMap["工作"], tagMap["效率"]], nowMs - 10_000L);

// 5. Once (tomorrow - alarm)
await repo.CreateTaskAsync(new TaskItem
{
    Title = "高铁出行前检查证件与充电宝",
    Notes = "提前 30 分钟抵达检票口。",
    TriggerType = TriggerType.Once,
    DueAtMs = LocalTimeToday(8, 30, 1),
    Timezone = tz,
    AckMode = AckMode.Alarm
}, [tagMap["出行"], tagMap["生活"]], nowMs - 9_000L);

// 6. RRule (weekly Mon/Wed/Fri)
TaskItem t6 = await repo.CreateTaskAsync(new TaskItem
{
    Title = "晚间 30 分钟有氧跑步",
    Notes = "保持配速轻松，结束后拉伸 5 分钟。",
    TriggerType = TriggerType.RRule,
    RRule = "FREQ=WEEKLY;BYDAY=MO,WE,FR",
    DueAtMs = LocalTimeToday(19, 30, -30),
    Timezone = tz,
    AckMode = AckMode.Confirm
}, [tagMap["健康"]], nowMs - 31 * 86400_000L);

// 7. RRule (monthly 1st & 15th)
await repo.CreateTaskAsync(new TaskItem
{
    Title = "备份本地重要项目资料",
    Notes = "同步归档至离线硬盘并校验完整性。",
    TriggerType = TriggerType.RRule,
    RRule = "FREQ=MONTHLY;BYMONTHDAY=1,15",
    DueAtMs = LocalTimeToday(20, 0, 0),
    Timezone = tz,
    AckMode = AckMode.Notify
}, [tagMap["效率"], tagMap["项目"]], nowMs - 20 * 86400_000L);

// 8. Interval (after completion every 7 days)
await repo.CreateTaskAsync(new TaskItem
{
    Title = "更换床单与枕套",
    Notes = "温水轻柔模式清洗并及时晾晒。",
    TriggerType = TriggerType.Interval,
    IntervalDays = 7,
    DueAtMs = LocalTimeToday(10, 0, 2),
    TimeOfDayMinutes = 10 * 60,
    Timezone = tz,
    AckMode = AckMode.Confirm
}, [tagMap["家务"], tagMap["生活"]], nowMs - 15 * 86400_000L);

// 9. Deadline (future + lead reminders)
TaskItem t9 = new()
{
    Title = "提交年度个人所得税专项附加扣除确认",
    Notes = "核对子女教育、租房及赡养老人信息。",
    TriggerType = TriggerType.Deadline,
    DueAtMs = LocalTimeToday(18, 0, 5),
    Timezone = tz,
    AckMode = AckMode.Alarm
};
t9.SetLeadReminders([4320, 1440, 120]);
await repo.CreateTaskAsync(t9, [tagMap["财务"]], nowMs - 8_000L);

// 10. Lunar (annual lunar birthday)
await repo.CreateTaskAsync(new TaskItem
{
    Title = "准备家人农历生日礼物",
    Notes = "提前预订蛋糕与餐厅。",
    TriggerType = TriggerType.Lunar,
    LunarMonth = 11,
    LunarDay = 20,
    LunarIsLeap = false,
    TimeOfDayMinutes = 9 * 60,
    Timezone = tz,
    AckMode = AckMode.Confirm
}, [tagMap["家人"]], nowMs - 7_000L);

// 11. Workday (Chinese statutory workday)
TaskItem t11 = await repo.CreateTaskAsync(new TaskItem
{
    Title = "工作日晨会同步进度",
    Notes = "同步昨日完成、今日计划和阻塞项。",
    TriggerType = TriggerType.Workday,
    TimeOfDayMinutes = 9 * 60 + 30,
    Timezone = tz,
    AckMode = AckMode.Notify
}, [tagMap["工作"]], nowMs - 30 * 86400_000L);

// 12. Timer template #1 (active timer #1)
TaskItem timer1 = await repo.CreateTaskAsync(new TaskItem
{
    Title = "洗衣服",
    Notes = "标准洗 45 分钟，结束后记得及时晾晒。",
    TriggerType = TriggerType.Timer,
    TimerMinutes = 45,
    Timezone = tz,
    AckMode = AckMode.Confirm,
    CalendarMode = CalendarMode.Off
}, [tagMap["家务"]], nowMs - 6_000L);

// 13. Timer template #2 (active timer #2)
TaskItem timer2 = await repo.CreateTaskAsync(new TaskItem
{
    Title = "番茄专注",
    Notes = "25 分钟深度工作，免打扰。",
    TriggerType = TriggerType.Timer,
    TimerMinutes = 25,
    Timezone = tz,
    AckMode = AckMode.Confirm,
    CalendarMode = CalendarMode.Off
}, [tagMap["学习"], tagMap["效率"]], nowMs - 5_000L);

// 14. Inbox
TaskItem inboxTask = await repo.CreateTaskAsync(new TaskItem
{
    Title = "研究书房桌面理线与灯光方案",
    Notes = "比较屏幕挂灯显色指数与理线槽尺寸。",
    TriggerType = TriggerType.Inbox,
    Timezone = tz,
    AckMode = AckMode.Notify,
    CalendarMode = CalendarMode.Off
}, [tagMap["灵感"], tagMap["生活"]], nowMs - 4_000L);
inboxTask.SetSubtasks([
    new SubtaskItem(UuidV7Generator.Shared.NextString(), "测量桌面宽度", true, 0),
    new SubtaskItem(UuidV7Generator.Shared.NextString(), "筛选两款屏幕挂灯", false, 1),
]);
await repo.UpdateSubtasksAsync(inboxTask.Id, inboxTask.GetSubtasks(), nowMs - 3_000L);

// Expand 30 days of historical recurring occurrences and mark past ones done for 30-day completion history
await repo.ExpandRecurringWindowAsync(nowMs: nowMs, pastDays: 30, futureDays: 14);

IReadOnlyList<Occurrence> t6Occs = await repo.GetOccurrencesForTaskAsync(t6.Id);
foreach (Occurrence occ in t6Occs.Where(o => o.ScheduledAtMs is long s && s < nowMs - 3600_000L))
{
    await repo.MarkDoneAsync(occ.Id, nowMs: occ.ScheduledAtMs!.Value + 10 * 60_000L);
}

IReadOnlyList<Occurrence> t11Occs = await repo.GetOccurrencesForTaskAsync(t11.Id);
foreach (Occurrence occ in t11Occs.Where(o => o.ScheduledAtMs is long s && s < nowMs - 3600_000L))
{
    await repo.MarkDoneAsync(occ.Id, nowMs: occ.ScheduledAtMs!.Value + 5 * 60_000L);
}

// Start 2 active running timers
await repo.StartTimerAsync(timer1.Id, nowMs: nowMs - 10 * 60_000L);
await repo.StartTimerAsync(timer2.Id, nowMs: nowMs - 5 * 60_000L);

// Also insert a couple of sample spike_event_log rows
await db.InsertSpikeEventAsync("demo", "seeded", "已生成脱敏演示库（14 任务 / 12 标签 / 2 计时 / 3 逾期 / 30 天历史）");

// Checkpoint WAL cleanly so the db file is self-contained
await db.ExecuteWriteAsync(async (conn, tx) =>
{
    await Task.CompletedTask;
});
using (var conn = new SqliteConnection(db.ConnectionString))
{
    await conn.OpenAsync();
    using var cmd = conn.CreateCommand();
    cmd.CommandText = "PRAGMA wal_checkpoint(TRUNCATE);";
    await cmd.ExecuteNonQueryAsync();
}
SqliteConnection.ClearAllPools();

if (!string.IsNullOrWhiteSpace(v1FixturePath))
{
    Directory.CreateDirectory(Path.GetDirectoryName(v1FixturePath)!);
    File.Copy(dbPath, v1FixturePath, overwrite: true);
    Console.WriteLine($"Saved v1 SQLite fixture: {v1FixturePath}");
}

(long seq, string digest) = await repo.ComputeDigestAsync();
Console.WriteLine($"Demo data generated at: {outputDir}");
Console.WriteLine($"Database: {dbPath} (local_seq={seq}, digest={digest[..16]}...)");
