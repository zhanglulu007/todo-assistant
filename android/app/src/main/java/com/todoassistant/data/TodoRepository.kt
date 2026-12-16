package com.todoassistant.data

import androidx.room.withTransaction
import com.todoassistant.data.local.ActionLogDao
import com.todoassistant.data.local.ActionLogEntity
import com.todoassistant.data.local.AdhocTimerDao
import com.todoassistant.data.local.AdhocTimerTaskEntity
import com.todoassistant.data.local.MetaDao
import com.todoassistant.data.local.MetaEntity
import com.todoassistant.data.local.OccurrenceDao
import com.todoassistant.data.local.OccurrenceEntity
import com.todoassistant.data.local.TagDao
import com.todoassistant.data.local.TagEntity
import com.todoassistant.data.local.TaskDao
import com.todoassistant.data.local.TaskEntity
import com.todoassistant.data.local.TaskTagEntity
import com.todoassistant.data.local.TimerTemplateLocalMetaDao
import com.todoassistant.data.local.TimerTemplateLocalMetaEntity
import com.todoassistant.data.local.TodoDatabase
import com.todoassistant.data.undo.UndoToken
import com.todoassistant.domain.AckMode
import com.todoassistant.domain.ActionLogType
import com.todoassistant.domain.AttentionClass
import com.todoassistant.domain.AttentionCounts
import com.todoassistant.domain.AttentionRules
import com.todoassistant.domain.CalendarMode
import com.todoassistant.domain.DigestRecordRow
import com.todoassistant.domain.DigestTaskTagRow
import com.todoassistant.domain.HlcClock
import com.todoassistant.domain.NagPolicy
import com.todoassistant.domain.Occurrence
import com.todoassistant.domain.OccurrenceState
import com.todoassistant.domain.OccurrenceWithTask
import com.todoassistant.domain.QuietHoursEngine
import com.todoassistant.domain.QuietHoursPolicy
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
import com.todoassistant.domain.presentation.ReminderPresentation
import com.todoassistant.reminder.LocalFireAlertDispatcher
import com.todoassistant.reminder.OccurrenceAlarmScheduler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.flow.shareIn
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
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
    val inboxItems: List<OccurrenceWithTask> = emptyList(),
    val tomorrowPreview: List<OccurrenceWithTask> = emptyList(),
    val nextUpcoming7d: OccurrenceWithTask? = null,
    val todayCompleted: List<OccurrenceWithTask> = emptyList(),
    val timerStartedAtMap: Map<String, Long> = emptyMap(),
    val attentionCounts: AttentionCounts = AttentionCounts(),
)

data class TodayWidgetSnapshot(
    val items: List<OccurrenceWithTask> = emptyList(),
    val needsAttention: List<OccurrenceWithTask> = emptyList(),
    val activeTimers: List<OccurrenceWithTask> = emptyList(),
    val todayPending: List<OccurrenceWithTask> = emptyList(),
    val inboxItems: List<OccurrenceWithTask> = emptyList(),
    val todayCompleted: List<OccurrenceWithTask> = emptyList(),
    val tomorrowFirstItem: OccurrenceWithTask? = null,
    val timerStartedAtMap: Map<String, Long> = emptyMap(),
    val activeTimerCount: Int = 0,
    val overtimeTimerCount: Int = 0,
    val overdueCount: Int = 0,
    val todayPendingCount: Int = 0,
    val attentionCounts: AttentionCounts = AttentionCounts(),
    val generatedAtMs: Long = 0L,
) {
    val totalAttentionCount: Int
        get() = attentionCounts.needsAttention + attentionCounts.todayPending
}

data class TimerWidgetSnapshot(
    val activeTimers: List<OccurrenceWithTask> = emptyList(),
    val templates: List<Task> = emptyList(),
    val templateMeta: Map<String, TimerTemplateLocalMetaEntity> = emptyMap(),
    val timerStartedAtMap: Map<String, Long> = emptyMap(),
    val generatedAtMs: Long = 0L,
)

sealed interface FireProcessingResult {
    data object NoOp : FireProcessingResult
    data class Handled(
        val occurrence: Occurrence,
        val task: Task,
        val shouldNotify: Boolean,
        val isLeadReminder: Boolean,
        val firedLeadMinutes: Int?,
        val transitionedToMissed: Boolean,
        val autoCompleted: Boolean = false,
        val suppressedByQuietHours: Boolean = false,
    ) : FireProcessingResult
}

data class SyncExportResult(
    val localSeq: Long,
    val digest: String,
    val changeset: SyncChangeset,
)

data class PeerFiredSyncEvent(
    val occurrenceId: String,
    val isLeadReminder: Boolean = false,
    val firedLeadMinutes: Int? = null,
)

data class SyncMergeOutcome(
    val appliedCount: Int,
    val cancelledOccurrenceIds: Set<String>,
    val peerFiredEvents: List<PeerFiredSyncEvent> = emptyList(),
    val currentLocalSeq: Long,
    val localDigest: String,
)

@Serializable
data class LocalBackupBundle(
    val version: Int = 1,
    val exportedAtMs: Long,
    val changeset: SyncChangeset,
)

@Singleton
class TodoRepository @Inject constructor(
    private val database: TodoDatabase,
    private val metaDao: MetaDao,
    private val taskDao: TaskDao,
    private val occurrenceDao: OccurrenceDao,
    private val actionLogDao: ActionLogDao,
    private val tagDao: TagDao,
    private val adhocTimerDao: AdhocTimerDao,
    private val timerTemplateLocalMetaDao: TimerTemplateLocalMetaDao,
    private val hlcManager: LocalHlcManager,
    private val holidayCalendarProvider: HolidayCalendarProvider,
    private val alarmScheduler: OccurrenceAlarmScheduler,
    @ApplicationScope private val appScope: CoroutineScope,
) {
    private val _localMutationFlow = MutableSharedFlow<Unit>(
        extraBufferCapacity = 16,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )

    private val _anyDataChangeFlow = MutableSharedFlow<Unit>(
        extraBufferCapacity = 16,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )

    private val _occurrenceResolvedFlow = MutableSharedFlow<String>(
        extraBufferCapacity = 32,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )

    private val _peerFiredFlow = MutableSharedFlow<PeerFiredSyncEvent>(
        extraBufferCapacity = 64,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )

    /** Emits ONLY after local user/scheduler mutations (never after remote sync merges). */
    val localMutationFlow: SharedFlow<Unit> = _localMutationFlow.asSharedFlow()

    /** Emits after BOTH local mutations AND remote sync merges. */
    val anyDataChangeFlow: SharedFlow<Unit> = _anyDataChangeFlow.asSharedFlow()

    /** Emits resolved/cancelled occurrence IDs so AlarmRingerService & FullScreenAlarmActivity close immediately (T-B2 / N-02). */
    val occurrenceResolvedFlow: SharedFlow<String> = _occurrenceResolvedFlow.asSharedFlow()

    /** P0-3: Emits occurrences freshly transitioned to FIRED (or new lead warning) by a peer device sync. */
    val peerFiredFlow: SharedFlow<PeerFiredSyncEvent> = _peerFiredFlow.asSharedFlow()

    private val lastExpandDateIso = AtomicReference<String?>(null)
    private val lastExpandAtMs = AtomicLong(0L)

    // T-F1: Shared TodaySnapshot streams keyed by (LocalDate, ZoneId) so NavBadge & TodayScreen share computation.
    private val daySnapshotCache = ConcurrentHashMap<Pair<LocalDate, String>, SharedFlow<TodaySnapshot>>()

    private fun notifyLocalMutation() {
        _localMutationFlow.tryEmit(Unit)
        _anyDataChangeFlow.tryEmit(Unit)
    }

    private fun notifyRemoteDataChanged() {
        _anyDataChangeFlow.tryEmit(Unit)
    }

    private fun emitOccurrenceResolved(occurrenceId: String) {
        _occurrenceResolvedFlow.tryEmit(occurrenceId)
    }

    // -------------------------------------------------------------------------
    // Reactive Flows (Offloaded to Dispatchers.Default per T-F1 / P-01)
    // -------------------------------------------------------------------------

    fun observeTags(): Flow<List<Tag>> =
        tagDao.observeActiveTags()
            .map { list -> list.map { it.toDomain() } }
            .flowOn(Dispatchers.Default)
            .distinctUntilChanged()

    fun observeTaskTagsMap(): Flow<Map<String, List<Tag>>> =
        combine(tagDao.observeActiveTags(), tagDao.observeActiveTaskTags()) { tags, links ->
            val tagById = tags.associate { it.id to it.toDomain() }
            links.groupBy { it.taskId }.mapValues { (_, taskLinks) ->
                taskLinks.mapNotNull { tagById[it.tagId] }
            }
        }
            .flowOn(Dispatchers.Default)
            .distinctUntilChanged()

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
            .flowOn(Dispatchers.Default)
            .distinctUntilChanged()

    fun observeWindowedOccurrencesWithTasks(
        windowStartMs: Long,
        windowEndMs: Long,
    ): Flow<List<OccurrenceWithTask>> =
        combine(
            occurrenceDao.observeRelevantInWindow(windowStartMs, windowEndMs),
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
            .flowOn(Dispatchers.Default)
            .distinctUntilChanged()

    fun observeOccurrenceWithTask(occurrenceId: String): Flow<OccurrenceWithTask?> =
        combine(
            occurrenceDao.observeById(occurrenceId),
            taskDao.observeAllActive(),
            observeTaskTagsMap(),
        ) { occEntity, taskEntities, tagsByTask ->
            if (occEntity == null || occEntity.deleted) return@combine null
            val taskEntity = taskEntities.firstOrNull { it.id == occEntity.taskId } ?: return@combine null
            val task = taskEntity.toDomain()
            if (task.deleted) return@combine null
            OccurrenceWithTask(
                occurrence = occEntity.toDomain(),
                task = task,
                tags = tagsByTask[task.id].orEmpty(),
            )
        }
            .flowOn(Dispatchers.Default)
            .distinctUntilChanged()

    fun observeDaySnapshot(
        date: LocalDate,
        zoneId: ZoneId = ZoneId.systemDefault(),
    ): Flow<TodaySnapshot> {
        val key = date to zoneId.id
        // Prune stale cache entries if more than 10 dates cached.
        if (daySnapshotCache.size > 10) {
            daySnapshotCache.keys.filter { it != key }.forEach { daySnapshotCache.remove(it) }
        }
        return daySnapshotCache.getOrPut(key) {
            val (dayStartMs, dayEndMs) = localDayBoundsMs(date, zoneId)
            val tomorrowEndMs = date.plusDays(2).atStartOfDay(zoneId).toInstant().toEpochMilli()
            val upcomingEndMs = date.plusDays(8).atStartOfDay(zoneId).toInstant().toEpochMilli()
            val windowStartMs = dayStartMs - DAY_MS
            observeWindowedOccurrencesWithTasks(windowStartMs, upcomingEndMs)
                .mapLatest { items ->
                    val isSelectedToday = date == LocalDate.now(zoneId)
                    buildDaySnapshot(
                        items = items,
                        dayStartMs = dayStartMs,
                        dayEndMs = dayEndMs,
                        tomorrowEndMs = tomorrowEndMs,
                        upcomingEndMs = upcomingEndMs,
                        nowMs = System.currentTimeMillis(),
                        zoneId = zoneId,
                        includeGlobalNeedsAttention = isSelectedToday,
                    )
                }
                .flowOn(Dispatchers.Default)
                .distinctUntilChanged()
                .shareIn(
                    scope = appScope,
                    started = SharingStarted.WhileSubscribed(5_000L),
                    replay = 1,
                )
        }
    }

    fun observeTodaySnapshot(
        dayStartMs: Long,
        dayEndMs: Long,
    ): Flow<TodaySnapshot> {
        val zone = ZoneId.systemDefault()
        val date = Instant.ofEpochMilli(dayStartMs).atZone(zone).toLocalDate()
        return observeDaySnapshot(date, zone)
    }

    /**
     * T-A1 / W-01 / P1-2: Room-backed reactive Flow for TodayTasksWidget so Glance collects inside
     * `provideContent`. Accepts an explicit [day] so widgets re-key cleanly across midnight.
     */
    fun observeTodayWidgetSnapshot(
        zoneId: ZoneId = ZoneId.systemDefault(),
        day: LocalDate = LocalDate.now(zoneId),
    ): Flow<TodayWidgetSnapshot> {
        val (dayStartMs, dayEndMs) = localDayBoundsMs(day, zoneId)
        val tomorrowEndMs = day.plusDays(2).atStartOfDay(zoneId).toInstant().toEpochMilli()
        val upcomingEndMs = day.plusDays(8).atStartOfDay(zoneId).toInstant().toEpochMilli()
        return observeWindowedOccurrencesWithTasks(dayStartMs - DAY_MS, upcomingEndMs)
            .mapLatest { items ->
                val nowMs = System.currentTimeMillis()
                val snap = buildDaySnapshot(
                    items = items,
                    dayStartMs = dayStartMs,
                    dayEndMs = dayEndMs,
                    tomorrowEndMs = tomorrowEndMs,
                    upcomingEndMs = upcomingEndMs,
                    nowMs = nowMs,
                    zoneId = zoneId,
                    includeGlobalNeedsAttention = true,
                )
                val prioritized = (snap.overdueOrMissed + snap.activeTimers + snap.todayPending).take(12)
                val counts = snap.attentionCounts
                TodayWidgetSnapshot(
                    items = prioritized,
                    needsAttention = snap.overdueOrMissed,
                    activeTimers = snap.activeTimers,
                    todayPending = snap.todayPending,
                    inboxItems = snap.inboxItems,
                    todayCompleted = snap.todayCompleted,
                    tomorrowFirstItem = snap.nextUpcoming7d ?: snap.tomorrowPreview.firstOrNull(),
                    timerStartedAtMap = snap.timerStartedAtMap,
                    activeTimerCount = counts.timerRunning,
                    overtimeTimerCount = counts.overtimeTimers,
                    overdueCount = counts.needsAttention,
                    todayPendingCount = counts.todayPending,
                    attentionCounts = counts,
                    generatedAtMs = nowMs,
                )
            }
            .flowOn(Dispatchers.Default)
            .distinctUntilChanged()
    }

    /**
     * T-A1 / W-01: Room-backed reactive Flow for TimerWidget so Glance collects inside `provideContent`.
     */
    fun observeTimerWidgetSnapshot(): Flow<TimerWidgetSnapshot> =
        combine(
            observeActiveTimers(),
            observeTimerTemplates(),
            timerTemplateLocalMetaDao.observeAll(),
        ) { activeTimers, templates, metaList ->
            val metaMap = metaList.associateBy { it.taskId }
            val timerIds = activeTimers.map { it.occurrence.id }
            val startedMap = if (timerIds.isEmpty()) {
                emptyMap()
            } else {
                withContext(Dispatchers.IO) {
                    actionLogDao.getStartTimerAtMsForOccurrences(timerIds)
                        .associate { it.occurrenceId to it.startedAtMs }
                }
            }
            TimerWidgetSnapshot(
                activeTimers = activeTimers,
                templates = templates,
                templateMeta = metaMap,
                timerStartedAtMap = startedMap,
                generatedAtMs = System.currentTimeMillis(),
            )
        }
            .flowOn(Dispatchers.Default)
            .distinctUntilChanged()

    private suspend fun buildDaySnapshot(
        items: List<OccurrenceWithTask>,
        dayStartMs: Long,
        dayEndMs: Long,
        tomorrowEndMs: Long,
        upcomingEndMs: Long,
        nowMs: Long,
        zoneId: ZoneId,
        includeGlobalNeedsAttention: Boolean,
    ): TodaySnapshot {
        val activeTimers = ArrayList<OccurrenceWithTask>()
        val needsAttention = ArrayList<OccurrenceWithTask>()
        val todayPending = ArrayList<OccurrenceWithTask>()
        val inboxItems = ArrayList<OccurrenceWithTask>()
        val tomorrowPreview = ArrayList<OccurrenceWithTask>()
        val upcoming7d = ArrayList<OccurrenceWithTask>()
        val todayCompleted = ArrayList<OccurrenceWithTask>()

        for (item in items) {
            val occ = item.occurrence
            val task = item.task

            if (task.triggerType == TriggerType.INBOX) {
                when (occ.state) {
                    OccurrenceState.DONE -> {
                        if ((occ.completedAtMs ?: 0L) in dayStartMs until dayEndMs) {
                            todayCompleted.add(item)
                        }
                    }
                    OccurrenceState.SKIPPED -> Unit
                    else -> if (includeGlobalNeedsAttention) inboxItems.add(item)
                }
                continue
            }

            val attentionClass = AttentionRules.classifyWithDayBounds(
                occurrence = occ,
                task = task,
                nowMs = nowMs,
                startOfTodayMs = dayStartMs,
                endOfTodayMs = dayEndMs,
            )

            when (attentionClass) {
                AttentionClass.DONE -> {
                    if (occ.state == OccurrenceState.DONE &&
                        (occ.completedAtMs ?: 0L) in dayStartMs until dayEndMs
                    ) {
                        todayCompleted.add(item)
                    }
                }

                AttentionClass.TIMER_RUNNING -> {
                    if (includeGlobalNeedsAttention) {
                        activeTimers.add(item)
                    }
                }

                AttentionClass.NEEDS_ATTENTION -> {
                    if (includeGlobalNeedsAttention) {
                        needsAttention.add(item)
                    }
                }

                AttentionClass.TODAY_PENDING -> {
                    todayPending.add(item)
                }

                AttentionClass.NOTIFIED -> {
                    val eff = occ.snoozeUntilMs ?: occ.scheduledAtMs
                    if (eff != null && eff in dayStartMs until dayEndMs) {
                        todayPending.add(item)
                    }
                }

                AttentionClass.UPCOMING -> {
                    val eff = occ.snoozeUntilMs ?: occ.scheduledAtMs
                    if (includeGlobalNeedsAttention && eff != null) {
                        if (eff in dayEndMs until tomorrowEndMs) {
                            tomorrowPreview.add(item)
                        }
                        if (eff in dayEndMs until upcomingEndMs) {
                            upcoming7d.add(item)
                        }
                    }
                }
            }
        }

        val sortedTimers = activeTimers.sortedBy {
            it.occurrence.snoozeUntilMs ?: it.occurrence.scheduledAtMs ?: Long.MAX_VALUE
        }
        val sortedNeedsAttention = needsAttention.sortedWith(
            compareBy<OccurrenceWithTask>(
                {
                    when {
                        it.task.ackMode == AckMode.ALARM && it.occurrence.state == OccurrenceState.FIRED -> 0
                        it.task.triggerType == TriggerType.TIMER -> 1
                        else -> 2
                    }
                },
                { it.occurrence.snoozeUntilMs ?: it.occurrence.scheduledAtMs ?: Long.MAX_VALUE },
            ),
        )
        val timerIds = (sortedTimers + sortedNeedsAttention.filter { it.task.triggerType == TriggerType.TIMER })
            .map { it.occurrence.id }
            .distinct()
        val startedMap = if (timerIds.isEmpty()) {
            emptyMap()
        } else {
            withContext(Dispatchers.IO) {
                actionLogDao.getStartTimerAtMsForOccurrences(timerIds)
                    .associate { it.occurrenceId to it.startedAtMs }
            }
        }
        val counts = AttentionRules.summarize(items, nowMs = nowMs, zone = zoneId)
        val sortedUpcoming7d = upcoming7d.sortedBy {
            it.occurrence.snoozeUntilMs ?: it.occurrence.scheduledAtMs ?: Long.MAX_VALUE
        }

        return TodaySnapshot(
            activeTimers = sortedTimers,
            overdueOrMissed = sortedNeedsAttention,
            todayPending = todayPending.sortedWith(
                compareBy<OccurrenceWithTask>(
                    { it.occurrence.snoozeUntilMs ?: it.occurrence.scheduledAtMs ?: Long.MAX_VALUE },
                ),
            ),
            inboxItems = inboxItems.sortedByDescending { it.task.createdAtMs },
            tomorrowPreview = tomorrowPreview.sortedBy {
                it.occurrence.snoozeUntilMs ?: it.occurrence.scheduledAtMs ?: Long.MAX_VALUE
            },
            nextUpcoming7d = sortedUpcoming7d.firstOrNull(),
            todayCompleted = todayCompleted.sortedByDescending { it.occurrence.completedAtMs ?: 0L },
            timerStartedAtMap = startedMap,
            attentionCounts = counts,
        )
    }

    /**
     * Counts non-terminal occurrences per date for the Today 7-day week strip dots (02 §4.1).
     */
    fun observeDateDotCounts(
        dates: List<LocalDate>,
        zoneId: ZoneId = ZoneId.systemDefault(),
    ): Flow<Map<LocalDate, Int>> {
        if (dates.isEmpty()) return kotlinx.coroutines.flow.flowOf(emptyMap())
        val firstStart = dates.min().atStartOfDay(zoneId).toInstant().toEpochMilli()
        val lastEnd = dates.max().plusDays(1).atStartOfDay(zoneId).toInstant().toEpochMilli()
        val dateSet = dates.toSet()
        return observeWindowedOccurrencesWithTasks(firstStart, lastEnd)
            .map { items ->
                val counts = HashMap<LocalDate, Int>()
                for (item in items) {
                    val occ = item.occurrence
                    if (occ.state.isTerminal) continue
                    if (item.task.triggerType == TriggerType.INBOX || item.task.triggerType == TriggerType.TIMER) continue
                    val eff = occ.snoozeUntilMs ?: occ.scheduledAtMs ?: continue
                    val d = Instant.ofEpochMilli(eff).atZone(zoneId).toLocalDate()
                    if (d in dateSet) {
                        counts[d] = (counts[d] ?: 0) + 1
                    }
                }
                counts
            }
            .flowOn(Dispatchers.Default)
            .distinctUntilChanged()
    }

    /**
     * T-D4: Upcoming 14 days occurrences starting tomorrow.
     */
    fun observeUpcomingOccurrences(
        fromDate: LocalDate = LocalDate.now().plusDays(1),
        days: Int = 14,
        zoneId: ZoneId = ZoneId.systemDefault(),
    ): Flow<List<OccurrenceWithTask>> {
        val startMs = fromDate.atStartOfDay(zoneId).toInstant().toEpochMilli()
        val endMs = fromDate.plusDays(days.toLong()).atStartOfDay(zoneId).toInstant().toEpochMilli()
        return observeWindowedOccurrencesWithTasks(startMs, endMs)
            .map { items ->
                items.filter { item ->
                    val occ = item.occurrence
                    !occ.state.isTerminal &&
                        item.task.triggerType != TriggerType.INBOX &&
                        item.task.triggerType != TriggerType.TIMER &&
                        (occ.snoozeUntilMs ?: occ.scheduledAtMs)?.let { it in startMs until endMs } == true
                }.sortedBy { it.occurrence.snoozeUntilMs ?: it.occurrence.scheduledAtMs ?: Long.MAX_VALUE }
            }
            .flowOn(Dispatchers.Default)
            .distinctUntilChanged()
    }

    /**
     * T-D4: Inbox active occurrences.
     */
    fun observeInboxOccurrences(): Flow<List<OccurrenceWithTask>> =
        observeAllOccurrencesWithTasks()
            .map { items ->
                items.filter { it.task.triggerType == TriggerType.INBOX && !it.occurrence.state.isTerminal }
                    .sortedByDescending { it.task.createdAtMs }
            }
            .flowOn(Dispatchers.Default)
            .distinctUntilChanged()

    /**
     * T-D4 & D2: Completed/skipped history over recent 30 days (plus prior-day NOTIFY+FIRED delivered history).
     */
    fun observeCompletedHistory(
        days: Int = 30,
        zoneId: ZoneId = ZoneId.systemDefault(),
    ): Flow<List<OccurrenceWithTask>> {
        val nowMs = System.currentTimeMillis()
        val startOfTodayMs = LocalDate.now(zoneId).atStartOfDay(zoneId).toInstant().toEpochMilli()
        val sinceMs = nowMs - days * DAY_MS
        return observeWindowedOccurrencesWithTasks(sinceMs, nowMs + DAY_MS)
            .map { items ->
                items.filter { item ->
                    val occ = item.occurrence
                    val isDoneOrSkipped = (occ.state == OccurrenceState.DONE || occ.state == OccurrenceState.SKIPPED) &&
                        (occ.completedAtMs ?: occ.updatedAtMs) >= sinceMs
                    val isPriorDelivered = ReminderPresentation.isPriorDayNotifyDelivered(occ, item.task, startOfTodayMs) &&
                        (occ.scheduledAtMs ?: 0L) >= sinceMs
                    isDoneOrSkipped || isPriorDelivered
                }.sortedByDescending {
                    it.occurrence.completedAtMs ?: it.occurrence.lastFiredAtMs ?: it.occurrence.scheduledAtMs ?: 0L
                }
            }
            .flowOn(Dispatchers.Default)
            .distinctUntilChanged()
    }

    /**
     * T-D4 & U-11: All tasks with details; nextOccurrence strictly picks effective >= nowMs,
     * past active/missed items are counted in overdueCount, and adhoc timer tasks are excluded.
     */
    fun observeAllTasksWithDetails(): Flow<List<TaskWithDetails>> =
        combine(
            taskDao.observeAllActive(),
            occurrenceDao.observeAllNonDeleted(),
            observeTaskTagsMap(),
            adhocTimerDao.observeAdhocTaskIds(),
        ) { taskEntities, occEntities, tagsByTask, adhocIds ->
            val adhocSet = adhocIds.toSet()
            val nowMs = System.currentTimeMillis()
            val occsByTask = occEntities.groupBy { it.taskId }
            taskEntities.mapNotNull { entity ->
                if (entity.id in adhocSet) return@mapNotNull null
                val task = entity.toDomain()
                val taskOccs = occsByTask[task.id].orEmpty().map { it.toDomain() }
                val active = taskOccs.filter { !it.state.isTerminal }

                // U-11: Next upcoming reminder strictly has effective >= nowMs
                val nextOcc = active
                    .filter { occ ->
                        val eff = occ.snoozeUntilMs ?: occ.scheduledAtMs
                        eff == null || eff >= nowMs
                    }
                    .minByOrNull { it.snoozeUntilMs ?: it.scheduledAtMs ?: Long.MAX_VALUE }

                // T-A1 / U2-03: Unified AttentionRules classification (D11: NOTIFY never counts as overdue)
                val zoneId = ZoneId.systemDefault()
                val overdueCount = taskOccs.count { occ ->
                    AttentionRules.classify(occ, task, nowMs, zoneId) == AttentionClass.NEEDS_ATTENTION
                }

                TaskWithDetails(
                    task = task,
                    tags = tagsByTask[task.id].orEmpty(),
                    nextOccurrence = nextOcc,
                    activeOccurrenceCount = active.size,
                    overdueCount = overdueCount,
                )
            }
        }
            .flowOn(Dispatchers.Default)
            .distinctUntilChanged()

    fun observeTimerTemplates(): Flow<List<Task>> =
        combine(
            taskDao.observeTimerTemplates(),
            adhocTimerDao.observeAdhocTaskIds(),
            timerTemplateLocalMetaDao.observeAll(),
        ) { templates, adhocIds, metas ->
            val adhocSet = adhocIds.toSet()
            val metaById = metas.associateBy { it.taskId }
            templates
                .filter { it.id !in adhocSet }
                .map { it.toDomain() }
                .sortedWith(
                    compareBy<Task>(
                        { metaById[it.id]?.sortOrder ?: Int.MAX_VALUE },
                        { it.createdAtMs },
                    ),
                )
        }
            .flowOn(Dispatchers.Default)
            .distinctUntilChanged()

    fun observeTimerTemplateMetaMap(): Flow<Map<String, TimerTemplateLocalMetaEntity>> =
        timerTemplateLocalMetaDao.observeAll()
            .map { list -> list.associateBy { it.taskId } }
            .flowOn(Dispatchers.Default)
            .distinctUntilChanged()

    fun observeActiveTimers(): Flow<List<OccurrenceWithTask>> =
        observeAllOccurrencesWithTasks()
            .map { list ->
                list.filter { item ->
                    item.task.triggerType == TriggerType.TIMER &&
                        (item.occurrence.state == OccurrenceState.PENDING ||
                            item.occurrence.state == OccurrenceState.FIRED ||
                            item.occurrence.state == OccurrenceState.SNOOZED ||
                            item.occurrence.state == OccurrenceState.MISSED)
                }.sortedBy { it.occurrence.snoozeUntilMs ?: it.occurrence.scheduledAtMs ?: Long.MAX_VALUE }
            }
            .flowOn(Dispatchers.Default)
            .distinctUntilChanged()

    suspend fun getTaskById(taskId: String): Task? = withContext(Dispatchers.IO) {
        taskDao.getById(taskId)?.toDomain()
    }

    suspend fun getTaskTagIds(taskId: String): Set<String> = withContext(Dispatchers.IO) {
        tagDao.getTaskTagsForTask(taskId).filter { !it.deleted }.map { it.tagId }.toSet()
    }

    suspend fun getOccurrenceWithTask(occurrenceId: String): OccurrenceWithTask? = withContext(Dispatchers.IO) {
        val occ = occurrenceDao.getById(occurrenceId)?.toDomain() ?: return@withContext null
        val task = taskDao.getById(occ.taskId)?.toDomain() ?: return@withContext null
        val tagLinks = tagDao.getTaskTagsForTask(task.id).filter { !it.deleted }
        val tags = tagLinks.mapNotNull { tagDao.getTagById(it.tagId)?.takeIf { t -> !t.deleted }?.toDomain() }
        OccurrenceWithTask(occurrence = occ, task = task, tags = tags)
    }

    suspend fun getNextActiveOccurrenceForTask(taskId: String): Occurrence? = withContext(Dispatchers.IO) {
        occurrenceDao.getActiveByTaskId(taskId)
            .map { it.toDomain() }
            .minByOrNull { it.snoozeUntilMs ?: it.scheduledAtMs ?: Long.MAX_VALUE }
    }

    suspend fun getTimerStartedAtMs(occurrenceId: String): Long? = withContext(Dispatchers.IO) {
        actionLogDao.getLatestStartTimerAtMs(occurrenceId)
    }

    suspend fun getTimerStartedAtMsMap(occurrenceIds: List<String>): Map<String, Long> = withContext(Dispatchers.IO) {
        if (occurrenceIds.isEmpty()) return@withContext emptyMap()
        actionLogDao.getStartTimerAtMsForOccurrences(occurrenceIds)
            .associate { it.occurrenceId to it.startedAtMs }
    }

    suspend fun saveTimerTemplateMeta(taskId: String, emoji: String, sortOrder: Int? = null) = withContext(Dispatchers.IO) {
        val existing = timerTemplateLocalMetaDao.getByTaskId(taskId)
        val resolvedOrder = sortOrder ?: existing?.sortOrder ?: timerTemplateLocalMetaDao.getAll().size
        timerTemplateLocalMetaDao.upsert(
            TimerTemplateLocalMetaEntity(
                taskId = taskId,
                emoji = emoji.ifBlank { "⏱" },
                sortOrder = resolvedOrder,
                lastUsedAtMs = existing?.lastUsedAtMs ?: 0L,
            ),
        )
    }

    suspend fun reorderTimerTemplates(orderedTaskIds: List<String>) = withContext(Dispatchers.IO) {
        val existingMap = timerTemplateLocalMetaDao.getAll().associateBy { it.taskId }
        val updated = orderedTaskIds.mapIndexed { idx, taskId ->
            val prev = existingMap[taskId]
            TimerTemplateLocalMetaEntity(
                taskId = taskId,
                emoji = prev?.emoji ?: "⏱",
                sortOrder = idx,
                lastUsedAtMs = prev?.lastUsedAtMs ?: 0L,
            )
        }
        timerTemplateLocalMetaDao.upsertAll(updated)
    }

    suspend fun duplicateTimerTemplate(taskId: String): Task? = withContext(Dispatchers.IO) {
        val orig = taskDao.getById(taskId)?.toDomain() ?: return@withContext null
        val origMeta = timerTemplateLocalMetaDao.getByTaskId(taskId)
        val copy = createTask(
            TaskDraft(
                title = "${orig.title}（副本）",
                notes = orig.notes,
                triggerType = TriggerType.TIMER,
                timerMinutes = orig.timerMinutes ?: 25,
                ackMode = orig.ackMode,
                nagPolicy = orig.nagPolicy,
                calendarMode = CalendarMode.OFF,
            ),
        )
        saveTimerTemplateMeta(copy.id, origMeta?.emoji ?: "⏱")
        copy
    }

    // -------------------------------------------------------------------------
    // M3 / v1.1 Snapshot Queries (Missed Summary, Glance Widgets, Calendar)
    // -------------------------------------------------------------------------

    suspend fun getAttentionCountsNow(
        nowMs: Long = System.currentTimeMillis(),
        zoneId: ZoneId = ZoneId.systemDefault(),
    ): AttentionCounts = withContext(Dispatchers.IO) {
        val activeTasksById = taskDao.getAllActiveUnarchived().associate { it.id to it.toDomain() }
        val items = occurrenceDao.getAllNonDeleted().mapNotNull { entity ->
            val task = activeTasksById[entity.taskId] ?: return@mapNotNull null
            OccurrenceWithTask(occurrence = entity.toDomain(), task = task)
        }
        AttentionRules.summarize(items, nowMs = nowMs, zone = zoneId)
    }

    /**
     * Eligible items for Daily Missed Summary Digest per `spec/recurrence.md` §5.2 & §6 (Decision D11):
     * unified via `AttentionRules.classify == NEEDS_ATTENTION`.
     */
    suspend fun getMissedSummaryItems(
        nowMs: Long = System.currentTimeMillis(),
        zoneId: ZoneId = ZoneId.systemDefault(),
    ): List<OccurrenceWithTask> = withContext(Dispatchers.IO) {
        val localDate = Instant.ofEpochMilli(nowMs).atZone(zoneId).toLocalDate()
        val (startOfTodayMs, endOfTodayMs) = localDayBoundsMs(localDate, zoneId)
        val activeTasksById = taskDao.getAllActiveUnarchived().associate { it.id to it.toDomain() }
        val nonDeletedOccs = occurrenceDao.getAllNonDeleted()

        nonDeletedOccs.mapNotNull { entity ->
            val task = activeTasksById[entity.taskId] ?: return@mapNotNull null
            val occ = entity.toDomain()
            val cls = AttentionRules.classifyWithDayBounds(occ, task, nowMs, startOfTodayMs, endOfTodayMs)
            if (cls == AttentionClass.NEEDS_ATTENTION) OccurrenceWithTask(occurrence = occ, task = task) else null
        }.sortedBy { it.occurrence.scheduledAtMs ?: it.occurrence.lastFiredAtMs ?: Long.MAX_VALUE }
    }

    suspend fun getTodayWidgetSnapshot(
        nowMs: Long = System.currentTimeMillis(),
        zoneId: ZoneId = ZoneId.systemDefault(),
    ): TodayWidgetSnapshot = withContext(Dispatchers.IO) {
        val localDate = Instant.ofEpochMilli(nowMs).atZone(zoneId).toLocalDate()
        val (dayStartMs, dayEndMs) = localDayBoundsMs(localDate, zoneId)
        val tomorrowEndMs = localDate.plusDays(2).atStartOfDay(zoneId).toInstant().toEpochMilli()
        val upcomingEndMs = localDate.plusDays(8).atStartOfDay(zoneId).toInstant().toEpochMilli()
        val activeTasksById = taskDao.getAllActiveUnarchived().associate { it.id to it.toDomain() }
        val items = occurrenceDao.getAllNonDeleted().mapNotNull { entity ->
            val task = activeTasksById[entity.taskId] ?: return@mapNotNull null
            OccurrenceWithTask(occurrence = entity.toDomain(), task = task)
        }
        val snap = buildDaySnapshot(
            items = items,
            dayStartMs = dayStartMs,
            dayEndMs = dayEndMs,
            tomorrowEndMs = tomorrowEndMs,
            upcomingEndMs = upcomingEndMs,
            nowMs = nowMs,
            zoneId = zoneId,
            includeGlobalNeedsAttention = true,
        )
        val prioritized = (snap.overdueOrMissed + snap.activeTimers + snap.todayPending).take(12)
        val counts = snap.attentionCounts
        TodayWidgetSnapshot(
            items = prioritized,
            needsAttention = snap.overdueOrMissed,
            activeTimers = snap.activeTimers,
            todayPending = snap.todayPending,
            inboxItems = snap.inboxItems,
            todayCompleted = snap.todayCompleted,
            tomorrowFirstItem = snap.nextUpcoming7d ?: snap.tomorrowPreview.firstOrNull(),
            timerStartedAtMap = snap.timerStartedAtMap,
            activeTimerCount = counts.timerRunning,
            overtimeTimerCount = counts.overtimeTimers,
            overdueCount = counts.needsAttention,
            todayPendingCount = counts.todayPending,
            attentionCounts = counts,
            generatedAtMs = nowMs,
        )
    }

    suspend fun getTimerTemplatesSnapshot(): List<Task> = withContext(Dispatchers.IO) {
        val adhocSet = adhocTimerDao.getAdhocTaskIds().toSet()
        val metaById = timerTemplateLocalMetaDao.getAll().associateBy { it.taskId }
        taskDao.getTimerTemplates()
            .filter { it.id !in adhocSet }
            .map { it.toDomain() }
            .sortedWith(
                compareBy<Task>(
                    { metaById[it.id]?.sortOrder ?: Int.MAX_VALUE },
                    { it.createdAtMs },
                ),
            )
    }

    suspend fun getTimerTemplatesByRecency(): List<Task> = withContext(Dispatchers.IO) {
        val templates = getTimerTemplatesSnapshot()
        val metaById = timerTemplateLocalMetaDao.getAll().associateBy { it.taskId }
        templates.sortedWith(
            compareByDescending<Task> { metaById[it.id]?.lastUsedAtMs ?: 0L }
                .thenBy { metaById[it.id]?.sortOrder ?: Int.MAX_VALUE }
                .thenBy { it.createdAtMs },
        )
    }

    suspend fun getActiveTimersSnapshot(): List<OccurrenceWithTask> = withContext(Dispatchers.IO) {
        val activeTasksById = taskDao.getAllActiveUnarchived().associate { it.id to it.toDomain() }
        occurrenceDao.getAllNonDeleted().mapNotNull { entity ->
            val task = activeTasksById[entity.taskId] ?: return@mapNotNull null
            if (task.triggerType != TriggerType.TIMER) return@mapNotNull null
            val occ = entity.toDomain()
            if (occ.state == OccurrenceState.DONE || occ.state == OccurrenceState.SKIPPED) return@mapNotNull null
            OccurrenceWithTask(occurrence = occ, task = task)
        }.sortedBy { it.occurrence.snoozeUntilMs ?: it.occurrence.scheduledAtMs ?: Long.MAX_VALUE }
    }

    /**
     * Computes the earliest next timestamp when a widget needs a boundary refresh:
     * min(next due item, next timer due, next local midnight). (01 §8.5 / W-03)
     */
    suspend fun computeNextWidgetBoundaryMs(
        nowMs: Long = System.currentTimeMillis(),
        zoneId: ZoneId = ZoneId.systemDefault(),
    ): Long = withContext(Dispatchers.IO) {
        val today = Instant.ofEpochMilli(nowMs).atZone(zoneId).toLocalDate()
        val nextMidnightMs = today.plusDays(1).atStartOfDay(zoneId).toInstant().toEpochMilli() + 1_000L
        val activeTasksById = taskDao.getAllActiveUnarchived().associate { it.id to it.toDomain() }
        var earliest = nextMidnightMs
        for (entity in occurrenceDao.getAllNonDeleted()) {
            val task = activeTasksById[entity.taskId] ?: continue
            val occ = entity.toDomain()
            if (occ.state.isTerminal) continue
            val eff = occ.snoozeUntilMs ?: occ.scheduledAtMs ?: continue
            if (eff > nowMs && eff < earliest) {
                earliest = eff + 1_000L // 1s after due so PAST_DUE_TODAY / TIMER_OVERTIME flips immediately
            }
        }
        earliest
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

    /**
     * P-03 / T-F1: Throttled expansion for UI resume: runs only when local date changes or >= 6h elapsed.
     */
    suspend fun expandRecurringWindowThrottled(
        nowMs: Long = System.currentTimeMillis(),
        zoneId: ZoneId = ZoneId.systemDefault(),
    ): Int {
        val todayIso = Instant.ofEpochMilli(nowMs).atZone(zoneId).toLocalDate().toString()
        val prevDate = lastExpandDateIso.get()
        val prevAt = lastExpandAtMs.get()
        if (prevDate == todayIso && nowMs - prevAt < EXPAND_THROTTLE_MS) {
            return 0
        }
        val inserted = expandRecurringWindow(nowMs = nowMs)
        lastExpandDateIso.set(todayIso)
        lastExpandAtMs.set(nowMs)
        return inserted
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
                    minScheduledMs = null, // startup/daily catch-up keeps past window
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
    // Task CRUD, Subtasks & Reconciliation (Fixes E-01, E-02, R-03)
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
                // E-01: Never synthesize past recurring occurrences on task creation!
                expandTaskOccurrencesInTx(
                    task = task,
                    windowStartMs = nowMs,
                    windowEndMs = nowMs + DEFAULT_FUTURE_DAYS * DAY_MS,
                    nowMs = nowMs,
                    holidays = holidays,
                    minScheduledMs = nowMs,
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
            val (hlc, deviceId) = stampHlcInTx(nowMs)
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

            // R-03: Reconcile ALL active occurrences (pending, fired, snoozed), not just pending!
            if (updated.archived) {
                val active = occurrenceDao.getActiveByTaskId(taskId)
                for (occ in active) {
                    cancelledOccurrenceIds.add(occ.id)
                }
            } else if (scheduleChanged) {
                val active = occurrenceDao.getActiveByTaskId(taskId)
                val keepIds = when (updated.triggerType) {
                    TriggerType.ONCE, TriggerType.DEADLINE -> {
                        val due = updated.dueAtMs
                        if (due != null) setOf(RecurrenceEngine.makeOccurrenceId(taskId, updated.triggerType, due)) else emptySet()
                    }
                    TriggerType.INBOX -> setOf(RecurrenceEngine.makeOccurrenceId(taskId, TriggerType.INBOX, null))
                    TriggerType.TIMER -> {
                        if (existing.triggerType == TriggerType.TIMER) {
                            active.map { it.id }.toSet()
                        } else {
                            emptySet()
                        }
                    }
                    TriggerType.INTERVAL -> {
                        val targetDue = resolveFutureIntervalDueMs(updated, nowMs)
                        if (existing.dueAtMs != updated.dueAtMs || existing.timeOfDayMinutes != updated.timeOfDayMinutes) {
                            setOf(RecurrenceEngine.makeOccurrenceId(taskId, TriggerType.INTERVAL, targetDue))
                        } else {
                            active.map { it.id }.toSet()
                        }
                    }
                    TriggerType.RRULE, TriggerType.LUNAR, TriggerType.WORKDAY -> {
                        // E-01: Keep/expand strictly from nowMs forward on edit!
                        val wEnd = nowMs + DEFAULT_FUTURE_DAYS * DAY_MS
                        RecurrenceEngine.expand(updated, nowMs, wEnd, holidays)
                            .map { RecurrenceEngine.makeOccurrenceId(taskId, updated.triggerType, it) }
                            .toSet()
                    }
                }

                // Reconcile obsolete active occurrences:
                // - pending -> soft-delete
                // - fired / snoozed -> mark skipped (payload reason:rescheduled) so nagging stops cleanly (R-03)
                for (occ in active) {
                    if (occ.id !in keepIds) {
                        val (oHlc, _) = stampHlcInTx(nowMs)
                        val oSeq = nextSeqInTx()
                        if (occ.state == OccurrenceState.PENDING.wireName) {
                            occurrenceDao.upsert(
                                occ.copy(
                                    nextFireAtMs = null,
                                    updatedAtMs = nowMs,
                                    hlc = oHlc,
                                    deleted = true,
                                    localSeq = oSeq,
                                ),
                            )
                        } else {
                            occurrenceDao.upsert(
                                occ.copy(
                                    state = OccurrenceState.SKIPPED.wireName,
                                    snoozeUntilMs = null,
                                    nextFireAtMs = null,
                                    completedAtMs = nowMs,
                                    updatedAtMs = nowMs,
                                    hlc = oHlc,
                                    localSeq = oSeq,
                                ),
                            )
                            appendActionLogInTx(
                                occurrenceId = occ.id,
                                taskId = taskId,
                                action = ActionLogType.SKIP,
                                deviceId = deviceId,
                                atMs = nowMs,
                                payloadJson = """{"reason":"rescheduled"}""",
                            )
                        }
                        cancelledOccurrenceIds.add(occ.id)
                    } else if (updated.triggerType == TriggerType.DEADLINE && occ.scheduledAtMs != null && occ.state == OccurrenceState.PENDING.wireName) {
                        val newNextFire = RecurrenceEngine.computeInitialDeadlineNextFireAt(
                            dueAtMs = occ.scheduledAtMs,
                            leadRemindersMinutes = updated.leadReminders,
                            firedLeadMinutes = TodoJson.decodeIntList(occ.firedLeadIndicesJson).toSet(),
                            nowMs = nowMs,
                        )
                        if (newNextFire != occ.nextFireAtMs) {
                            val (oHlc, _) = stampHlcInTx(nowMs)
                            val oSeq = nextSeqInTx()
                            occurrenceDao.upsert(
                                occ.copy(
                                    nextFireAtMs = newNextFire,
                                    updatedAtMs = nowMs,
                                    hlc = oHlc,
                                    localSeq = oSeq,
                                ),
                            )
                        }
                    }
                }

                // Insert newly scheduled occurrences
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
                            if (existingOcc == null || existingOcc.deleted) {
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
                        if (existingOcc == null || existingOcc.deleted) {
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
                        val activeNow = occurrenceDao.getActiveByTaskId(taskId)
                        if (activeNow.isEmpty()) {
                            // E-02 safeguard: ensure INTERVAL next occurrence is never in the past!
                            val nextMs = resolveFutureIntervalDueMs(updated, nowMs)
                            val occId = RecurrenceEngine.makeOccurrenceId(taskId, TriggerType.INTERVAL, nextMs)
                            val existingOcc = occurrenceDao.getById(occId)
                            if (existingOcc == null || existingOcc.deleted) {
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
                        // E-01: Never generate past occurrences when editing recurring schedules!
                        // S-03: Resurrect tombstoned future occurrences matching the updated rule.
                        expandTaskOccurrencesInTx(
                            task = updated,
                            windowStartMs = nowMs,
                            windowEndMs = nowMs + DEFAULT_FUTURE_DAYS * DAY_MS,
                            nowMs = nowMs,
                            holidays = holidays,
                            minScheduledMs = nowMs,
                            resurrectTombstones = true,
                        )
                    }
                    TriggerType.TIMER -> Unit
                }
            }

            updated
        }

        for (occId in cancelledOccurrenceIds) {
            alarmScheduler.cancelAlarmsForOccurrence(occId)
            emitOccurrenceResolved(occId)
        }
        alarmScheduler.syncAllAlarms(nowMs)
        if (updatedTask != null) {
            notifyLocalMutation()
        }
        updatedTask
    }

    private fun resolveFutureIntervalDueMs(task: Task, nowMs: Long): Long {
        val intervalDays = (task.intervalDays ?: 1).coerceAtLeast(1)
        val raw = task.dueAtMs ?: RecurrenceEngine.computeNextIntervalMs(
            intervalDays = intervalDays,
            timeOfDayMinutes = task.timeOfDayMinutes,
            timezone = task.timezone,
            completedAtMs = nowMs,
        )
        if (raw >= nowMs) return raw
        val zone = RecurrenceEngine.safeZoneId(task.timezone)
        var candidate = Instant.ofEpochMilli(raw).atZone(zone)
        val nowZdt = Instant.ofEpochMilli(nowMs).atZone(zone)
        var guard = 0
        while (candidate.toInstant().toEpochMilli() < nowMs && guard < 2000) {
            candidate = candidate.plusDays(intervalDays.toLong())
            guard += 1
        }
        return if (candidate.toInstant().toEpochMilli() >= nowMs) {
            candidate.toInstant().toEpochMilli()
        } else {
            RecurrenceEngine.computeNextIntervalMs(
                intervalDays = intervalDays,
                timeOfDayMinutes = task.timeOfDayMinutes ?: (nowZdt.hour * 60 + nowZdt.minute),
                timezone = task.timezone,
                completedAtMs = nowMs,
            )
        }
    }

    suspend fun softDeleteTask(
        taskId: String,
        nowMs: Long = System.currentTimeMillis(),
    ) {
        softDeleteTaskWithUndo(taskId, nowMs)
    }

    suspend fun softDeleteTaskWithUndo(
        taskId: String,
        nowMs: Long = System.currentTimeMillis(),
    ): UndoToken? = withContext(Dispatchers.IO) {
        hlcManager.ensureInitialized()
        val cancelledIds = ArrayList<String>()
        val deletedOccIds = ArrayList<String>()
        val deletedTagIds = ArrayList<String>()
        var mutated = false

        database.withTransaction {
            val existing = taskDao.getById(taskId) ?: return@withTransaction
            if (existing.deleted) return@withTransaction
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
                    deletedOccIds.add(occ.id)
                }
                cancelledIds.add(occ.id)
            }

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
                    deletedTagIds.add(link.tagId)
                }
            }
        }

        for (occId in cancelledIds) {
            alarmScheduler.cancelAlarmsForOccurrence(occId)
            emitOccurrenceResolved(occId)
        }
        if (mutated) {
            notifyLocalMutation()
            UndoToken.TaskDeleteUndo(
                taskId = taskId,
                previousOccurrenceIds = deletedOccIds,
                previousTagIds = deletedTagIds,
            )
        } else {
            null
        }
    }

    suspend fun setTaskArchived(
        taskId: String,
        archived: Boolean,
        nowMs: Long = System.currentTimeMillis(),
    ) {
        setTaskArchivedWithUndo(taskId, archived, nowMs)
    }

    suspend fun setTaskArchivedWithUndo(
        taskId: String,
        archived: Boolean,
        nowMs: Long = System.currentTimeMillis(),
    ): UndoToken? = withContext(Dispatchers.IO) {
        hlcManager.ensureInitialized()
        val cancelledIds = ArrayList<String>()
        var previousArchived: Boolean? = null

        database.withTransaction {
            val existing = taskDao.getById(taskId) ?: return@withTransaction
            if (existing.archived == archived) return@withTransaction
            previousArchived = existing.archived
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
            if (archived) {
                for (occ in occurrenceDao.getActiveByTaskId(taskId)) {
                    cancelledIds.add(occ.id)
                }
            }
        }

        for (occId in cancelledIds) {
            alarmScheduler.cancelAlarmsForOccurrence(occId)
            emitOccurrenceResolved(occId)
        }
        val prevArchived = previousArchived
        if (prevArchived != null) {
            if (!archived) {
                expandRecurringWindow(nowMs)
                alarmScheduler.syncAllAlarms(nowMs)
            }
            notifyLocalMutation()
            UndoToken.TaskArchiveUndo(taskId = taskId, previousArchived = prevArchived)
        } else {
            null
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
    // Timers (including Adhoc Temporary Timers per Decision D6 / T-D3)
    // -------------------------------------------------------------------------

    suspend fun startTimer(
        taskId: String,
        nowMs: Long = System.currentTimeMillis(),
        allowDuplicate: Boolean = true,
    ): Occurrence? = withContext(Dispatchers.IO) {
        hlcManager.ensureInitialized()
        var createdPair: Pair<Occurrence, Task>? = null

        database.withTransaction {
            val taskEntity = taskDao.getById(taskId) ?: return@withTransaction
            val task = taskEntity.toDomain()
            if (task.deleted || task.triggerType != TriggerType.TIMER) return@withTransaction

            // T-02: Prevent accidental duplicate starts unless explicitly requested ("再开一个").
            if (!allowDuplicate) {
                val existingActive = occurrenceDao.getActiveByTaskId(taskId)
                if (existingActive.isNotEmpty()) {
                    return@withTransaction
                }
            }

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

            // Update local lastUsedAtMs for recency sorting in widgets/tiles.
            if (!adhocTimerDao.isAdhoc(task.id)) {
                val prevMeta = timerTemplateLocalMetaDao.getByTaskId(task.id)
                timerTemplateLocalMetaDao.upsert(
                    TimerTemplateLocalMetaEntity(
                        taskId = task.id,
                        emoji = prevMeta?.emoji ?: "⏱",
                        sortOrder = prevMeta?.sortOrder ?: timerTemplateLocalMetaDao.getAll().size,
                        lastUsedAtMs = nowMs,
                    ),
                )
            }

            createdPair = occurrence to task
        }

        createdPair?.let { (occ, task) ->
            alarmScheduler.scheduleOccurrenceAlarms(occ, task)
            notifyLocalMutation()
            occ
        }
    }

    /**
     * Decision D6 / T-D3 / Q-03 / T-01:
     * Starts a temporary countdown timer tracked in local-only `adhoc_timer_tasks`.
     * Excluded from template lists, and auto-soft-deleted when the countdown finishes.
     */
    suspend fun startAdhocTimer(
        title: String,
        minutes: Int,
        ackMode: AckMode,
        nagPolicy: NagPolicy = NagPolicy.DEFAULT,
        nowMs: Long = System.currentTimeMillis(),
    ): Occurrence? = withContext(Dispatchers.IO) {
        val safeMinutes = minutes.coerceIn(1, 1440)
        val cleanTitle = title.trim().ifBlank { "${safeMinutes} 分钟倒计时" }
        val task = createTask(
            draft = TaskDraft(
                title = cleanTitle,
                notes = "",
                triggerType = TriggerType.TIMER,
                timerMinutes = safeMinutes,
                ackMode = ackMode,
                nagPolicy = nagPolicy,
                calendarMode = CalendarMode.OFF,
            ),
            nowMs = nowMs,
        )
        adhocTimerDao.upsert(AdhocTimerTaskEntity(taskId = task.id, createdAtMs = nowMs))
        startTimer(task.id, nowMs = nowMs, allowDuplicate = true)
    }

    // -------------------------------------------------------------------------
    // Occurrence State Actions with Snapshot Undo & Terminal Guard (T-A2 / T-A3)
    // -------------------------------------------------------------------------

    suspend fun markDone(
        occurrenceId: String,
        nowMs: Long = System.currentTimeMillis(),
    ): Occurrence? = markDoneWithUndo(occurrenceId, nowMs)?.first

    suspend fun markDoneWithUndo(
        occurrenceId: String,
        nowMs: Long = System.currentTimeMillis(),
    ): Pair<Occurrence, UndoToken>? = withContext(Dispatchers.IO) {
        hlcManager.ensureInitialized()
        var nextIntervalToSchedule: Pair<Occurrence, Task>? = null
        var wasAlreadyTerminal = false

        val result: Pair<Occurrence, UndoToken>? = database.withTransaction {
            val occEntity = occurrenceDao.getById(occurrenceId) ?: return@withTransaction null
            val taskEntity = taskDao.getById(occEntity.taskId) ?: return@withTransaction null
            val occ = occEntity.toDomain()
            val task = taskEntity.toDomain()

            // R-02: Terminal guard — DONE/SKIPPED cannot be re-completed.
            if (occ.state == OccurrenceState.DONE || occ.state == OccurrenceState.SKIPPED) {
                wasAlreadyTerminal = true
                return@withTransaction null
            }

            val transition = ReminderStateMachine.onDone(occ, task, nowMs)
            if (transition.actionLogType == null) return@withTransaction null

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

            var createdIntervalId: String? = null
            if (task.triggerType == TriggerType.INTERVAL && !task.deleted && !task.archived) {
                val createdNext = createNextIntervalOccurrenceInTx(task, nowMs)
                if (createdNext != null) {
                    nextIntervalToSchedule = createdNext to task
                    createdIntervalId = createdNext.id
                }
            }

            // D6: Auto-soft-delete adhoc timer task upon completion.
            val autoDeletedTaskId = maybeSoftDeleteAdhocTaskInTx(task.id, nowMs)

            saved to UndoToken.OccurrenceUndo(
                previous = occ,
                fromAction = "done",
                createdIntervalOccurrenceId = createdIntervalId,
                autoDeletedAdhocTaskId = autoDeletedTaskId,
            )
        }

        if (wasAlreadyTerminal || result != null) {
            alarmScheduler.cancelAlarmsForOccurrence(occurrenceId)
            emitOccurrenceResolved(occurrenceId)
        }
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
    ): Occurrence? = markSkippedWithUndo(occurrenceId, nowMs)?.first

    suspend fun markSkippedWithUndo(
        occurrenceId: String,
        nowMs: Long = System.currentTimeMillis(),
    ): Pair<Occurrence, UndoToken>? = withContext(Dispatchers.IO) {
        hlcManager.ensureInitialized()
        var nextIntervalToSchedule: Pair<Occurrence, Task>? = null
        var wasAlreadyTerminal = false

        val result: Pair<Occurrence, UndoToken>? = database.withTransaction {
            val occEntity = occurrenceDao.getById(occurrenceId) ?: return@withTransaction null
            val taskEntity = taskDao.getById(occEntity.taskId) ?: return@withTransaction null
            val occ = occEntity.toDomain()
            val task = taskEntity.toDomain()

            // R-02: Terminal guard.
            if (occ.state == OccurrenceState.DONE || occ.state == OccurrenceState.SKIPPED) {
                wasAlreadyTerminal = true
                return@withTransaction null
            }

            val transition = ReminderStateMachine.onSkip(occ, task, nowMs)
            if (transition.actionLogType == null) return@withTransaction null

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

            var createdIntervalId: String? = null
            if (task.triggerType == TriggerType.INTERVAL && !task.deleted && !task.archived) {
                val createdNext = createNextIntervalOccurrenceInTx(task, nowMs)
                if (createdNext != null) {
                    nextIntervalToSchedule = createdNext to task
                    createdIntervalId = createdNext.id
                }
            }

            val autoDeletedTaskId = maybeSoftDeleteAdhocTaskInTx(task.id, nowMs)

            saved to UndoToken.OccurrenceUndo(
                previous = occ,
                fromAction = "skip",
                createdIntervalOccurrenceId = createdIntervalId,
                autoDeletedAdhocTaskId = autoDeletedTaskId,
            )
        }

        if (wasAlreadyTerminal || result != null) {
            alarmScheduler.cancelAlarmsForOccurrence(occurrenceId)
            emitOccurrenceResolved(occurrenceId)
        }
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
    ): Occurrence? = snoozeWithUndo(occurrenceId, snoozeUntilMs, nowMs, snoozeMinutes)?.first

    suspend fun snoozeWithUndo(
        occurrenceId: String,
        snoozeUntilMs: Long,
        nowMs: Long = System.currentTimeMillis(),
        snoozeMinutes: Int? = null,
    ): Pair<Occurrence, UndoToken>? = snoozeWithTarget(
        occurrenceId = occurrenceId,
        nowMs = nowMs,
        snoozeMinutes = snoozeMinutes,
    ) { snoozeUntilMs }

    suspend fun extendMinutes(
        occurrenceId: String,
        minutes: Int,
        nowMs: Long = System.currentTimeMillis(),
    ): Occurrence? = extendMinutesWithUndo(occurrenceId, minutes, nowMs)?.first

    suspend fun extendMinutesWithUndo(
        occurrenceId: String,
        minutes: Int,
        nowMs: Long = System.currentTimeMillis(),
    ): Pair<Occurrence, UndoToken>? {
        val safeMinutes = minutes.coerceAtLeast(1)
        val addMs = safeMinutes * 60_000L
        return snoozeWithTarget(
            occurrenceId = occurrenceId,
            nowMs = nowMs,
            snoozeMinutes = safeMinutes,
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
    ): Pair<Occurrence, UndoToken>? = withContext(Dispatchers.IO) {
        hlcManager.ensureInitialized()
        var rescheduledPair: Pair<Occurrence, Task>? = null
        var wasAlreadyTerminal = false

        val result: Pair<Occurrence, UndoToken>? = database.withTransaction {
            val occEntity = occurrenceDao.getById(occurrenceId) ?: return@withTransaction null
            val taskEntity = taskDao.getById(occEntity.taskId) ?: return@withTransaction null
            val occ = occEntity.toDomain()
            val task = taskEntity.toDomain()

            // R-02: Terminal guard.
            if (occ.state == OccurrenceState.DONE || occ.state == OccurrenceState.SKIPPED) {
                wasAlreadyTerminal = true
                return@withTransaction null
            }

            val targetMs = computeTargetMs(occ)
            // R-01: Pass task so pre-due deadline snooze preserves PENDING + leads.
            val transition = ReminderStateMachine.onSnooze(occ, task, targetMs, nowMs)
            if (transition.actionLogType == null) return@withTransaction null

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
            saved to UndoToken.OccurrenceUndo(
                previous = occ,
                fromAction = "snooze",
            )
        }

        if (wasAlreadyTerminal || result != null) {
            alarmScheduler.cancelAlarmsForOccurrence(occurrenceId)
            emitOccurrenceResolved(occurrenceId)
        }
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
    ): Occurrence? = snoozeMinutesWithUndo(occurrenceId, minutes, nowMs)?.first

    suspend fun snoozeMinutesWithUndo(
        occurrenceId: String,
        minutes: Int,
        nowMs: Long = System.currentTimeMillis(),
    ): Pair<Occurrence, UndoToken>? = snoozeWithUndo(
        occurrenceId = occurrenceId,
        snoozeUntilMs = nowMs + minutes.coerceAtLeast(1) * 60_000L,
        nowMs = nowMs,
        snoozeMinutes = minutes,
    )

    suspend fun snoozeTonight(
        occurrenceId: String,
        nowMs: Long = System.currentTimeMillis(),
        timezone: String = ZoneId.systemDefault().id,
    ): Occurrence? = snoozeTonightWithUndo(occurrenceId, nowMs, timezone)?.first

    suspend fun snoozeTonightWithUndo(
        occurrenceId: String,
        nowMs: Long = System.currentTimeMillis(),
        timezone: String = ZoneId.systemDefault().id,
    ): Pair<Occurrence, UndoToken>? = snoozeWithUndo(
        occurrenceId = occurrenceId,
        snoozeUntilMs = ReminderStateMachine.computeSnoozeTonightMs(nowMs, timezone),
        nowMs = nowMs,
        snoozeMinutes = null,
    )

    /**
     * Schedules an Inbox item to a concrete date/time (converts INBOX task to ONCE) or reschedules
     * an upcoming occurrence via snooze/reschedule.
     */
    suspend fun scheduleInboxTask(
        taskId: String,
        dueAtMs: Long,
        nowMs: Long = System.currentTimeMillis(),
    ): Task? = scheduleInboxTaskWithUndo(taskId, dueAtMs, nowMs)?.first

    /**
     * T-D6 / U2-14: Schedules an inbox task to a concrete due time and returns an [UndoToken.InboxScheduleUndo].
     */
    suspend fun scheduleInboxTaskWithUndo(
        taskId: String,
        dueAtMs: Long,
        nowMs: Long = System.currentTimeMillis(),
    ): Pair<Task, UndoToken.InboxScheduleUndo>? = withContext(Dispatchers.IO) {
        val existing = taskDao.getById(taskId)?.toDomain() ?: return@withContext null
        val prevOccs = occurrenceDao.getAllByTaskId(taskId).filter { !it.deleted }.map { it.toDomain() }
        val tagIds = getTaskTagIds(taskId)
        val updated = updateTask(
            taskId = taskId,
            draft = TaskDraft(
                title = existing.title,
                notes = existing.notes,
                triggerType = TriggerType.ONCE,
                dueAtMs = dueAtMs,
                timezone = existing.timezone,
                ackMode = existing.ackMode,
                nagPolicy = existing.nagPolicy,
                calendarMode = existing.calendarMode,
                subtasks = existing.subtasks,
                tagIds = tagIds,
                archived = existing.archived,
            ),
            nowMs = nowMs,
        ) ?: return@withContext null
        updated to UndoToken.InboxScheduleUndo(
            taskId = taskId,
            previousTask = existing,
            previousOccurrences = prevOccs,
        )
    }

    /**
     * T-D6 / U2-14: Reopens a terminal occurrence and returns an [UndoToken.OccurrenceUndo].
     */
    suspend fun reopenWithUndo(
        occurrenceId: String,
        nowMs: Long = System.currentTimeMillis(),
    ): Pair<Occurrence, UndoToken.OccurrenceUndo>? = withContext(Dispatchers.IO) {
        val prev = occurrenceDao.getById(occurrenceId)?.toDomain() ?: return@withContext null
        val updated = reopen(occurrenceId, nowMs) ?: return@withContext null
        updated to UndoToken.OccurrenceUndo(previous = prev, fromAction = "reopen")
    }

    /**
     * T-D6 / U2-14: Soft-deletes a tag and its links and returns an [UndoToken.TagDeleteUndo].
     */
    suspend fun deleteTagWithUndo(
        tagId: String,
        nowMs: Long = System.currentTimeMillis(),
    ): UndoToken.TagDeleteUndo? = withContext(Dispatchers.IO) {
        val existing = tagDao.getTagById(tagId)?.toDomain() ?: return@withContext null
        val linkedTaskIds = tagDao.getTaskTagsForTag(tagId).filter { !it.deleted }.map { it.taskId }
        deleteTag(tagId, nowMs)
        UndoToken.TagDeleteUndo(tag = existing, linkedTaskIds = linkedTaskIds)
    }

    /**
     * T-D1 / U2-12: Atomically completes the earliest non-terminal occurrence (including overdue/missed!)
     * for each selected task inside a single Room transaction and returns a single [UndoToken.BatchUndo].
     */
    suspend fun batchCompleteTasksWithUndo(
        taskIds: Set<String>,
        nowMs: Long = System.currentTimeMillis(),
    ): UndoToken.BatchUndo? = withContext(Dispatchers.IO) {
        if (taskIds.isEmpty()) return@withContext null
        val tokens = ArrayList<UndoToken>()
        database.withTransaction {
            for (taskId in taskIds) {
                val nonTerminal = occurrenceDao.getAllByTaskId(taskId)
                    .filter { !it.deleted }
                    .map { it.toDomain() }
                    .filter { !it.state.isTerminal }
                    .sortedWith(
                        compareBy<Occurrence> { it.snoozeUntilMs ?: it.scheduledAtMs ?: Long.MAX_VALUE }
                            .thenBy { it.updatedAtMs },
                    )
                val targetOcc = nonTerminal.firstOrNull() ?: continue
                val res = markDoneWithUndo(targetOcc.id, nowMs)
                if (res != null) {
                    tokens.add(res.second)
                }
            }
        }
        if (tokens.isEmpty()) null else UndoToken.BatchUndo(tokens)
    }

    /**
     * T-D1 / U2-12: Atomically archives/unarchives selected tasks inside a single Room transaction.
     */
    suspend fun batchArchiveTasksWithUndo(
        taskIds: Set<String>,
        archived: Boolean,
        nowMs: Long = System.currentTimeMillis(),
    ): UndoToken.BatchUndo? = withContext(Dispatchers.IO) {
        if (taskIds.isEmpty()) return@withContext null
        val tokens = ArrayList<UndoToken>()
        database.withTransaction {
            for (taskId in taskIds) {
                setTaskArchivedWithUndo(taskId, archived, nowMs)?.let { tokens.add(it) }
            }
        }
        if (tokens.isEmpty()) null else UndoToken.BatchUndo(tokens)
    }

    /**
     * T-D1 / U2-12: Atomically soft-deletes selected tasks inside a single Room transaction.
     */
    suspend fun batchDeleteTasksWithUndo(
        taskIds: Set<String>,
        nowMs: Long = System.currentTimeMillis(),
    ): UndoToken.BatchUndo? = withContext(Dispatchers.IO) {
        if (taskIds.isEmpty()) return@withContext null
        val tokens = ArrayList<UndoToken>()
        database.withTransaction {
            for (taskId in taskIds) {
                softDeleteTaskWithUndo(taskId, nowMs)?.let { tokens.add(it) }
            }
        }
        if (tokens.isEmpty()) null else UndoToken.BatchUndo(tokens)
    }

    /**
     * T-A2 / U-01 / U-02 / T-03 / U-18:
     * Atomically restores a previous state captured by [UndoToken], removes side-effect rows,
     * stamps fresh HLC + localSeq, logs `reopen`, and re-arms OS alarms.
     */
    suspend fun restore(
        token: UndoToken,
        nowMs: Long = System.currentTimeMillis(),
    ): Boolean = withContext(Dispatchers.IO) {
        hlcManager.ensureInitialized()
        when (token) {
            is UndoToken.BatchUndo -> {
                var allOk = true
                database.withTransaction {
                    for (sub in token.tokens.asReversed()) {
                        if (!restore(sub, nowMs)) allOk = false
                    }
                }
                allOk
            }

            is UndoToken.TaskCreateUndo -> {
                softDeleteTask(token.taskId, nowMs)
                true
            }

            is UndoToken.TaskArchiveUndo -> {
                setTaskArchived(token.taskId, token.previousArchived, nowMs)
                true
            }

            is UndoToken.InboxScheduleUndo -> {
                val prevTask = token.previousTask
                val currentOccs = occurrenceDao.getAllByTaskId(token.taskId)
                database.withTransaction {
                    val (tHlc, _) = stampHlcInTx(nowMs)
                    val tSeq = nextSeqInTx()
                    taskDao.upsert(
                        TaskEntity.fromDomain(
                            task = prevTask.copy(updatedAtMs = nowMs, hlc = tHlc, localSeq = tSeq),
                        ),
                    )
                    val prevIds = token.previousOccurrences.map { it.id }.toSet()
                    for (cur in currentOccs) {
                        if (cur.id !in prevIds && !cur.deleted) {
                            val (oHlc, _) = stampHlcInTx(nowMs)
                            val oSeq = nextSeqInTx()
                            occurrenceDao.upsert(
                                cur.copy(deleted = true, nextFireAtMs = null, updatedAtMs = nowMs, hlc = oHlc, localSeq = oSeq),
                            )
                        }
                    }
                    for (prevOcc in token.previousOccurrences) {
                        val (oHlc, _) = stampHlcInTx(nowMs)
                        val oSeq = nextSeqInTx()
                        occurrenceDao.upsert(
                            OccurrenceEntity.fromDomain(
                                occurrence = prevOcc.copy(deleted = false, updatedAtMs = nowMs, hlc = oHlc, localSeq = oSeq),
                            ),
                        )
                    }
                }
                for (cur in currentOccs) {
                    alarmScheduler.cancelAlarmsForOccurrence(cur.id)
                }
                alarmScheduler.syncAllAlarms(nowMs)
                notifyLocalMutation()
                true
            }

            is UndoToken.TagDeleteUndo -> {
                database.withTransaction {
                    val existing = tagDao.getTagById(token.tag.id)
                    val (hlc, _) = stampHlcInTx(nowMs)
                    val seq = nextSeqInTx()
                    if (existing != null) {
                        tagDao.upsertTag(existing.copy(deleted = false, hlc = hlc, localSeq = seq))
                    } else {
                        tagDao.upsertTag(
                            TagEntity(
                                id = token.tag.id,
                                name = token.tag.name,
                                colorHex = token.tag.colorHex,
                                hlc = hlc,
                                deleted = false,
                                localSeq = seq,
                            ),
                        )
                    }
                    for (taskId in token.linkedTaskIds) {
                        val (lHlc, _) = stampHlcInTx(nowMs)
                        val lSeq = nextSeqInTx()
                        tagDao.upsertTaskTag(
                            TaskTagEntity(
                                taskId = taskId,
                                tagId = token.tag.id,
                                hlc = lHlc,
                                deleted = false,
                                localSeq = lSeq,
                            ),
                        )
                    }
                }
                notifyLocalMutation()
                true
            }

            is UndoToken.TaskDeleteUndo -> {
                var restored = false
                database.withTransaction {
                    val existing = taskDao.getById(token.taskId) ?: return@withTransaction
                    val (hlc, _) = stampHlcInTx(nowMs)
                    val seq = nextSeqInTx()
                    taskDao.upsert(
                        existing.copy(
                            deleted = false,
                            updatedAtMs = nowMs,
                            hlc = hlc,
                            localSeq = seq,
                        ),
                    )
                    restored = true

                    for (occId in token.previousOccurrenceIds) {
                        val occ = occurrenceDao.getById(occId) ?: continue
                        val (oHlc, _) = stampHlcInTx(nowMs)
                        val oSeq = nextSeqInTx()
                        val restoredNextFire = if (occ.state == OccurrenceState.PENDING.wireName &&
                            occ.scheduledAtMs != null &&
                            occ.scheduledAtMs > nowMs
                        ) {
                            occ.scheduledAtMs
                        } else {
                            occ.nextFireAtMs
                        }
                        occurrenceDao.upsert(
                            occ.copy(
                                deleted = false,
                                nextFireAtMs = restoredNextFire,
                                updatedAtMs = nowMs,
                                hlc = oHlc,
                                localSeq = oSeq,
                            ),
                        )
                    }

                    for (tagId in token.previousTagIds) {
                        val link = tagDao.getTaskTag(token.taskId, tagId) ?: continue
                        val (lHlc, _) = stampHlcInTx(nowMs)
                        val lSeq = nextSeqInTx()
                        tagDao.upsertTaskTag(
                            link.copy(
                                deleted = false,
                                hlc = lHlc,
                                localSeq = lSeq,
                            ),
                        )
                    }
                }
                if (restored) {
                    alarmScheduler.syncAllAlarms(nowMs)
                    notifyLocalMutation()
                }
                restored
            }

            is UndoToken.OccurrenceUndo -> {
                var toSchedule: Pair<Occurrence, Task>? = null
                val cancelledSideEffects = ArrayList<String>()

                val restored = database.withTransaction {
                    val prev = token.previous

                    // Revive auto-deleted adhoc timer task if applicable.
                    token.autoDeletedAdhocTaskId?.let { adhocId ->
                        val adhocTask = taskDao.getById(adhocId)
                        if (adhocTask != null && adhocTask.deleted) {
                            val (tHlc, _) = stampHlcInTx(nowMs)
                            val tSeq = nextSeqInTx()
                            taskDao.upsert(
                                adhocTask.copy(
                                    deleted = false,
                                    updatedAtMs = nowMs,
                                    hlc = tHlc,
                                    localSeq = tSeq,
                                ),
                            )
                        }
                    }

                    val taskEntity = taskDao.getById(prev.taskId) ?: return@withTransaction false
                    val task = taskEntity.toDomain()

                    // Soft-delete side-effect INTERVAL next occurrence created during markDone/markSkipped (U-02).
                    token.createdIntervalOccurrenceId?.let { sideId ->
                        val sideEntity = occurrenceDao.getById(sideId)
                        if (sideEntity != null && !sideEntity.deleted) {
                            val (sHlc, _) = stampHlcInTx(nowMs)
                            val sSeq = nextSeqInTx()
                            occurrenceDao.upsert(
                                sideEntity.copy(
                                    nextFireAtMs = null,
                                    deleted = true,
                                    updatedAtMs = nowMs,
                                    hlc = sHlc,
                                    localSeq = sSeq,
                                ),
                            )
                            cancelledSideEffects.add(sideId)
                        }
                    }

                    // If restoring a FIRED confirm/alarm occurrence whose nextFireAtMs has already elapsed,
                    // push nextFireAtMs forward by one nag interval so it doesn't immediately spam (02 §2.1).
                    val adjustedNextFire = when {
                        prev.nextFireAtMs == null -> null
                        prev.nextFireAtMs <= nowMs &&
                            prev.state == OccurrenceState.FIRED &&
                            task.ackMode != AckMode.NOTIFY -> {
                            nowMs + task.nagPolicy.safeIntervalMinutes * 60_000L
                        }
                        else -> prev.nextFireAtMs
                    }

                    val (hlc, deviceId) = stampHlcInTx(nowMs)
                    val seq = nextSeqInTx()
                    val restoredOcc = prev.copy(
                        nextFireAtMs = adjustedNextFire,
                        updatedAtMs = nowMs,
                        hlc = hlc,
                        deleted = false,
                        localSeq = seq,
                    )
                    occurrenceDao.upsert(OccurrenceEntity.fromDomain(restoredOcc))

                    appendActionLogInTx(
                        occurrenceId = restoredOcc.id,
                        taskId = task.id,
                        action = ActionLogType.REOPEN,
                        deviceId = deviceId,
                        atMs = nowMs,
                        payloadJson = """{"undo":true,"from":"${token.fromAction}"}""",
                    )

                    if (restoredOcc.nextFireAtMs != null && !task.deleted && !task.archived) {
                        toSchedule = restoredOcc to task
                    }
                    true
                }

                for (sideId in cancelledSideEffects) {
                    alarmScheduler.cancelAlarmsForOccurrence(sideId)
                }
                if (restored) {
                    alarmScheduler.cancelAlarmsForOccurrence(token.previous.id)
                    toSchedule?.let { (occ, task) ->
                        alarmScheduler.scheduleOccurrenceAlarms(occ, task)
                    }
                    notifyLocalMutation()
                }
                restored
            }
        }
    }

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

    /**
     * Processes a due/lead/nag fire with D3 (NOTIFY timer auto-done) and D5 (Quiet Hours nag deferral).
     */
    suspend fun processFire(
        occurrenceId: String,
        firedAtMs: Long = System.currentTimeMillis(),
        quietHoursPolicy: QuietHoursPolicy? = null,
        localTimezone: String = ZoneId.systemDefault().id,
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

            val suppressed = quietHoursPolicy != null &&
                transition.shouldNotify &&
                QuietHoursEngine.shouldSuppressNotification(
                    nowMs = firedAtMs,
                    timezone = localTimezone,
                    ackMode = task.ackMode,
                    isLeadReminder = transition.isLeadReminder,
                    policy = quietHoursPolicy,
                )

            // Decision D5: Defer subsequent nag alarms until end of Quiet Hours instead of waking overnight.
            val effectiveNextFire = if (quietHoursPolicy != null && suppressed) {
                QuietHoursEngine.computeDeferredNextFireMs(
                    firedAtMs = firedAtMs,
                    normalNextFireMs = transition.occurrence.nextFireAtMs,
                    timezone = localTimezone,
                    ackMode = task.ackMode,
                    isLeadReminder = transition.isLeadReminder,
                    policy = quietHoursPolicy,
                )
            } else {
                transition.occurrence.nextFireAtMs
            }

            val (hlc, deviceId) = stampHlcInTx(firedAtMs)
            val seq = nextSeqInTx()
            val saved = transition.occurrence.copy(
                nextFireAtMs = effectiveNextFire,
                hlc = hlc,
                localSeq = seq,
            )
            occurrenceDao.upsert(OccurrenceEntity.fromDomain(saved))

            transition.actionLogType?.let { actionType ->
                val payload = when {
                    transition.autoCompleted -> """{"auto":true}"""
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

            // D3 + D6: If an adhoc timer auto-completed or transitioned to MISSED, soft-delete its task.
            if (saved.state.isTerminal) {
                maybeSoftDeleteAdhocTaskInTx(task.id, firedAtMs)
            }

            FireProcessingResult.Handled(
                occurrence = saved,
                task = task,
                shouldNotify = transition.shouldNotify,
                isLeadReminder = transition.isLeadReminder,
                firedLeadMinutes = transition.firedLeadMinutes,
                transitionedToMissed = transition.transitionedToMissed,
                autoCompleted = transition.autoCompleted,
                suppressedByQuietHours = suppressed,
            )
        }
        if (fireResult is FireProcessingResult.Handled) {
            if (fireResult.occurrence.state.isTerminal) {
                emitOccurrenceResolved(occurrenceId)
            }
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

    suspend fun addTagToTasks(
        taskIds: Collection<String>,
        tagId: String,
        nowMs: Long = System.currentTimeMillis(),
    ) = withContext(Dispatchers.IO) {
        hlcManager.ensureInitialized()
        var mutated = false
        database.withTransaction {
            for (taskId in taskIds) {
                val existing = tagDao.getTaskTag(taskId, tagId)
                if (existing == null || existing.deleted) {
                    val (hlc, _) = stampHlcInTx(nowMs)
                    val seq = nextSeqInTx()
                    tagDao.upsertTaskTag(
                        TaskTagEntity(
                            taskId = taskId,
                            tagId = tagId,
                            hlc = hlc,
                            deleted = false,
                            localSeq = seq,
                        ),
                    )
                    mutated = true
                }
            }
        }
        if (mutated) {
            notifyLocalMutation()
        }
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
    // JSON Local Backup & HLC-Safe Import (T-E4)
    // -------------------------------------------------------------------------

    suspend fun exportFullBackupJson(nowMs: Long = System.currentTimeMillis()): String {
        val export = exportChangesSince(sinceSeq = 0L, full = true)
        val bundle = LocalBackupBundle(
            version = 1,
            exportedAtMs = nowMs,
            changeset = export.changeset,
        )
        return TodoJson.json.encodeToString(bundle)
    }

    suspend fun importBackupJson(
        rawJson: String,
        nowMs: Long = System.currentTimeMillis(),
    ): SyncMergeOutcome {
        val bundle = TodoJson.json.decodeFromString<LocalBackupBundle>(rawJson)
        return mergeRemoteChanges(bundle.changeset, nowMs)
    }

    // -------------------------------------------------------------------------
    // M2 Sync Support: Digest, Export & Atomic LWW Merge (R-09 NonCancellable)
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

    suspend fun mergeRemoteChanges(
        changeset: SyncChangeset,
        nowMs: Long = System.currentTimeMillis(),
    ): SyncMergeOutcome = withContext(Dispatchers.IO) {
        hlcManager.ensureInitialized()

        val outcome = database.withTransaction {
            var appliedCount = 0
            val cancelledOccurrenceIds = LinkedHashSet<String>()
            val peerFiredEvents = ArrayList<PeerFiredSyncEvent>()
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
                    } else if (LocalFireAlertDispatcher.isRecentPeerFired(dto.lastFiredAtMs, nowMs)) {
                        // P0-3: Detect fresh peer-triggered FIRED or deadline lead warning so Android
                        // still alerts locally even when PC's clock runs ahead and pushes via sync.
                        if (state == OccurrenceState.FIRED &&
                            (local == null ||
                                local.state != OccurrenceState.FIRED.wireName ||
                                local.nagCount != dto.nagCount ||
                                local.lastFiredAtMs != dto.lastFiredAtMs)
                        ) {
                            peerFiredEvents.add(PeerFiredSyncEvent(occurrenceId = dto.id))
                        } else if (state == OccurrenceState.PENDING) {
                            val prevLeads = local?.firedLeadIndicesJson?.let(TodoJson::decodeIntList).orEmpty().toSet()
                            val nextLeads = TodoJson.decodeIntList(dto.firedLeadIndicesJson)
                            val newlyFiredLead = nextLeads.firstOrNull { it !in prevLeads }
                            if (newlyFiredLead != null) {
                                peerFiredEvents.add(
                                    PeerFiredSyncEvent(
                                        occurrenceId = dto.id,
                                        isLeadReminder = true,
                                        firedLeadMinutes = newlyFiredLead,
                                    ),
                                )
                            }
                        }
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

            // 5. action_logs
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
                peerFiredEvents = peerFiredEvents,
                currentLocalSeq = currentSeq,
                localDigest = localDigest,
            )
        }

        // R-09: Post-merge alarm/notification convergence must not be dropped if caller coroutine cancels!
        withContext(NonCancellable) {
            for (occId in outcome.cancelledOccurrenceIds) {
                alarmScheduler.cancelAlarmsForOccurrence(occId)
                emitOccurrenceResolved(occId)
            }
            if (outcome.appliedCount > 0) {
                alarmScheduler.syncAllAlarms(nowMs)
                notifyRemoteDataChanged()
            }
            for (event in outcome.peerFiredEvents) {
                _peerFiredFlow.tryEmit(event)
            }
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

    private suspend fun maybeSoftDeleteAdhocTaskInTx(taskId: String, nowMs: Long): String? {
        if (!adhocTimerDao.isAdhoc(taskId)) return null
        val existing = taskDao.getById(taskId) ?: return null
        if (existing.deleted) return null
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
        return taskId
    }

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
        minScheduledMs: Long? = null,
        resurrectTombstones: Boolean = false,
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
                    val rawScheduled = task.dueAtMs ?: RecurrenceEngine.computeNextIntervalMs(
                        intervalDays = (task.intervalDays ?: 1).coerceAtLeast(1),
                        timeOfDayMinutes = task.timeOfDayMinutes,
                        timezone = task.timezone,
                        completedAtMs = task.createdAtMs.takeIf { it > 0L } ?: nowMs,
                    )
                    val scheduled = if (minScheduledMs != null && rawScheduled < minScheduledMs) {
                        resolveFutureIntervalDueMs(task, minScheduledMs)
                    } else {
                        rawScheduled
                    }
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
                val effectiveStart = computeEffectiveWindowStart(task, windowStartMs, minScheduledMs)
                val timestamps = RecurrenceEngine.expand(
                    task = task,
                    windowStartMs = effectiveStart,
                    windowEndMs = windowEndMs,
                    holidays = holidays,
                )
                for (ts in timestamps) {
                    if (minScheduledMs != null && ts < minScheduledMs) continue
                    val occId = RecurrenceEngine.makeOccurrenceId(task.id, task.triggerType, ts)
                    val existingOcc = if (resurrectTombstones) occurrenceDao.getById(occId) else null
                    val shouldInsert = if (resurrectTombstones) {
                        existingOcc == null || existingOcc.deleted
                    } else {
                        !occurrenceDao.exists(occId)
                    }
                    if (shouldInsert) {
                        val (hlc, _) = stampHlcInTx(nowMs)
                        val seq = nextSeqInTx()
                        val entity = OccurrenceEntity.fromDomain(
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
                        )
                        if (existingOcc != null && existingOcc.deleted) {
                            occurrenceDao.upsert(entity)
                            inserted += 1
                        } else {
                            val rowId = occurrenceDao.insertIgnore(entity)
                            if (rowId != -1L) inserted += 1
                        }
                    }
                }
            }
        }
        return inserted
    }

    private fun computeEffectiveWindowStart(
        task: Task,
        windowStartMs: Long,
        minScheduledMs: Long?,
    ): Long {
        val base = if (task.triggerType == TriggerType.WORKDAY || task.triggerType == TriggerType.LUNAR) {
            maxOf(windowStartMs, task.createdAtMs)
        } else {
            windowStartMs
        }
        return if (minScheduledMs != null) maxOf(base, minScheduledMs) else base
    }

    companion object {
        const val DAY_MS = 86_400_000L
        const val DEFAULT_PAST_DAYS = 2
        const val DEFAULT_FUTURE_DAYS = 60
        private const val EXPAND_THROTTLE_MS = 6L * 3_600_000L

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
