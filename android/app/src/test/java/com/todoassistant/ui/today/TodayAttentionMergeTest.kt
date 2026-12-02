package com.todoassistant.ui.today

import com.todoassistant.domain.AckMode
import com.todoassistant.domain.Occurrence
import com.todoassistant.domain.OccurrenceState
import com.todoassistant.domain.OccurrenceWithTask
import com.todoassistant.domain.Task
import com.todoassistant.domain.TriggerType
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Verifies Today "需要处理" recurring overdue merging (`02-交互与易用性改造.md` §4.1):
 * repeated overdue occurrences of the same recurring task collapse into 1 entry with `missedCount`,
 * keeping the most recent occurrence as `primary`, while one-off tasks stay distinct.
 */
class TodayAttentionMergeTest {

    private fun makeTask(id: String, title: String, triggerType: TriggerType): Task = Task(
        id = id,
        title = title,
        triggerType = triggerType,
        ackMode = AckMode.CONFIRM,
        createdAtMs = 1_000L,
        updatedAtMs = 1_000L,
        hlc = "0-0-dev",
    )

    private fun makeOcc(id: String, taskId: String, scheduledAtMs: Long): Occurrence = Occurrence(
        id = id,
        taskId = taskId,
        scheduledAtMs = scheduledAtMs,
        state = OccurrenceState.MISSED,
        updatedAtMs = 1_000L,
        hlc = "0-0-dev",
    )

    @Test
    fun `merges multiple missed recurring occurrences into one row with latest as primary`() {
        val recurringTask = makeTask("t-rec", "每日吃药", TriggerType.RRULE)
        val onceTask = makeTask("t-once", "交水费", TriggerType.ONCE)

        val items = listOf(
            OccurrenceWithTask(makeOcc("occ-1", "t-rec", 10_000L), recurringTask),
            OccurrenceWithTask(makeOcc("occ-3", "t-rec", 30_000L), recurringTask),
            OccurrenceWithTask(makeOcc("occ-2", "t-rec", 20_000L), recurringTask),
            OccurrenceWithTask(makeOcc("occ-once", "t-once", 25_000L), onceTask),
        )

        val merged = TodayViewModel.mergeRecurringAttentionItems(items)
        assertEquals(2, merged.size)

        val recEntry = merged.first { it.primary.task.id == "t-rec" }
        assertEquals("occ-3", recEntry.primary.occurrence.id)
        assertEquals(3, recEntry.missedCount)
        assertEquals(listOf("occ-2", "occ-1"), recEntry.duplicateOccurrenceIds)
        assertEquals(listOf("occ-3", "occ-2", "occ-1"), recEntry.allOccurrenceIds)

        val onceEntry = merged.first { it.primary.task.id == "t-once" }
        assertEquals(1, onceEntry.missedCount)
        assertEquals(emptyList<String>(), onceEntry.duplicateOccurrenceIds)
    }

    @Test
    fun `empty list returns empty`() {
        assertEquals(emptyList<AttentionEntry>(), TodayViewModel.mergeRecurringAttentionItems(emptyList()))
    }
}
