package com.todoassistant.ui.timer

import android.content.ComponentName
import android.content.Context
import android.service.quicksettings.TileService
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.todoassistant.data.TaskDraft
import com.todoassistant.data.TodoRepository
import com.todoassistant.data.local.TimerTemplateLocalMetaEntity
import com.todoassistant.data.preferences.DevicePreferencesRepository
import com.todoassistant.domain.AckMode
import com.todoassistant.domain.NagPolicy
import com.todoassistant.domain.OccurrenceWithTask
import com.todoassistant.domain.Task
import com.todoassistant.domain.TriggerType
import com.todoassistant.reminder.TimerLiveUpdateController
import com.todoassistant.tile.QuickTimerTileService
import com.todoassistant.ui.common.UiEvent
import com.todoassistant.ui.common.UiEventBus
import com.todoassistant.widget.WidgetUpdater
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

data class StarterTimerTemplate(
    val title: String,
    val emoji: String,
    val minutes: Int,
    val notes: String,
    val ackMode: AckMode = AckMode.CONFIRM,
)

data class TimerUiState(
    val isLoaded: Boolean = false,
    val activeTimers: List<OccurrenceWithTask> = emptyList(),
    val templates: List<Task> = emptyList(),
    val templateMeta: Map<String, TimerTemplateLocalMetaEntity> = emptyMap(),
    val timerStartedAtMap: Map<String, Long> = emptyMap(),
    val defaultAckMode: AckMode = AckMode.CONFIRM,
    val tileDefaultTemplateId: String? = null,
)

@HiltViewModel
class TimerViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    private val todoRepository: TodoRepository,
    private val preferencesRepository: DevicePreferencesRepository,
    private val timerLiveUpdateController: TimerLiveUpdateController,
    private val widgetUpdater: WidgetUpdater,
    val uiEventBus: UiEventBus,
) : ViewModel() {

    private val _highlightedOccurrenceId = MutableStateFlow<String?>(null)
    val highlightedOccurrenceId: StateFlow<String?> = _highlightedOccurrenceId.asStateFlow()

    val uiState: StateFlow<TimerUiState> = combine(
        todoRepository.observeTimerWidgetSnapshot(),
        preferencesRepository.defaultReminderSettingsFlow,
        preferencesRepository.tileDefaultTimerTemplateIdFlow,
    ) { snap, defaults, tileDefaultId ->
        TimerUiState(
            isLoaded = true,
            activeTimers = snap.activeTimers,
            templates = snap.templates,
            templateMeta = snap.templateMeta,
            timerStartedAtMap = snap.timerStartedAtMap,
            defaultAckMode = defaults.defaultAckMode,
            tileDefaultTemplateId = tileDefaultId,
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000L),
        initialValue = TimerUiState(),
    )

    /**
     * T-02: By default, tapping a template that is already running scrolls to and highlights its active card
     * instead of spawning a duplicate. Passing `allowDuplicate = true` from the context menu starts another.
     */
    fun startTemplate(task: Task, allowDuplicate: Boolean = false, onAlreadyRunning: (occurrenceId: String) -> Unit = {}) {
        val existingActive = uiState.value.activeTimers.firstOrNull { it.task.id == task.id }
        if (existingActive != null && !allowDuplicate) {
            pulseHighlight(existingActive.occurrence.id)
            onAlreadyRunning(existingActive.occurrence.id)
            uiEventBus.showMessage("「${task.title}」正在计时中，长按模板可再开一个")
            return
        }
        viewModelScope.launch {
            runCatching {
                val started = todoRepository.startTimer(task.id, allowDuplicate = allowDuplicate)
                if (started != null) {
                    timerLiveUpdateController.syncLiveTimerState()
                    widgetUpdater.updateAllWidgets()
                    uiEventBus.showMessage("已开始「${task.title}」倒计时（${task.timerMinutes ?: 1} 分钟）")
                }
            }.onFailure { err ->
                uiEventBus.showError(err, "启动计时失败")
            }
        }
    }

    /**
     * T-01 / D6: Quick countdown chips start a temporary ad-hoc timer that does NOT pollute templates
     * and auto-soft-deletes upon completion/cancel.
     */
    fun startQuickAdhocCountdown(minutes: Int, customTitle: String? = null) {
        viewModelScope.launch {
            runCatching {
                val safeMins = minutes.coerceIn(1, 1440)
                val title = customTitle?.trim()?.ifBlank { null } ?: "${safeMins} 分钟倒计时"
                val ackMode = uiState.value.defaultAckMode
                val started = todoRepository.startAdhocTimer(
                    title = title,
                    minutes = safeMins,
                    ackMode = ackMode,
                )
                if (started != null) {
                    timerLiveUpdateController.syncLiveTimerState()
                    widgetUpdater.updateAllWidgets()
                    uiEventBus.showMessage("已开始临时计时：$title")
                }
            }.onFailure { err ->
                uiEventBus.showError(err, "启动临时计时失败")
            }
        }
    }

    fun saveTemplate(
        editingTaskId: String?,
        title: String,
        emoji: String,
        minutes: Int,
        ackMode: AckMode,
        notes: String,
    ) {
        viewModelScope.launch {
            runCatching {
                val draft = TaskDraft(
                    title = title,
                    notes = notes,
                    triggerType = TriggerType.TIMER,
                    timerMinutes = minutes,
                    ackMode = ackMode,
                    nagPolicy = NagPolicy.DEFAULT,
                )
                val savedTask = if (editingTaskId != null) {
                    todoRepository.updateTask(editingTaskId, draft)
                } else {
                    todoRepository.createTask(draft)
                }
                if (savedTask != null) {
                    todoRepository.saveTimerTemplateMeta(savedTask.id, emoji)
                    widgetUpdater.updateAllWidgets()
                    uiEventBus.showMessage(if (editingTaskId != null) "已保存模板「$title」" else "已创建模板「$title」")
                }
            }.onFailure { err ->
                uiEventBus.showError(err, "保存计时模板失败")
            }
        }
    }

    fun duplicateTemplate(task: Task) {
        viewModelScope.launch {
            runCatching {
                val copy = todoRepository.duplicateTimerTemplate(task.id)
                if (copy != null) {
                    widgetUpdater.updateAllWidgets()
                    uiEventBus.showMessage("已复制模板「${copy.title}」")
                }
            }.onFailure { err ->
                uiEventBus.showError(err, "复制模板失败")
            }
        }
    }

    fun deleteTemplate(task: Task) {
        viewModelScope.launch {
            runCatching {
                val token = todoRepository.softDeleteTaskWithUndo(task.id)
                widgetUpdater.updateAllWidgets()
                if (token != null) {
                    uiEventBus.showMessage("已删除模板「${task.title}」", undoToken = token)
                }
            }.onFailure { err ->
                uiEventBus.showError(err, "删除模板失败")
            }
        }
    }

    fun setAsTileDefault(task: Task) {
        viewModelScope.launch {
            runCatching {
                preferencesRepository.setTileDefaultTimerTemplateId(task.id)
                runCatching {
                    TileService.requestListeningState(
                        context,
                        ComponentName(context, QuickTimerTileService::class.java),
                    )
                }
                uiEventBus.showMessage("已将「${task.title}」设为快捷磁贴默认模板")
            }.onFailure { err ->
                uiEventBus.showError(err, "设置磁贴默认模板失败")
            }
        }
    }

    fun moveTemplateOrder(taskId: String, delta: Int) {
        viewModelScope.launch {
            val ids = uiState.value.templates.map { it.id }.toMutableList()
            val idx = ids.indexOf(taskId)
            val targetIdx = (idx + delta).coerceIn(0, ids.lastIndex)
            if (idx < 0 || idx == targetIdx) return@launch
            val moved = ids.removeAt(idx)
            ids.add(targetIdx, moved)
            todoRepository.reorderTimerTemplates(ids)
            widgetUpdater.updateAllWidgets()
        }
    }

    fun markDone(item: OccurrenceWithTask) {
        viewModelScope.launch {
            runCatching {
                val res = todoRepository.markDoneWithUndo(item.occurrence.id)
                timerLiveUpdateController.syncLiveTimerState()
                if (res != null) {
                    uiEventBus.showMessage("已完成「${item.task.title}」", undoToken = res.second)
                }
            }.onFailure { err ->
                uiEventBus.showError(err, "完成计时失败")
            }
        }
    }

    fun extendMinutes(item: OccurrenceWithTask, minutes: Int) {
        viewModelScope.launch {
            runCatching {
                todoRepository.extendMinutes(item.occurrence.id, minutes)
                timerLiveUpdateController.syncLiveTimerState()
                widgetUpdater.updateAllWidgets()
                uiEventBus.showMessage("已为「${item.task.title}」延长 $minutes 分钟")
            }.onFailure { err ->
                uiEventBus.showError(err, "延长计时失败")
            }
        }
    }

    fun cancelActiveTimer(item: OccurrenceWithTask) {
        viewModelScope.launch {
            runCatching {
                val res = todoRepository.markSkippedWithUndo(item.occurrence.id)
                timerLiveUpdateController.syncLiveTimerState()
                if (res != null) {
                    uiEventBus.showMessage("已取消「${item.task.title}」", undoToken = res.second)
                }
            }.onFailure { err ->
                uiEventBus.showError(err, "取消计时失败")
            }
        }
    }

    fun openDetail(occurrenceId: String) {
        uiEventBus.emit(UiEvent.OpenOccurrenceDetail(occurrenceId))
    }

    fun addStarterTemplate(template: StarterTimerTemplate) {
        saveTemplate(
            editingTaskId = null,
            title = template.title,
            emoji = template.emoji,
            minutes = template.minutes,
            ackMode = template.ackMode,
            notes = template.notes,
        )
    }

    fun addAllStarterTemplates() {
        viewModelScope.launch {
            val existingTitles = uiState.value.templates.map { it.title }.toSet()
            STARTER_TEMPLATES
                .filter { it.title !in existingTitles }
                .forEach { tpl ->
                    val created = todoRepository.createTask(
                        TaskDraft(
                            title = tpl.title,
                            notes = tpl.notes,
                            triggerType = TriggerType.TIMER,
                            timerMinutes = tpl.minutes,
                            ackMode = tpl.ackMode,
                            nagPolicy = NagPolicy.DEFAULT,
                        ),
                    )
                    todoRepository.saveTimerTemplateMeta(created.id, tpl.emoji)
                }
            widgetUpdater.updateAllWidgets()
            uiEventBus.showMessage("已添加常用计时模板")
        }
    }

    private fun pulseHighlight(occurrenceId: String) {
        viewModelScope.launch {
            _highlightedOccurrenceId.value = occurrenceId
            delay(1_600L)
            if (_highlightedOccurrenceId.value == occurrenceId) {
                _highlightedOccurrenceId.value = null
            }
        }
    }

    companion object {
        val QUICK_COUNTDOWN_MINUTES = listOf(5, 10, 15, 25, 45)

        val STARTER_TEMPLATES = listOf(
            StarterTimerTemplate("洗衣服", "🧺", 45, "洗衣机结束提醒及时晾晒", AckMode.CONFIRM),
            StarterTimerTemplate("煮饭", "🍚", 30, "电饭煲焖饭完成提醒", AckMode.CONFIRM),
            StarterTimerTemplate("番茄钟", "🍅", 25, "25 分钟专注倒计时", AckMode.NOTIFY),
        )
    }
}
