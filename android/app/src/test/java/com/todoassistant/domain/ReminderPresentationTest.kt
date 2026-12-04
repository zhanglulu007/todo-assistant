package com.todoassistant.domain

import com.todoassistant.domain.presentation.PresentationAccent
import com.todoassistant.domain.presentation.PresentationActionKind
import com.todoassistant.domain.presentation.PresentationKind
import com.todoassistant.domain.presentation.ReminderPresentation
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.OffsetDateTime
import java.time.ZoneId

class ReminderPresentationTest {

    @Serializable
    private data class PresentationVectorsFile(
        val version: Int,
        val timezone: String,
        val cases: List<PresentationCase>,
    )

    @Serializable
    private data class PresentationCase(
        val name: String,
        val title: String,
        val triggerType: String,
        val ackMode: String,
        val timerMinutes: Int? = null,
        val state: String,
        val nagCount: Int = 0,
        val nagMaxCount: Int = 6,
        val isLeadReminder: Boolean = false,
        val firedLeadMinutes: Int? = null,
        val scheduledAtIso: String? = null,
        val snoozeUntilIso: String? = null,
        val nextFireAtIso: String? = null,
        val completedAtIso: String? = null,
        val timerStartedAtIso: String? = null,
        val nowIso: String,
        val expectKind: String,
        val expectTitle: String,
        val expectSubtitleContains: List<String> = emptyList(),
        val expectAccent: String,
        val expectChronoCountDown: Boolean? = null,
        val expectActions: List<String>? = null,
        val expectThirdActionLabel: String? = null,
        val expectIsPriorDayDelivered: Boolean? = null,
        val expectNeedsAttention: Boolean? = null,
        val expectMinProgress: Float? = null,
        val expectMaxProgress: Float? = null,
    )

    private val json = Json { ignoreUnknownKeys = true }

    private fun isoToMs(iso: String): Long = OffsetDateTime.parse(iso).toInstant().toEpochMilli()

    @Test
    fun presentationGoldenVectorsCoverAllKinds() {
        val file = HlcVectorTest.resolveSpecFile("vectors/presentation_vectors.json")
        val vectors = json.decodeFromString<PresentationVectorsFile>(file.readText(Charsets.UTF_8))
        assertTrue("Expected >= 40 presentation vector cases", vectors.cases.size >= 40)

        val zone = ZoneId.of(vectors.timezone)
        val seenKinds = mutableSetOf<PresentationKind>()

        for (c in vectors.cases) {
            val triggerType = TriggerType.fromWireName(c.triggerType)
            val ackMode = AckMode.fromWireName(c.ackMode)
            val state = OccurrenceState.fromWireName(c.state)
            val scheduledMs = c.scheduledAtIso?.let(::isoToMs)
            val task = Task(
                id = "task-${c.name}",
                title = c.title,
                triggerType = triggerType,
                timerMinutes = c.timerMinutes,
                dueAtMs = scheduledMs,
                timezone = vectors.timezone,
                ackMode = ackMode,
                nagPolicy = NagPolicy(intervalMinutes = 10, maxCount = c.nagMaxCount, graceMinutes = 120),
            )
            val occ = Occurrence(
                id = RecurrenceEngine.makeOccurrenceId(task.id, triggerType, scheduledMs),
                taskId = task.id,
                scheduledAtMs = scheduledMs,
                state = state,
                snoozeUntilMs = c.snoozeUntilIso?.let(::isoToMs),
                nagCount = c.nagCount,
                nextFireAtMs = c.nextFireAtIso?.let(::isoToMs),
                completedAtMs = c.completedAtIso?.let(::isoToMs),
            )

            val model = ReminderPresentation.of(
                occurrence = occ,
                task = task,
                nowMs = isoToMs(c.nowIso),
                zone = zone,
                isLeadReminder = c.isLeadReminder,
                firedLeadMinutes = c.firedLeadMinutes,
                timerStartedAtMs = c.timerStartedAtIso?.let(::isoToMs),
            )

            seenKinds.add(model.kind)
            val prefix = "case=${c.name}"
            assertEquals("$prefix kind", PresentationKind.valueOf(c.expectKind), model.kind)
            assertEquals("$prefix title", c.expectTitle, model.title)
            assertEquals("$prefix accent", PresentationAccent.valueOf(c.expectAccent), model.accent)
            for (token in c.expectSubtitleContains) {
                assertTrue(
                    "$prefix subtitle '${model.subtitle}' should contain '$token'",
                    model.subtitle.contains(token),
                )
            }
            c.expectChronoCountDown?.let { expectedCd ->
                assertNotNull("$prefix expected chronometer", model.chronometer)
                assertEquals("$prefix chrono countDown", expectedCd, model.chronometer!!.countDown)
            }
            c.expectActions?.let { expectedActs ->
                assertEquals(
                    "$prefix actions",
                    expectedActs.map { PresentationActionKind.valueOf(it) },
                    model.actions.map { it.kind },
                )
            }
            c.expectThirdActionLabel?.let { expectedLabel ->
                assertEquals("$prefix 3rd action label", expectedLabel, model.actions[2].label)
            }
            c.expectIsPriorDayDelivered?.let { expectedPrior ->
                assertEquals("$prefix isPriorDayDelivered", expectedPrior, model.isPriorDayDelivered)
            }
            c.expectNeedsAttention?.let { expectedAttention ->
                assertEquals("$prefix needsAttention", expectedAttention, model.needsAttention)
            }
            c.expectMinProgress?.let { minP ->
                assertNotNull("$prefix progress", model.progress)
                assertTrue("$prefix progress ${model.progress} >= $minP", model.progress!! >= minP)
            }
            c.expectMaxProgress?.let { maxP ->
                assertNotNull("$prefix progress", model.progress)
                assertTrue("$prefix progress ${model.progress} <= $maxP", model.progress!! <= maxP)
            }
        }

        assertEquals(
            "All 12 PresentationKinds must be covered by presentation_vectors.json",
            PresentationKind.entries.toSet(),
            seenKinds,
        )
    }

    @Test
    fun `indicatorAccent unifies cross-surface checkbox ring semantics (V2-16)`() {
        val zone = ZoneId.of("Asia/Shanghai")
        val nowMs = isoToMs("2026-12-02T14:00:00+08:00")
        val futureMs = isoToMs("2026-12-02T19:00:00+08:00")
        val pastDayMs = isoToMs("2026-12-01T18:00:00+08:00")

        // 1. Future ALARM -> DANGER red ring across Today/Plan/Detail/Widget (V2-16)
        val futureAlarmTask = Task(id = "t1", title = "强提醒任务", triggerType = TriggerType.ONCE, ackMode = AckMode.ALARM, dueAtMs = futureMs)
        val futureAlarmOcc = Occurrence(id = "o1", taskId = "t1", scheduledAtMs = futureMs, state = OccurrenceState.PENDING)
        assertEquals(PresentationAccent.DANGER, ReminderPresentation.of(futureAlarmOcc, futureAlarmTask, nowMs, zone).indicatorAccent)

        // 2. Future NOTIFY -> ACCENT
        val futureNotifyTask = Task(id = "t2", title = "普通任务", triggerType = TriggerType.ONCE, ackMode = AckMode.NOTIFY, dueAtMs = futureMs)
        val futureNotifyOcc = Occurrence(id = "o2", taskId = "t2", scheduledAtMs = futureMs, state = OccurrenceState.PENDING)
        assertEquals(PresentationAccent.ACCENT, ReminderPresentation.of(futureNotifyOcc, futureNotifyTask, nowMs, zone).indicatorAccent)

        // 3. Delivered NOTIFY -> NEUTRAL
        val deliveredOcc = Occurrence(id = "o3", taskId = "t2", scheduledAtMs = isoToMs("2026-12-02T10:00:00+08:00"), state = OccurrenceState.FIRED)
        assertEquals(PresentationAccent.NEUTRAL, ReminderPresentation.of(deliveredOcc, futureNotifyTask, nowMs, zone).indicatorAccent)

        // 4. Overdue CONFIRM -> DANGER; Overdue NOTIFY -> NEUTRAL (D11)
        val overdueConfirmTask = Task(id = "t3", title = "需确认逾期", triggerType = TriggerType.ONCE, ackMode = AckMode.CONFIRM, dueAtMs = pastDayMs)
        val overdueConfirmOcc = Occurrence(id = "o4", taskId = "t3", scheduledAtMs = pastDayMs, state = OccurrenceState.PENDING)
        assertEquals(PresentationAccent.DANGER, ReminderPresentation.of(overdueConfirmOcc, overdueConfirmTask, nowMs, zone).indicatorAccent)

        val overdueNotifyOcc = Occurrence(id = "o5", taskId = "t2", scheduledAtMs = pastDayMs, state = OccurrenceState.PENDING)
        assertEquals(PresentationAccent.NEUTRAL, ReminderPresentation.of(overdueNotifyOcc, futureNotifyTask, nowMs, zone).indicatorAccent)

        // 5. Running timer -> WARNING; Overtime timer -> DANGER
        val timerTask = Task(id = "t4", title = "煮面", triggerType = TriggerType.TIMER, ackMode = AckMode.CONFIRM, timerMinutes = 10)
        val runningTimer = Occurrence(id = "o6", taskId = "t4", scheduledAtMs = nowMs + 5 * 60_000L, state = OccurrenceState.PENDING)
        val overtimeTimer = Occurrence(id = "o7", taskId = "t4", scheduledAtMs = nowMs - 2 * 60_000L, state = OccurrenceState.FIRED)
        assertEquals(PresentationAccent.WARNING, ReminderPresentation.of(runningTimer, timerTask, nowMs, zone).indicatorAccent)
        assertEquals(PresentationAccent.DANGER, ReminderPresentation.of(overtimeTimer, timerTask, nowMs, zone).indicatorAccent)

        // 6. Done -> SUCCESS; Skipped -> NEUTRAL
        val doneOcc = Occurrence(id = "o8", taskId = "t2", scheduledAtMs = futureMs, state = OccurrenceState.DONE, completedAtMs = nowMs)
        val skippedOcc = Occurrence(id = "o9", taskId = "t2", scheduledAtMs = futureMs, state = OccurrenceState.SKIPPED, completedAtMs = nowMs)
        assertEquals(PresentationAccent.SUCCESS, ReminderPresentation.of(doneOcc, futureNotifyTask, nowMs, zone).indicatorAccent)
        assertEquals(PresentationAccent.NEUTRAL, ReminderPresentation.of(skippedOcc, futureNotifyTask, nowMs, zone).indicatorAccent)
    }
}
