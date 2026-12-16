using TodoAssistant.Core.Recurrence;
using Xunit;

namespace TodoAssistant.Presentation.Tests;

public sealed class M2PresentationTests
{
    [Fact]
    public void Presets_BeforeFiveAm_TomorrowMorningIsToday_AndTonightShowsToday20()
    {
        string tz = "Asia/Shanghai";
        long at0030 = DateTimeOffset.Parse("2026-12-16T00:30:00+08:00").ToUnixTimeMilliseconds();
        long expectedToday0900 = DateTimeOffset.Parse("2026-12-16T09:00:00+08:00").ToUnixTimeMilliseconds();
        long expectedToday2000 = DateTimeOffset.Parse("2026-12-16T20:00:00+08:00").ToUnixTimeMilliseconds();

        Assert.Equal(expectedToday0900, ReminderStateMachine.ComputeSnoozeTomorrowMorningMs(at0030, tz));
        Assert.Equal("今天 09:00", ReminderStateMachine.GetTomorrowMorningLabel(at0030, tz));
        Assert.Equal(expectedToday2000, ReminderStateMachine.ComputeSnoozeTonightMs(at0030, tz));
        Assert.Equal("今天 20:00", ReminderStateMachine.GetSnoozeTonightLabel(at0030, tz));

        long at0500 = DateTimeOffset.Parse("2026-12-16T05:00:00+08:00").ToUnixTimeMilliseconds();
        long expectedTomorrow0900 = DateTimeOffset.Parse("2026-12-17T09:00:00+08:00").ToUnixTimeMilliseconds();
        Assert.Equal(expectedTomorrow0900, ReminderStateMachine.ComputeSnoozeTomorrowMorningMs(at0500, tz));
        Assert.Equal("明天 09:00", ReminderStateMachine.GetTomorrowMorningLabel(at0500, tz));
        Assert.Equal("今晚 20:00", ReminderStateMachine.GetSnoozeTonightLabel(at0500, tz));
    }

    [Fact]
    public void Editor_RoundTrip_PreservesTimeInTaskTimezone()
    {
        // N-19: A task created in America/New_York (UTC-5 in winter) at 09:30 local time
        // must round-trip to the exact same UTC epoch ms even when edited on an Asia/Shanghai machine.
        string taskTzId = "America/New_York";
        TimeZoneInfo taskTz = TimeZoneHelper.ResolveTimeZone(taskTzId);
        long originalUtcMs = DateTimeOffset.Parse("2026-12-16T09:30:00-05:00").ToUnixTimeMilliseconds();

        // Display step (N-19 fix: UtcMsToZoned in task.Timezone instead of ToLocalTime)
        DateTimeOffset displayed = TimeZoneHelper.UtcMsToZoned(originalUtcMs, taskTz);
        Assert.Equal(2026, displayed.Year);
        Assert.Equal(12, displayed.Month);
        Assert.Equal(16, displayed.Day);
        Assert.Equal(9, displayed.Hour);
        Assert.Equal(30, displayed.Minute);

        // Save step (recombine displayed date + time in taskTz)
        var dateOnly = new DateOnly(displayed.Year, displayed.Month, displayed.Day);
        int todMinutes = displayed.Hour * 60 + displayed.Minute;
        long roundTrippedUtcMs = TimeZoneHelper.LocalDateTimeToUtcMs(dateOnly, todMinutes, taskTz);

        Assert.Equal(originalUtcMs, roundTrippedUtcMs);
    }
}
