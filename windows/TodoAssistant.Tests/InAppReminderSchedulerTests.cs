using TodoAssistant.Core.Scheduling;
using Xunit;

namespace TodoAssistant.Tests;

public sealed class InAppReminderSchedulerTests
{
    [Fact]
    public async Task Scheduler_FiresScheduledReminderOnTime()
    {
        await using var scheduler = new InAppReminderScheduler();
        var tcs = new TaskCompletionSource<ReminderDueEventArgs>(TaskCreationOptions.RunContinuationsAsynchronously);

        scheduler.ReminderDue += (_, args) => tcs.TrySetResult(args);
        scheduler.Start();

        var reminder = new ScheduledReminder(
            Id: "rem-1",
            Title: "测试提醒",
            Body: "到点了",
            DueAtUtc: DateTimeOffset.UtcNow.AddMilliseconds(80));

        scheduler.Schedule(reminder);
        Assert.Single(scheduler.GetPending());

        ReminderDueEventArgs fired = await tcs.Task.WaitAsync(TimeSpan.FromSeconds(3));
        Assert.Equal("rem-1", fired.Reminder.Id);
        Assert.Equal("测试提醒", fired.Reminder.Title);
        Assert.Empty(scheduler.GetPending());
    }

    [Fact]
    public async Task Scheduler_CancelPreventsFiring()
    {
        await using var scheduler = new InAppReminderScheduler();
        bool fired = false;

        scheduler.ReminderDue += (_, _) => fired = true;
        scheduler.Start();

        scheduler.Schedule(new ScheduledReminder(
            Id: "rem-cancel",
            Title: "将被取消",
            Body: "不应触发",
            DueAtUtc: DateTimeOffset.UtcNow.AddMilliseconds(150)));

        Assert.True(scheduler.Cancel("rem-cancel"));
        Assert.Empty(scheduler.GetPending());

        await Task.Delay(300);
        Assert.False(fired);
    }

    [Fact]
    public async Task Scheduler_ReschedulingSameIdReplacesEarlierDueTime()
    {
        await using var scheduler = new InAppReminderScheduler();
        var firedIds = new List<string>();
        var tcs = new TaskCompletionSource<ReminderDueEventArgs>(TaskCreationOptions.RunContinuationsAsynchronously);

        scheduler.ReminderDue += (_, args) =>
        {
            lock (firedIds)
            {
                firedIds.Add(args.Reminder.Title);
            }
            tcs.TrySetResult(args);
        };

        scheduler.Start();

        scheduler.Schedule(new ScheduledReminder(
            Id: "rem-replace",
            Title: "旧版本",
            Body: "10秒后",
            DueAtUtc: DateTimeOffset.UtcNow.AddSeconds(10)));

        scheduler.Schedule(new ScheduledReminder(
            Id: "rem-replace",
            Title: "新版本",
            Body: "立刻",
            DueAtUtc: DateTimeOffset.UtcNow.AddMilliseconds(60)));

        Assert.Single(scheduler.GetPending());

        ReminderDueEventArgs fired = await tcs.Task.WaitAsync(TimeSpan.FromSeconds(3));
        Assert.Equal("新版本", fired.Reminder.Title);
        Assert.Single(firedIds);
    }
}
