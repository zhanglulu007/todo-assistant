using TodoAssistant.Core.Ai;
using TodoAssistant.Core.Data;
using TodoAssistant.Core.Models;
using TodoAssistant.Core.Recurrence;
using TodoAssistant.Core.Settings;

namespace TodoAssistant.App.Services;

/// <summary>
/// High-level Windows AI assistant orchestrator wiring TodoRepository, AppSettings,
/// DPAPI-backed AiSecretStore, LlmTodoClient, AsrClient, AiOperationExecutor, and VoiceRecorderService.
/// </summary>
public sealed class AiAssistantService : IDisposable
{
    private readonly TodoRepository _repository;
    private readonly AppSettings _settings;
    private readonly SettingsStore _settingsStore;
    private readonly AiSecretStore _secretStore;
    private readonly LlmTodoClient _llmClient;
    private readonly AsrClient _asrClient;
    private readonly AiOperationExecutor _executor;
    private readonly VoiceRecorderService _voiceRecorder;

    public event EventHandler? AiConfigChanged;

    public VoiceRecorderService VoiceRecorder => _voiceRecorder;

    /// <summary>
    /// Optional handoff text/plan from QuickAddWindow when the user chooses to continue editing in AI Assistant page.
    /// </summary>
    public string? PendingHandoffInput { get; set; }

    public AiAssistantService(
        TodoRepository repository,
        AppSettings settings,
        SettingsStore settingsStore,
        AiSecretStore secretStore,
        LlmTodoClient llmClient,
        AsrClient asrClient,
        AiOperationExecutor executor,
        VoiceRecorderService voiceRecorder)
    {
        _repository = repository;
        _settings = settings;
        _settingsStore = settingsStore;
        _secretStore = secretStore;
        _llmClient = llmClient;
        _asrClient = asrClient;
        _executor = executor;
        _voiceRecorder = voiceRecorder;
    }

    public AiRuntimeConfig GetRuntimeConfig() => AiRuntimeConfig.FromSettings(_settings);

    public bool HasLlmApiKey => _secretStore.HasLlmApiKey();

    public bool HasAsrApiKey => _secretStore.HasAsrApiKey();

    public bool PreferOfflineAiParser
    {
        get => _settings.PreferOfflineAiParser;
        set
        {
            if (_settings.PreferOfflineAiParser == value)
            {
                return;
            }

            _settings.PreferOfflineAiParser = value;
            _settingsStore.Save(_settings);
            NotifyConfigChanged();
        }
    }

    public string GetActiveModeSummary()
    {
        AiRuntimeConfig cfg = GetRuntimeConfig();
        return TodoAssistant.Presentation.ActionCopyCatalog.DescribeAiProviderMode(
            preferOffline: cfg.PreferOfflineAiParser,
            hasLlmApiKey: HasLlmApiKey,
            llmBaseUrl: cfg.LlmBaseUrl,
            llmModel: cfg.LlmModel);
    }

    public bool IsOnlineModeActive => !_settings.PreferOfflineAiParser && HasLlmApiKey;

    public void SaveLlmApiKey(string? apiKey)
    {
        _secretStore.SaveLlmApiKey(apiKey);
        NotifyConfigChanged();
    }

    public void ClearLlmApiKey()
    {
        _secretStore.ClearLlmApiKey();
        NotifyConfigChanged();
    }

    public void SaveAsrApiKey(string? apiKey)
    {
        _secretStore.SaveAsrApiKey(apiKey);
        NotifyConfigChanged();
    }

    public void ClearAsrApiKey()
    {
        _secretStore.ClearAsrApiKey();
        NotifyConfigChanged();
    }

    public void NotifyConfigChanged() => AiConfigChanged?.Invoke(this, EventArgs.Empty);

    public async Task<AiContextSnapshot> BuildContextSnapshotAsync(CancellationToken cancellationToken = default)
    {
        long nowMs = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
        string tzId = TimeZoneHelper.GetDefaultIanaTimeZoneId();

        IReadOnlyList<TaskWithTags> activeTasks = await _repository
            .GetTasksAsync(includeArchived: false, cancellationToken: cancellationToken)
            .ConfigureAwait(false);
        TodayViewData today = await _repository
            .GetTodayViewAsync(nowMs, cancellationToken)
            .ConfigureAwait(false);

        var taskSummaries = activeTasks
            .Select(t => new AiTaskSummary(
                Id: t.Task.Id,
                Title: t.Task.Title,
                TriggerType: t.Task.TriggerType,
                TimerMinutes: t.Task.TimerMinutes,
                NextDueMs: t.NextActiveOccurrence?.SnoozeUntilMs ?? t.NextActiveOccurrence?.ScheduledAtMs ?? t.Task.DueAtMs,
                AckMode: t.Task.AckMode))
            .ToList();

        var occSummaries = new List<AiOccurrenceSummary>();
        var seenOccIds = new HashSet<string>(StringComparer.Ordinal);
        foreach (OccurrenceWithTask item in today.ActiveTimers
                     .Concat(today.Overdue)
                     .Concat(today.TodayActive)
                     .Concat(today.InboxPending))
        {
            if (seenOccIds.Add(item.Occurrence.Id))
            {
                occSummaries.Add(new AiOccurrenceSummary(
                    OccurrenceId: item.Occurrence.Id,
                    TaskId: item.Task.Id,
                    Title: item.Task.Title,
                    State: item.Occurrence.State,
                    ScheduledAtMs: item.Occurrence.ScheduledAtMs,
                    SnoozeUntilMs: item.Occurrence.SnoozeUntilMs));
            }
        }

        var timerTitles = activeTasks
            .Where(t => t.Task.TriggerType == TriggerType.Timer)
            .Select(t => t.Task.Title)
            .Distinct(StringComparer.OrdinalIgnoreCase)
            .ToList();

        return new AiContextSnapshot(
            NowMs: nowMs,
            Timezone: tzId,
            ActiveTasks: taskSummaries,
            ActiveOccurrences: occSummaries,
            ExistingTimerTitles: timerTitles);
    }

    public async Task<AiPlanResult> PlanAsync(string inputText, CancellationToken cancellationToken = default)
    {
        AiContextSnapshot context = await BuildContextSnapshotAsync(cancellationToken).ConfigureAwait(false);
        AiRuntimeConfig config = GetRuntimeConfig();
        string apiKey = _secretStore.GetLlmApiKey();
        return await _llmClient.PlanAsync(inputText, context, config, apiKey, cancellationToken).ConfigureAwait(false);
    }

    public Task<AiExecutionSummary> ExecuteOperationsAsync(
        IReadOnlyList<AiOperation> operations,
        CancellationToken cancellationToken = default)
    {
        AiRuntimeConfig config = GetRuntimeConfig();
        return _executor.ExecuteAsync(operations, config, cancellationToken: cancellationToken);
    }

    public Task<TaskItem?> ResolveTargetTaskAsync(
        string? taskId,
        string? titleHint,
        bool includeArchived = true,
        CancellationToken cancellationToken = default)
    {
        return _executor.ResolveTaskAsync(taskId, titleHint, includeArchived, cancellationToken);
    }

    public Task<IReadOnlyList<AiQueryMatch>> ExecuteQueryAsync(
        AiOperation queryOp,
        CancellationToken cancellationToken = default)
    {
        return _executor.ExecuteQueryAsync(queryOp, cancellationToken: cancellationToken);
    }

    public Task<AsrTranscriptionResult> TranscribeAudioAsync(
        byte[] wavBytes,
        CancellationToken cancellationToken = default)
    {
        AiRuntimeConfig config = GetRuntimeConfig();
        string llmKey = _secretStore.GetLlmApiKey();
        string asrKey = _secretStore.GetAsrApiKey();
        return _asrClient.TranscribeAsync(wavBytes, config, llmKey, asrKey, cancellationToken);
    }

    public Task<LlmConnectionTestResult> TestLlmConnectionAsync(
        AiRuntimeConfig? overrideConfig = null,
        string? overrideApiKey = null,
        CancellationToken cancellationToken = default)
    {
        AiRuntimeConfig config = overrideConfig ?? GetRuntimeConfig();
        string key = !string.IsNullOrWhiteSpace(overrideApiKey)
            ? overrideApiKey.Trim()
            : _secretStore.GetLlmApiKey();
        return _llmClient.TestConnectionAsync(config, key, cancellationToken);
    }

    public void Dispose()
    {
        _voiceRecorder.Dispose();
    }
}
