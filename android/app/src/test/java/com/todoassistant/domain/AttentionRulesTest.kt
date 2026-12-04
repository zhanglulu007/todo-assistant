package com.todoassistant.domain

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.OffsetDateTime
import java.time.ZoneId

/**
 * T-E1 / D11: Runs all cross-platform golden vectors in `spec/vectors/attention_vectors.json`
 * and verifies `AttentionRules.summarize(...)` count invariants across Today / Plan / Badge / Widget / Digest.
 */
class AttentionRulesTest {

    @Serializable
    private data class AttentionVectorsDoc(
        val version: Int,
        val timezone: String,
        val nowIso: String,
        val cases: List<AttentionCase>,
    )

    @Serializable
    private data class AttentionCase(
        val name: String,
        val triggerType: String,
        val ackMode: String,
        val state: String,
        val scheduledAtIso: String? = null,
        val snoozeUntilIso: String? = null,
        val timezone: String? = null,
        val nowIso: String? = null,
        val expectClass: String,
    )

    private val json = Json { ignoreUnknownKeys = true }

    private fun isoToMs(iso: String): Long = OffsetDateTime.parse(iso).toInstant().toEpochMilli()

    @Test
    fun `attention golden vectors match every expected class and cover all six classes`() {
        val file = HlcVectorTest.resolveSpecFile("vectors/attention_vectors.json")
        val doc = json.decodeFromString<AttentionVectorsDoc>(file.readText(Charsets.UTF_8))
        assertTrue("Expected >= 20 attention vectors, got ${doc.cases.size}", doc.cases.size >= 20)

        val seenClasses = mutableSetOf<AttentionClass>()

        for (c in doc.cases) {
            val tz = c.timezone ?: doc.timezone
            val zone = ZoneId.of(tz)
            val nowMs = isoToMs(c.nowIso ?: doc.nowIso)
            val scheduledMs = c.scheduledAtIso?.let(::isoToMs)
            val snoozeMs = c.snoozeUntilIso?.let(::isoToMs)
            val triggerType = TriggerType.fromWireName(c.triggerType)
            val ackMode = AckMode.fromWireName(c.ackMode)
            val state = OccurrenceState.fromWireName(c.state)

            val task = Task(
                id = "task-${c.name}",
                title = c.name,
                triggerType = triggerType,
                dueAtMs = scheduledMs,
                timezone = tz,
                ackMode = ackMode,
            )
            val occ = Occurrence(
                id = RecurrenceEngine.makeOccurrenceId(task.id, triggerType, scheduledMs),
                taskId = task.id,
                scheduledAtMs = scheduledMs,
                snoozeUntilMs = snoozeMs,
                state = state,
            )

            val actual = AttentionRules.classify(occ, task, nowMs, zone)
            val expected = AttentionClass.fromWireName(c.expectClass)
            assertEquals("case=${c.name}", expected, actual)
            seenClasses.add(actual)
        }

        assertEquals(
            "All 6 AttentionClass values must be covered by attention_vectors.json",
            AttentionClass.entries.toSet(),
            seenClasses,
        )
    }

    @Test
    fun `summarize enforces D11 unified attention counts and excludes NOTIFY and archived items`() {
        val zone = ZoneId.of("Asia/Shanghai")
        val nowMs = isoToMs("2026-12-02T14:00:00+08:00")

        fun item(
            id: String,
            triggerType: TriggerType,
            ackMode: AckMode,
            state: OccurrenceState,
            scheduledIso: String? = null,
            snoozeIso: String? = null,
            deleted: Boolean = false,
            archived: Boolean = false,
        ): OccurrenceWithTask {
            val sched = scheduledIso?.let(::isoToMs)
            val task = Task(
                id = "t-$id",
                title = id,
                triggerType = triggerType,
                dueAtMs = sched,
                timezone = zone.id,
                ackMode = ackMode,
                deleted = deleted,
                archived = archived,
            )
            val occ = Occurrence(
                id = "o-$id",
                taskId = task.id,
                scheduledAtMs = sched,
                snoozeUntilMs = snoozeIso?.let(::isoToMs),
                state = state,
                deleted = deleted,
            )
            return OccurrenceWithTask(occurrence = occ, task = task)
        }

        val items = listOf(
            // 1. Overdue CONFIRM (needs attention)
            item("overdue_confirm", TriggerType.ONCE, AckMode.CONFIRM, OccurrenceState.MISSED, "2026-12-01T18:00:00+08:00"),
            // 2. Fired NOTIFY today -> NOTIFIED, never needsAttention
            item("notify_fired_today", TriggerType.ONCE, AckMode.NOTIFY, OccurrenceState.FIRED, "2026-12-02T10:00:00+08:00"),
            // 3. Fired NOTIFY yesterday -> NOTIFIED (not today), never needsAttention
            item("notify_fired_yesterday", TriggerType.ONCE, AckMode.NOTIFY, OccurrenceState.FIRED, "2026-12-01T10:00:00+08:00"),
            // 4. Overtime timer -> needsAttention AND overtimeTimers
            item("timer_overtime", TriggerType.TIMER, AckMode.CONFIRM, OccurrenceState.FIRED, "2026-12-02T13:50:00+08:00"),
            // 5. Running timer -> timerRunning
            item("timer_running", TriggerType.TIMER, AckMode.CONFIRM, OccurrenceState.PENDING, "2026-12-02T14:25:00+08:00"),
            // 6. Future today pending task -> todayPending
            item("today_future", TriggerType.ONCE, AckMode.ALARM, OccurrenceState.PENDING, "2026-12-02T19:00:00+08:00"),
            // 7. Inbox task -> inboxPending
            item("inbox_1", TriggerType.INBOX, AckMode.NOTIFY, OccurrenceState.PENDING),
            // 8. Deleted / archived items should be ignored completely
            item("deleted_missed", TriggerType.ONCE, AckMode.ALARM, OccurrenceState.MISSED, "2026-12-01T08:00:00+08:00", deleted = true),
            item("archived_missed", TriggerType.ONCE, AckMode.ALARM, OccurrenceState.MISSED, "2026-12-01T08:00:00+08:00", archived = true),
        )

        val counts = AttentionRules.summarize(items, nowMs, zone)
        assertEquals(2, counts.needsAttention)
        assertEquals(1, counts.overtimeTimers)
        assertEquals(1, counts.nonTimerNeedsAttention)
        assertEquals(1, counts.timerRunning)
        assertEquals(2, counts.activeTimersTotal)
        assertEquals(1, counts.todayPending)
        assertEquals(3, counts.todayActionableTotal)
        assertEquals(1, counts.todayNotified)
        assertEquals(1, counts.inboxPending)
    }

    @Test
    fun `isOvertimeTimer distinguishes running, overtime, and notify-fired timers`() {
        val zone = ZoneId.of("Asia/Shanghai")
        val nowMs = isoToMs("2026-12-02T14:00:00+08:00")

        val confirmTimer = Task(id = "t1", title = "洗衣", triggerType = TriggerType.TIMER, ackMode = AckMode.CONFIRM)
        val runningOcc = Occurrence(
            id = "o1",
            taskId = "t1",
            scheduledAtMs = nowMs + 60_000L,
            state = OccurrenceState.PENDING,
        )
        val overtimeOcc = Occurrence(
            id = "o2",
            taskId = "t1",
            scheduledAtMs = nowMs - 60_000L,
            state = OccurrenceState.FIRED,
        )
        val notifyTimer = Task(id = "t2", title = "泡茶", triggerType = TriggerType.TIMER, ackMode = AckMode.NOTIFY)
        val notifyFiredOcc = Occurrence(
            id = "o3",
            taskId = "t2",
            scheduledAtMs = nowMs - 60_000L,
            state = OccurrenceState.FIRED,
        )

        assertFalse(AttentionRules.isOvertimeTimer(runningOcc, confirmTimer, nowMs, zone))
        assertTrue(AttentionRules.isOvertimeTimer(overtimeOcc, confirmTimer, nowMs, zone))
        assertFalse(AttentionRules.isOvertimeTimer(notifyFiredOcc, notifyTimer, nowMs, zone))
    }
}
