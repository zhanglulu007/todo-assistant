package com.todoassistant.ui.timer

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.todoassistant.data.TaskDraft
import com.todoassistant.data.TodoRepository
import com.todoassistant.domain.AckMode
import com.todoassistant.domain.NagPolicy
import com.todoassistant.domain.OccurrenceWithTask
import com.todoassistant.domain.Task
import com.todoassistant.domain.TriggerType
import com.todoassistant.reminder.TimerLiveUpdateController
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

data class StarterTimerTemplate(
    val title: String,
    val minutes: Int,
    val notes: String,
    val ackMode: AckMode = AckMode.CONFIRM,
)

data class TimerUiState(
    val activeTimers: List<OccurrenceWithTask> = emptyList(),
    val templates: List<Task> = emptyList(),
)

@HiltViewModel
class TimerViewModel @Inject constructor(
    private val todoRepository: TodoRepository,
    private val timerLiveUpdateController: TimerLiveUpdateController,
) : ViewModel() {

    val uiState: StateFlow<TimerUiState> = combine(
        todoRepository.observeActiveTimers(),
        todoRepository.observeTimerTemplates(),
    ) { active, templates ->
        TimerUiState(activeTimers = active, templates = templates)
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000L),
        initialValue = TimerUiState(),
    )

    fun startTimer(taskId: String) {
        viewModelScope.launch {
            todoRepository.startTimer(taskId)
            timerLiveUpdateController.syncLiveTimerState()
        }
    }

    fun startQuickCountdown(minutes: Int) {
        viewModelScope.launch {
            val existing = uiState.value.templates.firstOrNull {
                it.timerMinutes == minutes && it.title == "${minutes} 分钟倒计时"
            }
            val taskId = existing?.id ?: todoRepository.createTask(
                TaskDraft(
                    title = "${minutes} 分钟倒计时",
                    notes = "快捷倒计时",
                    triggerType = TriggerType.TIMER,
                    timerMinutes = minutes,
                    ackMode = AckMode.CONFIRM,
                    nagPolicy = NagPolicy.DEFAULT,
                ),
            ).id
            todoRepository.startTimer(taskId)
            timerLiveUpdateController.syncLiveTimerState()
        }
    }

    fun markDone(occurrenceId: String) {
        viewModelScope.launch {
            todoRepository.markDone(occurrenceId)
            timerLiveUpdateController.syncLiveTimerState()
        }
    }

    fun snooze10m(occurrenceId: String) {
        viewModelScope.launch {
            todoRepository.extendMinutes(occurrenceId, 10)
            timerLiveUpdateController.syncLiveTimerState()
        }
    }

    fun cancelActiveTimer(occurrenceId: String) {
        viewModelScope.launch {
            todoRepository.markSkipped(occurrenceId)
            timerLiveUpdateController.syncLiveTimerState()
        }
    }

    fun reopen(occurrenceId: String) {
        viewModelScope.launch {
            todoRepository.reopen(occurrenceId)
            timerLiveUpdateController.syncLiveTimerState()
        }
    }

    fun deleteTemplate(taskId: String) {
        viewModelScope.launch {
            todoRepository.softDeleteTask(taskId)
        }
    }

    fun addStarterTemplate(template: StarterTimerTemplate) {
        viewModelScope.launch {
            todoRepository.createTask(
                TaskDraft(
                    title = template.title,
                    notes = template.notes,
                    triggerType = TriggerType.TIMER,
                    timerMinutes = template.minutes,
                    ackMode = template.ackMode,
                    nagPolicy = NagPolicy.DEFAULT,
                ),
            )
        }
    }

    fun addAllStarterTemplates() {
        viewModelScope.launch {
            val existingTitles = uiState.value.templates.map { it.title }.toSet()
            STARTER_TEMPLATES
                .filter { it.title !in existingTitles }
                .forEach { tpl ->
                    todoRepository.createTask(
                        TaskDraft(
                            title = tpl.title,
                            notes = tpl.notes,
                            triggerType = TriggerType.TIMER,
                            timerMinutes = tpl.minutes,
                            ackMode = tpl.ackMode,
                            nagPolicy = NagPolicy.DEFAULT,
                        ),
                    )
                }
        }
    }

    companion object {
        val QUICK_COUNTDOWN_MINUTES = listOf(5, 15, 25, 45)

        val STARTER_TEMPLATES = listOf(
            StarterTimerTemplate("洗衣服", 45, "洗衣机结束提醒及时晾晒", AckMode.CONFIRM),
            StarterTimerTemplate("煮饭", 30, "电饭煲焖饭完成提醒", AckMode.CONFIRM),
            StarterTimerTemplate("番茄钟", 25, "25 分钟专注倒计时", AckMode.NOTIFY),
        )
    }
}
