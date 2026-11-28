namespace TodoAssistant.Core.Scheduling;

public sealed record ScheduledReminder(
    string Id,
    string Title,
    string Body,
    DateTimeOffset DueAtUtc);

public sealed class ReminderDueEventArgs : EventArgs
{
    public ReminderDueEventArgs(ScheduledReminder reminder, DateTimeOffset firedAtUtc)
    {
        Reminder = reminder;
        FiredAtUtc = firedAtUtc;
    }

    public ScheduledReminder Reminder { get; }
    public DateTimeOffset FiredAtUtc { get; }
}

public interface IReminderScheduler : IAsyncDisposable
{
    event EventHandler<ReminderDueEventArgs>? ReminderDue;

    void Start();
    Task StopAsync(CancellationToken cancellationToken = default);
    void Schedule(ScheduledReminder reminder);
    bool Cancel(string reminderId);
    IReadOnlyList<ScheduledReminder> GetPending();
    void TriggerDueCheck();
}
