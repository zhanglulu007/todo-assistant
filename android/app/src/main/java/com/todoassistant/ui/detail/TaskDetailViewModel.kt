package com.todoassistant.ui.detail

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.todoassistant.data.TodoRepository
import com.todoassistant.domain.OccurrenceWithTask
import com.todoassistant.domain.ReminderStateMachine
import com.todoassistant.domain.Tag
import com.todoassistant.domain.TriggerType
import com.todoassistant.reminder.TimerLiveUpdateController
import com.todoassistant.ui.common.UiEventBus
import com.todoassistant.ui.components.TodoFormatting
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import java.time.ZoneId
import javax.inject.Inject

data class TaskDetailData(
    val item: OccurrenceWithTask,
    val tags: List<Tag>,
)

@HiltViewModel
class TaskDetailViewModel @Inject constructor(
    private val todoRepository: TodoRepository,
    private val timerLiveUpdateController: TimerLiveUpdateController,
    private val uiEventBus: UiEventBus,
) : ViewModel() {

    fun observeDetail(occurrenceId: String): Flow<TaskDetailData?> = combine(
        todoRepository.observeOccurrenceWithTask(occurrenceId),
        todoRepository.observeTaskTagsMap(),
    ) { item, tagsByTaskId ->
        item?.let {
            TaskDetailData(item = it, tags = tagsByTaskId[it.task.id].orEmpty())
        }
    }

    fun markDone(item: OccurrenceWithTask, onDismiss: () -> Unit) {
        viewModelScope.launch {
            runCatching {
                val res = todoRepository.markDoneWithUndo(item.occurrence.id)
                timerLiveUpdateController.syncLiveTimerState()
                if (res != null) {
                    uiEventBus.showMessage(
                        message = "已完成「${item.task.title}」",
                        undoToken = res.second,
                    )
                    onDismiss()
                }
            }.onFailure { err ->
                uiEventBus.showError(err, "标记完成失败")
            }
        }
    }

    fun markSkipped(item: OccurrenceWithTask, onDismiss: () -> Unit) {
        viewModelScope.launch {
            runCatching {
                val res = todoRepository.markSkippedWithUndo(item.occurrence.id)
                timerLiveUpdateController.syncLiveTimerState()
                if (res != null) {
                    uiEventBus.showMessage(
                        message = "已跳过「${item.task.title}」",
                        undoToken = res.second,
                    )
                    onDismiss()
                }
            }.onFailure { err ->
                uiEventBus.showError(err, "跳过失败")
            }
        }
    }

    fun reopen(item: OccurrenceWithTask) {
        viewModelScope.launch {
            runCatching {
                val res = todoRepository.reopenWithUndo(item.occurrence.id)
                timerLiveUpdateController.syncLiveTimerState()
                if (res != null) {
                    uiEventBus.showMessage(
                        message = "已重新打开「${item.task.title}」",
                        undoToken = res.second,
                    )
                }
            }.onFailure { err ->
                uiEventBus.showError(err, "重新打开失败")
            }
        }
    }

    fun extendTimerMinutes(item: OccurrenceWithTask, minutes: Int, onDismiss: () -> Unit) {
        viewModelScope.launch {
            runCatching {
                val res = todoRepository.extendMinutesWithUndo(item.occurrence.id, minutes)
                timerLiveUpdateController.syncLiveTimerState()
                if (res != null) {
                    uiEventBus.showMessage(
                        message = "已延长「${item.task.title}」$minutes 分钟",
                        undoToken = res.second,
                    )
                    onDismiss()
                }
            }.onFailure { err ->
                uiEventBus.showError(err, "延长计时失败")
            }
        }
    }

    fun snoozeMinutes(item: OccurrenceWithTask, minutes: Int, onDismiss: () -> Unit) {
        viewModelScope.launch {
            runCatching {
                val res = todoRepository.snoozeMinutesWithUndo(item.occurrence.id, minutes)
                timerLiveUpdateController.syncLiveTimerState()
                if (res != null) {
                    val targetMs = res.first.snoozeUntilMs ?: res.first.scheduledAtMs
                    val label = targetMs?.let { TodoFormatting.formatEpochDateTime(it, ZoneId.systemDefault()) }
                        ?: if (minutes >= 60) "${minutes / 60} 小时后" else "$minutes 分钟后"
                    uiEventBus.showMessage(
                        message = "已推迟至 $label",
                        undoToken = res.second,
                    )
                    onDismiss()
                }
            }.onFailure { err ->
                uiEventBus.showError(err, "推迟失败")
            }
        }
    }

    fun snoozeTonight(item: OccurrenceWithTask, onDismiss: () -> Unit) {
        viewModelScope.launch {
            runCatching {
                val nowMs = System.currentTimeMillis()
                val label = ReminderStateMachine.tonightSnoozeLabel(nowMs, item.task.timezone)
                val res = todoRepository.snoozeTonightWithUndo(item.occurrence.id, nowMs = nowMs, timezone = item.task.timezone)
                timerLiveUpdateController.syncLiveTimerState()
                if (res != null) {
                    uiEventBus.showMessage(
                        message = "已推迟至 $label",
                        undoToken = res.second,
                    )
                    onDismiss()
                }
            }.onFailure { err ->
                uiEventBus.showError(err, "推迟失败")
            }
        }
    }

    fun rescheduleTo(item: OccurrenceWithTask, targetEpochMs: Long, label: String, onDismiss: () -> Unit) {
        viewModelScope.launch {
            runCatching {
                if (item.task.triggerType == TriggerType.INBOX) {
                    val res = todoRepository.scheduleInboxTaskWithUndo(item.task.id, targetEpochMs)
                    if (res != null) {
                        uiEventBus.showMessage("已安排至 $label", undoToken = res.second)
                    }
                    onDismiss()
                } else {
                    val res = todoRepository.snoozeWithUndo(item.occurrence.id, targetEpochMs)
                    timerLiveUpdateController.syncLiveTimerState()
                    if (res != null) {
                        uiEventBus.showMessage(
                            message = "已改到 $label",
                            undoToken = res.second,
                        )
                        onDismiss()
                    }
                }
            }.onFailure { err ->
                uiEventBus.showError(err, "修改时间失败")
            }
        }
    }

    fun toggleSubtask(taskId: String, subtaskId: String) {
        viewModelScope.launch {
            runCatching {
                todoRepository.toggleSubtask(taskId, subtaskId)
            }.onFailure { err ->
                uiEventBus.showError(err, "更新子任务失败")
            }
        }
    }

    fun archiveTask(item: OccurrenceWithTask, onDismiss: () -> Unit) {
        viewModelScope.launch {
            runCatching {
                val token = todoRepository.setTaskArchivedWithUndo(item.task.id, !item.task.archived)
                timerLiveUpdateController.syncLiveTimerState()
                if (token != null) {
                    val verb = if (item.task.archived) "已取消归档" else "已归档"
                    uiEventBus.showMessage(
                        message = "$verb「${item.task.title}」",
                        undoToken = token,
                    )
                    onDismiss()
                }
            }.onFailure { err ->
                uiEventBus.showError(err, "归档失败")
            }
        }
    }

    fun deleteTask(item: OccurrenceWithTask, onDismiss: () -> Unit) {
        viewModelScope.launch {
            runCatching {
                val token = todoRepository.softDeleteTaskWithUndo(item.task.id)
                timerLiveUpdateController.syncLiveTimerState()
                if (token != null) {
                    uiEventBus.showMessage(
                        message = "已删除「${item.task.title}」",
                        undoToken = token,
                    )
                    onDismiss()
                }
            }.onFailure { err ->
                uiEventBus.showError(err, "删除失败")
            }
        }
    }
}
