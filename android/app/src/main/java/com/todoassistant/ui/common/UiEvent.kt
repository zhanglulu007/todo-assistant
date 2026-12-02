package com.todoassistant.ui.common

import com.todoassistant.data.undo.UndoToken
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import java.time.LocalDate
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Root-level UI events (`02-交互与易用性改造.md` §2.1).
 * Lifting Snackbar & Undo to `TodoAssistantRoot` guarantees Undo stays active across Tab switches.
 */
sealed interface UiEvent {
    data class ShowSnackbar(
        val message: String,
        val undoToken: UndoToken? = null,
        val actionLabel: String? = null,
        val onAction: (() -> Unit)? = null,
        val isError: Boolean = false,
    ) : UiEvent

    data class OpenOccurrenceDetail(
        val occurrenceId: String,
    ) : UiEvent

    data class OpenQuickAdd(
        val mode: String = "task",
        val initialText: String? = null,
        val initialDate: LocalDate? = null,
    ) : UiEvent

    data class OpenTimerTemplateEditor(
        val taskId: String? = null,
    ) : UiEvent

    data class Navigate(
        val route: String,
    ) : UiEvent
}

@Singleton
class UiEventBus @Inject constructor() {
    private val _events = MutableSharedFlow<UiEvent>(extraBufferCapacity = 32)
    val events: SharedFlow<UiEvent> = _events.asSharedFlow()

    fun emit(event: UiEvent) {
        _events.tryEmit(event)
    }

    fun showMessage(
        message: String,
        undoToken: UndoToken? = null,
        actionLabel: String? = null,
        onAction: (() -> Unit)? = null,
        isError: Boolean = false,
    ) {
        emit(
            UiEvent.ShowSnackbar(
                message = message,
                undoToken = undoToken,
                actionLabel = actionLabel,
                onAction = onAction,
                isError = isError,
            ),
        )
    }

    fun showError(error: Throwable, fallback: String = "操作失败，请重试", onRetry: (() -> Unit)? = null) {
        emit(
            UiEvent.ShowSnackbar(
                message = ErrorText.from(error, fallback),
                actionLabel = if (onRetry != null) "重试" else null,
                onAction = onRetry,
                isError = true,
            ),
        )
    }
}
