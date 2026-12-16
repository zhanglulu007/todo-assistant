using Microsoft.Extensions.Logging;
using TodoAssistant.Core.Data;
using TodoAssistant.Core.Scheduling;
using TodoAssistant.Core.Settings;
using TodoAssistant.Presentation;

namespace TodoAssistant.App.Services;

/// <summary>
/// Thin WinUI DI adapter over <see cref="ReminderOrchestratorCore"/> connecting TodoRepository,
/// InAppReminderScheduler, NotificationService, PowerMonitorService, AppDatabase, and DiagnosticsState.
/// </summary>
public sealed class ReminderOrchestratorService : IDisposable
{
    private readonly ReminderOrchestratorCore _core;
    private readonly AppDatabase _database;
    private readonly DiagnosticsState _diagnostics;
    private readonly ILogger<ReminderOrchestratorService> _logger;

    public event EventHandler? RemindersUpdated
    {
        add => _core.RemindersUpdated += value;
        remove => _core.RemindersUpdated -= value;
    }

    public event EventHandler? DayChanged
    {
        add => _core.DayChanged += value;
        remove => _core.DayChanged -= value;
    }

    public ReminderOrchestratorService(
        TodoRepository repository,
        IReminderScheduler scheduler,
        NotificationService notifications,
        PowerMonitorService powerMonitor,
        AppDatabase database,
        DiagnosticsState diagnostics,
        AppSettings settings,
        SettingsStore settingsStore,
        ILogger<ReminderOrchestratorService> logger)
    {
        _database = database;
        _diagnostics = diagnostics;
        _logger = logger;

        _core = new ReminderOrchestratorCore(
            repository: repository,
            scheduler: scheduler,
            notifications: notifications,
            powerEvents: powerMonitor,
            settings: settings,
            settingsStore: settingsStore,
            clock: SystemClock.Instance,
            logEventAsync: LogSpikeEventAsync,
            onPendingCountChanged: count => _diagnostics.RunOnUi(() => _diagnostics.PendingReminderCount = count),
            onError: (ex, msg) => _logger.LogError(ex, "{Message}", msg));
    }

    public Task StartAsync(CancellationToken cancellationToken = default) =>
        _core.StartAsync(enableBackgroundTimers: true, cancellationToken);

    public void RefreshDigestSchedule() => _core.RefreshDigestSchedule();

    public Task<(int Count, bool Sent, string Message)> TriggerMissedSummaryNowAsync(
        bool allowEmptyTest = true,
        CancellationToken cancellationToken = default) =>
        _core.TriggerMissedSummaryNowAsync(allowEmptyTest, cancellationToken);

    public Task SyncSchedulerAsync(CancellationToken cancellationToken = default) =>
        _core.SyncSchedulerAsync(cancellationToken);

    public Task HandleCatchUpAsync(bool isSleepResume, CancellationToken cancellationToken = default) =>
        _core.HandleCatchUpAsync(isSleepResume, cancellationToken);

    private async Task LogSpikeEventAsync(
        string category,
        string action,
        string summary,
        string? reminderId,
        string? details)
    {
        try
        {
            SpikeEventRecord rec = await _database.InsertSpikeEventAsync(
                category: category,
                action: action,
                summary: summary,
                reminderId: reminderId,
                details: details).ConfigureAwait(false);
            _diagnostics.AddSpikeEvent(rec);
        }
        catch (Exception ex)
        {
            _logger.LogDebug(ex, "Failed to persist orchestrator event.");
        }
    }

    public void Dispose() => _core.Dispose();
}
