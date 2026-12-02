package com.todoassistant.data.ai

import com.todoassistant.calendar.CalendarSyncManager
import com.todoassistant.data.HolidayCalendarProvider
import com.todoassistant.data.TaskDraft
import com.todoassistant.data.TodoRepository
import com.todoassistant.data.preferences.DevicePreferencesRepository
import com.todoassistant.data.undo.UndoToken
import com.todoassistant.domain.AckMode
import com.todoassistant.domain.CalendarMode
import com.todoassistant.domain.OccurrenceWithTask
import com.todoassistant.domain.RecurrenceEngine
import com.todoassistant.domain.SubtaskItem
import com.todoassistant.domain.Task
import com.todoassistant.domain.TaskWithDetails
import com.todoassistant.domain.TriggerType
import com.todoassistant.domain.UuidV7
import com.todoassistant.domain.ai.AiContextSnapshot
import com.todoassistant.domain.ai.AiExecutionItemResult
import com.todoassistant.domain.ai.AiExecutionSummary
import com.todoassistant.domain.ai.AiOperation
import com.todoassistant.domain.ai.AiOperationKind
import com.todoassistant.domain.ai.AiQueryMatch
import com.todoassistant.reminder.TimerLiveUpdateController
import com.todoassistant.sync.SyncEngine
import com.todoassistant.sync.SyncResult
import com.todoassistant.ui.components.TodoFormatting
import com.todoassistant.widget.WidgetUpdater
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.ZonedDateTime
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.abs

@Singleton
class AiOperationExecutor @Inject constructor(
    private val todoRepository: TodoRepository,
    private val preferencesRepository: DevicePreferencesRepository,
    private val holidayCalendarProvider: HolidayCalendarProvider,
    private val timerLiveUpdateController: TimerLiveUpdateController,
    private val widgetUpdater: WidgetUpdater,
    private val calendarSyncManager: CalendarSyncManager,
    private val syncEngine: SyncEngine,
) {
    suspend fun buildContextSnapshot(nowMs: Long = System.currentTimeMillis()): AiContextSnapshot {
        val zoneId = ZoneId.systemDefault()
        val defaults = preferencesRepository.getDefaultReminderSettings()
        val activeTasks = todoRepository.observeAllTasksWithDetails().first()
            .filter { !it.task.deleted && !it.task.archived }
        val activeOccurrences = todoRepository.observeAllOccurrencesWithTasks().first()
        val timerTemplates = todoRepository.getTimerTemplatesSnapshot()

        return AiContextSnapshot(
            nowMs = nowMs,
            timezone = zoneId.id,
            activeTasks = activeTasks,
            activeOccurrences = activeOccurrences,
            timerTemplates = timerTemplates,
            holidayCalendar = holidayCalendarProvider.calendar,
            defaultAckMode = defaults.defaultAckMode,
            defaultCalendarMode = defaults.defaultCalendarMode,
        )
    }

    suspend fun executeQuery(
        op: AiOperation,
        nowMs: Long = System.currentTimeMillis(),
    ): List<AiQueryMatch> {
        val zoneId = ZoneId.systemDefault()
        val scope = op.scope?.trim()?.lowercase() ?: "all"
        val localDate = Instant.ofEpochMilli(nowMs).atZone(zoneId).toLocalDate()
        val dayStartMs = localDate.atStartOfDay(zoneId).toInstant().toEpochMilli()
        val dayEndMs = localDate.plusDays(1).atStartOfDay(zoneId).toInstant().toEpochMilli()

        return when (scope) {
            "today" -> {
                val snapshot = todoRepository.observeTodaySnapshot(dayStartMs, dayEndMs).first()
                val combined = snapshot.activeTimers + snapshot.overdueOrMissed + snapshot.todayPending
                combined.map { item -> item.toQueryMatch(zoneId) }
            }

            "overdue" -> {
                todoRepository.getMissedSummaryItems(nowMs, zoneId).map { item ->
                    item.toQueryMatch(zoneId)
                }
            }

            "upcoming" -> {
                val days = (op.daysAhead ?: 7).coerceIn(1, 90)
                val endMs = nowMs + days * DAY_MS
                todoRepository.observeAllOccurrencesWithTasks().first()
                    .filter { item ->
                        val occ = item.occurrence
                        if (occ.state.isTerminal) return@filter false
                        val eff = occ.snoozeUntilMs ?: occ.scheduledAtMs ?: return@filter false
                        eff in nowMs..endMs
                    }
                    .sortedBy { it.occurrence.snoozeUntilMs ?: it.occurrence.scheduledAtMs ?: Long.MAX_VALUE }
                    .map { it.toQueryMatch(zoneId) }
            }

            "timers" -> {
                val active = todoRepository.getActiveTimersSnapshot().map { it.toQueryMatch(zoneId) }
                val activeTaskIds = active.map { it.taskId }.toSet()
                val templates = todoRepository.getTimerTemplatesSnapshot()
                    .filter { it.id !in activeTaskIds }
                    .map { tpl ->
                        AiQueryMatch(
                            taskId = tpl.id,
                            title = tpl.title,
                            triggerType = tpl.triggerType,
                            ackMode = tpl.ackMode,
                            timerMinutes = tpl.timerMinutes,
                            subtitle = "计时模板 · ${tpl.timerMinutes ?: 0} 分钟",
                        )
                    }
                active + templates
            }

            "search" -> {
                val kw = op.keyword?.trim().orEmpty()
                val allTasks = todoRepository.observeAllTasksWithDetails().first()
                    .filter { !it.task.deleted && !it.task.archived }
                val filtered = if (kw.isEmpty()) {
                    allTasks
                } else {
                    allTasks.filter { detail ->
                        detail.task.title.contains(kw, ignoreCase = true) ||
                            detail.task.notes.contains(kw, ignoreCase = true) ||
                            detail.tags.any { it.name.contains(kw, ignoreCase = true) }
                    }
                }
                filtered.map { it.toQueryMatch(zoneId) }
            }

            else -> {
                todoRepository.observeAllTasksWithDetails().first()
                    .filter { !it.task.deleted && !it.task.archived }
                    .map { it.toQueryMatch(zoneId) }
            }
        }
    }

    suspend fun executeOperations(
        operations: List<AiOperation>,
        nowMs: Long = System.currentTimeMillis(),
    ): AiExecutionSummary {
        val results = ArrayList<AiExecutionItemResult>(operations.size)
        var anyWriteSucceeded = false

        for (op in operations) {
            val itemResult = try {
                when (op.kind) {
                    AiOperationKind.CREATE_TASK -> executeCreateTask(op, nowMs)
                    AiOperationKind.UPDATE_TASK -> executeUpdateTask(op, nowMs)
                    AiOperationKind.COMPLETE_OCCURRENCE -> executeCompleteOccurrence(op, nowMs)
                    AiOperationKind.SNOOZE_OCCURRENCE -> executeSnoozeOccurrence(op, nowMs)
                    AiOperationKind.START_TIMER -> executeStartTimer(op, nowMs)
                    AiOperationKind.DELETE_TASK -> executeDeleteTask(op, nowMs)
                    AiOperationKind.QUERY_TASKS -> {
                        val matches = executeQuery(op, nowMs)
                        AiExecutionItemResult(
                            operationId = op.id,
                            kind = op.kind,
                            summary = op.summary,
                            success = true,
                            message = "共找到 ${matches.size} 条匹配项",
                            queryMatches = matches,
                        )
                    }
                }
            } catch (t: Throwable) {
                AiExecutionItemResult(
                    operationId = op.id,
                    kind = op.kind,
                    summary = op.summary,
                    success = false,
                    message = "执行失败：${t.message ?: t.javaClass.simpleName}",
                )
            }
            if (itemResult.success && op.kind != AiOperationKind.QUERY_TASKS) {
                anyWriteSucceeded = true
            }
            results.add(itemResult)
        }

        var syncedToPeer = false
        var syncStatusMessage: String? = null

        if (anyWriteSucceeded) {
            runCatching { timerLiveUpdateController.syncLiveTimerState() }
            runCatching { widgetUpdater.updateAllWidgets() }
            runCatching { calendarSyncManager.syncAllToCalendar(nowMs) }

            if (syncEngine.isPaired()) {
                val syncResult = withTimeoutOrNull(SYNC_TIMEOUT_MS) {
                    syncEngine.syncNow("ai_assistant")
                }
                when (syncResult) {
                    is SyncResult.Success -> {
                        syncedToPeer = true
                        syncStatusMessage = "已同步到电脑"
                    }
                    is SyncResult.Failure -> {
                        syncStatusMessage = "本机已更新（同步稍后重试）"
                    }
                    SyncResult.NotPaired -> Unit
                    null -> {
                        syncStatusMessage = "本机已更新（后台继续同步）"
                    }
                }
            }
        }

        val undoTokens = results.mapNotNull { it.undoToken }
        val batchUndo = when {
            undoTokens.isEmpty() -> null
            undoTokens.size == 1 -> undoTokens.first()
            else -> UndoToken.BatchUndo(undoTokens)
        }

        return AiExecutionSummary(
            results = results,
            syncedToPeer = syncedToPeer,
            syncStatusMessage = syncStatusMessage,
            batchUndoToken = batchUndo,
        )
    }

    // -------------------------------------------------------------------------
    // Write Operation Handlers
    // -------------------------------------------------------------------------

    private suspend fun executeCreateTask(op: AiOperation, nowMs: Long): AiExecutionItemResult {
        val title = op.title?.trim().orEmpty()
        if (title.isEmpty()) {
            return AiExecutionItemResult(
                operationId = op.id,
                kind = op.kind,
                summary = op.summary,
                success = false,
                message = "缺少待办标题",
            )
        }
        val zoneId = ZoneId.systemDefault()
        val defaults = preferencesRepository.getDefaultReminderSettings()
        val dueAtMs = op.dueAtIso?.let { parseIsoToEpochMs(it, zoneId) }

        val triggerType = op.triggerType ?: when {
            !op.rrule.isNullOrBlank() -> TriggerType.RRULE
            op.intervalDays != null -> TriggerType.INTERVAL
            op.timerMinutes != null -> TriggerType.TIMER
            op.lunarMonth != null && op.lunarDay != null -> TriggerType.LUNAR
            op.leadReminders.isNotEmpty() -> TriggerType.DEADLINE
            dueAtMs != null -> TriggerType.ONCE
            else -> TriggerType.INBOX
        }

        val resolvedTimeOfDay = op.timeOfDayMinutes ?: dueAtMs?.let {
            val zdt = Instant.ofEpochMilli(it).atZone(zoneId)
            zdt.hour * 60 + zdt.minute
        }

        val resolvedDueAtMs = when (triggerType) {
            TriggerType.RRULE -> dueAtMs ?: defaultFutureAnchorMs(nowMs, resolvedTimeOfDay ?: 540, zoneId)
            TriggerType.INTERVAL -> dueAtMs ?: RecurrenceEngine.computeNextIntervalMs(
                intervalDays = op.intervalDays ?: 1,
                timeOfDayMinutes = resolvedTimeOfDay ?: 540,
                timezone = zoneId.id,
                completedAtMs = nowMs,
            )
            else -> dueAtMs
        }

        val ackMode = op.ackMode ?: if (triggerType == TriggerType.TIMER) {
            AckMode.CONFIRM
        } else {
            defaults.defaultAckMode
        }
        val calendarMode = op.calendarMode ?: if (triggerType == TriggerType.TIMER) {
            CalendarMode.OFF
        } else {
            defaults.defaultCalendarMode
        }

        val tagIds = LinkedHashSet<String>()
        for (tagName in op.tags) {
            val clean = tagName.trim()
            if (clean.isNotEmpty()) {
                val tag = todoRepository.createOrGetTag(clean, pickTagColor(clean), nowMs)
                tagIds.add(tag.id)
            }
        }

        val subtasks = op.subtasks.mapIndexedNotNull { idx, rawTitle ->
            val clean = rawTitle.trim()
            if (clean.isEmpty()) null else SubtaskItem(id = UuidV7.generate(), title = clean, done = false, sortOrder = idx)
        }

        val draft = TaskDraft(
            title = title,
            notes = op.notes.orEmpty(),
            triggerType = triggerType,
            rrule = op.rrule?.trim()?.ifBlank { null },
            intervalDays = op.intervalDays,
            timerMinutes = op.timerMinutes,
            dueAtMs = resolvedDueAtMs,
            timeOfDayMinutes = resolvedTimeOfDay,
            timezone = zoneId.id,
            leadReminders = op.leadReminders,
            lunarMonth = op.lunarMonth,
            lunarDay = op.lunarDay,
            lunarIsLeap = op.lunarIsLeap,
            ackMode = ackMode,
            nagPolicy = defaults.toNagPolicy(),
            calendarMode = calendarMode,
            subtasks = subtasks,
            tagIds = tagIds,
            archived = false,
        )

        val created = todoRepository.createTask(draft, nowMs)
        return AiExecutionItemResult(
            operationId = op.id,
            kind = op.kind,
            summary = op.summary,
            success = true,
            message = "已创建「${created.title}」",
            createdTaskId = created.id,
            affectedTaskId = created.id,
            undoToken = UndoToken.TaskCreateUndo(taskId = created.id),
        )
    }

    private suspend fun executeUpdateTask(op: AiOperation, nowMs: Long): AiExecutionItemResult {
        val target = resolveActiveTask(op.taskId, op.taskTitleHint)
            ?: return unresolvedResult(op, op.taskTitleHint ?: op.taskId)

        val zoneId = RecurrenceEngine.safeZoneId(target.timezone)
        val existingTags = todoRepository.getTaskTagIds(target.id).toMutableSet()
        if (op.tags.isNotEmpty()) {
            for (tagName in op.tags) {
                val clean = tagName.trim()
                if (clean.isNotEmpty()) {
                    val tag = todoRepository.createOrGetTag(clean, pickTagColor(clean), nowMs)
                    existingTags.add(tag.id)
                }
            }
        }

        val updatedSubtasks = if (op.subtasks.isNotEmpty()) {
            op.subtasks.mapIndexedNotNull { idx, rawTitle ->
                val clean = rawTitle.trim()
                if (clean.isEmpty()) null else SubtaskItem(id = UuidV7.generate(), title = clean, done = false, sortOrder = idx)
            }
        } else {
            target.subtasks
        }

        val updatedDueAtMs = op.dueAtIso?.let { parseIsoToEpochMs(it, zoneId) } ?: target.dueAtMs

        val draft = TaskDraft(
            title = op.newTitle?.trim()?.ifBlank { null } ?: target.title,
            notes = op.notes ?: target.notes,
            triggerType = op.triggerType ?: target.triggerType,
            rrule = op.rrule ?: target.rrule,
            intervalDays = op.intervalDays ?: target.intervalDays,
            timerMinutes = op.timerMinutes ?: target.timerMinutes,
            dueAtMs = updatedDueAtMs,
            timeOfDayMinutes = op.timeOfDayMinutes ?: target.timeOfDayMinutes,
            timezone = target.timezone,
            leadReminders = if (op.leadReminders.isNotEmpty()) op.leadReminders else target.leadReminders,
            lunarMonth = op.lunarMonth ?: target.lunarMonth,
            lunarDay = op.lunarDay ?: target.lunarDay,
            lunarIsLeap = if (op.lunarMonth != null || op.lunarDay != null) op.lunarIsLeap else target.lunarIsLeap,
            ackMode = op.ackMode ?: target.ackMode,
            nagPolicy = target.nagPolicy,
            calendarMode = op.calendarMode ?: target.calendarMode,
            subtasks = updatedSubtasks,
            tagIds = existingTags,
            archived = op.archived ?: target.archived,
        )

        val updated = todoRepository.updateTask(target.id, draft, nowMs)
            ?: return AiExecutionItemResult(
                operationId = op.id,
                kind = op.kind,
                summary = op.summary,
                success = false,
                message = "更新任务失败",
            )

        return AiExecutionItemResult(
            operationId = op.id,
            kind = op.kind,
            summary = op.summary,
            success = true,
            message = "已更新「${updated.title}」",
            affectedTaskId = updated.id,
        )
    }

    private suspend fun executeCompleteOccurrence(op: AiOperation, nowMs: Long): AiExecutionItemResult {
        val target = resolveOccurrence(op.occurrenceId, op.taskId, op.taskTitleHint, nowMs)
            ?: return unresolvedResult(op, op.taskTitleHint ?: op.occurrenceId ?: op.taskId)

        val isSkip = op.action.equals("skip", ignoreCase = true)
        val updated = if (isSkip) {
            todoRepository.markSkippedWithUndo(target.occurrence.id, nowMs)
        } else {
            todoRepository.markDoneWithUndo(target.occurrence.id, nowMs)
        }

        return if (updated != null) {
            AiExecutionItemResult(
                operationId = op.id,
                kind = op.kind,
                summary = op.summary,
                success = true,
                message = if (isSkip) "已跳过「${target.task.title}」" else "已完成「${target.task.title}」",
                affectedTaskId = target.task.id,
                affectedOccurrenceId = updated.first.id,
                undoToken = updated.second,
            )
        } else {
            AiExecutionItemResult(
                operationId = op.id,
                kind = op.kind,
                summary = op.summary,
                success = false,
                message = "未能更新「${target.task.title}」状态",
            )
        }
    }

    private suspend fun executeSnoozeOccurrence(op: AiOperation, nowMs: Long): AiExecutionItemResult {
        val target = resolveOccurrence(op.occurrenceId, op.taskId, op.taskTitleHint, nowMs)
            ?: return unresolvedResult(op, op.taskTitleHint ?: op.occurrenceId ?: op.taskId)

        val zoneId = RecurrenceEngine.safeZoneId(target.task.timezone)
        val explicitIsoMs = op.snoozeUntilIso?.let { parseIsoToEpochMs(it, zoneId) }

        val updatedPair = when {
            explicitIsoMs != null -> todoRepository.snoozeWithUndo(target.occurrence.id, explicitIsoMs, nowMs)
            op.snoozeMinutes != null && op.snoozeMinutes >= 1 -> {
                todoRepository.snoozeMinutesWithUndo(target.occurrence.id, op.snoozeMinutes, nowMs)
            }
            op.preset.equals("10m", ignoreCase = true) -> {
                todoRepository.snoozeMinutesWithUndo(target.occurrence.id, 10, nowMs)
            }
            op.preset.equals("1h", ignoreCase = true) -> {
                todoRepository.snoozeMinutesWithUndo(target.occurrence.id, 60, nowMs)
            }
            op.preset.equals("tonight", ignoreCase = true) -> {
                todoRepository.snoozeTonightWithUndo(target.occurrence.id, nowMs, zoneId.id)
            }
            op.preset.equals("tomorrow_morning", ignoreCase = true) -> {
                val tomorrowDate = Instant.ofEpochMilli(nowMs).atZone(zoneId).toLocalDate().plusDays(1)
                val tomorrow9Ms = ZonedDateTime.of(tomorrowDate, LocalTime.of(9, 0), zoneId)
                    .toInstant().toEpochMilli()
                todoRepository.snoozeWithUndo(target.occurrence.id, tomorrow9Ms, nowMs)
            }
            else -> todoRepository.snoozeMinutesWithUndo(target.occurrence.id, 10, nowMs)
        }

        return if (updatedPair != null) {
            val targetStr = updatedPair.first.snoozeUntilMs?.let { TodoFormatting.formatEpochDateTime(it, zoneId) }.orEmpty()
            AiExecutionItemResult(
                operationId = op.id,
                kind = op.kind,
                summary = op.summary,
                success = true,
                message = "已将「${target.task.title}」推迟至 $targetStr",
                affectedTaskId = target.task.id,
                affectedOccurrenceId = updatedPair.first.id,
                undoToken = updatedPair.second,
            )
        } else {
            AiExecutionItemResult(
                operationId = op.id,
                kind = op.kind,
                summary = op.summary,
                success = false,
                message = "推迟「${target.task.title}」失败",
            )
        }
    }

    private suspend fun executeStartTimer(op: AiOperation, nowMs: Long): AiExecutionItemResult {
        val templates = todoRepository.getTimerTemplatesSnapshot()
        val matched = resolveTimerTemplate(templates, op.taskId, op.taskTitleHint)

        val template: Task = if (matched != null) {
            matched
        } else {
            val minutes = op.timerMinutes
            if (minutes == null || minutes < 1) {
                return AiExecutionItemResult(
                    operationId = op.id,
                    kind = op.kind,
                    summary = op.summary,
                    success = false,
                    message = "未找到计时模板「${op.taskTitleHint.orEmpty()}」，且未指定倒计时时长",
                )
            }
            val defaults = preferencesRepository.getDefaultReminderSettings()
            val title = op.taskTitleHint?.trim()?.ifBlank { null }
                ?: op.title?.trim()?.ifBlank { null }
                ?: "倒计时 ${minutes} 分钟"
            todoRepository.createTask(
                draft = TaskDraft(
                    title = title,
                    triggerType = TriggerType.TIMER,
                    timerMinutes = minutes,
                    timezone = ZoneId.systemDefault().id,
                    ackMode = op.ackMode ?: AckMode.CONFIRM,
                    nagPolicy = defaults.toNagPolicy(),
                    calendarMode = CalendarMode.OFF,
                ),
                nowMs = nowMs,
            )
        }

        val started = todoRepository.startTimer(template.id, nowMs)
        return if (started != null) {
            AiExecutionItemResult(
                operationId = op.id,
                kind = op.kind,
                summary = op.summary,
                success = true,
                message = "已开始计时「${template.title}」（${template.timerMinutes ?: op.timerMinutes ?: 1} 分钟）",
                createdTaskId = if (matched == null) template.id else null,
                affectedTaskId = template.id,
                affectedOccurrenceId = started.id,
            )
        } else {
            AiExecutionItemResult(
                operationId = op.id,
                kind = op.kind,
                summary = op.summary,
                success = false,
                message = "启动计时「${template.title}」失败",
            )
        }
    }

    private suspend fun executeDeleteTask(op: AiOperation, nowMs: Long): AiExecutionItemResult {
        val target = resolveActiveTask(op.taskId, op.taskTitleHint)
            ?: return unresolvedResult(op, op.taskTitleHint ?: op.taskId)

        val token = todoRepository.softDeleteTaskWithUndo(target.id, nowMs)
        return AiExecutionItemResult(
            operationId = op.id,
            kind = op.kind,
            summary = op.summary,
            success = true,
            message = "已删除「${target.title}」",
            affectedTaskId = target.id,
            undoToken = token,
        )
    }

    // -------------------------------------------------------------------------
    // Target Resolution Helpers (§3 Safety Contract #4)
    // -------------------------------------------------------------------------

    private suspend fun resolveActiveTask(taskId: String?, titleHint: String?): Task? {
        if (!taskId.isNullOrBlank()) {
            val exact = todoRepository.getTaskById(taskId.trim())
            if (exact != null && !exact.deleted) return exact
        }
        val hint = titleHint?.trim().orEmpty()
        if (hint.isEmpty()) return null

        val active = todoRepository.observeAllTasksWithDetails().first()
            .map { it.task }
            .filter { !it.deleted && !it.archived }

        return matchTaskByTitle(active, hint)
    }

    private suspend fun resolveOccurrence(
        occurrenceId: String?,
        taskId: String?,
        titleHint: String?,
        nowMs: Long,
    ): OccurrenceWithTask? {
        if (!occurrenceId.isNullOrBlank()) {
            val direct = todoRepository.getOccurrenceWithTask(occurrenceId.trim())
            if (direct != null && !direct.occurrence.deleted && !direct.task.deleted) {
                return direct
            }
        }

        val allOccurrences = todoRepository.observeAllOccurrencesWithTasks().first()

        if (!taskId.isNullOrBlank()) {
            val byTask = allOccurrences.filter { it.task.id == taskId.trim() }
            pickBestOccurrence(byTask, nowMs)?.let { return it }
        }

        val hint = titleHint?.trim().orEmpty()
        if (hint.isEmpty()) return null

        val exactTitle = allOccurrences.filter { it.task.title.equals(hint, ignoreCase = true) }
        pickBestOccurrence(exactTitle, nowMs)?.let { return it }

        val prefixTitle = allOccurrences.filter { it.task.title.startsWith(hint, ignoreCase = true) }
        pickBestOccurrence(prefixTitle, nowMs)?.let { return it }

        val containsTitle = allOccurrences.filter {
            it.task.title.contains(hint, ignoreCase = true) || hint.contains(it.task.title, ignoreCase = true)
        }
        return pickBestOccurrence(containsTitle, nowMs)
    }

    private fun pickBestOccurrence(candidates: List<OccurrenceWithTask>, nowMs: Long): OccurrenceWithTask? {
        if (candidates.isEmpty()) return null
        val nonTerminal = candidates.filter { !it.occurrence.state.isTerminal }
        val pool = nonTerminal.ifEmpty { candidates }
        return pool.minWithOrNull(
            compareBy<OccurrenceWithTask>(
                { if (it.occurrence.state.isTerminal) 1 else 0 },
                { abs((it.occurrence.snoozeUntilMs ?: it.occurrence.scheduledAtMs ?: nowMs) - nowMs) },
            ),
        )
    }

    private fun resolveTimerTemplate(
        templates: List<Task>,
        taskId: String?,
        titleHint: String?,
    ): Task? {
        if (!taskId.isNullOrBlank()) {
            templates.firstOrNull { it.id == taskId.trim() }?.let { return it }
        }
        val hint = titleHint?.trim().orEmpty()
        if (hint.isEmpty()) return null
        return matchTaskByTitle(templates, hint)
    }

    private fun matchTaskByTitle(tasks: List<Task>, hint: String): Task? {
        tasks.firstOrNull { it.title.equals(hint, ignoreCase = true) }?.let { return it }
        tasks.firstOrNull { it.title.startsWith(hint, ignoreCase = true) }?.let { return it }
        tasks.firstOrNull { it.title.contains(hint, ignoreCase = true) }?.let { return it }
        return tasks.firstOrNull { hint.contains(it.title, ignoreCase = true) }
    }

    private fun unresolvedResult(op: AiOperation, hint: String?): AiExecutionItemResult {
        val label = hint?.ifBlank { null } ?: op.summary
        return AiExecutionItemResult(
            operationId = op.id,
            kind = op.kind,
            summary = op.summary,
            success = false,
            message = "未找到匹配的任务：「$label」",
        )
    }

    private fun OccurrenceWithTask.toQueryMatch(zoneId: ZoneId): AiQueryMatch {
        val effectiveMs = occurrence.snoozeUntilMs ?: occurrence.scheduledAtMs
        val timeText = effectiveMs?.let { TodoFormatting.formatEpochDateTime(it, zoneId) }
            ?: TodoFormatting.formatTaskScheduleSummary(task)
        return AiQueryMatch(
            taskId = task.id,
            occurrenceId = occurrence.id,
            title = task.title,
            triggerType = task.triggerType,
            state = occurrence.state,
            scheduledAtMs = occurrence.scheduledAtMs,
            snoozeUntilMs = occurrence.snoozeUntilMs,
            ackMode = task.ackMode,
            timerMinutes = task.timerMinutes,
            subtitle = "$timeText · ${occurrence.state.labelZh}",
        )
    }

    private fun TaskWithDetails.toQueryMatch(zoneId: ZoneId): AiQueryMatch {
        val next = nextOccurrence
        val effectiveMs = next?.snoozeUntilMs ?: next?.scheduledAtMs
        val schedule = effectiveMs?.let { TodoFormatting.formatEpochDateTime(it, zoneId) }
            ?: TodoFormatting.formatTaskScheduleSummary(task)
        return AiQueryMatch(
            taskId = task.id,
            occurrenceId = next?.id,
            title = task.title,
            triggerType = task.triggerType,
            state = next?.state,
            scheduledAtMs = next?.scheduledAtMs,
            snoozeUntilMs = next?.snoozeUntilMs,
            ackMode = task.ackMode,
            timerMinutes = task.timerMinutes,
            subtitle = "${task.triggerType.labelZh} · $schedule",
        )
    }

    private fun pickTagColor(name: String): String {
        val palette = TodoFormatting.TAG_COLOR_PALETTE
        val idx = abs(name.hashCode()) % palette.size
        return palette[idx]
    }

    private fun defaultFutureAnchorMs(nowMs: Long, timeOfDayMinutes: Int, zoneId: ZoneId): Long {
        val nowZdt = Instant.ofEpochMilli(nowMs).atZone(zoneId)
        val time = LocalTime.of((timeOfDayMinutes / 60).coerceIn(0, 23), (timeOfDayMinutes % 60).coerceIn(0, 59))
        val todayCandidate = ZonedDateTime.of(nowZdt.toLocalDate(), time, zoneId)
        val target = if (todayCandidate.isAfter(nowZdt)) todayCandidate else todayCandidate.plusDays(1)
        return target.toInstant().toEpochMilli()
    }

    companion object {
        private const val DAY_MS = 86_400_000L
        private const val SYNC_TIMEOUT_MS = 4_000L

        fun parseIsoToEpochMs(iso: String, fallbackZone: ZoneId = ZoneId.systemDefault()): Long? {
            val clean = iso.trim()
            if (clean.isEmpty()) return null
            runCatching { return OffsetDateTime.parse(clean).toInstant().toEpochMilli() }
            runCatching { return ZonedDateTime.parse(clean).toInstant().toEpochMilli() }
            runCatching { return Instant.parse(clean).toEpochMilli() }
            runCatching {
                return LocalDateTime.parse(clean).atZone(fallbackZone).toInstant().toEpochMilli()
            }
            runCatching {
                return LocalDate.parse(clean).atTime(9, 0).atZone(fallbackZone).toInstant().toEpochMilli()
            }
            return null
        }
    }
}
