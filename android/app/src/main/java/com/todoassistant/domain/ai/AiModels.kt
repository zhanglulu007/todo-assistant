package com.todoassistant.domain.ai

import com.todoassistant.data.undo.UndoToken
import com.todoassistant.domain.AckMode
import com.todoassistant.domain.CalendarMode
import com.todoassistant.domain.HolidayCalendar
import com.todoassistant.domain.OccurrenceState
import com.todoassistant.domain.OccurrenceWithTask
import com.todoassistant.domain.Task
import com.todoassistant.domain.TaskWithDetails
import com.todoassistant.domain.TriggerType
import com.todoassistant.domain.UuidV7

enum class AiOperationKind(val wireName: String, val labelZh: String) {
    CREATE_TASK("create_task", "新建"),
    UPDATE_TASK("update_task", "修改"),
    COMPLETE_OCCURRENCE("complete_occurrence", "完成"),
    SNOOZE_OCCURRENCE("snooze_occurrence", "推迟"),
    START_TIMER("start_timer", "计时"),
    DELETE_TASK("delete_task", "删除"),
    QUERY_TASKS("query_tasks", "查询"),
    ;

    val defaultRisk: AiActionRisk
        get() = when (this) {
            QUERY_TASKS -> AiActionRisk.READ
            DELETE_TASK -> AiActionRisk.DESTRUCTIVE
            CREATE_TASK, UPDATE_TASK, COMPLETE_OCCURRENCE, SNOOZE_OCCURRENCE, START_TIMER -> AiActionRisk.NORMAL
        }

    companion object {
        fun fromWireName(value: String): AiOperationKind? =
            entries.firstOrNull { it.wireName.equals(value.trim(), ignoreCase = true) }
    }
}

enum class AiActionRisk(val wireName: String) {
    READ("read"),
    NORMAL("normal"),
    DESTRUCTIVE("destructive"),
    ;

    companion object {
        fun fromWireName(value: String): AiActionRisk? =
            entries.firstOrNull { it.wireName.equals(value.trim(), ignoreCase = true) }
    }
}

enum class AsrProvider(val wireName: String, val labelZh: String) {
    DEEPSEEK("deepseek", "DeepSeek 原生语音"),
    OPENAI_COMPATIBLE("openai_compatible", "OpenAI 兼容"),
    SYSTEM("system", "系统语音"),
    ;

    companion object {
        fun fromWireName(value: String?): AsrProvider =
            entries.firstOrNull { it.wireName.equals(value?.trim(), ignoreCase = true) } ?: DEEPSEEK
    }
}

data class AiOperation(
    val id: String = UuidV7.generate(),
    val kind: AiOperationKind,
    val risk: AiActionRisk = kind.defaultRisk,
    val summary: String,
    // Create / Update task fields
    val title: String? = null,
    val newTitle: String? = null,
    val notes: String? = null,
    val triggerType: TriggerType? = null,
    val dueAtIso: String? = null,
    val rrule: String? = null,
    val intervalDays: Int? = null,
    val timerMinutes: Int? = null,
    val timeOfDayMinutes: Int? = null,
    val leadReminders: List<Int> = emptyList(),
    val lunarMonth: Int? = null,
    val lunarDay: Int? = null,
    val lunarIsLeap: Boolean = false,
    val ackMode: AckMode? = null,
    val ackModeExplicit: Boolean = false,
    val calendarMode: CalendarMode? = null,
    val tags: List<String> = emptyList(),
    val subtasks: List<String> = emptyList(),
    val archived: Boolean? = null,
    // Target & action fields
    val taskId: String? = null,
    val occurrenceId: String? = null,
    val taskTitleHint: String? = null,
    val action: String? = null,
    val snoozeUntilIso: String? = null,
    val snoozeMinutes: Int? = null,
    val preset: String? = null,
    val reason: String? = null,
    // Query fields
    val scope: String? = null,
    val keyword: String? = null,
    val daysAhead: Int? = null,
) {
    val isReadOnly: Boolean
        get() = kind == AiOperationKind.QUERY_TASKS || risk == AiActionRisk.READ

    val isDestructive: Boolean
        get() = kind == AiOperationKind.DELETE_TASK || risk == AiActionRisk.DESTRUCTIVE
}

data class AiPlanResult(
    val inputText: String,
    val assistantReply: String,
    val operations: List<AiOperation>,
    val usedOfflineFallback: Boolean,
    val fallbackReason: String? = null,
    val modelUsed: String? = null,
) {
    val readOperations: List<AiOperation>
        get() = operations.filter { it.isReadOnly }

    val writeOperations: List<AiOperation>
        get() = operations.filter { !it.isReadOnly }
}

data class AiQueryMatch(
    val taskId: String,
    val occurrenceId: String? = null,
    val title: String,
    val triggerType: TriggerType,
    val state: OccurrenceState? = null,
    val scheduledAtMs: Long? = null,
    val snoozeUntilMs: Long? = null,
    val ackMode: AckMode = AckMode.NOTIFY,
    val timerMinutes: Int? = null,
    val subtitle: String = "",
)

data class AiExecutionItemResult(
    val operationId: String,
    val kind: AiOperationKind,
    val summary: String,
    val success: Boolean,
    val message: String,
    val createdTaskId: String? = null,
    val affectedTaskId: String? = null,
    val affectedOccurrenceId: String? = null,
    val queryMatches: List<AiQueryMatch> = emptyList(),
    val undoToken: UndoToken? = null,
)

data class AiExecutionSummary(
    val results: List<AiExecutionItemResult>,
    val succeededCount: Int = results.count { it.success },
    val failedCount: Int = results.count { !it.success },
    val writeCount: Int = results.count { it.success && it.kind != AiOperationKind.QUERY_TASKS },
    val syncedToPeer: Boolean = false,
    val syncStatusMessage: String? = null,
    val batchUndoToken: UndoToken? = null,
)

data class AiConfig(
    val llmBaseUrl: String = DEFAULT_LLM_BASE_URL,
    val llmModel: String = DEFAULT_LLM_MODEL,
    val asrProvider: AsrProvider = AsrProvider.DEEPSEEK,
    val asrBaseUrl: String = "",
    val asrModel: String = "",
    val preferOfflineParser: Boolean = false,
    val hasLlmApiKey: Boolean = false,
    val hasAsrApiKey: Boolean = false,
) {
    val isOnlineLlmReady: Boolean
        get() = !preferOfflineParser && hasLlmApiKey && llmBaseUrl.isNotBlank()

    /** S2-04: Friendly human-readable model label instead of raw API model identifiers. */
    val friendlyLlmModelLabel: String
        get() = formatFriendlyModelName(llmModel)

    companion object {
        const val DEFAULT_LLM_BASE_URL = "https://api.deepseek.com"
        const val DEFAULT_LLM_MODEL = "deepseek-flash"
        val RECOMMENDED_MODELS: List<String> = listOf(
            "deepseek-flash",
            "deepseek-v4-pro",
            "deepseek-chat",
        )

        fun formatFriendlyModelName(rawModel: String?): String {
            val cleaned = rawModel?.trim().orEmpty()
            if (cleaned.isEmpty()) return "在线模型"
            return when (cleaned.lowercase()) {
                "deepseek-flash" -> "DeepSeek 快速模型"
                "deepseek-v4-pro" -> "DeepSeek Pro 模型"
                "deepseek-chat" -> "DeepSeek 对话模型"
                "deepseek-reasoner" -> "DeepSeek 推理模型"
                "gpt-4o-mini" -> "GPT-4o Mini"
                "gpt-4o" -> "GPT-4o"
                else -> cleaned
            }
        }
    }
}

data class AiContextSnapshot(
    val nowMs: Long,
    val timezone: String,
    val activeTasks: List<TaskWithDetails> = emptyList(),
    val activeOccurrences: List<OccurrenceWithTask> = emptyList(),
    val timerTemplates: List<Task> = emptyList(),
    val holidayCalendar: HolidayCalendar = HolidayCalendar.EMPTY,
    val defaultAckMode: AckMode = AckMode.NOTIFY,
    val defaultCalendarMode: CalendarMode = CalendarMode.DISPLAY,
) {
    val existingTimerTitles: List<String>
        get() = timerTemplates.map { it.title }
}
