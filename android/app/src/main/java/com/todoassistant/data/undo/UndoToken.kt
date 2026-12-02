package com.todoassistant.data.undo

import com.todoassistant.domain.Occurrence

/**
 * Snapshot-based undo tokens returned by [com.todoassistant.data.TodoRepository] write operations.
 * Restoring via `TodoRepository.restore(token)` atomically restores previous occurrence/task states,
 * cleans up side-effect entities (like newly created INTERVAL next occurrences), stamps fresh HLC/seq,
 * and re-arms alarms (fixes U-01, U-02, T-03, U-18).
 */
sealed interface UndoToken {

    data class OccurrenceUndo(
        val previous: Occurrence,
        val fromAction: String,
        val createdIntervalOccurrenceId: String? = null,
        val autoDeletedAdhocTaskId: String? = null,
    ) : UndoToken

    data class TaskArchiveUndo(
        val taskId: String,
        val previousArchived: Boolean,
    ) : UndoToken

    data class TaskDeleteUndo(
        val taskId: String,
        val previousOccurrenceIds: List<String>,
        val previousTagIds: List<String>,
    ) : UndoToken

    data class TaskCreateUndo(
        val taskId: String,
    ) : UndoToken

    data class BatchUndo(
        val tokens: List<UndoToken>,
    ) : UndoToken
}
