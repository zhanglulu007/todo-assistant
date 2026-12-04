package com.todoassistant.ui.plan

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.todoassistant.data.TodoRepository
import com.todoassistant.data.preferences.DevicePreferencesRepository
import com.todoassistant.data.undo.UndoToken
import com.todoassistant.domain.OccurrenceWithTask
import com.todoassistant.domain.Tag
import com.todoassistant.domain.TaskWithDetails
import com.todoassistant.domain.TriggerType
import com.todoassistant.reminder.TimerLiveUpdateController
import com.todoassistant.ui.common.UiEvent
import com.todoassistant.ui.common.UiEventBus
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import javax.inject.Inject

enum class PlanSegment(val wire: String, val labelZh: String) {
    UPCOMING("upcoming", "即将到来"),
    INBOX("inbox", "收件箱"),
    ALL("all", "全部任务"),
    DONE("done", "已完成"),
    ;

    companion object {
        fun fromWire(wire: String?): PlanSegment =
            entries.firstOrNull { it.wire.equals(wire, ignoreCase = true) } ?: UPCOMING
    }
}

enum class PlanSortOrder(val wire: String, val labelZh: String) {
    NEXT_FIRE(DevicePreferencesRepository.PLAN_SORT_NEXT_FIRE, "下次提醒"),
    CREATED_DESC(DevicePreferencesRepository.PLAN_SORT_CREATED, "创建时间"),
    TITLE_ASC(DevicePreferencesRepository.PLAN_SORT_TITLE, "标题"),
    TYPE(DevicePreferencesRepository.PLAN_SORT_TRIGGER_TYPE, "类型"),
    ;

    companion object {
        fun fromWire(wire: String?): PlanSortOrder =
            entries.firstOrNull { it.wire == wire } ?: NEXT_FIRE
    }
}

data class PlanDateGroup(
    val date: LocalDate,
    val items: List<OccurrenceWithTask>,
)

data class PlanUiState(
    val isLoaded: Boolean = false,
    val todayDate: LocalDate = LocalDate.now(),
    val segment: PlanSegment = PlanSegment.UPCOMING,
    val searchQuery: String = "",
    val showArchivedInAll: Boolean = false,
    val selectedTagId: String? = null,
    val sortOrder: PlanSortOrder = PlanSortOrder.NEXT_FIRE,
    val tags: List<Tag> = emptyList(),
    val tagsByTaskId: Map<String, List<Tag>> = emptyMap(),
    val upcomingGroups: List<PlanDateGroup> = emptyList(),
    val inboxItems: List<OccurrenceWithTask> = emptyList(),
    val allTasks: List<TaskWithDetails> = emptyList(),
    val completedGroups: List<PlanDateGroup> = emptyList(),
    val totalActiveCount: Int = 0,
)

@HiltViewModel
class PlanViewModel @Inject constructor(
    private val todoRepository: TodoRepository,
    private val preferencesRepository: DevicePreferencesRepository,
    private val timerLiveUpdateController: TimerLiveUpdateController,
    val uiEventBus: UiEventBus,
) : ViewModel() {

    private val todayDateFlow = MutableStateFlow(LocalDate.now())
    private val segmentFlow = MutableStateFlow(PlanSegment.UPCOMING)
    private val searchQueryFlow = MutableStateFlow("")
    private val showArchivedFlow = MutableStateFlow(false)
    private val selectedTagIdFlow = MutableStateFlow<String?>(null)

    init {
        // U2-11: Midnight date rollover ticker so "明天 / 今天 / 昨天" headers never go stale overnight.
        viewModelScope.launch {
            while (true) {
                val zone = ZoneId.systemDefault()
                val now = System.currentTimeMillis()
                val nextMidnight = LocalDate.now(zone).plusDays(1)
                    .atStartOfDay(zone).toInstant().toEpochMilli()
                val waitMs = (nextMidnight - now + 500L).coerceIn(1_000L, 25 * 3_600_000L)
                delay(waitMs)
                todayDateFlow.value = LocalDate.now(zone)
            }
        }
    }

    fun refreshTodayDate() {
        val now = LocalDate.now()
        if (todayDateFlow.value != now) {
            todayDateFlow.value = now
        }
    }

    private val filterFlow = combine(
        segmentFlow,
        searchQueryFlow,
        showArchivedFlow,
        selectedTagIdFlow,
        preferencesRepository.planSortOrderFlow,
    ) { seg, query, showArchived, tagId, sortWire ->
        FilterBundle(seg, query, showArchived, tagId, PlanSortOrder.fromWire(sortWire))
    }

    // U2-11: flatMapLatest on todayDateFlow so crossing midnight refreshes SQL [startMs, endMs) windows.
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private val dataFlow = todayDateFlow.flatMapLatest { _ ->
        combine(
            todoRepository.observeUpcomingOccurrences(days = 14),
            todoRepository.observeInboxOccurrences(),
            todoRepository.observeAllTasksWithDetails(),
            todoRepository.observeCompletedHistory(days = 30),
            todoRepository.observeTags(),
        ) { upcoming, inbox, allTasks, completed, tags ->
            DataBundle(upcoming, inbox, allTasks, completed, tags)
        }
    }

    val uiState: StateFlow<PlanUiState> = combine(dataFlow, filterFlow, todayDateFlow) { data, filter, todayDate ->
        val zone = ZoneId.systemDefault()
        val kw = filter.query.trim()

        fun matchesTaskSearch(taskTitle: String, notes: String, subtaskTitles: List<String>, taskTags: List<Tag>): Boolean {
            if (kw.isEmpty()) return true
            return taskTitle.contains(kw, ignoreCase = true) ||
                notes.contains(kw, ignoreCase = true) ||
                subtaskTitles.any { it.contains(kw, ignoreCase = true) } ||
                taskTags.any { it.name.contains(kw, ignoreCase = true) }
        }

        val tagsByTaskId = data.allTasks.associate { it.task.id to it.tags }

        val filteredUpcoming = data.upcoming.filter { item ->
            val tTags = tagsByTaskId[item.task.id].orEmpty()
            val tagOk = filter.tagId == null || tTags.any { it.id == filter.tagId }
            tagOk && matchesTaskSearch(item.task.title, item.task.notes, item.task.subtasks.map { it.title }, tTags)
        }
        val upcomingGroups = filteredUpcoming
            .groupBy { item ->
                val ms = item.occurrence.snoozeUntilMs ?: item.occurrence.scheduledAtMs ?: 0L
                Instant.ofEpochMilli(ms).atZone(zone).toLocalDate()
            }
            .entries
            .sortedBy { it.key }
            .map { PlanDateGroup(it.key, it.value) }

        val filteredInbox = data.inbox.filter { item ->
            val tTags = tagsByTaskId[item.task.id].orEmpty()
            val tagOk = filter.tagId == null || tTags.any { it.id == filter.tagId }
            tagOk && matchesTaskSearch(item.task.title, item.task.notes, item.task.subtasks.map { it.title }, tTags)
        }

        val filteredAll = data.allTasks
            .filter { detail ->
                val matchesArchive = if (filter.showArchived) detail.task.archived else !detail.task.archived
                val tagOk = filter.tagId == null || detail.tags.any { it.id == filter.tagId }
                matchesArchive && tagOk && matchesTaskSearch(
                    detail.task.title,
                    detail.task.notes,
                    detail.task.subtasks.map { it.title },
                    detail.tags,
                )
            }
            .let { list ->
                when (filter.sortOrder) {
                    PlanSortOrder.NEXT_FIRE -> list.sortedWith(
                        compareBy<TaskWithDetails> {
                            it.nextOccurrence?.snoozeUntilMs ?: it.nextOccurrence?.scheduledAtMs ?: Long.MAX_VALUE
                        }.thenByDescending { it.overdueCount }.thenByDescending { it.task.updatedAtMs },
                    )

                    PlanSortOrder.CREATED_DESC -> list.sortedByDescending { it.task.createdAtMs }
                    PlanSortOrder.TITLE_ASC -> list.sortedBy { it.task.title.lowercase() }
                    PlanSortOrder.TYPE -> list.sortedWith(
                        compareBy<TaskWithDetails> { it.task.triggerType.ordinal }.thenBy { it.task.title },
                    )
                }
            }

        val filteredCompleted = data.completed.filter { item ->
            val tTags = tagsByTaskId[item.task.id].orEmpty()
            val tagOk = filter.tagId == null || tTags.any { it.id == filter.tagId }
            tagOk && matchesTaskSearch(item.task.title, item.task.notes, item.task.subtasks.map { it.title }, tTags)
        }
        val completedGroups = filteredCompleted
            .groupBy { item ->
                val ms = item.occurrence.completedAtMs
                    ?: item.occurrence.lastFiredAtMs
                    ?: item.occurrence.scheduledAtMs
                    ?: item.occurrence.updatedAtMs
                Instant.ofEpochMilli(ms).atZone(zone).toLocalDate()
            }
            .entries
            .sortedByDescending { it.key }
            .map { PlanDateGroup(it.key, it.value) }

        PlanUiState(
            isLoaded = true,
            todayDate = todayDate,
            segment = filter.segment,
            searchQuery = filter.query,
            showArchivedInAll = filter.showArchived,
            selectedTagId = filter.tagId,
            sortOrder = filter.sortOrder,
            tags = data.tags,
            tagsByTaskId = tagsByTaskId,
            upcomingGroups = upcomingGroups,
            inboxItems = filteredInbox,
            allTasks = filteredAll,
            completedGroups = completedGroups,
            totalActiveCount = data.allTasks.count { !it.task.archived },
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000L),
        initialValue = PlanUiState(),
    )

    fun selectSegment(segment: PlanSegment) {
        segmentFlow.value = segment
    }

    fun setSearchQuery(query: String) {
        searchQueryFlow.value = query
    }

    fun setShowArchivedInAll(showArchived: Boolean) {
        showArchivedFlow.value = showArchived
    }

    fun selectTag(tagId: String?) {
        selectedTagIdFlow.value = if (selectedTagIdFlow.value == tagId) null else tagId
    }

    fun setSortOrder(order: PlanSortOrder) {
        viewModelScope.launch {
            preferencesRepository.setPlanSortOrder(order.wire)
        }
    }

    fun openDetail(occurrenceId: String) {
        uiEventBus.emit(UiEvent.OpenOccurrenceDetail(occurrenceId))
    }

    fun openQuickAdd() {
        uiEventBus.emit(UiEvent.OpenQuickAdd(mode = "task"))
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
                uiEventBus.showError(err, "完成失败")
            }
        }
    }

    fun rescheduleItem(item: OccurrenceWithTask, targetEpochMs: Long, label: String) {
        viewModelScope.launch {
            runCatching {
                if (item.task.triggerType == TriggerType.INBOX) {
                    val res = todoRepository.scheduleInboxTaskWithUndo(item.task.id, targetEpochMs)
                    if (res != null) {
                        uiEventBus.showMessage("已安排「${item.task.title}」至 $label", undoToken = res.second)
                    }
                } else {
                    val res = todoRepository.snoozeWithUndo(item.occurrence.id, targetEpochMs)
                    timerLiveUpdateController.syncLiveTimerState()
                    if (res != null) {
                        uiEventBus.showMessage("已改到 $label", undoToken = res.second)
                    }
                }
            }.onFailure { err ->
                uiEventBus.showError(err, "修改时间失败")
            }
        }
    }

    fun reopen(item: OccurrenceWithTask) {
        viewModelScope.launch {
            runCatching {
                val res = todoRepository.reopenWithUndo(item.occurrence.id)
                timerLiveUpdateController.syncLiveTimerState()
                if (res != null) {
                    uiEventBus.showMessage("已重新打开「${item.task.title}」", undoToken = res.second)
                }
            }.onFailure { err ->
                uiEventBus.showError(err, "重新打开失败")
            }
        }
    }

    fun setTaskArchived(detail: TaskWithDetails, archived: Boolean) {
        viewModelScope.launch {
            runCatching {
                val token = todoRepository.setTaskArchivedWithUndo(detail.task.id, archived)
                if (token != null) {
                    val verb = if (archived) "已归档" else "已恢复"
                    uiEventBus.showMessage("$verb「${detail.task.title}」", undoToken = token)
                }
            }.onFailure { err ->
                uiEventBus.showError(err, "更新归档状态失败")
            }
        }
    }

    fun deleteTask(detail: TaskWithDetails) {
        viewModelScope.launch {
            runCatching {
                val token = todoRepository.softDeleteTaskWithUndo(detail.task.id)
                if (token != null) {
                    uiEventBus.showMessage("已删除「${detail.task.title}」", undoToken = token)
                }
            }.onFailure { err ->
                uiEventBus.showError(err, "删除失败")
            }
        }
    }

    // Batch multi-select actions for "全部任务" (T-D1 / U2-12: matches earliest non-terminal including overdue)
    fun batchCompleteTasks(taskIds: Set<String>) {
        viewModelScope.launch {
            runCatching {
                val batchUndo = todoRepository.batchCompleteTasksWithUndo(taskIds)
                timerLiveUpdateController.syncLiveTimerState()
                if (batchUndo != null) {
                    uiEventBus.showMessage(
                        message = "已批量完成 ${batchUndo.tokens.size} 项",
                        undoToken = batchUndo,
                    )
                } else {
                    uiEventBus.showMessage("所选任务暂无可完成的待办实例")
                }
            }.onFailure { err ->
                uiEventBus.showError(err, "批量完成失败")
            }
        }
    }

    fun batchArchiveTasks(taskIds: Set<String>, archived: Boolean) {
        viewModelScope.launch {
            runCatching {
                val batchUndo = todoRepository.batchArchiveTasksWithUndo(taskIds, archived)
                if (batchUndo != null) {
                    val verb = if (archived) "已归档" else "已取消归档"
                    uiEventBus.showMessage(
                        message = "$verb ${batchUndo.tokens.size} 项任务",
                        undoToken = batchUndo,
                    )
                }
            }.onFailure { err ->
                uiEventBus.showError(err, "批量归档失败")
            }
        }
    }

    fun batchDeleteTasks(taskIds: Set<String>) {
        viewModelScope.launch {
            runCatching {
                val batchUndo = todoRepository.batchDeleteTasksWithUndo(taskIds)
                if (batchUndo != null) {
                    uiEventBus.showMessage(
                        message = "已删除 ${batchUndo.tokens.size} 项任务",
                        undoToken = batchUndo,
                    )
                }
            }.onFailure { err ->
                uiEventBus.showError(err, "批量删除失败")
            }
        }
    }

    fun batchAddTag(taskIds: Set<String>, tagId: String) {
        viewModelScope.launch {
            runCatching {
                todoRepository.addTagToTasks(taskIds, tagId)
                uiEventBus.showMessage("已为 ${taskIds.size} 项任务添加标签")
            }.onFailure { err ->
                uiEventBus.showError(err, "批量打标签失败")
            }
        }
    }

    fun createTag(name: String, colorHex: String) {
        viewModelScope.launch {
            runCatching {
                todoRepository.createOrGetTag(name, colorHex)
            }.onFailure { err ->
                uiEventBus.showError(err, "创建标签失败")
            }
        }
    }

    fun deleteTag(tagId: String) {
        viewModelScope.launch {
            runCatching {
                if (selectedTagIdFlow.value == tagId) selectedTagIdFlow.value = null
                val undo = todoRepository.deleteTagWithUndo(tagId)
                uiEventBus.showMessage("已删除标签", undoToken = undo)
            }.onFailure { err ->
                uiEventBus.showError(err, "删除标签失败")
            }
        }
    }

    private data class FilterBundle(
        val segment: PlanSegment,
        val query: String,
        val showArchived: Boolean,
        val tagId: String?,
        val sortOrder: PlanSortOrder,
    )

    private data class DataBundle(
        val upcoming: List<OccurrenceWithTask>,
        val inbox: List<OccurrenceWithTask>,
        val allTasks: List<TaskWithDetails>,
        val completed: List<OccurrenceWithTask>,
        val tags: List<Tag>,
    )
}
