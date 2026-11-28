package com.todoassistant.domain

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.OffsetDateTime

class NagPolicyVectorTest {

    @Serializable
    private data class NagVectorsFile(
        val version: Int,
        val stateTransitionCases: List<StateTransitionCase>,
        val snoozeTonightCases: List<SnoozeTonightCase>,
    )

    @Serializable
    private data class StateTransitionCase(
        val name: String,
        val ackMode: String,
        val nagPolicy: NagPolicy,
        val scheduledAtIso: String,
        val steps: List<TransitionStep>,
    )

    @Serializable
    private data class TransitionStep(
        val op: String,
        val atIso: String,
        val snoozeUntilIso: String? = null,
        val expectNotify: Boolean,
        val expectState: String,
        val expectNagCount: Int,
        val expectNextFireIso: String? = null,
    )

    @Serializable
    private data class SnoozeTonightCase(
        val name: String,
        val nowIso: String,
        val timezone: String,
        val expectedIso: String,
    )

    private val json = Json { ignoreUnknownKeys = true }

    private fun isoToMs(iso: String): Long = OffsetDateTime.parse(iso).toInstant().toEpochMilli()

    private fun loadVectors(): NagVectorsFile {
        val file = HlcVectorTest.resolveSpecFile("vectors/nag_policy_vectors.json")
        return json.decodeFromString(file.readText(Charsets.UTF_8))
    }

    @Test
    fun stateTransitionGoldenVectors() {
        val vectors = loadVectors()
        assertTrue(vectors.stateTransitionCases.isNotEmpty())
        for (case in vectors.stateTransitionCases) {
            val scheduledAtMs = isoToMs(case.scheduledAtIso)
            val task = Task(
                id = "task-${case.name}",
                title = case.name,
                triggerType = TriggerType.ONCE,
                dueAtMs = scheduledAtMs,
                ackMode = AckMode.fromWireName(case.ackMode),
                nagPolicy = case.nagPolicy,
            )
            var occurrence = Occurrence(
                id = RecurrenceEngine.makeOccurrenceId(task.id, task.triggerType, scheduledAtMs),
                taskId = task.id,
                scheduledAtMs = scheduledAtMs,
                state = OccurrenceState.PENDING,
                nextFireAtMs = scheduledAtMs,
            )

            case.steps.forEachIndexed { idx, step ->
                val atMs = isoToMs(step.atIso)
                val result = when (step.op) {
                    "fire" -> ReminderStateMachine.onFire(occurrence, task, atMs)
                    "snooze" -> ReminderStateMachine.onSnooze(
                        occurrence = occurrence,
                        snoozeUntilMs = isoToMs(requireNotNull(step.snoozeUntilIso)),
                        atMs = atMs,
                    )
                    "done" -> ReminderStateMachine.onDone(occurrence, task, atMs)
                    "skip" -> ReminderStateMachine.onSkip(occurrence, task, atMs)
                    "reopen" -> ReminderStateMachine.onReopen(occurrence, task, atMs)
                    else -> error("Unsupported op '${step.op}' in ${case.name}")
                }
                occurrence = result.occurrence
                val prefix = "case=${case.name} step=$idx (${step.op})"
                assertEquals("$prefix shouldNotify", step.expectNotify, result.shouldNotify)
                assertEquals("$prefix state", OccurrenceState.fromWireName(step.expectState), occurrence.state)
                assertEquals("$prefix nagCount", step.expectNagCount, occurrence.nagCount)
                assertEquals("$prefix nextFireAtMs", step.expectNextFireIso?.let(::isoToMs), occurrence.nextFireAtMs)
            }
        }
    }

    @Test
    fun snoozeTonightGoldenVectors() {
        val vectors = loadVectors()
        assertTrue(vectors.snoozeTonightCases.isNotEmpty())
        for (case in vectors.snoozeTonightCases) {
            val actual = ReminderStateMachine.computeSnoozeTonightMs(
                nowMs = isoToMs(case.nowIso),
                timezone = case.timezone,
            )
            assertEquals("snoozeTonightCase=${case.name}", isoToMs(case.expectedIso), actual)
        }
    }

    @Test
    fun deadlineLeadRemindersFireBeforeDueThenTransitionOnDue() {
        val dueMs = isoToMs("2026-12-10T18:00:00+08:00")
        val task = Task(
            id = "deadline-1",
            title = "提交年度报告",
            triggerType = TriggerType.DEADLINE,
            dueAtMs = dueMs,
            leadReminders = listOf(1440, 120),
            ackMode = AckMode.CONFIRM,
            nagPolicy = NagPolicy(intervalMinutes = 10, maxCount = 3, graceMinutes = 120),
        )
        var occ = Occurrence(
            id = RecurrenceEngine.makeOccurrenceId(task.id, task.triggerType, dueMs),
            taskId = task.id,
            scheduledAtMs = dueMs,
            state = OccurrenceState.PENDING,
            nextFireAtMs = dueMs - 1440 * 60_000L,
        )

        // Lead 1: 1 day before
        val r1 = ReminderStateMachine.onFire(occ, task, dueMs - 1440 * 60_000L)
        occ = r1.occurrence
        assertTrue(r1.shouldNotify)
        assertTrue(r1.isLeadReminder)
        assertEquals(1440, r1.firedLeadMinutes)
        assertEquals(OccurrenceState.PENDING, occ.state)
        assertEquals(0, occ.nagCount)
        assertEquals(dueMs - 120 * 60_000L, occ.nextFireAtMs)

        // Lead 2: 2 hours before
        val r2 = ReminderStateMachine.onFire(occ, task, dueMs - 120 * 60_000L)
        occ = r2.occurrence
        assertTrue(r2.shouldNotify)
        assertTrue(r2.isLeadReminder)
        assertEquals(120, r2.firedLeadMinutes)
        assertEquals(OccurrenceState.PENDING, occ.state)
        assertEquals(dueMs, occ.nextFireAtMs)

        // Final due fire enters normal confirm nag cycle
        val r3 = ReminderStateMachine.onFire(occ, task, dueMs)
        occ = r3.occurrence
        assertTrue(r3.shouldNotify)
        assertEquals(false, r3.isLeadReminder)
        assertEquals(OccurrenceState.FIRED, occ.state)
        assertEquals(1, occ.nagCount)
        assertEquals(dueMs + 10 * 60_000L, occ.nextFireAtMs)
    }
}
