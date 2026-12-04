package com.todoassistant.data

import com.todoassistant.domain.AckMode
import com.todoassistant.domain.AttentionClass
import com.todoassistant.domain.AttentionRules
import com.todoassistant.domain.Occurrence
import com.todoassistant.domain.OccurrenceState
import com.todoassistant.domain.OccurrenceWithTask
import com.todoassistant.domain.Task
import com.todoassistant.domain.TriggerType
import com.todoassistant.domain.presentation.PresentationAccent
import com.todoassistant.domain.presentation.PresentationKind
import com.todoassistant.ui.components.TaskRowModel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.OffsetDateTime
import java.time.ZoneId

/**
 * T-A1 / T-A2 / U2-02 / U2-09: Verifies unified repository/UI attention parity between
 * [AttentionRules.summarize] (feeding Today / Plan / Widgets / Tiles / Badges) and [TaskRowModel].
 */
class TodoRepositoryAttentionTest {

    private val zone = ZoneId.of("Asia/Shanghai")
    private val nowMs = OffsetDateTime.parse("2026-12-03T15:00:00+08:00").toInstant().toEpochMilli()

    private fun makeItem(
        id: String,
        triggerType: TriggerType = TriggerType.ONCE,
        ackMode: AckMode = AckMode.CONFIRM,
        state: OccurrenceState = OccurrenceState.PENDING,
        scheduledIso: String? = "2026-12-03T16:00:00+08:00",
        snoozeIso: String? = null,
        timerMinutes: Int? = null,
        archived: Boolean = false,
    ): OccurrenceWithTask {
        val schedMs = scheduledIso?.let { OffsetDateTime.parse(it).toInstant().toEpochMilli() }
        val snoozeMs = snoozeIso?.let { OffsetDateTime.parse(it).toInstant().toEpochMilli() }
        val task = Task(
            id = "task-$id",
            title = "任务-$id",
            triggerType = triggerType,
            dueAtMs = schedMs,
            timerMinutes = timerMinutes,
            timezone = zone.id,
            ackMode = ackMode,
            archived = archived,
        )
        val occ = Occurrence(
            id = "occ-$id",
            taskId = task.id,
            scheduledAtMs = schedMs,
            snoozeUntilMs = snoozeMs,
            state = state,
        )
        return OccurrenceWithTask(occurrence = occ, task = task)
    }

    @Test
    fun `unified attention counts agree across Today, Widget, Badge, and TaskRowModel semantic indicators`() {
        val overdueConfirm = makeItem("c1", ackMode = AckMode.CONFIRM, state = OccurrenceState.FIRED, scheduledIso = "2026-12-03T14:00:00+08:00")
        val overdueMissed = makeItem("c2", ackMode = AckMode.CONFIRM, state = OccurrenceState.MISSED, scheduledIso = "2026-12-02T09:00:00+08:00")
        val upcomingAlarm = makeItem("a1", ackMode = AckMode.ALARM, state = OccurrenceState.PENDING, scheduledIso = "2026-12-03T18:00:00+08:00")
        val deliveredNotifyToday = makeItem("n1", ackMode = AckMode.NOTIFY, state = OccurrenceState.FIRED, scheduledIso = "2026-12-03T11:00:00+08:00")
        val deliveredNotifyPast = makeItem("n2", ackMode = AckMode.NOTIFY, state = OccurrenceState.FIRED, scheduledIso = "2026-12-01T11:00:00+08:00")
        val runningTimer = makeItem("t1", triggerType = TriggerType.TIMER, ackMode = AckMode.CONFIRM, state = OccurrenceState.PENDING, scheduledIso = "2026-12-03T15:20:00+08:00", timerMinutes = 25)
        val overtimeTimer = makeItem("t2", triggerType = TriggerType.TIMER, ackMode = AckMode.CONFIRM, state = OccurrenceState.FIRED, scheduledIso = "2026-12-03T14:55:00+08:00", timerMinutes = 10)
        val inboxItem = makeItem("i1", triggerType = TriggerType.INBOX, ackMode = AckMode.NOTIFY, state = OccurrenceState.PENDING, scheduledIso = null)
        val archivedOverdue = makeItem("arch", ackMode = AckMode.ALARM, state = OccurrenceState.MISSED, scheduledIso = "2026-12-02T08:00:00+08:00", archived = true)

        val all = listOf(
            overdueConfirm,
            overdueMissed,
            upcomingAlarm,
            deliveredNotifyToday,
            deliveredNotifyPast,
            runningTimer,
            overtimeTimer,
            inboxItem,
            archivedOverdue,
        )

        val counts = AttentionRules.summarize(all, nowMs, zone)
        // Needs attention: overdueConfirm + overdueMissed + overtimeTimer = 3
        assertEquals(3, counts.needsAttention)
        assertEquals(1, counts.overtimeTimers)
        assertEquals(2, counts.nonTimerNeedsAttention)
        assertEquals(1, counts.timerRunning)
        assertEquals(2, counts.activeTimersTotal)
        assertEquals(1, counts.todayPending) // upcomingAlarm only
        assertEquals(1, counts.todayNotified) // deliveredNotifyToday only (not past day)
        assertEquals(1, counts.inboxPending)

        // Verify TaskRowModel matches 01 §0 visual contract
        val alarmRow = TaskRowModel.from(upcomingAlarm, nowMs, zone)
        assertEquals(PresentationAccent.DANGER, alarmRow.indicatorAccent)
        assertEquals("⏰ 强提醒", alarmRow.ackBadgeText)

        val deliveredRow = TaskRowModel.from(deliveredNotifyToday, nowMs, zone)
        assertEquals(PresentationKind.DELIVERED, deliveredRow.presentation.kind)
        assertEquals(PresentationAccent.NEUTRAL, deliveredRow.indicatorAccent)
        assertNull(deliveredRow.ackBadgeText)

        val runningRow = TaskRowModel.from(runningTimer, nowMs, zone)
        assertEquals(PresentationKind.TIMER_RUNNING, runningRow.presentation.kind)
        assertEquals(PresentationAccent.WARNING, runningRow.indicatorAccent)

        val overtimeRow = TaskRowModel.from(overtimeTimer, nowMs, zone)
        assertEquals(PresentationKind.TIMER_OVERTIME, overtimeRow.presentation.kind)
        assertEquals(PresentationAccent.DANGER, overtimeRow.indicatorAccent)
        assertEquals(AttentionClass.NEEDS_ATTENTION, AttentionRules.classify(overtimeTimer.occurrence, overtimeTimer.task, nowMs, zone))

        // TodayWidgetSnapshot & TodaySnapshot expose identical AttentionCounts
        val todaySnap = TodaySnapshot(attentionCounts = counts)
        val widgetSnap = TodayWidgetSnapshot(attentionCounts = counts)
        assertEquals(todaySnap.attentionCounts, widgetSnap.attentionCounts)
        assertTrue(todaySnap.attentionCounts.needsAttention == 3)
    }
}
