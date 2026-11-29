package com.todoassistant.ui.all

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.todoassistant.data.TodoRepository
import com.todoassistant.domain.Tag
import com.todoassistant.domain.TaskWithDetails
import com.todoassistant.domain.TriggerType
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

data class AllTasksUiState(
    val searchQuery: String = "",
    val selectedTriggerType: TriggerType? = null,
    val selectedTagId: String? = null,
    val showArchived: Boolean = false,
    val tags: List<Tag> = emptyList(),
    val tasks: List<TaskWithDetails> = emptyList(),
    val totalTaskCount: Int = 0,
) {
    val hasActiveFilters: Boolean
        get() = searchQuery.isNotBlank() || selectedTriggerType != null || selectedTagId != null
}

@HiltViewModel
class AllTasksViewModel @Inject constructor(
    private val todoRepository: TodoRepository,
) : ViewModel() {

    private val searchQueryFlow = MutableStateFlow("")
    private val selectedTriggerTypeFlow = MutableStateFlow<TriggerType?>(null)
    private val selectedTagIdFlow = MutableStateFlow<String?>(null)
    private val showArchivedFlow = MutableStateFlow(false)

    val uiState: StateFlow<AllTasksUiState> = combine(
        todoRepository.observeAllTasksWithDetails(),
        todoRepository.observeTags(),
        searchQueryFlow,
        selectedTriggerTypeFlow,
        combine(selectedTagIdFlow, showArchivedFlow) { tagId, showArchived -> tagId to showArchived },
    ) { allTasks, tags, query, triggerFilter, (tagFilter, showArchived) ->
        val trimmedQuery = query.trim()
        val filtered = allTasks.filter { detail ->
            val task = detail.task
            val matchesArchive = showArchived || !task.archived
            val matchesTrigger = triggerFilter == null || task.triggerType == triggerFilter
            val matchesTag = tagFilter == null || detail.tags.any { it.id == tagFilter }
            val matchesQuery = trimmedQuery.isEmpty() ||
                task.title.contains(trimmedQuery, ignoreCase = true) ||
                task.notes.contains(trimmedQuery, ignoreCase = true) ||
                detail.tags.any { it.name.contains(trimmedQuery, ignoreCase = true) }
            matchesArchive && matchesTrigger && matchesTag && matchesQuery
        }
        AllTasksUiState(
            searchQuery = query,
            selectedTriggerType = triggerFilter,
            selectedTagId = tagFilter,
            showArchived = showArchived,
            tags = tags,
            tasks = filtered,
            totalTaskCount = allTasks.count { showArchived || !it.task.archived },
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000L),
        initialValue = AllTasksUiState(),
    )

    fun setSearchQuery(query: String) {
        searchQueryFlow.value = query
    }

    fun selectTriggerType(type: TriggerType?) {
        selectedTriggerTypeFlow.value = type
    }

    fun selectTag(tagId: String?) {
        selectedTagIdFlow.value = if (selectedTagIdFlow.value == tagId) null else tagId
    }

    fun toggleShowArchived() {
        showArchivedFlow.value = !showArchivedFlow.value
    }

    fun clearAllFilters() {
        searchQueryFlow.value = ""
        selectedTriggerTypeFlow.value = null
        selectedTagIdFlow.value = null
    }

    fun createTag(name: String, colorHex: String) {
        viewModelScope.launch {
            todoRepository.createOrGetTag(name, colorHex)
        }
    }

    fun deleteTag(tagId: String) {
        viewModelScope.launch {
            if (selectedTagIdFlow.value == tagId) {
                selectedTagIdFlow.value = null
            }
            todoRepository.deleteTag(tagId)
        }
    }

    fun setTaskArchived(taskId: String, archived: Boolean) {
        viewModelScope.launch {
            todoRepository.setTaskArchived(taskId, archived)
        }
    }

    fun deleteTask(taskId: String) {
        viewModelScope.launch {
            todoRepository.softDeleteTask(taskId)
        }
    }
}
