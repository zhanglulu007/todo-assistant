package com.todoassistant.data

import androidx.room.withTransaction
import com.todoassistant.data.local.ActionLogDao
import com.todoassistant.data.local.ActionLogEntity
import com.todoassistant.data.local.MetaDao
import com.todoassistant.data.local.MetaEntity
import com.todoassistant.data.local.OccurrenceDao
import com.todoassistant.data.local.OccurrenceEntity
import com.todoassistant.data.local.TagDao
import com.todoassistant.data.local.TagEntity
import com.todoassistant.data.local.TaskDao
import com.todoassistant.data.local.TaskEntity
import com.todoassistant.data.local.TaskTagEntity
import com.todoassistant.data.local.TodoDatabase
import com.todoassistant.domain.AckMode
import com.todoassistant.domain.ActionLogType
import com.todoassistant.domain.CalendarMode
import com.todoassistant.domain.DigestRecordRow
import com.todoassistant.domain.DigestTaskTagRow
import com.todoassistant.domain.HlcClock
import com.todoassistant.domain.NagPolicy
import com.todoassistant.domain.Occurrence
import com.todoassistant.domain.OccurrenceState
import com.todoassistant.domain.OccurrenceWithTask
import com.todoassistant.domain.RecurrenceEngine
import com.todoassistant.domain.ReminderStateMachine
import com.todoassistant.domain.SubtaskItem
import com.todoassistant.domain.SyncChangeset
import com.todoassistant.domain.SyncDigest
import com.todoassistant.domain.SyncMergeRules
import com.todoassistant.domain.Tag
import com.todoassistant.domain.Task
import com.todoassistant.domain.TaskWithDetails
import com.todoassistant.domain.TodoJson
import com.todoassistant.domain.TriggerType
import com.todoassistant.domain.UuidV7
import com.todoassistant.reminder.OccurrenceAlarmScheduler
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import javax.inject.Inject
import javax.inject.Singleton

data class TaskDraft(
    val title: String,
    val notes: String = "",
    val triggerType: TriggerType,
    val rrule: String? = null,
    val intervalDays: Int? = null,
    val timerMinutes: Int? = null,
    val dueAtMs: Long? = null,
    val timeOfDayMinutes: Int? = null,
    val timezone: String = ZoneId.systemDefault().id,
    val leadReminders: List<Int> = emptyList(),
    val lunarMonth: Int? = null,
    val lunarDay: Int? = null,
    val lunarIsLeap: Boolean = false,
    val ackMode: AckMode = AckMode.NOTIFY,
    val nagPolicy: NagPolicy = NagPolicy.DEFAULT,
    val calendarMode: CalendarMode = CalendarMode.DISPLAY,
    val subtasks: List<SubtaskItem> = emptyList(),
    val tagIds: Set<String> = emptySet(),
    val archived: Boolean = false,
)

data class TodaySnapshot(
    val activeTimers: List<OccurrenceWithTask> = emptyList(),
    val overdueOrMissed: List<OccurrenceWithTask> = emptyList(),
    val todayPending: List<OccurrenceWithTask> = emptyList(),
    val todayCompleted: List<OccurrenceWithTask> = emptyList(),
)

data class TodayWidgetSnapshot(
    val items: List<OccurrenceWithTask> = emptyList(),
    val activeTimerCount: Int = 0,
    val overdueCount: Int = 0,
    val todayPendingCount: Int = 0,
) {
    val totalAttentionCount: Int
        get() = activeTimerCount + overdueCount + todayPendingCount
}

sealed interface FireProcessingResult {
    data object NoOp : FireProcessingResult
    data class Handled(
        val occurrence: Occurrence,
        val task: Task,
        val shouldNotify: Boolean,
        val isLeadReminder: Boolean,
        val firedLeadMinutes: Int?,
        val transitionedToMissed: Boolean,
    ) : FireProcessingResult
}

data class SyncExportResult(
    val localSeq: Long,
    val digest: String,
    val changeset: SyncChangeset,
)

data class SyncMergeOutcome(
    val appliedCount: Int,
    val cancelledOccurrenceIds: Set<String>,
    val currentLocalSeq: Long,
    val localDigest: String,
)

@Singleton
class TodoRepository @Inject constructor(
    private val database: TodoDatabase,
    private val metaDao: MetaDao,
    private val taskDao: TaskDao,
    private val occurrenceDao: OccurrenceDao,
    private val actionLogDao: ActionLogDao,
    private val tagDao: TagDao,
    private val hlcManager: LocalHlcManager,
    private val holidayCalendarProvider: HolidayCalendarProvider,
    private val alarmScheduler: OccurrenceAlarmScheduler,
) {
    private val _localMutationFlow = MutableSharedFlow<Unit>(
        extraBufferCapacity = 16,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )

    private val _anyDataChangeFlow = MutableSharedFlow<Unit>(
        extraBufferCapacity = 16,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )

    /**
     * Emits ONLY after local user/scheduler mutations (never after remote sync merges).
     */
    val localMutationFlow: SharedFlow<Unit> = _localMutationFlow.asSharedFlow()

    /**
     * Emits after BOTH local mutations AND remote sync merges, driving M3 system integrations
     * (Calendar sync, Glance widgets, Quick Timer tile, and Live Updates countdown).
     */
    val anyDataChangeFlow: SharedFlow<Unit> = _anyDataChangeFlow.asSharedFlow()

    private fun notifyLocalMutation() {
        _localMutationFlow.tryEmit(Unit)
        _anyDataChangeFlow.tryEmit(Unit)
    }

    private fun notifyRemoteDataChanged() {
        _anyDataChangeFlow.tryEmit(Unit)
    }
    // -------------------------------------------------------------------------
    // Reactive Flows
    // -------------------------------------------------------------------------

    fun observeTags(): Flow<List<Tag>> =
        tagDao.observeActiveTags().map { list -> list.map { it.toDomain() } }

    fun observeTaskTagsMap(): Flow<Map<String, List<Tag>>> =
        combine(tagDao.observeActiveTags(), tagDao.observeActiveTaskTags()) { tags, links ->
            val tagById = tags.associate { it.id to it.toDomain() }
            links.groupBy { it.taskId }.mapValues { (_, taskLinks) ->
                taskLinks.mapNotNull { tagById[it.tagId] }
            }
        }

    fun observeAllOccurrencesWithTasks(): Flow<List<OccurrenceWithTask>> =
        combine(
            occurrenceDao.observeAllNonDeleted(),
            taskDao.observeAllActive(),
            observeTaskTagsMap(),
        ) { occEntities, taskEntities, tagsByTask ->
            val taskById = taskEntities.associate { it.id to it.toDomain() }
            occEntities.mapNotNull { occEntity ->
                val task = taskById[occEntity.taskId] ?: return@mapNotNull null
                if (task.deleted || task.archived) return@mapNotNull null
                OccurrenceWithTask(
                    occurrence = occEntity.toDomain(),
                    task = task,
                    tags = tagsByTask[task.id].orEmpty(),
                )
            }
        }

    fun observeTodaySnapshot(
        dayStartMs: Long,
        dayEndMs: Long,
    ): Flow<TodaySnapshot> = observeAllOccurrencesWithTasks().map { items ->
        val activeTimers = ArrayList<OccurrenceWithTask>()
        val overdueOrMissed = ArrayList<OccurrenceWithTask>()
        val todayPending = ArrayList<OccurrenceWithTask>()
        val todayCompleted = ArrayList<OccurrenceWithTask>()

        for (item in items) {
            val occ = item.occurrence
            val task = item.task
            val scheduled = occ.scheduledAtMs

            if (task.triggerType == TriggerType.TIMER) {
                when (occ.state) {
                    OccurrenceState.PENDING, OccurrenceState.FIRED, OccurrenceState.SNOOZED -> {
                        activeTimers.add(item)
                    }
                    OccurrenceState.DONE -> {
                        if ((occ.completedAtMs ?: 0L) in dayStartMs until dayEndMs) {
                            todayCompleted.add(item)
                        }
                    }
                    OccurrenceState.MISSED -> {
                        overdueOrMissed.add(item)
                    }
                    OccurrenceState.SKIPPED -> Unit
                }
                continue
            }

            if (task.triggerType == TriggerType.INBOX) {
                if (occ.state == OccurrenceState.DONE && (occ.completedAtMs ?: 0L) in dayStartMs until dayEndMs) {
                    todayCompleted.add(item)
                }
                continue
            }

            when (occ.state) {
                OccurrenceState.DONE -> {
                    if ((occ.completedAtMs ?: 0L) in dayStartMs until dayEndMs) {
                        todayCompleted.add(item)
                    }
                }
                OccurrenceState.SKIPPED -> Unit
                OccurrenceState.MISSED -> {
                    overdueOrMissed.add(item)
                }
                OccurrenceState.PENDING, OccurrenceState.FIRED, OccurrenceState.SNOOZED -> {
                    val effectiveMs = occ.snoozeUntilMs ?: scheduled ?: continue
                    when {
                        scheduled != null && scheduled < dayStartMs -> overdueOrMissed.add(item)
                        effectiveMs in dayStartMs until dayEndMs || (scheduled != null && scheduled in dayStartMs until dayEndMs) -> {
                            todayPending.add(item)
                        }
                    }
                }
            }
        }

        TodaySnapshot(
            activeTimers = activeTimers.sortedBy { it.occurrence.scheduledAtMs ?: Long.MAX_VALUE },
            overdueOrMissed = overdueOrMissed.sortedBy { it.occurrence.scheduledAtMs ?: Long.MAX_VALUE },
            todayPending = todayPending.sortedWith(
                compareBy<OccurrenceWithTask>(
                    { if (it.occurrence.state == OccurrenceState.FIRED) 0 else 1 },
                    { it.occurrence.snoozeUntilMs ?: it.occurrence.scheduledAtMs ?: Long.MAX_VALUE },
                ),
            ),
            todayCompleted = todayCompleted.sortedByDescending { it.occurrence.completedAtMs ?: 0L },
        )
    }

    fun observeAllTasksWithDetails(): Flow<List<TaskWithDetails>> =
        combine(
            taskDao.observeAllActive(),
            occurrenceDao.observeAllNonDeleted(),
            observeTaskTagsMap(),
        ) { taskEntities, occEntities, tagsByTask ->
            val occsByTask = occEntities.groupBy { it.taskId }
            taskEntities.map { entity ->
                val task = entity.toDomain()
                val taskOccs = occsByTask[task.id].orEmpty().map { it.toDomain() }
                val active = taskOccs.filter { !it.state.isTerminal }
                val nextOcc = active.minByOrNull { it.nextFireAtMs ?: it.scheduledAtMs ?: Long.MAX_VALUE }
                TaskWithDetails(
                    task = task,
                    tags = tagsByTask[task.id].orEmpty(),
                    nextOccurrence = nextOcc,
                    activeOccurrenceCount = active.size,
                )
            }
        }

    fun observeTimerTemplates(): Flow<List<Task>> =
        taskDao.observeTimerTemplates().map { list -> list.map { it.toDomain() } }

    fun observeActiveTimers(): Flow<List<OccurrenceWithTask>> =
        observeAllOccurrencesWithTasks().map { list ->
            list.filter { item ->
                item.task.triggerType == TriggerType.TIMER && !item.occurrence.state.isTerminal
            }.sortedBy { it.occurrence.scheduledAtMs ?: Long.MAX_VALUE }
        }

    suspend fun getTaskById(taskId: String): Task? = withContext(Dispatchers.IO) {
        taskDao.getById(taskId)?.toDomain()
    }

    suspend fun getTaskTagIds(taskId: String): Set<String> = withContext(Dispatchers.IO) {
        tagDao.getTaskTagsForTask(taskId).filter { !it.deleted }.map { it.tagId }.toSet()
    }

    suspend fun getOccurrenceWithTask(occurrenceId: String): OccurrenceWithTask? = withContext(Dispatchers.IO) {
        val occ = occurrenceDao.getById(occurrenceId)?.toDomain() ?: return@withContext null
        val task = taskDao.getById(occ.taskId)?.toDomain() ?: return@withContext null
        OccurrenceWithTask(occurrence = occ, task = task)
    }

    // -------------------------------------------------------------------------
    // M3 Snapshot Queries (Missed Summary, Glance Widgets, Live Updates, Calendar)
    // -------------------------------------------------------------------------

    /**
     * Eligible items for Daily Missed Summary Digest per `spec/recurrence.md` §5.2:
     * non-deleted, non-archived occurrences that are:
     * - `state == missed`, OR
     * - `state == fired` and `scheduledAtMs <= nowMs`, OR
     * - `state == pending` and `scheduledAtMs < startOfTodayMs`.
     */
    suspend fun getMissedSummaryItems(
        nowMs: Long = System.currentTimeMillis(),
        zoneId: ZoneId = ZoneId.systemDefault(),
    ): List<OccurrenceWithTask> = withContext(Dispatchers.IO) {
        val localDate = Instant.ofEpochMilli(nowMs).atZone(zoneId).toLocalDate()
        val startOfTodayMs = localDate.atStartOfDay(zoneId).toInstant().toEpochMilli()
        val activeTasksById = taskDao.getAllActiveUnarchived().associate { it.id to it.toDomain() }
        val nonDeletedOccs = occurrenceDao.getAllNonDeleted()

        nonDeletedOccs.mapNotNull { entity ->
            val task = activeTasksById[entity.taskId] ?: return@mapNotNull null
            val occ = entity.toDomain()
            val eligible = when (occ.state) {
                OccurrenceState.MISSED -> true
                OccurrenceState.FIRED -> occ.scheduledAtMs != null && occ.scheduledAtMs <= nowMs
                OccurrenceState.PENDING -> occ.scheduledAtMs != null && occ.scheduledAtMs < startOfTodayMs
                OccurrenceState.SNOOZED, OccurrenceState.DONE, OccurrenceState.SKIPPED -> false
            }
            if (eligible) OccurrenceWithTask(occurrence = occ, task = task) else null
        }.sortedBy { it.occurrence.scheduledAtMs ?: it.occurrence.lastFiredAtMs ?: Long.MAX_VALUE }
    }

    suspend fun getTodayWidgetSnapshot(
        nowMs: Long = System.currentTimeMillis(),
        zoneId: ZoneId = ZoneId.systemDefault(),
    ): TodayWidgetSnapshot = withContext(Dispatchers.IO) {
        val localDate = Instant.ofEpochMilli(nowMs).atZone(zoneId).toLocalDate()
        val (dayStartMs, dayEndMs) = localDayBoundsMs(localDate, zoneId)
        val activeTasksById = taskDao.getAllActiveUnarchived().associate { it.id to it.toDomain() }
        val nonDeletedOccs = occurrenceDao.getAllNonDeleted()

        val activeTimers = ArrayList<OccurrenceWithTask>()
        val overdueOrMissed = ArrayList<OccurrenceWithTask>()
        val todayPending = ArrayList<OccurrenceWithTask>()

        for (entity in nonDeletedOccs) {
            val task = activeTasksById[entity.taskId] ?: continue
            val occ = entity.toDomain()
            val item = OccurrenceWithTask(occurrence = occ, task = task)
            val scheduled = occ.scheduledAtMs

            if (task.triggerType == TriggerType.TIMER) {
                when (occ.state) {
                    OccurrenceState.PENDING, OccurrenceState.FIRED, OccurrenceState.SNOOZED -> activeTimers.add(item)
                    OccurrenceState.MISSED -> overdueOrMissed.add(item)
                    OccurrenceState.DONE, OccurrenceState.SKIPPED -> Unit
                }
                continue
            }

            if (task.triggerType == TriggerType.INBOX) continue

            when (occ.state) {
                OccurrenceState.DONE, OccurrenceState.SKIPPED -> Unit
                OccurrenceState.MISSED -> overdueOrMissed.add(item)
                OccurrenceState.PENDING, OccurrenceState.FIRED, OccurrenceState.SNOOZED -> {
                    val effectiveMs = occ.snoozeUntilMs ?: scheduled ?: continue
                    when {
                        scheduled != null && scheduled < dayStartMs -> overdueOrMissed.add(item)
                        effectiveMs in dayStartMs until dayEndMs || (scheduled != null && scheduled in dayStartMs until dayEndMs) -> {
                            todayPending.add(item)
                        }
                    }
                }
            }
        }

        val sortedTimers = activeTimers.sortedBy { it.occurrence.snoozeUntilMs ?: it.occurrence.scheduledAtMs ?: Long.MAX_VALUE }
        val sortedOverdue = overdueOrMissed.sortedBy { it.occurrence.scheduledAtMs ?: Long.MAX_VALUE }
        val sortedToday = todayPending.sortedWith(
            compareBy<OccurrenceWithTask>(
                { if (it.occurrence.state == OccurrenceState.FIRED) 0 else 1 },
                { it.occurrence.snoozeUntilMs ?: it.occurrence.scheduledAtMs ?: Long.MAX_VALUE },
            ),
        )

        val prioritized = (sortedTimers + sortedOverdue + sortedToday).take(6)
        TodayWidgetSnapshot(
            items = prioritized,
            activeTimerCount = sortedTimers.size,
            overdueCount = sortedOverdue.size,
            todayPendingCount = sortedToday.size,
        )
    }

    suspend fun getTimerTemplatesSnapshot(): List<Task> = withContext(Dispatchers.IO) {
        taskDao.getTimerTemplates().map { it.toDomain() }
    }

    suspend fun getActiveTimersSnapshot(): List<OccurrenceWithTask> = withContext(Dispatchers.IO) {
        val activeTasksById = taskDao.getAllActiveUnarchived().associate { it.id to it.toDomain() }
        occurrenceDao.getAllNonDeleted().mapNotNull { entity ->
            val task = activeTasksById[entity.taskId] ?: return@mapNotNull null
            if (task.triggerType != TriggerType.TIMER) return@mapNotNull null
            val occ = entity.toDomain()
            if (occ.state.isTerminal) return@mapNotNull null
            OccurrenceWithTask(occurrence = occ, task = task)
        }.sortedBy { it.occurrence.snoozeUntilMs ?: it.occurrence.scheduledAtMs ?: Long.MAX_VALUE }
    }

    suspend fun getCalendarSyncCandidates(horizonMs: Long): List<OccurrenceWithTask> = withContext(Dispatchers.IO) {
        val activeTasksById = taskDao.getAllActiveUnarchived().associate { it.id to it.toDomain() }
        occurrenceDao.getAllNonDeleted().mapNotNull { entity ->
            val task = activeTasksById[entity.taskId] ?: return@mapNotNull null
            if (task.calendarMode == CalendarMode.OFF) return@mapNotNull null
            val occ = entity.toDomain()
            if (occ.state.isTerminal) return@mapNotNull null
            val scheduled = occ.snoozeUntilMs ?: occ.scheduledAtMs ?: return@mapNotNull null
            if (scheduled > horizonMs) return@mapNotNull null
            OccurrenceWithTask(occurrence = occ, task = task)
        }.sortedBy { it.occurrence.snoozeUntilMs ?: it.occurrence.scheduledAtMs ?: Long.MAX_VALUE }
    }

    // -------------------------------------------------------------------------
    // Startup & Window Expansion
    // -------------------------------------------------------------------------

    suspend fun initializeAndExpand(nowMs: Long = System.currentTimeMillis()): Int = withContext(Dispatchers.IO) {
        hlcManager.ensureInitialized()
        expandRecurringWindow(nowMs = nowMs)
    }

    suspend fun expandRecurringWindow(
        nowMs: Long = System.currentTimeMillis(),
        pastDays: Int = DEFAULT_PAST_DAYS,
        futureDays: Int = DEFAULT_FUTURE_DAYS,
    ): Int = withContext(Dispatchers.IO) {
        hlcManager.ensureInitialized()
        val windowStartMs = nowMs - pastDays * DAY_MS
        val windowEndMs = nowMs + futureDays * DAY_MS
        val holidays = holidayCalendarProvider.calendar

        val insertedCount = database.withTransaction {
            val activeTasks = taskDao.getAllActiveUnarchived().map { it.toDomain() }
            var inserted = 0
            for (task in activeTasks) {
                inserted += expandTaskOccurrencesInTx(
                    task = task,
                    windowStartMs = windowStartMs,
                    windowEndMs = windowEndMs,
                    nowMs = nowMs,
                    holidays = holidays,
                )
            }
            inserted
        }

        if (insertedCount > 0) {
            alarmScheduler.syncAllAlarms(nowMs)
            notifyLocalMutation()
        }
        insertedCount
    }

    // -------------------------------------------------------------------------
    // Task CRUD & Subtasks
    // -------------------------------------------------------------------------

    suspend fun createTask(
        draft: TaskDraft,
        nowMs: Long = System.currentTimeMillis(),
    ): Task = withContext(Dispatchers.IO) {
        val trimmedTitle = draft.title.trim()
        require(trimmedTitle.isNotEmpty()) { "Task title must not be empty" }
        hlcManager.ensureInitialized()

        val holidays = holidayCalendarProvider.calendar
        val normalizedLeads = RecurrenceEngine.normalizeLeadReminders(draft.leadReminders)

        val createdTask = database.withTransaction {
            val taskId = UuidV7.generate()
            val (hlc, _) = stampHlcInTx(nowMs)
            val seq = nextSeqInTx()

            val task = Task(
                id = taskId,
                title = trimmedTitle,
                notes = draft.notes.trim(),
                triggerType = draft.triggerType,
                rrule = draft.rrule?.trim()?.ifBlank { null },
                intervalDays = draft.intervalDays?.coerceAtLeast(1),
                timerMinutes = draft.timerMinutes?.coerceAtLeast(1),
                dueAtMs = draft.dueAtMs,
                timeOfDayMinutes = draft.timeOfDayMinutes?.coerceIn(0, 1439),
                timezone = draft.timezone.ifBlank { ZoneId.systemDefault().id },
                leadReminders = normalizedLeads,
                lunarMonth = draft.lunarMonth?.coerceIn(1, 12),
                lunarDay = draft.lunarDay?.coerceIn(1, 30),
                lunarIsLeap = draft.lunarIsLeap,
                ackMode = draft.ackMode,
                nagPolicy = draft.nagPolicy,
                calendarMode = draft.calendarMode,
                subtasks = draft.subtasks.mapIndexed { idx, item -> item.copy(sortOrder = idx) },
                archived = draft.archived,
                createdAtMs = nowMs,
                updatedAtMs = nowMs,
                hlc = hlc,
                deleted = false,
                localSeq = seq,
            )

            taskDao.upsert(TaskEntity.fromDomain(task))

            for (tagId in draft.tagIds) {
                val (tagHlc, _) = stampHlcInTx(nowMs)
                val tagSeq = nextSeqInTx()
                tagDao.upsertTaskTag(
                    TaskTagEntity(
                        taskId = taskId,
                        tagId = tagId,
                        hlc = tagHlc,
                        deleted = false,
                        localSeq = tagSeq,
                    ),
                )
            }

            if (!task.archived) {
                expandTaskOccurrencesInTx(
                    task = task,
                    windowStartMs = nowMs - DEFAULT_PAST_DAYS * DAY_MS,
                    windowEndMs = nowMs + DEFAULT_FUTURE_DAYS * DAY_MS,
                    nowMs = nowMs,
                    holidays = holidays,
                )
            }
            task
        }

        alarmScheduler.syncAllAlarms(nowMs)
        notifyLocalMutation()
        createdTask
    }

    suspend fun updateTask(
        taskId: String,
        draft: TaskDraft,
        nowMs: Long = System.currentTimeMillis(),
    ): Task? = withContext(Dispatchers.IO) {
        val trimmedTitle = draft.title.trim()
        require(trimmedTitle.isNotEmpty()) { "Task title must not be empty" }
        hlcManager.ensureInitialized()

        val holidays = holidayCalendarProvider.calendar
        val normalizedLeads = RecurrenceEngine.normalizeLeadReminders(draft.leadReminders)
        val cancelledOccurrenceIds = ArrayList<String>()

        val updatedTask = database.withTransaction {
            val existingEntity = taskDao.getById(taskId) ?: return@withTransaction null
            val existing = existingEntity.toDomain()
            val (hlc, _) = stampHlcInTx(nowMs)
            val seq = nextSeqInTx()

            val updated = existing.copy(
                title = trimmedTitle,
                notes = draft.notes.trim(),
                triggerType = draft.triggerType,
                rrule = draft.rrule?.trim()?.ifBlank { null },
                intervalDays = draft.intervalDays?.coerceAtLeast(1),
                timerMinutes = draft.timerMinutes?.coerceAtLeast(1),
                dueAtMs = draft.dueAtMs,
                timeOfDayMinutes = draft.timeOfDayMinutes?.coerceIn(0, 1439),
                timezone = draft.timezone.ifBlank { existing.timezone },
                leadReminders = normalizedLeads,
                lunarMonth = draft.lunarMonth?.coerceIn(1, 12),
                lunarDay = draft.lunarDay?.coerceIn(1, 30),
                lunarIsLeap = draft.lunarIsLeap,
                ackMode = draft.ackMode,
                nagPolicy = draft.nagPolicy,
                calendarMode = draft.calendarMode,
                subtasks = draft.subtasks.mapIndexed { idx, item -> item.copy(sortOrder = idx) },
                archived = draft.archived,
                updatedAtMs = nowMs,
                hlc = hlc,
                localSeq = seq,
            )
            taskDao.upsert(TaskEntity.fromDomain(updated))

            // Sync tag links via tombstone / upsert.
            val existingLinks = tagDao.getTaskTagsForTask(taskId).associateBy { it.tagId }
            for (tagId in draft.tagIds) {
                val old = existingLinks[tagId]
                if (old == null || old.deleted) {
                    val (tHlc, _) = stampHlcInTx(nowMs)
                    val tSeq = nextSeqInTx()
                    tagDao.upsertTaskTag(
                        TaskTagEntity(
                            taskId = taskId,
                            tagId = tagId,
                            hlc = tHlc,
                            deleted = false,
                            localSeq = tSeq,
                        ),
                    )
                }
            }
            for ((tagId, link) in existingLinks) {
                if (!link.deleted && tagId !in draft.tagIds) {
                    val (tHlc, _) = stampHlcInTx(nowMs)
                    val tSeq = nextSeqInTx()
                    tagDao.upsertTaskTag(
                        link.copy(
                            hlc = tHlc,
                            deleted = true,
                            localSeq = tSeq,
                        ),
                    )
                }
            }

            // Reconcile pending occurrences if schedule fields changed.
            val scheduleChanged = existing.triggerType != updated.triggerType ||
                existing.rrule != updated.rrule ||
                existing.intervalDays != updated.intervalDays ||
                existing.dueAtMs != updated.dueAtMs ||
                existing.timeOfDayMinutes != updated.timeOfDayMinutes ||
                existing.timezone != updated.timezone ||
                existing.leadReminders != updated.leadReminders ||
                existing.lunarMonth != updated.lunarMonth ||
                existing.lunarDay != updated.lunarDay ||
                existing.lunarIsLeap != updated.lunarIsLeap

            if (updated.archived) {
                val pending = occurrenceDao.getPendingByTaskId(taskId)
                for (p in pending) {
                    cancelledOccurrenceIds.add(p.id)
                }
            } else if (scheduleChanged) {
                val pending = occurrenceDao.getPendingByTaskId(taskId)
                val keepIds = when (updated.triggerType) {
                    TriggerType.ONCE, TriggerType.DEADLINE -> {
                        val due = updated.dueAtMs
                        if (due != null) setOf(RecurrenceEngine.makeOccurrenceId(taskId, updated.triggerType, due)) else emptySet()
                    }
                    TriggerType.INBOX -> setOf(RecurrenceEngine.makeOccurrenceId(taskId, TriggerType.INBOX, null))
                    TriggerType.TIMER -> {
                        if (existing.triggerType == TriggerType.TIMER) {
                            pending.map { it.id }.toSet()
                        } else {
                            emptySet()
                        }
                    }
                    TriggerType.INTERVAL -> {
                        val targetDue = updated.dueAtMs
                        if (targetDue != null && existing.dueAtMs != targetDue) {
                            setOf(RecurrenceEngine.makeOccurrenceId(taskId, TriggerType.INTERVAL, targetDue))
                        } else {
                            pending.map { it.id }.toSet()
                        }
                    }
                    TriggerType.RRULE, TriggerType.LUNAR, TriggerType.WORKDAY -> {
                        val wStart = computeEffectiveWindowStart(updated, nowMs - DEFAULT_PAST_DAYS * DAY_MS)
                        val wEnd = nowMs + DEFAULT_FUTURE_DAYS * DAY_MS
                        RecurrenceEngine.expand(updated, wStart, wEnd, holidays)
                            .map { RecurrenceEngine.makeOccurrenceId(taskId, updated.triggerType, it) }
                            .toSet()
                    }
                }

                // Soft-delete obsolete pending occurrences.
                for (p in pending) {
                    if (p.id !in keepIds) {
                        val (oHlc, _) = stampHlcInTx(nowMs)
                        val oSeq = nextSeqInTx()
                        occurrenceDao.upsert(
                            p.copy(
                                nextFireAtMs = null,
                                updatedAtMs = nowMs,
                                hlc = oHlc,
                                deleted = true,
                                localSeq = oSeq,
                            ),
                        )
                        cancelledOccurrenceIds.add(p.id)
                    } else if (updated.triggerType == TriggerType.DEADLINE && p.scheduledAtMs != null) {
                        // Recompute nextFireAtMs if leadReminders changed on the same deadline occurrence.
                        val newNextFire = RecurrenceEngine.computeInitialDeadlineNextFireAt(
                            dueAtMs = p.scheduledAtMs,
                            leadRemindersMinutes = updated.leadReminders,
                            firedLeadMinutes = TodoJson.decodeIntList(p.firedLeadIndicesJson).toSet(),
                            nowMs = nowMs,
                        )
                        if (newNextFire != p.nextFireAtMs) {
                            val (oHlc, _) = stampHlcInTx(nowMs)
                            val oSeq = nextSeqInTx()
                            occurrenceDao.upsert(
                                p.copy(
                                    nextFireAtMs = newNextFire,
                                    updatedAtMs = nowMs,
                                    hlc = oHlc,
                                    localSeq = oSeq,
                                ),
                            )
                        }
                    }
                }

                // Insert newly scheduled occurrences (and for explicit ONCE/DEADLINE/INBOX/INTERVAL edits,
                // revive if previously tombstoned while still pending).
                when (updated.triggerType) {
                    TriggerType.ONCE, TriggerType.DEADLINE -> {
                        val due = updated.dueAtMs
                        if (due != null) {
                            val occId = RecurrenceEngine.makeOccurrenceId(taskId, updated.triggerType, due)
                            val existingOcc = occurrenceDao.getById(occId)
                            val nextFire = if (updated.triggerType == TriggerType.DEADLINE) {
                                RecurrenceEngine.computeInitialDeadlineNextFireAt(due, updated.leadReminders, emptySet(), nowMs)
                            } else {
                                due
                            }
                            if (existingOcc == null || (existingOcc.deleted && existingOcc.state == OccurrenceState.PENDING.wireName)) {
                                val (oHlc, _) = stampHlcInTx(nowMs)
                                val oSeq = nextSeqInTx()
                                occurrenceDao.upsert(
                                    OccurrenceEntity.fromDomain(
                                        Occurrence(
                                            id = occId,
                                            taskId = taskId,
                                            scheduledAtMs = due,
                                            state = OccurrenceState.PENDING,
                                            nextFireAtMs = nextFire,
                                            updatedAtMs = nowMs,
                                            hlc = oHlc,
                                            deleted = false,
                                            localSeq = oSeq,
                                        ),
                                    ),
                                )
                            }
                        }
                    }
                    TriggerType.INBOX -> {
                        val occId = RecurrenceEngine.makeOccurrenceId(taskId, TriggerType.INBOX, null)
                        val existingOcc = occurrenceDao.getById(occId)
                        if (existingOcc == null || (existingOcc.deleted && existingOcc.state == OccurrenceState.PENDING.wireName)) {
                            val (oHlc, _) = stampHlcInTx(nowMs)
                            val oSeq = nextSeqInTx()
                            occurrenceDao.upsert(
                                OccurrenceEntity.fromDomain(
                                    Occurrence(
                                        id = occId,
                                        taskId = taskId,
                                        scheduledAtMs = null,
                                        state = OccurrenceState.PENDING,
                                        nextFireAtMs = null,
                                        updatedAtMs = nowMs,
                                        hlc = oHlc,
                                        deleted = false,
                                        localSeq = oSeq,
                                    ),
                                ),
                            )
                        }
                    }
                    TriggerType.INTERVAL -> {
                        val activeNow = occurrenceDao.getPendingByTaskId(taskId)
                        if (activeNow.isEmpty()) {
                            val nextMs = updated.dueAtMs ?: RecurrenceEngine.computeNextIntervalMs(
                                intervalDays = updated.intervalDays ?: 1,
                                timeOfDayMinutes = updated.timeOfDayMinutes,
                                timezone = updated.timezone,
                                completedAtMs = nowMs,
                            )
                            val occId = RecurrenceEngine.makeOccurrenceId(taskId, TriggerType.INTERVAL, nextMs)
                            val existingOcc = occurrenceDao.getById(occId)
                            if (existingOcc == null || (existingOcc.deleted && existingOcc.state == OccurrenceState.PENDING.wireName)) {
                                val (oHlc, _) = stampHlcInTx(nowMs)
                                val oSeq = nextSeqInTx()
                                occurrenceDao.upsert(
                                    OccurrenceEntity.fromDomain(
                                        Occurrence(
                                            id = occId,
                                            taskId = taskId,
                                            scheduledAtMs = nextMs,
                                            state = OccurrenceState.PENDING,
                                            nextFireAtMs = nextMs,
                                            updatedAtMs = nowMs,
                                            hlc = oHlc,
                                            deleted = false,
                                            localSeq = oSeq,
                                        ),
                                    ),
                                )
                            }
                        }
                    }
                    TriggerType.RRULE, TriggerType.LUNAR, TriggerType.WORKDAY -> {
                        expandTaskOccurrencesInTx(
                            task = updated,
                            windowStartMs = nowMs - DEFAULT_PAST_DAYS * DAY_MS,
                            windowEndMs = nowMs + DEFAULT_FUTURE_DAYS * DAY_MS,
                            nowMs = nowMs,
                            holidays = holidays,
                        )
                    }
                    TriggerType.TIMER -> Unit
                }
            }

            updated
        }

        for (occId in cancelledOccurrenceIds) {
            alarmScheduler.cancelAlarmsForOccurrence(occId)
        }
        alarmScheduler.syncAllAlarms(nowMs)
        if (updatedTask != null) {
            notifyLocalMutation()
        }
        updatedTask
    }

    suspend fun softDeleteTask(
        taskId: String,
        nowMs: Long = System.currentTimeMillis(),
    ) = withContext(Dispatchers.IO) {
        hlcManager.ensureInitialized()
        val cancelledIds = ArrayList<String>()
        var mutated = false

        database.withTransaction {
            val existing = taskDao.getById(taskId) ?: return@withTransaction
            val (hlc, _) = stampHlcInTx(nowMs)
            val seq = nextSeqInTx()
            taskDao.upsert(
                existing.copy(
                    deleted = true,
                    updatedAtMs = nowMs,
                    hlc = hlc,
                    localSeq = seq,
                ),
            )
            mutated = true

            val occurrences = occurrenceDao.getAllByTaskId(taskId)
            for (occ in occurrences) {
                if (!occ.deleted) {
                    val (oHlc, _) = stampHlcInTx(nowMs)
                    val oSeq = nextSeqInTx()
                    occurrenceDao.upsert(
                        occ.copy(
                            nextFireAtMs = null,
                            deleted = true,
                            updatedAtMs = nowMs,
                            hlc = oHlc,
                            localSeq = oSeq,
                        ),
                    )
                }
                cancelledIds.add(occ.id)
            }

            // Soft-delete active task_tags links with HLC + local_seq tombstones so Android & Windows stay identical.
            val links = tagDao.getTaskTagsForTask(taskId)
            for (link in links) {
                if (!link.deleted) {
                    val (lHlc, _) = stampHlcInTx(nowMs)
                    val lSeq = nextSeqInTx()
                    tagDao.upsertTaskTag(
                        link.copy(
                            deleted = true,
                            hlc = lHlc,
                            localSeq = lSeq,
                        ),
                    )
                }
            }
        }

        for (occId in cancelledIds) {
            alarmScheduler.cancelAlarmsForOccurrence(occId)
        }
        if (mutated) {
            notifyLocalMutation()
        }
    }

    suspend fun setTaskArchived(
        taskId: String,
        archived: Boolean,
        nowMs: Long = System.currentTimeMillis(),
    ) = withContext(Dispatchers.IO) {
        hlcManager.ensureInitialized()
        val cancelledIds = ArrayList<String>()
        var mutated = false

        database.withTransaction {
            val existing = taskDao.getById(taskId) ?: return@withTransaction
            val (hlc, _) = stampHlcInTx(nowMs)
            val seq = nextSeqInTx()
            taskDao.upsert(
                existing.copy(
                    archived = archived,
                    updatedAtMs = nowMs,
                    hlc = hlc,
                    localSeq = seq,
                ),
            )
            mutated = true
            if (archived) {
                for (occ in occurrenceDao.getAllByTaskId(taskId)) {
                    cancelledIds.add(occ.id)
                }
            }
        }

        for (occId in cancelledIds) {
            alarmScheduler.cancelAlarmsForOccurrence(occId)
        }
        if (!archived) {
            expandRecurringWindow(nowMs)
            alarmScheduler.syncAllAlarms(nowMs)
        }
        if (mutated) {
            notifyLocalMutation()
        }
    }

    suspend fun toggleSubtask(
        taskId: String,
        subtaskId: String,
        nowMs: Long = System.currentTimeMillis(),
    ) = withContext(Dispatchers.IO) {
        hlcManager.ensureInitialized()
        var mutated = false
        database.withTransaction {
            val existing = taskDao.getById(taskId) ?: return@withTransaction
            val subtasks = TodoJson.decodeSubtasks(existing.subtasksJson)
            val updatedSubtasks = subtasks.map { item ->
                if (item.id == subtaskId) item.copy(done = !item.done) else item
            }
            val (hlc, _) = stampHlcInTx(nowMs)
            val seq = nextSeqInTx()
            taskDao.upsert(
                existing.copy(
                    subtasksJson = TodoJson.encodeSubtasks(updatedSubtasks),
                    updatedAtMs = nowMs,
                    hlc = hlc,
                    localSeq = seq,
                ),
            )
            mutated = true
        }
        if (mutated) {
            notifyLocalMutation()
        }
    }

    // -------------------------------------------------------------------------
    // Timers & Occurrence State Actions
    // -------------------------------------------------------------------------

    suspend fun startTimer(
        taskId: String,
        nowMs: Long = System.currentTimeMillis(),
    ): Occurrence? = withContext(Dispatchers.IO) {
        hlcManager.ensureInitialized()
        var createdPair: Pair<Occurrence, Task>? = null

        database.withTransaction {
            val taskEntity = taskDao.getById(taskId) ?: return@withTransaction
            val task = taskEntity.toDomain()
            if (task.deleted || task.triggerType != TriggerType.TIMER) return@withTransaction
            val minutes = (task.timerMinutes ?: 1).coerceAtLeast(1)

            var scheduledAtMs = RecurrenceEngine.computeTimerDueMs(nowMs, minutes)
            var occId = RecurrenceEngine.makeOccurrenceId(task.id, TriggerType.TIMER, scheduledAtMs)
            while (occurrenceDao.exists(occId)) {
                scheduledAtMs += 1_000L
                occId = RecurrenceEngine.makeOccurrenceId(task.id, TriggerType.TIMER, scheduledAtMs)
            }

            val (hlc, deviceId) = stampHlcInTx(nowMs)
            val seq = nextSeqInTx()
            val occurrence = Occurrence(
                id = occId,
                taskId = task.id,
                scheduledAtMs = scheduledAtMs,
                state = OccurrenceState.PENDING,
                nextFireAtMs = scheduledAtMs,
                updatedAtMs = nowMs,
                hlc = hlc,
                deleted = false,
                localSeq = seq,
            )
            occurrenceDao.upsert(OccurrenceEntity.fromDomain(occurrence))
            appendActionLogInTx(
                occurrenceId = occId,
                taskId = task.id,
                action = ActionLogType.START_TIMER,
                deviceId = deviceId,
                atMs = nowMs,
                payloadJson = """{"timerMinutes":$minutes}""",
            )
            createdPair = occurrence to task
        }

        createdPair?.let { (occ, task) ->
            alarmScheduler.scheduleOccurrenceAlarms(occ, task)
            notifyLocalMutation()
            occ
        }
    }

    suspend fun markDone(
        occurrenceId: String,
        nowMs: Long = System.currentTimeMillis(),
    ): Occurrence? = withContext(Dispatchers.IO) {
        hlcManager.ensureInitialized()
        var nextIntervalToSchedule: Pair<Occurrence, Task>? = null

        val result = database.withTransaction {
            val occEntity = occurrenceDao.getById(occurrenceId) ?: return@withTransaction null
            val taskEntity = taskDao.getById(occEntity.taskId) ?: return@withTransaction null
            val occ = occEntity.toDomain()
            val task = taskEntity.toDomain()

            val transition = ReminderStateMachine.onDone(occ, task, nowMs)
            val (hlc, deviceId) = stampHlcInTx(nowMs)
            val seq = nextSeqInTx()
            val saved = transition.occurrence.copy(hlc = hlc, localSeq = seq)
            occurrenceDao.upsert(OccurrenceEntity.fromDomain(saved))

            appendActionLogInTx(
                occurrenceId = occ.id,
                taskId = task.id,
                action = ActionLogType.DONE,
                deviceId = deviceId,
                atMs = nowMs,
                payloadJson = null,
            )

            if (task.triggerType == TriggerType.INTERVAL && !task.deleted && !task.archived) {
                val createdNext = createNextIntervalOccurrenceInTx(task, nowMs)
                if (createdNext != null) {
                    nextIntervalToSchedule = createdNext to task
                }
            }
            saved
        }

        alarmScheduler.cancelAlarmsForOccurrence(occurrenceId)
        nextIntervalToSchedule?.let { (nextOcc, task) ->
            alarmScheduler.scheduleOccurrenceAlarms(nextOcc, task)
        }
        if (result != null) {
            notifyLocalMutation()
        }
        result
    }

    suspend fun markSkipped(
        occurrenceId: String,
        nowMs: Long = System.currentTimeMillis(),
    ): Occurrence? = withContext(Dispatchers.IO) {
        hlcManager.ensureInitialized()
        var nextIntervalToSchedule: Pair<Occurrence, Task>? = null

        val result = database.withTransaction {
            val occEntity = occurrenceDao.getById(occurrenceId) ?: return@withTransaction null
            val taskEntity = taskDao.getById(occEntity.taskId) ?: return@withTransaction null
            val occ = occEntity.toDomain()
            val task = taskEntity.toDomain()

            val transition = ReminderStateMachine.onSkip(occ, task, nowMs)
            val (hlc, deviceId) = stampHlcInTx(nowMs)
            val seq = nextSeqInTx()
            val saved = transition.occurrence.copy(hlc = hlc, localSeq = seq)
            occurrenceDao.upsert(OccurrenceEntity.fromDomain(saved))

            appendActionLogInTx(
                occurrenceId = occ.id,
                taskId = task.id,
                action = ActionLogType.SKIP,
                deviceId = deviceId,
                atMs = nowMs,
                payloadJson = null,
            )

            if (task.triggerType == TriggerType.INTERVAL && !task.deleted && !task.archived) {
                val createdNext = createNextIntervalOccurrenceInTx(task, nowMs)
                if (createdNext != null) {
                    nextIntervalToSchedule = createdNext to task
                }
            }
            saved
        }

        alarmScheduler.cancelAlarmsForOccurrence(occurrenceId)
        nextIntervalToSchedule?.let { (nextOcc, task) ->
            alarmScheduler.scheduleOccurrenceAlarms(nextOcc, task)
        }
        if (result != null) {
            notifyLocalMutation()
        }
        result
    }

    suspend fun snooze(
        occurrenceId: String,
        snoozeUntilMs: Long,
        nowMs: Long = System.currentTimeMillis(),
        snoozeMinutes: Int? = null,
    ): Occurrence? = snoozeWithTarget(
        occurrenceId = occurrenceId,
        nowMs = nowMs,
        snoozeMinutes = snoozeMinutes,
    ) { snoozeUntilMs }

    /**
     * Extends an active or overdue occurrence by [minutes] from `max(nowMs, currentDueMs)`,
     * so tapping `+10分钟` on a 45-minute live timer extends it to 55 minutes rather than
     * shortening it to `nowMs + 10m`.
     */
    suspend fun extendMinutes(
        occurrenceId: String,
        minutes: Int,
        nowMs: Long = System.currentTimeMillis(),
    ): Occurrence? {
        val addMs = minutes.coerceAtLeast(1) * 60_000L
        return snoozeWithTarget(
            occurrenceId = occurrenceId,
            nowMs = nowMs,
            snoozeMinutes = minutes.coerceAtLeast(1),
        ) { occ ->
            val currentDueMs = occ.snoozeUntilMs ?: occ.scheduledAtMs ?: nowMs
            maxOf(nowMs, currentDueMs) + addMs
        }
    }

    private suspend fun snoozeWithTarget(
        occurrenceId: String,
        nowMs: Long,
        snoozeMinutes: Int?,
        computeTargetMs: (Occurrence) -> Long,
    ): Occurrence? = withContext(Dispatchers.IO) {
        hlcManager.ensureInitialized()
        var rescheduledPair: Pair<Occurrence, Task>? = null

        val result = database.withTransaction {
            val occEntity = occurrenceDao.getById(occurrenceId) ?: return@withTransaction null
            val taskEntity = taskDao.getById(occEntity.taskId) ?: return@withTransaction null
            val occ = occEntity.toDomain()
            val task = taskEntity.toDomain()

            val targetMs = computeTargetMs(occ)
            val transition = ReminderStateMachine.onSnooze(occ, targetMs, nowMs)
            val (hlc, deviceId) = stampHlcInTx(nowMs)
            val seq = nextSeqInTx()
            val saved = transition.occurrence.copy(hlc = hlc, localSeq = seq)
            occurrenceDao.upsert(OccurrenceEntity.fromDomain(saved))

            val payload = if (snoozeMinutes != null) {
                """{"snoozeMinutes":$snoozeMinutes,"snoozeUntilMs":$targetMs}"""
            } else {
                """{"snoozeUntilMs":$targetMs}"""
            }
            appendActionLogInTx(
                occurrenceId = occ.id,
                taskId = task.id,
                action = ActionLogType.SNOOZE,
                deviceId = deviceId,
                atMs = nowMs,
                payloadJson = payload,
            )
            rescheduledPair = saved to task
            saved
        }

        alarmScheduler.cancelAlarmsForOccurrence(occurrenceId)
        rescheduledPair?.let { (occ, task) ->
            alarmScheduler.scheduleOccurrenceAlarms(occ, task)
        }
        if (result != null) {
            notifyLocalMutation()
        }
        result
    }

    suspend fun snoozeMinutes(
        occurrenceId: String,
        minutes: Int,
        nowMs: Long = System.currentTimeMillis(),
    ): Occurrence? = snooze(
        occurrenceId = occurrenceId,
        snoozeUntilMs = nowMs + minutes.coerceAtLeast(1) * 60_000L,
        nowMs = nowMs,
        snoozeMinutes = minutes,
    )

    suspend fun snoozeTonight(
        occurrenceId: String,
        nowMs: Long = System.currentTimeMillis(),
        timezone: String = ZoneId.systemDefault().id,
    ): Occurrence? = snooze(
        occurrenceId = occurrenceId,
        snoozeUntilMs = ReminderStateMachine.computeSnoozeTonightMs(nowMs, timezone),
        nowMs = nowMs,
        snoozeMinutes = null,
    )

    suspend fun reopen(
        occurrenceId: String,
        nowMs: Long = System.currentTimeMillis(),
    ): Occurrence? = withContext(Dispatchers.IO) {
        hlcManager.ensureInitialized()
        var schedulePair: Pair<Occurrence, Task>? = null

        val result = database.withTransaction {
            val occEntity = occurrenceDao.getById(occurrenceId) ?: return@withTransaction null
            val taskEntity = taskDao.getById(occEntity.taskId) ?: return@withTransaction null
            val occ = occEntity.toDomain()
            val task = taskEntity.toDomain()

            val transition = ReminderStateMachine.onReopen(occ, task, nowMs)
            val (hlc, deviceId) = stampHlcInTx(nowMs)
            val seq = nextSeqInTx()
            val saved = transition.occurrence.copy(hlc = hlc, localSeq = seq)
            occurrenceDao.upsert(OccurrenceEntity.fromDomain(saved))

            appendActionLogInTx(
                occurrenceId = occ.id,
                taskId = task.id,
                action = ActionLogType.REOPEN,
                deviceId = deviceId,
                atMs = nowMs,
                payloadJson = null,
            )
            if (saved.nextFireAtMs != null && !task.deleted && !task.archived) {
                schedulePair = saved to task
            }
            saved
        }

        schedulePair?.let { (occ, task) ->
            alarmScheduler.scheduleOccurrenceAlarms(occ, task)
        }
        if (result != null) {
            notifyLocalMutation()
        }
        result
    }

    suspend fun processFire(
        occurrenceId: String,
        firedAtMs: Long = System.currentTimeMillis(),
    ): FireProcessingResult = withContext(Dispatchers.IO) {
        hlcManager.ensureInitialized()
        val fireResult = database.withTransaction {
            val occEntity = occurrenceDao.getById(occurrenceId) ?: return@withTransaction FireProcessingResult.NoOp
            if (occEntity.deleted) return@withTransaction FireProcessingResult.NoOp
            val taskEntity = taskDao.getById(occEntity.taskId) ?: return@withTransaction FireProcessingResult.NoOp
            val occ = occEntity.toDomain()
            val task = taskEntity.toDomain()
            if (task.deleted || task.archived || occ.state.isTerminal) {
                return@withTransaction FireProcessingResult.NoOp
            }

            val transition = ReminderStateMachine.onFire(occ, task, firedAtMs)
            if (transition.actionLogType == null && transition.occurrence == occ) {
                return@withTransaction FireProcessingResult.NoOp
            }

            val (hlc, deviceId) = stampHlcInTx(firedAtMs)
            val seq = nextSeqInTx()
            val saved = transition.occurrence.copy(hlc = hlc, localSeq = seq)
            occurrenceDao.upsert(OccurrenceEntity.fromDomain(saved))

            transition.actionLogType?.let { actionType ->
                val payload = when {
                    transition.isLeadReminder -> """{"leadMinutes":${transition.firedLeadMinutes ?: 0}}"""
                    actionType == ActionLogType.FIRE -> """{"nagCount":${saved.nagCount}}"""
                    actionType == ActionLogType.MISS -> """{"nagCount":${saved.nagCount}}"""
                    else -> null
                }
                appendActionLogInTx(
                    occurrenceId = saved.id,
                    taskId = task.id,
                    action = actionType,
                    deviceId = deviceId,
                    atMs = firedAtMs,
                    payloadJson = payload,
                )
            }

            FireProcessingResult.Handled(
                occurrence = saved,
                task = task,
                shouldNotify = transition.shouldNotify,
                isLeadReminder = transition.isLeadReminder,
                firedLeadMinutes = transition.firedLeadMinutes,
                transitionedToMissed = transition.transitionedToMissed,
            )
        }
        if (fireResult is FireProcessingResult.Handled) {
            notifyLocalMutation()
        }
        fireResult
    }

    // -------------------------------------------------------------------------
    // Tags CRUD
    // -------------------------------------------------------------------------

    suspend fun createOrGetTag(
        name: String,
        colorHex: String,
        nowMs: Long = System.currentTimeMillis(),
    ): Tag = withContext(Dispatchers.IO) {
        val trimmed = name.trim()
        require(trimmed.isNotEmpty()) { "Tag name must not be empty" }
        hlcManager.ensureInitialized()

        var mutated = false
        val tag = database.withTransaction {
            val existing = tagDao.getTagByNameIgnoreCase(trimmed)
            if (existing != null && !existing.deleted) {
                return@withTransaction existing.toDomain()
            }
            val (hlc, _) = stampHlcInTx(nowMs)
            val seq = nextSeqInTx()
            val entity = if (existing != null) {
                existing.copy(
                    name = trimmed,
                    colorHex = colorHex,
                    hlc = hlc,
                    deleted = false,
                    localSeq = seq,
                )
            } else {
                TagEntity(
                    id = UuidV7.generate(),
                    name = trimmed,
                    colorHex = colorHex,
                    hlc = hlc,
                    deleted = false,
                    localSeq = seq,
                )
            }
            tagDao.upsertTag(entity)
            mutated = true
            entity.toDomain()
        }
        if (mutated) {
            notifyLocalMutation()
        }
        tag
    }

    suspend fun deleteTag(
        tagId: String,
        nowMs: Long = System.currentTimeMillis(),
    ) = withContext(Dispatchers.IO) {
        hlcManager.ensureInitialized()
        var mutated = false
        database.withTransaction {
            val existing = tagDao.getTagById(tagId) ?: return@withTransaction
            val (hlc, _) = stampHlcInTx(nowMs)
            val seq = nextSeqInTx()
            tagDao.upsertTag(existing.copy(deleted = true, hlc = hlc, localSeq = seq))
            mutated = true

            val links = tagDao.getTaskTagsForTag(tagId)
            for (link in links) {
                if (!link.deleted) {
                    val (lHlc, _) = stampHlcInTx(nowMs)
                    val lSeq = nextSeqInTx()
                    tagDao.upsertTaskTag(link.copy(deleted = true, hlc = lHlc, localSeq = lSeq))
                }
            }
        }
        if (mutated) {
            notifyLocalMutation()
        }
    }

    // -------------------------------------------------------------------------
    // M2 Sync Support: Digest, Export & Atomic LWW Merge
    // -------------------------------------------------------------------------

    suspend fun computeLocalDigest(): Pair<Long, String> = withContext(Dispatchers.IO) {
        database.withTransaction {
            computeLocalDigestInTx()
        }
    }

    suspend fun exportChangesSince(
        sinceSeq: Long,
        full: Boolean,
    ): SyncExportResult = withContext(Dispatchers.IO) {
        database.withTransaction {
            val currentSeq = metaDao.getValue(MetaEntity.KEY_LOCAL_SEQ)?.toLongOrNull() ?: 0L
            val allTasks = taskDao.getAllIncludingDeleted()
            val allOccurrences = occurrenceDao.getAllIncludingDeleted()
            val allTags = tagDao.getAllTagsIncludingDeleted()
            val allTaskTags = tagDao.getAllTaskTagsIncludingDeleted()
            val allActionLogs = actionLogDao.getAll()

            val digest = SyncDigest.compute(
                tasks = allTasks.map { DigestRecordRow(it.id, it.hlc, it.deleted) },
                occurrences = allOccurrences.map { DigestRecordRow(it.id, it.hlc, it.deleted) },
                tags = allTags.map { DigestRecordRow(it.id, it.hlc, it.deleted) },
                taskTags = allTaskTags.map { DigestTaskTagRow(it.taskId, it.tagId, it.hlc, it.deleted) },
                actionLogs = allActionLogs.map { it.id },
            )

            val changeset = if (full) {
                SyncChangeset(
                    tasks = allTasks.map { it.toSyncDto() },
                    occurrences = allOccurrences.map { it.toSyncDto() },
                    tags = allTags.map { it.toSyncDto() },
                    taskTags = allTaskTags.map { it.toSyncDto() },
                    actionLogs = allActionLogs.map { it.toSyncDto() },
                )
            } else {
                SyncChangeset(
                    tasks = allTasks.filter { it.localSeq > sinceSeq }.map { it.toSyncDto() },
                    occurrences = allOccurrences.filter { it.localSeq > sinceSeq }.map { it.toSyncDto() },
                    tags = allTags.filter { it.localSeq > sinceSeq }.map { it.toSyncDto() },
                    taskTags = allTaskTags.filter { it.localSeq > sinceSeq }.map { it.toSyncDto() },
                    actionLogs = allActionLogs.filter { it.localSeq > sinceSeq }.map { it.toSyncDto() },
                )
            }

            SyncExportResult(
                localSeq = currentSeq,
                digest = digest,
                changeset = changeset,
            )
        }
    }

    /**
     * Deterministic LWW merge inside a single atomic Room transaction in FK order:
     * `tasks -> tags -> occurrences -> task_tags -> action_logs`.
     * Never emits [localMutationFlow].
     */
    suspend fun mergeRemoteChanges(
        changeset: SyncChangeset,
        nowMs: Long = System.currentTimeMillis(),
    ): SyncMergeOutcome = withContext(Dispatchers.IO) {
        hlcManager.ensureInitialized()

        val outcome = database.withTransaction {
            var appliedCount = 0
            val cancelledOccurrenceIds = LinkedHashSet<String>()
            val deactivatedTaskIds = LinkedHashSet<String>()
            var highestObservedHlc = metaDao.getValue(MetaEntity.KEY_MAX_HLC)

            suspend fun advanceHlc(remoteHlc: String) {
                if (remoteHlc.isBlank()) return
                val (advanced, _) = runCatching { hlcManager.receive(remoteHlc, nowMs) }
                    .getOrElse { return }
                if (highestObservedHlc == null || HlcClock.compare(advanced, highestObservedHlc!!) > 0) {
                    highestObservedHlc = advanced
                }
            }

            // 1. tasks
            for (dto in changeset.tasks) {
                advanceHlc(dto.hlc)
                val local = taskDao.getById(dto.id)
                if (SyncMergeRules.shouldApplyLww(local?.hlc, dto.hlc)) {
                    val seq = nextSeqInTx()
                    taskDao.upsert(TaskEntity.fromSyncDto(dto, localSeq = seq))
                    appliedCount += 1
                    if (dto.deleted || dto.archived) {
                        deactivatedTaskIds.add(dto.id)
                    }
                }
            }

            // 2. tags
            for (dto in changeset.tags) {
                advanceHlc(dto.hlc)
                val local = tagDao.getTagById(dto.id)
                if (SyncMergeRules.shouldApplyLww(local?.hlc, dto.hlc)) {
                    val seq = nextSeqInTx()
                    tagDao.upsertTag(TagEntity.fromSyncDto(dto, localSeq = seq))
                    appliedCount += 1
                }
            }

            // 3. occurrences
            for (dto in changeset.occurrences) {
                advanceHlc(dto.hlc)
                val local = occurrenceDao.getById(dto.id)
                if (SyncMergeRules.shouldApplyLww(local?.hlc, dto.hlc)) {
                    val seq = nextSeqInTx()
                    occurrenceDao.upsert(OccurrenceEntity.fromSyncDto(dto, localSeq = seq))
                    appliedCount += 1
                    val state = runCatching { OccurrenceState.fromWireName(dto.state) }.getOrNull()
                    if (dto.deleted || state == null || state.isTerminal || state == OccurrenceState.SNOOZED) {
                        cancelledOccurrenceIds.add(dto.id)
                    }
                }
            }

            for (taskId in deactivatedTaskIds) {
                for (occ in occurrenceDao.getAllByTaskId(taskId)) {
                    cancelledOccurrenceIds.add(occ.id)
                }
            }

            // 4. task_tags
            for (dto in changeset.taskTags) {
                advanceHlc(dto.hlc)
                val local = tagDao.getTaskTag(dto.taskId, dto.tagId)
                if (SyncMergeRules.shouldApplyLww(local?.hlc, dto.hlc)) {
                    val seq = nextSeqInTx()
                    tagDao.upsertTaskTag(TaskTagEntity.fromSyncDto(dto, localSeq = seq))
                    appliedCount += 1
                }
            }

            // 5. action_logs (append-only, insert-if-missing)
            for (dto in changeset.actionLogs) {
                if (!actionLogDao.exists(dto.id)) {
                    val seq = nextSeqInTx()
                    val rowId = actionLogDao.insertIgnore(ActionLogEntity.fromSyncDto(dto, localSeq = seq))
                    if (rowId != -1L) {
                        appliedCount += 1
                    }
                }
            }

            highestObservedHlc?.let { hlc ->
                metaDao.upsert(MetaEntity(MetaEntity.KEY_MAX_HLC, hlc))
            }

            val (currentSeq, localDigest) = computeLocalDigestInTx()
            SyncMergeOutcome(
                appliedCount = appliedCount,
                cancelledOccurrenceIds = cancelledOccurrenceIds,
                currentLocalSeq = currentSeq,
                localDigest = localDigest,
            )
        }

        for (occId in outcome.cancelledOccurrenceIds) {
            alarmScheduler.cancelAlarmsForOccurrence(occId)
        }
        if (outcome.appliedCount > 0) {
            alarmScheduler.syncAllAlarms(nowMs)
            notifyRemoteDataChanged()
        }

        outcome
    }

    private suspend fun computeLocalDigestInTx(): Pair<Long, String> {
        val currentSeq = metaDao.getValue(MetaEntity.KEY_LOCAL_SEQ)?.toLongOrNull() ?: 0L
        val tasks = taskDao.getAllIncludingDeleted().map { DigestRecordRow(it.id, it.hlc, it.deleted) }
        val occurrences = occurrenceDao.getAllIncludingDeleted().map { DigestRecordRow(it.id, it.hlc, it.deleted) }
        val tags = tagDao.getAllTagsIncludingDeleted().map { DigestRecordRow(it.id, it.hlc, it.deleted) }
        val taskTags = tagDao.getAllTaskTagsIncludingDeleted().map {
            DigestTaskTagRow(it.taskId, it.tagId, it.hlc, it.deleted)
        }
        val actionLogs = actionLogDao.getAll().map { it.id }
        val digest = SyncDigest.compute(
            tasks = tasks,
            occurrences = occurrences,
            tags = tags,
            taskTags = taskTags,
            actionLogs = actionLogs,
        )
        return currentSeq to digest
    }

    // -------------------------------------------------------------------------
    // Internal Transaction Helpers
    // -------------------------------------------------------------------------

    private suspend fun nextSeqInTx(): Long {
        val current = metaDao.getValue(MetaEntity.KEY_LOCAL_SEQ)?.toLongOrNull() ?: 0L
        val next = current + 1L
        metaDao.upsert(MetaEntity(MetaEntity.KEY_LOCAL_SEQ, next.toString()))
        return next
    }

    private suspend fun stampHlcInTx(nowMs: Long): Pair<String, String> {
        val (hlc, deviceId) = hlcManager.tick(nowMs)
        metaDao.upsert(MetaEntity(MetaEntity.KEY_MAX_HLC, hlc))
        return hlc to deviceId
    }

    private suspend fun appendActionLogInTx(
        occurrenceId: String,
        taskId: String,
        action: ActionLogType,
        deviceId: String,
        atMs: Long,
        payloadJson: String?,
    ) {
        val seq = nextSeqInTx()
        actionLogDao.insert(
            ActionLogEntity(
                id = UuidV7.generate(),
                occurrenceId = occurrenceId,
                taskId = taskId,
                action = action.wireName,
                deviceId = deviceId,
                atMs = atMs,
                payloadJson = payloadJson,
                localSeq = seq,
            ),
        )
    }

    private suspend fun createNextIntervalOccurrenceInTx(
        task: Task,
        completedAtMs: Long,
    ): Occurrence? {
        val intervalDays = (task.intervalDays ?: 1).coerceAtLeast(1)
        val nextMs = RecurrenceEngine.computeNextIntervalMs(
            intervalDays = intervalDays,
            timeOfDayMinutes = task.timeOfDayMinutes,
            timezone = task.timezone,
            completedAtMs = completedAtMs,
            fallbackDueAtMs = task.dueAtMs,
        )
        val occId = RecurrenceEngine.makeOccurrenceId(task.id, TriggerType.INTERVAL, nextMs)
        if (occurrenceDao.exists(occId)) return null

        val (hlc, _) = stampHlcInTx(completedAtMs)
        val seq = nextSeqInTx()
        val nextOcc = Occurrence(
            id = occId,
            taskId = task.id,
            scheduledAtMs = nextMs,
            state = OccurrenceState.PENDING,
            nextFireAtMs = nextMs,
            updatedAtMs = completedAtMs,
            hlc = hlc,
            deleted = false,
            localSeq = seq,
        )
        val rowId = occurrenceDao.insertIgnore(OccurrenceEntity.fromDomain(nextOcc))
        return if (rowId != -1L) nextOcc else null
    }

    private suspend fun expandTaskOccurrencesInTx(
        task: Task,
        windowStartMs: Long,
        windowEndMs: Long,
        nowMs: Long,
        holidays: com.todoassistant.domain.HolidayCalendar,
    ): Int {
        var inserted = 0
        when (task.triggerType) {
            TriggerType.TIMER -> return 0

            TriggerType.INBOX -> {
                val occId = RecurrenceEngine.makeOccurrenceId(task.id, TriggerType.INBOX, null)
                if (!occurrenceDao.exists(occId)) {
                    val (hlc, _) = stampHlcInTx(nowMs)
                    val seq = nextSeqInTx()
                    val rowId = occurrenceDao.insertIgnore(
                        OccurrenceEntity.fromDomain(
                            Occurrence(
                                id = occId,
                                taskId = task.id,
                                scheduledAtMs = null,
                                state = OccurrenceState.PENDING,
                                nextFireAtMs = null,
                                updatedAtMs = nowMs,
                                hlc = hlc,
                                deleted = false,
                                localSeq = seq,
                            ),
                        ),
                    )
                    if (rowId != -1L) inserted += 1
                }
            }

            TriggerType.ONCE -> {
                val due = task.dueAtMs ?: return 0
                val occId = RecurrenceEngine.makeOccurrenceId(task.id, TriggerType.ONCE, due)
                if (!occurrenceDao.exists(occId)) {
                    val (hlc, _) = stampHlcInTx(nowMs)
                    val seq = nextSeqInTx()
                    val rowId = occurrenceDao.insertIgnore(
                        OccurrenceEntity.fromDomain(
                            Occurrence(
                                id = occId,
                                taskId = task.id,
                                scheduledAtMs = due,
                                state = OccurrenceState.PENDING,
                                nextFireAtMs = due,
                                updatedAtMs = nowMs,
                                hlc = hlc,
                                deleted = false,
                                localSeq = seq,
                            ),
                        ),
                    )
                    if (rowId != -1L) inserted += 1
                }
            }

            TriggerType.DEADLINE -> {
                val due = task.dueAtMs ?: return 0
                val occId = RecurrenceEngine.makeOccurrenceId(task.id, TriggerType.DEADLINE, due)
                if (!occurrenceDao.exists(occId)) {
                    val nextFire = RecurrenceEngine.computeInitialDeadlineNextFireAt(
                        dueAtMs = due,
                        leadRemindersMinutes = task.leadReminders,
                        firedLeadMinutes = emptySet(),
                        nowMs = nowMs,
                    )
                    val (hlc, _) = stampHlcInTx(nowMs)
                    val seq = nextSeqInTx()
                    val rowId = occurrenceDao.insertIgnore(
                        OccurrenceEntity.fromDomain(
                            Occurrence(
                                id = occId,
                                taskId = task.id,
                                scheduledAtMs = due,
                                state = OccurrenceState.PENDING,
                                nextFireAtMs = nextFire,
                                updatedAtMs = nowMs,
                                hlc = hlc,
                                deleted = false,
                                localSeq = seq,
                            ),
                        ),
                    )
                    if (rowId != -1L) inserted += 1
                }
            }

            TriggerType.INTERVAL -> {
                if (occurrenceDao.countAllByTaskId(task.id) == 0) {
                    val scheduled = task.dueAtMs ?: RecurrenceEngine.computeNextIntervalMs(
                        intervalDays = (task.intervalDays ?: 1).coerceAtLeast(1),
                        timeOfDayMinutes = task.timeOfDayMinutes,
                        timezone = task.timezone,
                        completedAtMs = task.createdAtMs.takeIf { it > 0L } ?: nowMs,
                    )
                    val occId = RecurrenceEngine.makeOccurrenceId(task.id, TriggerType.INTERVAL, scheduled)
                    if (!occurrenceDao.exists(occId)) {
                        val (hlc, _) = stampHlcInTx(nowMs)
                        val seq = nextSeqInTx()
                        val rowId = occurrenceDao.insertIgnore(
                            OccurrenceEntity.fromDomain(
                                Occurrence(
                                    id = occId,
                                    taskId = task.id,
                                    scheduledAtMs = scheduled,
                                    state = OccurrenceState.PENDING,
                                    nextFireAtMs = scheduled,
                                    updatedAtMs = nowMs,
                                    hlc = hlc,
                                    deleted = false,
                                    localSeq = seq,
                                ),
                            ),
                        )
                        if (rowId != -1L) inserted += 1
                    }
                }
            }

            TriggerType.RRULE, TriggerType.LUNAR, TriggerType.WORKDAY -> {
                val effectiveStart = computeEffectiveWindowStart(task, windowStartMs)
                val timestamps = RecurrenceEngine.expand(
                    task = task,
                    windowStartMs = effectiveStart,
                    windowEndMs = windowEndMs,
                    holidays = holidays,
                )
                for (ts in timestamps) {
                    val occId = RecurrenceEngine.makeOccurrenceId(task.id, task.triggerType, ts)
                    if (!occurrenceDao.exists(occId)) {
                        val (hlc, _) = stampHlcInTx(nowMs)
                        val seq = nextSeqInTx()
                        val rowId = occurrenceDao.insertIgnore(
                            OccurrenceEntity.fromDomain(
                                Occurrence(
                                    id = occId,
                                    taskId = task.id,
                                    scheduledAtMs = ts,
                                    state = OccurrenceState.PENDING,
                                    nextFireAtMs = ts,
                                    updatedAtMs = nowMs,
                                    hlc = hlc,
                                    deleted = false,
                                    localSeq = seq,
                                ),
                            ),
                        )
                        if (rowId != -1L) inserted += 1
                    }
                }
            }
        }
        return inserted
    }

    private fun computeEffectiveWindowStart(task: Task, windowStartMs: Long): Long {
        // For workday/lunar tasks without an explicit DTSTART, do not generate phantom overdue
        // occurrences from days before the task was created.
        return if (task.triggerType == TriggerType.WORKDAY || task.triggerType == TriggerType.LUNAR) {
            maxOf(windowStartMs, task.createdAtMs)
        } else {
            windowStartMs
        }
    }

    companion object {
        const val DAY_MS = 86_400_000L
        const val DEFAULT_PAST_DAYS = 2
        const val DEFAULT_FUTURE_DAYS = 60

        fun localDayBoundsMs(
            date: LocalDate = LocalDate.now(),
            zoneId: ZoneId = ZoneId.systemDefault(),
        ): Pair<Long, Long> {
            val start = date.atStartOfDay(zoneId).toInstant().toEpochMilli()
            val end = date.plusDays(1).atStartOfDay(zoneId).toInstant().toEpochMilli()
            return start to end
        }

        fun formatTime(epochMs: Long, zoneId: ZoneId = ZoneId.systemDefault()): String {
            val zdt = Instant.ofEpochMilli(epochMs).atZone(zoneId)
            return "%02d:%02d".format(zdt.hour, zdt.minute)
        }
    }
}
