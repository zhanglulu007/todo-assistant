package com.todoassistant.data

import com.todoassistant.domain.AttentionCounts
import com.todoassistant.domain.AttentionRules
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import java.time.ZoneId
import javax.inject.Inject
import javax.inject.Singleton

/**
 * T-A1: Single source of truth for attention / overdue / timer / today pending counts across
 * TodayScreen, PlanScreen, Bottom Nav badges, ReminderNotifier, TodayTasksWidget, QuickAddTileService,
 * and Daily Missed Summary Digest.
 */
@Singleton
class AttentionCounter @Inject constructor(
    private val todoRepository: TodoRepository,
) {
    private val minuteTickerFlow: Flow<Long> = flow {
        while (true) {
            emit(System.currentTimeMillis())
            delay(30_000L)
        }
    }

    fun observeCounts(zoneId: ZoneId = ZoneId.systemDefault()): Flow<AttentionCounts> =
        combine(
            todoRepository.observeAllOccurrencesWithTasks(),
            minuteTickerFlow,
        ) { items, tickNowMs ->
            AttentionRules.summarize(
                items = items,
                nowMs = maxOf(tickNowMs, System.currentTimeMillis()),
                zone = zoneId,
            )
        }
            .flowOn(Dispatchers.Default)
            .distinctUntilChanged()

    suspend fun countNow(
        nowMs: Long = System.currentTimeMillis(),
        zoneId: ZoneId = ZoneId.systemDefault(),
    ): AttentionCounts = todoRepository.getAttentionCountsNow(nowMs = nowMs, zoneId = zoneId)
}
