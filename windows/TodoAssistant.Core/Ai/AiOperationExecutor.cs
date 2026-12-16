using System.Globalization;
using TodoAssistant.Core.Data;
using TodoAssistant.Core.Identity;
using TodoAssistant.Core.Models;
using TodoAssistant.Core.Recurrence;
using TodoAssistant.Core.Undo;

namespace TodoAssistant.Core.Ai;

/// <summary>
/// Executes confirmed AI operations against TodoRepository with deterministic target resolution
/// (occurrenceId/taskId first, then case-insensitive exact/prefix/contains title matching).
/// </summary>
public sealed class AiOperationExecutor
{
    private const long DayMs = 86_400_000L;

    private readonly TodoRepository _repository;
    private readonly TimeProvider _timeProvider;
    private readonly UuidV7Generator _uuid;

    public AiOperationExecutor(
        TodoRepository repository,
        TimeProvider? timeProvider = null,
        UuidV7Generator? uuid = null)
    {
        _repository = repository ?? throw new ArgumentNullException(nameof(repository));
        _timeProvider = timeProvider ?? TimeProvider.System;
        _uuid = uuid ?? UuidV7Generator.Shared;
    }

    public async Task<AiExecutionSummary> ExecuteAsync(
        IReadOnlyList<AiOperation> operations,
        AiRuntimeConfig config,
        long? nowMs = null,
        string? timezone = null,
        CancellationToken cancellationToken = default)
    {
        ArgumentNullException.ThrowIfNull(operations);
        ArgumentNullException.ThrowIfNull(config);

        long now = nowMs ?? _timeProvider.GetUtcNow().ToUnixTimeMilliseconds();
        string tzId = string.IsNullOrWhiteSpace(timezone) ? TimeZoneHelper.GetDefaultIanaTimeZoneId() : timezone.Trim();

        var results = new List<AiExecutionItemResult>(operations.Count);
        foreach (AiOperation op in operations)
        {
            cancellationToken.ThrowIfCancellationRequested();
            AiExecutionItemResult item = await ExecuteSingleAsync(op, config, now, tzId, cancellationToken).ConfigureAwait(false);
            results.Add(item);
        }

        return new AiExecutionSummary(results);
    }

    public async Task<IReadOnlyList<AiQueryMatch>> ExecuteQueryAsync(
        AiOperation op,
        long? nowMs = null,
        string? timezone = null,
        CancellationToken cancellationToken = default)
    {
        ArgumentNullException.ThrowIfNull(op);
        long now = nowMs ?? _timeProvider.GetUtcNow().ToUnixTimeMilliseconds();
        string tzId = string.IsNullOrWhiteSpace(timezone) ? TimeZoneHelper.GetDefaultIanaTimeZoneId() : timezone.Trim();
        return await QueryTasksInternalAsync(op, now, tzId, cancellationToken).ConfigureAwait(false);
    }

    private async Task<AiExecutionItemResult> ExecuteSingleAsync(
        AiOperation op,
        AiRuntimeConfig config,
        long nowMs,
        string tzId,
        CancellationToken cancellationToken)
    {
        try
        {
            return op.Kind switch
            {
                AiOperationKind.CreateTask => await ExecuteCreateTaskAsync(op, config, nowMs, tzId, cancellationToken).ConfigureAwait(false),
                AiOperationKind.UpdateTask => await ExecuteUpdateTaskAsync(op, nowMs, cancellationToken).ConfigureAwait(false),
                AiOperationKind.CompleteOccurrence => await ExecuteCompleteOccurrenceAsync(op, nowMs, cancellationToken).ConfigureAwait(false),
                AiOperationKind.SnoozeOccurrence => await ExecuteSnoozeOccurrenceAsync(op, nowMs, tzId, cancellationToken).ConfigureAwait(false),
                AiOperationKind.StartTimer => await ExecuteStartTimerAsync(op, config, nowMs, tzId, cancellationToken).ConfigureAwait(false),
                AiOperationKind.DeleteTask => await ExecuteDeleteTaskAsync(op, nowMs, cancellationToken).ConfigureAwait(false),
                AiOperationKind.QueryTasks => await ExecuteQueryOpAsync(op, nowMs, tzId, cancellationToken).ConfigureAwait(false),
                _ => new AiExecutionItemResult(op, false, $"不支持的操作类型：{op.Kind}")
            };
        }
        catch (OperationCanceledException) when (cancellationToken.IsCancellationRequested)
        {
            throw;
        }
        catch (Exception ex)
        {
            return new AiExecutionItemResult(op, false, $"执行失败：{ex.Message}");
        }
    }

    // =========================================================================
    // 1. create_task
    // =========================================================================

    private async Task<AiExecutionItemResult> ExecuteCreateTaskAsync(
        AiOperation op,
        AiRuntimeConfig config,
        long nowMs,
        string tzId,
        CancellationToken cancellationToken)
    {
        string title = op.Title?.Trim() ?? string.Empty;
        if (string.IsNullOrEmpty(title))
        {
            return new AiExecutionItemResult(op, false, "创建失败：待办标题不能为空。");
        }

        TriggerType trigger = op.TriggerType ?? TriggerType.Inbox;
        long? dueAtMs = ParseIsoToUtcMs(op.DueAtIso);

        AckMode ackMode = op.AckMode ?? (trigger == TriggerType.Timer ? AckMode.Confirm : config.DefaultAckMode);
        CalendarMode calMode = op.CalendarMode ?? (trigger == TriggerType.Timer ? CalendarMode.Off : config.DefaultCalendarMode);

        var task = new TaskItem
        {
            Title = title,
            Notes = op.Notes?.Trim() ?? string.Empty,
            TriggerType = trigger,
            RRule = op.RRule,
            IntervalDays = trigger == TriggerType.Interval ? Math.Max(1, op.IntervalDays ?? 1) : op.IntervalDays,
            TimerMinutes = trigger == TriggerType.Timer ? Math.Max(1, op.TimerMinutes ?? 25) : op.TimerMinutes,
            DueAtMs = dueAtMs,
            TimeOfDayMinutes = op.TimeOfDayMinutes,
            Timezone = tzId,
            LunarMonth = op.LunarMonth,
            LunarDay = op.LunarDay,
            LunarIsLeap = op.LunarIsLeap ?? false,
            AckMode = ackMode,
            CalendarMode = calMode,
            NagPolicyJson = new NagPolicy(config.DefaultNagIntervalMinutes, config.DefaultNagMaxCount, 120).ToJson()
        };

        if (trigger == TriggerType.Deadline)
        {
            IReadOnlyList<int> leads = op.LeadReminders is { Count: > 0 } ? op.LeadReminders : [1440, 120];
            task.SetLeadReminders(leads);
        }
        else if (op.LeadReminders is { Count: > 0 })
        {
            task.SetLeadReminders(op.LeadReminders);
        }

        if (op.Subtasks is { Count: > 0 })
        {
            var subtasks = op.Subtasks
                .Where(s => !string.IsNullOrWhiteSpace(s))
                .Select((s, idx) => new SubtaskItem(_uuid.NextString(), s.Trim(), Done: false, SortOrder: idx))
                .ToList();
            if (subtasks.Count > 0)
            {
                task.SetSubtasks(subtasks);
            }
        }

        List<string>? tagIds = null;
        if (op.Tags is { Count: > 0 })
        {
            tagIds = new List<string>(op.Tags.Count);
            foreach (string rawTag in op.Tags)
            {
                string trimmedTag = rawTag?.Trim() ?? string.Empty;
                if (string.IsNullOrEmpty(trimmedTag))
                {
                    continue;
                }

                TagItem tag = await _repository.CreateOrGetTagAsync(trimmedTag, nowMs: nowMs, cancellationToken: cancellationToken).ConfigureAwait(false);
                tagIds.Add(tag.Id);
            }
        }

        TaskItem created = await _repository.CreateTaskAsync(task, tagIds, nowMs: nowMs, cancellationToken: cancellationToken).ConfigureAwait(false);
        IReadOnlyList<Occurrence> createdOccs = await _repository.GetOccurrencesForTaskAsync(created.Id, cancellationToken: cancellationToken).ConfigureAwait(false);
        string? firstOccId = createdOccs.FirstOrDefault()?.Id;

        return new AiExecutionItemResult(
            Operation: op,
            Success: true,
            Message: $"已创建待办「{created.Title}」（{created.TriggerType.ToDisplayName()}）",
            AffectedTaskId: created.Id,
            AffectedOccurrenceId: firstOccId,
            UndoToken: new TaskCreateUndoToken(created.Id));
    }

    // =========================================================================
    // 2. update_task
    // =========================================================================

    private async Task<AiExecutionItemResult> ExecuteUpdateTaskAsync(
        AiOperation op,
        long nowMs,
        CancellationToken cancellationToken)
    {
        TaskItem? target = await ResolveTaskAsync(op.TaskId, op.TaskTitleHint, includeArchived: true, cancellationToken).ConfigureAwait(false);
        if (target is null)
        {
            return new AiExecutionItemResult(op, false, $"未找到匹配的待办「{op.TaskTitleHint ?? op.TaskId}」。");
        }

        if (!string.IsNullOrWhiteSpace(op.NewTitle))
        {
            target.Title = op.NewTitle.Trim();
        }

        if (op.Notes is not null)
        {
            target.Notes = op.Notes.Trim();
        }

        if (!string.IsNullOrWhiteSpace(op.DueAtIso) && ParseIsoToUtcMs(op.DueAtIso) is long newDueMs)
        {
            target.DueAtMs = newDueMs;
            if (target.TriggerType == TriggerType.Inbox)
            {
                target.TriggerType = TriggerType.Once;
            }
        }

        if (!string.IsNullOrWhiteSpace(op.RRule))
        {
            target.RRule = op.RRule;
            target.TriggerType = TriggerType.RRule;
        }

        if (op.IntervalDays.HasValue)
        {
            target.IntervalDays = Math.Max(1, op.IntervalDays.Value);
            target.TriggerType = TriggerType.Interval;
        }

        if (op.TimerMinutes.HasValue)
        {
            target.TimerMinutes = Math.Max(1, op.TimerMinutes.Value);
        }

        if (op.TimeOfDayMinutes.HasValue)
        {
            target.TimeOfDayMinutes = Math.Clamp(op.TimeOfDayMinutes.Value, 0, 1439);
        }

        if (op.AckMode.HasValue)
        {
            target.AckMode = op.AckMode.Value;
        }

        if (op.CalendarMode.HasValue)
        {
            target.CalendarMode = op.CalendarMode.Value;
        }

        if (op.Archived.HasValue)
        {
            target.Archived = op.Archived.Value;
        }

        TaskItem updated = await _repository.UpdateTaskAsync(target, nowMs: nowMs, cancellationToken: cancellationToken).ConfigureAwait(false);
        return new AiExecutionItemResult(
            Operation: op,
            Success: true,
            Message: $"已更新待办「{updated.Title}」",
            AffectedTaskId: updated.Id);
    }

    // =========================================================================
    // 3. complete_occurrence
    // =========================================================================

    private async Task<AiExecutionItemResult> ExecuteCompleteOccurrenceAsync(
        AiOperation op,
        long nowMs,
        CancellationToken cancellationToken)
    {
        OccurrenceWithTask? target = await ResolveActiveOccurrenceAsync(
            op.OccurrenceId, op.TaskId, op.TaskTitleHint, nowMs, cancellationToken).ConfigureAwait(false);

        if (target is null)
        {
            return new AiExecutionItemResult(op, false, $"未找到可处理的待办实例「{op.TaskTitleHint ?? op.OccurrenceId ?? op.TaskId}」。");
        }

        bool isSkip = string.Equals(op.Action, "skip", StringComparison.OrdinalIgnoreCase);
        OccurrenceActionResult result = isSkip
            ? await _repository.MarkSkippedAsync(target.Occurrence.Id, nowMs: nowMs, cancellationToken: cancellationToken).ConfigureAwait(false)
            : await _repository.MarkDoneAsync(target.Occurrence.Id, nowMs: nowMs, cancellationToken: cancellationToken).ConfigureAwait(false);

        string verb = isSkip ? "跳过" : "完成";
        string nextNote = result.NextIntervalOccurrence?.ScheduledAtMs is long nextMs
            ? $"（已自动安排下一次：{DateTimeOffset.FromUnixTimeMilliseconds(nextMs).ToLocalTime():MM-dd HH:mm}）"
            : string.Empty;

        return new AiExecutionItemResult(
            Operation: op,
            Success: true,
            Message: $"已{verb}「{target.Task.Title}」{nextNote}",
            AffectedTaskId: target.Task.Id,
            AffectedOccurrenceId: result.UpdatedOccurrence.Id,
            UndoToken: result.UndoToken);
    }

    // =========================================================================
    // 4. snooze_occurrence
    // =========================================================================

    private async Task<AiExecutionItemResult> ExecuteSnoozeOccurrenceAsync(
        AiOperation op,
        long nowMs,
        string tzId,
        CancellationToken cancellationToken)
    {
        OccurrenceWithTask? target = await ResolveActiveOccurrenceAsync(
            op.OccurrenceId, op.TaskId, op.TaskTitleHint, nowMs, cancellationToken).ConfigureAwait(false);

        if (target is null)
        {
            return new AiExecutionItemResult(op, false, $"未找到可推迟的待办实例「{op.TaskTitleHint ?? op.OccurrenceId ?? op.TaskId}」。");
        }

        TimeZoneInfo tz = TimeZoneHelper.ResolveTimeZone(tzId);
        Occurrence updated;
        OccurrenceUndoToken? snoozeUndo;

        if (op.SnoozeMinutes.HasValue && op.SnoozeMinutes.Value > 0)
        {
            // Uses ExtendOccurrenceMinutesWithUndoAsync so active countdown timers extend from max(now, currentDue).
            (updated, snoozeUndo) = await _repository.ExtendOccurrenceMinutesWithUndoAsync(
                target.Occurrence.Id,
                op.SnoozeMinutes.Value,
                nowMs: nowMs,
                cancellationToken: cancellationToken).ConfigureAwait(false);
        }
        else if (ParseIsoToUtcMs(op.SnoozeUntilIso) is long explicitUntilMs)
        {
            (updated, snoozeUndo) = await _repository.SnoozeOccurrenceWithUndoAsync(
                target.Occurrence.Id,
                explicitUntilMs,
                nowMs: nowMs,
                cancellationToken: cancellationToken).ConfigureAwait(false);
        }
        else
        {
            string preset = op.Preset?.Trim().ToLowerInvariant() ?? "10m";
            switch (preset)
            {
                case "10m":
                    (updated, snoozeUndo) = await _repository.ExtendOccurrenceMinutesWithUndoAsync(target.Occurrence.Id, 10, nowMs: nowMs, cancellationToken: cancellationToken).ConfigureAwait(false);
                    break;
                case "1h":
                    (updated, snoozeUndo) = await _repository.ExtendOccurrenceMinutesWithUndoAsync(target.Occurrence.Id, 60, nowMs: nowMs, cancellationToken: cancellationToken).ConfigureAwait(false);
                    break;
                case "tonight":
                {
                    long tonightMs = ReminderStateMachine.ComputeSnoozeTonightMs(nowMs, tzId);
                    (updated, snoozeUndo) = await _repository.SnoozeOccurrenceWithUndoAsync(target.Occurrence.Id, tonightMs, nowMs: nowMs, cancellationToken: cancellationToken).ConfigureAwait(false);
                    break;
                }
                case "tomorrow_morning":
                {
                    long tomorrowMs = ReminderStateMachine.ComputeSnoozeTomorrowMorningMs(nowMs, tzId);
                    (updated, snoozeUndo) = await _repository.SnoozeOccurrenceWithUndoAsync(target.Occurrence.Id, tomorrowMs, nowMs: nowMs, cancellationToken: cancellationToken).ConfigureAwait(false);
                    break;
                }
                default:
                    (updated, snoozeUndo) = await _repository.ExtendOccurrenceMinutesWithUndoAsync(target.Occurrence.Id, 10, nowMs: nowMs, cancellationToken: cancellationToken).ConfigureAwait(false);
                    break;
            }
        }

        string formattedUntil = updated.SnoozeUntilMs.HasValue
            ? TimeZoneHelper.UtcMsToZoned(updated.SnoozeUntilMs.Value, tz).ToString("MM-dd HH:mm", CultureInfo.InvariantCulture)
            : "稍后";

        return new AiExecutionItemResult(
            Operation: op,
            Success: true,
            Message: $"已将「{target.Task.Title}」推迟至 {formattedUntil}",
            AffectedTaskId: target.Task.Id,
            AffectedOccurrenceId: updated.Id,
            UndoToken: snoozeUndo);
    }

    // =========================================================================
    // 5. start_timer
    // =========================================================================

    private async Task<AiExecutionItemResult> ExecuteStartTimerAsync(
        AiOperation op,
        AiRuntimeConfig config,
        long nowMs,
        string tzId,
        CancellationToken cancellationToken)
    {
        TaskItem? template = null;

        if (!string.IsNullOrWhiteSpace(op.TaskId))
        {
            TaskItem? byId = await _repository.GetTaskByIdAsync(op.TaskId, includeDeleted: false, cancellationToken).ConfigureAwait(false);
            if (byId is not null && byId.TriggerType == TriggerType.Timer)
            {
                template = byId;
            }
        }

        if (template is null && !string.IsNullOrWhiteSpace(op.TaskTitleHint))
        {
            IReadOnlyList<TaskWithTags> templates = await _repository.GetTimerTemplatesAsync(cancellationToken).ConfigureAwait(false);
            template = MatchBestTaskByHint(templates.Select(t => t.Task).ToList(), op.TaskTitleHint);
        }

        bool createdNewTemplate = false;
        if (template is null)
        {
            if (!op.TimerMinutes.HasValue || op.TimerMinutes.Value < 1)
            {
                return new AiExecutionItemResult(
                    op,
                    false,
                    $"未找到名为「{op.TaskTitleHint ?? op.TaskId}」的计时模板，且未指定倒计时分钟数。");
            }

            string title = !string.IsNullOrWhiteSpace(op.TaskTitleHint)
                ? op.TaskTitleHint.Trim()
                : $"{op.TimerMinutes.Value}分钟倒计时";

            var newTemplate = new TaskItem
            {
                Title = title,
                TriggerType = TriggerType.Timer,
                TimerMinutes = op.TimerMinutes.Value,
                Timezone = tzId,
                AckMode = AckMode.Confirm,
                CalendarMode = CalendarMode.Off,
                NagPolicyJson = new NagPolicy(config.DefaultNagIntervalMinutes, config.DefaultNagMaxCount, 120).ToJson()
            };

            template = await _repository.CreateTaskAsync(newTemplate, nowMs: nowMs, cancellationToken: cancellationToken).ConfigureAwait(false);
            createdNewTemplate = true;
        }

        // S-33: If user explicitly spoke a duration on an existing template, honor it for this run without modifying the template.
        int? overrideMinutes = !createdNewTemplate && op.TimerMinutes is > 0
            ? op.TimerMinutes.Value
            : null;
        Occurrence occ = await _repository.StartTimerAsync(
            template.Id,
            nowMs: nowMs,
            overrideMinutes: overrideMinutes,
            cancellationToken: cancellationToken).ConfigureAwait(false);
        int mins = Math.Max(1, overrideMinutes ?? template.TimerMinutes ?? 1);
        string suffix = createdNewTemplate ? "（已自动创建计时模板）" : string.Empty;

        return new AiExecutionItemResult(
            Operation: op,
            Success: true,
            Message: $"已启动倒计时「{template.Title}」（{mins} 分钟）{suffix}",
            AffectedTaskId: template.Id,
            AffectedOccurrenceId: occ.Id);
    }

    // =========================================================================
    // 6. delete_task
    // =========================================================================

    private async Task<AiExecutionItemResult> ExecuteDeleteTaskAsync(
        AiOperation op,
        long nowMs,
        CancellationToken cancellationToken)
    {
        TaskItem? target = await ResolveTaskAsync(op.TaskId, op.TaskTitleHint, includeArchived: true, cancellationToken).ConfigureAwait(false);
        if (target is null)
        {
            return new AiExecutionItemResult(op, false, $"未找到要删除的待办「{op.TaskTitleHint ?? op.TaskId}」。");
        }

        TaskDeleteUndoToken? deleteUndo = await _repository.SoftDeleteTaskWithUndoAsync(target.Id, nowMs: nowMs, cancellationToken: cancellationToken).ConfigureAwait(false);
        return new AiExecutionItemResult(
            Operation: op,
            Success: true,
            Message: $"已删除待办「{target.Title}」",
            AffectedTaskId: target.Id,
            UndoToken: deleteUndo);
    }

    // =========================================================================
    // 7. query_tasks (Read-only)
    // =========================================================================

    private async Task<AiExecutionItemResult> ExecuteQueryOpAsync(
        AiOperation op,
        long nowMs,
        string tzId,
        CancellationToken cancellationToken)
    {
        IReadOnlyList<AiQueryMatch> matches = await QueryTasksInternalAsync(op, nowMs, tzId, cancellationToken).ConfigureAwait(false);
        string msg = matches.Count == 0
            ? $"{op.Summary}：未找到符合条件的待办。"
            : $"{op.Summary}：共找到 {matches.Count} 条记录。";
        return new AiExecutionItemResult(op, true, msg, QueryMatches: matches);
    }

    private async Task<IReadOnlyList<AiQueryMatch>> QueryTasksInternalAsync(
        AiOperation op,
        long nowMs,
        string tzId,
        CancellationToken cancellationToken)
    {
        TimeZoneInfo tz = TimeZoneHelper.ResolveTimeZone(tzId);
        string scope = op.Scope?.Trim().ToLowerInvariant() ?? "all";

        switch (scope)
        {
            case "today":
            {
                TodayViewData today = await _repository.GetTodayViewAsync(nowMs, cancellationToken).ConfigureAwait(false);
                var list = new List<AiQueryMatch>();
                var seen = new HashSet<string>(StringComparer.Ordinal);
                foreach (OccurrenceWithTask item in today.ActiveTimers.Concat(today.Overdue).Concat(today.TodayActive))
                {
                    if (seen.Add(item.Occurrence.Id))
                    {
                        list.Add(ToQueryMatch(item, tz));
                    }
                }
                return list;
            }

            case "overdue":
            {
                TodayViewData today = await _repository.GetTodayViewAsync(nowMs, cancellationToken).ConfigureAwait(false);
                IReadOnlyList<OccurrenceWithTask> missed = await _repository.GetMissedSummaryItemsAsync(nowMs, tzId, cancellationToken).ConfigureAwait(false);
                var list = new List<AiQueryMatch>();
                var seen = new HashSet<string>(StringComparer.Ordinal);
                foreach (OccurrenceWithTask item in today.Overdue.Concat(missed))
                {
                    if (seen.Add(item.Occurrence.Id))
                    {
                        list.Add(ToQueryMatch(item, tz));
                    }
                }
                return list;
            }

            case "upcoming":
            {
                int daysAhead = Math.Clamp(op.DaysAhead ?? 7, 1, 90);
                long maxMs = nowMs + daysAhead * DayMs;
                IReadOnlyList<OccurrenceWithTask> upcoming = await _repository.GetActiveUpcomingFiresAsync(maxFireAtMs: maxMs, cancellationToken).ConfigureAwait(false);
                return upcoming
                    .Where(item => (item.Occurrence.SnoozeUntilMs ?? item.Occurrence.ScheduledAtMs ?? 0) >= nowMs - DayMs)
                    .Select(item => ToQueryMatch(item, tz))
                    .ToList();
            }

            case "timers":
            {
                IReadOnlyList<OccurrenceWithTask> running = await _repository.GetActiveTimersAsync(cancellationToken).ConfigureAwait(false);
                IReadOnlyList<TaskWithTags> templates = await _repository.GetTimerTemplatesAsync(cancellationToken).ConfigureAwait(false);

                var list = new List<AiQueryMatch>();
                var runningTaskIds = new HashSet<string>(StringComparer.Ordinal);
                foreach (OccurrenceWithTask r in running)
                {
                    runningTaskIds.Add(r.Task.Id);
                    list.Add(ToQueryMatch(r, tz));
                }

                foreach (TaskWithTags t in templates)
                {
                    if (!runningTaskIds.Contains(t.Task.Id))
                    {
                        list.Add(ToQueryMatch(t, tz));
                    }
                }

                return list;
            }

            case "search":
            {
                string kw = op.Keyword?.Trim() ?? string.Empty;
                IReadOnlyList<TaskWithTags> all = await _repository.GetTasksAsync(includeArchived: false, cancellationToken: cancellationToken).ConfigureAwait(false);
                if (string.IsNullOrEmpty(kw))
                {
                    return all.Select(t => ToQueryMatch(t, tz)).ToList();
                }

                return all
                    .Where(t =>
                        t.Task.Title.Contains(kw, StringComparison.OrdinalIgnoreCase) ||
                        t.Task.Notes.Contains(kw, StringComparison.OrdinalIgnoreCase) ||
                        t.Tags.Any(tag => tag.Name.Contains(kw, StringComparison.OrdinalIgnoreCase)))
                    .Select(t => ToQueryMatch(t, tz))
                    .ToList();
            }

            default:
            {
                IReadOnlyList<TaskWithTags> all = await _repository.GetTasksAsync(includeArchived: false, cancellationToken: cancellationToken).ConfigureAwait(false);
                return all.Select(t => ToQueryMatch(t, tz)).ToList();
            }
        }
    }

    // =========================================================================
    // Target Resolution & Helpers
    // =========================================================================

    public async Task<TaskItem?> ResolveTaskAsync(
        string? taskId,
        string? titleHint,
        bool includeArchived,
        CancellationToken cancellationToken = default)
    {
        if (!string.IsNullOrWhiteSpace(taskId))
        {
            TaskItem? exact = await _repository.GetTaskByIdAsync(taskId.Trim(), includeDeleted: false, cancellationToken).ConfigureAwait(false);
            if (exact is not null)
            {
                return exact;
            }
        }

        if (string.IsNullOrWhiteSpace(titleHint))
        {
            return null;
        }

        IReadOnlyList<TaskWithTags> tasks = await _repository.GetTasksAsync(includeArchived: includeArchived, cancellationToken: cancellationToken).ConfigureAwait(false);
        return MatchBestTaskByHint(tasks.Select(t => t.Task).ToList(), titleHint);
    }

    private async Task<OccurrenceWithTask?> ResolveActiveOccurrenceAsync(
        string? occurrenceId,
        string? taskId,
        string? titleHint,
        long nowMs,
        CancellationToken cancellationToken)
    {
        // 1. Exact occurrenceId
        if (!string.IsNullOrWhiteSpace(occurrenceId))
        {
            OccurrenceWithTask? occ = await _repository.GetOccurrenceWithTaskAsync(occurrenceId.Trim(), cancellationToken).ConfigureAwait(false);
            if (occ is not null && !occ.Occurrence.Deleted && !occ.Task.Deleted)
            {
                return occ;
            }
        }

        // 2. Exact taskId -> pick earliest active occurrence
        if (!string.IsNullOrWhiteSpace(taskId))
        {
            TaskItem? task = await _repository.GetTaskByIdAsync(taskId.Trim(), includeDeleted: false, cancellationToken).ConfigureAwait(false);
            if (task is not null)
            {
                Occurrence? occ = await PickBestActiveOccurrenceForTaskAsync(task.Id, cancellationToken).ConfigureAwait(false);
                if (occ is not null)
                {
                    IReadOnlyList<TagItem> tags = await _repository.GetTagsForTaskAsync(task.Id, cancellationToken).ConfigureAwait(false);
                    return new OccurrenceWithTask(occ, task, tags);
                }
            }
        }

        if (string.IsNullOrWhiteSpace(titleHint))
        {
            return null;
        }

        string hint = titleHint.Trim();

        // 3. Favor today / overdue / active timers / inbox first per spec §3 Safety & Preview Contract
        TodayViewData today = await _repository.GetTodayViewAsync(nowMs, cancellationToken).ConfigureAwait(false);
        List<OccurrenceWithTask> todayCandidates = today.ActiveTimers
            .Concat(today.Overdue)
            .Concat(today.TodayActive)
            .Concat(today.InboxPending)
            .ToList();

        OccurrenceWithTask? fromToday = MatchBestOccurrenceByHint(todayCandidates, hint);
        if (fromToday is not null)
        {
            return fromToday;
        }

        // 4. Fallback to all upcoming active fires
        IReadOnlyList<OccurrenceWithTask> upcoming = await _repository.GetActiveUpcomingFiresAsync(cancellationToken: cancellationToken).ConfigureAwait(false);
        OccurrenceWithTask? fromUpcoming = MatchBestOccurrenceByHint(upcoming, hint);
        if (fromUpcoming is not null)
        {
            return fromUpcoming;
        }

        // 5. Final fallback: resolve task by title and pick its best active occurrence
        TaskItem? fallbackTask = await ResolveTaskAsync(null, hint, includeArchived: false, cancellationToken).ConfigureAwait(false);
        if (fallbackTask is not null)
        {
            Occurrence? occ = await PickBestActiveOccurrenceForTaskAsync(fallbackTask.Id, cancellationToken).ConfigureAwait(false);
            if (occ is not null)
            {
                IReadOnlyList<TagItem> tags = await _repository.GetTagsForTaskAsync(fallbackTask.Id, cancellationToken).ConfigureAwait(false);
                return new OccurrenceWithTask(occ, fallbackTask, tags);
            }
        }

        return null;
    }

    private async Task<Occurrence?> PickBestActiveOccurrenceForTaskAsync(string taskId, CancellationToken cancellationToken)
    {
        IReadOnlyList<Occurrence> all = await _repository.GetOccurrencesForTaskAsync(taskId, includeDeleted: false, cancellationToken).ConfigureAwait(false);
        return all
            .Where(o => o.State is OccurrenceState.Fired or OccurrenceState.Pending or OccurrenceState.Snoozed or OccurrenceState.Missed)
            .OrderBy(o => o.State == OccurrenceState.Fired ? 0 : o.State == OccurrenceState.Missed ? 1 : 2)
            .ThenBy(o => o.SnoozeUntilMs ?? o.ScheduledAtMs ?? long.MaxValue)
            .FirstOrDefault();
    }

    private static TaskItem? MatchBestTaskByHint(IReadOnlyList<TaskItem> candidates, string hint)
    {
        string clean = hint.Trim();
        if (string.IsNullOrEmpty(clean) || candidates.Count == 0)
        {
            return null;
        }

        return candidates.FirstOrDefault(t => !t.Archived && string.Equals(t.Title, clean, StringComparison.OrdinalIgnoreCase))
            ?? candidates.FirstOrDefault(t => string.Equals(t.Title, clean, StringComparison.OrdinalIgnoreCase))
            ?? candidates.FirstOrDefault(t => !t.Archived && t.Title.StartsWith(clean, StringComparison.OrdinalIgnoreCase))
            ?? candidates.FirstOrDefault(t => !t.Archived && t.Title.Contains(clean, StringComparison.OrdinalIgnoreCase))
            ?? candidates.FirstOrDefault(t => !t.Archived && clean.Contains(t.Title, StringComparison.OrdinalIgnoreCase))
            ?? candidates.FirstOrDefault(t => t.Title.Contains(clean, StringComparison.OrdinalIgnoreCase));
    }

    private static OccurrenceWithTask? MatchBestOccurrenceByHint(IReadOnlyList<OccurrenceWithTask> candidates, string hint)
    {
        string clean = hint.Trim();
        if (string.IsNullOrEmpty(clean) || candidates.Count == 0)
        {
            return null;
        }

        return candidates.FirstOrDefault(c => string.Equals(c.Task.Title, clean, StringComparison.OrdinalIgnoreCase))
            ?? candidates.FirstOrDefault(c => c.Task.Title.StartsWith(clean, StringComparison.OrdinalIgnoreCase))
            ?? candidates.FirstOrDefault(c => c.Task.Title.Contains(clean, StringComparison.OrdinalIgnoreCase))
            ?? candidates.FirstOrDefault(c => clean.Contains(c.Task.Title, StringComparison.OrdinalIgnoreCase));
    }

    private static AiQueryMatch ToQueryMatch(OccurrenceWithTask item, TimeZoneInfo tz)
    {
        long? effectiveMs = item.Occurrence.State == OccurrenceState.Snoozed && item.Occurrence.SnoozeUntilMs.HasValue
            ? item.Occurrence.SnoozeUntilMs.Value
            : item.Occurrence.ScheduledAtMs;

        string summary = FormatScheduleForQuery(item.Task, effectiveMs, item.Occurrence.State, tz);
        return new AiQueryMatch(
            TaskId: item.Task.Id,
            OccurrenceId: item.Occurrence.Id,
            Title: item.Task.Title,
            TriggerType: item.Task.TriggerType,
            State: item.Occurrence.State,
            ScheduledAtMs: effectiveMs,
            AckMode: item.Task.AckMode,
            ScheduleSummary: summary,
            Tags: item.Tags.Select(t => t.Name).ToArray());
    }

    private static AiQueryMatch ToQueryMatch(TaskWithTags item, TimeZoneInfo tz)
    {
        long? nextMs = item.NextActiveOccurrence?.SnoozeUntilMs ?? item.NextActiveOccurrence?.ScheduledAtMs ?? item.Task.DueAtMs;
        string summary = FormatScheduleForQuery(item.Task, nextMs, item.NextActiveOccurrence?.State, tz);
        return new AiQueryMatch(
            TaskId: item.Task.Id,
            OccurrenceId: item.NextActiveOccurrence?.Id,
            Title: item.Task.Title,
            TriggerType: item.Task.TriggerType,
            State: item.NextActiveOccurrence?.State,
            ScheduledAtMs: nextMs,
            AckMode: item.Task.AckMode,
            ScheduleSummary: summary,
            Tags: item.Tags.Select(t => t.Name).ToArray());
    }

    private static string FormatScheduleForQuery(TaskItem task, long? ms, OccurrenceState? state, TimeZoneInfo tz)
    {
        string statePrefix = state switch
        {
            OccurrenceState.Missed => "已错过 · ",
            OccurrenceState.Fired => "待确认 · ",
            OccurrenceState.Snoozed => "已推迟至 ",
            _ => string.Empty
        };

        if (task.TriggerType == TriggerType.Timer && !ms.HasValue)
        {
            return $"计时模板 · {Math.Max(1, task.TimerMinutes ?? 1)} 分钟";
        }

        if (ms.HasValue)
        {
            DateTimeOffset zoned = TimeZoneHelper.UtcMsToZoned(ms.Value, tz);
            return $"{statePrefix}{zoned:yyyy-MM-dd HH:mm} · {task.TriggerType.ToDisplayName()}";
        }

        return task.TriggerType.ToDisplayName();
    }

    private static long? ParseIsoToUtcMs(string? iso)
    {
        if (string.IsNullOrWhiteSpace(iso))
        {
            return null;
        }

        return DateTimeOffset.TryParse(iso.Trim(), CultureInfo.InvariantCulture, DateTimeStyles.RoundtripKind, out DateTimeOffset dto)
            ? dto.ToUnixTimeMilliseconds()
            : null;
    }
}
