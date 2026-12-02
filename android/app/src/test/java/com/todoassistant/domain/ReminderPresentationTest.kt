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
}
