using TodoAssistant.Core.Models;

namespace TodoAssistant.Core.Undo;

/// <summary>
/// E-02b / I-09b: Snapshot-based undo tokens matching Android's <c>com.todoassistant.data.undo.UndoToken</c>.
/// Restoring via <c>TodoRepository.UndoAsync(token)</c> atomically restores previous entity snapshots,
/// cleans up side-effect rows (such as newly spawned INTERVAL next occurrences), revives auto-deleted
/// ad-hoc timer tasks, stamps fresh monotonic HLC/local_seq, and logs <c>reopen</c> with
/// <c>{"undo":true,"from":"..."}</c> per <c>spec/data-model.md</c> §4.
/// </summary>
public abstract record UndoToken;

public sealed record OccurrenceUndoToken(
    Occurrence Previous,
    string FromAction,
    string? CreatedIntervalOccurrenceId = null,
    string? AutoDeletedAdhocTaskId = null) : UndoToken;

public sealed record TaskArchiveUndoToken(
    string TaskId,
    bool PreviousArchived) : UndoToken;

public sealed record TaskDeleteUndoToken(
    string TaskId,
    IReadOnlyList<string> PreviousOccurrenceIds,
    IReadOnlyList<string> PreviousTagIds,
    IReadOnlyList<Occurrence>? PreviousOccurrences = null) : UndoToken;

public sealed record TaskCreateUndoToken(
    string TaskId) : UndoToken;

public sealed record InboxScheduleUndoToken(
    string TaskId,
    TaskItem PreviousTask,
    IReadOnlyList<Occurrence> PreviousOccurrences) : UndoToken;

public sealed record TaskRescheduleUndoToken(
    string TaskId,
    TaskItem PreviousTask,
    IReadOnlyList<Occurrence> PreviousOccurrences) : UndoToken;

public sealed record TagDeleteUndoToken(
    TagItem Tag,
    IReadOnlyList<string> LinkedTaskIds) : UndoToken;

public sealed record BatchTagAssignUndoToken(
    IReadOnlyList<string> TaskIds,
    string TagId,
    bool WasAdded) : UndoToken;

public sealed record BatchUndoToken(
    IReadOnlyList<UndoToken> Tokens) : UndoToken;
