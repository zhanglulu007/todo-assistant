package com.todoassistant.domain

import com.todoassistant.domain.ai.AiActionRisk
import com.todoassistant.domain.ai.AiOperationKind
import com.todoassistant.domain.ai.OfflineNaturalLanguageParser
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.OffsetDateTime

class NlParserVectorTest {

    @Serializable
    private data class NlVectorsFile(
        val version: Int,
        val referenceNowIso: String,
        val timezone: String,
        val existingTimerTitles: List<String> = emptyList(),
        val offlineParseCases: List<OfflineParseCase>,
        val toolCallNormalizationCases: List<ToolCallNormalizationCase>,
    )

    @Serializable
    private data class ExpectedOp(
        val kind: String,
        val risk: String? = null,
        val title: String? = null,
        val triggerType: String? = null,
        val dueAtIso: String? = null,
        val rrule: String? = null,
        val intervalDays: Int? = null,
        val timerMinutes: Int? = null,
        val timeOfDayMinutes: Int? = null,
        val leadReminders: List<Int>? = null,
        val lunarMonth: Int? = null,
        val lunarDay: Int? = null,
        val lunarIsLeap: Boolean? = null,
        val ackMode: String? = null,
        val calendarMode: String? = null,
        val tags: List<String>? = null,
        val taskTitleHint: String? = null,
        val action: String? = null,
        val snoozeMinutes: Int? = null,
        val snoozeUntilIso: String? = null,
        val preset: String? = null,
        val scope: String? = null,
        val keyword: String? = null,
        val daysAhead: Int? = null,
    )

    @Serializable
    private data class OfflineParseCase(
        val id: String,
        val input: String,
        val expectedOperations: List<ExpectedOp>,
    )

    @Serializable
    private data class ToolCallNormalizationCase(
        val id: String,
        val toolName: String,
        val argumentsJson: String,
        val expected: ExpectedOp,
    )

    private val json = Json { ignoreUnknownKeys = true }

    private fun loadVectors(): NlVectorsFile {
        val file = HlcVectorTest.resolveSpecFile("vectors/nl_parser_vectors.json")
        return json.decodeFromString(file.readText(Charsets.UTF_8))
    }

    @Test
    fun offlineParseGoldenVectorsPass100Percent() {
        val vectors = loadVectors()
        assertEquals("Expected all 34 golden offline parse cases", 34, vectors.offlineParseCases.size)
        val nowMs = OffsetDateTime.parse(vectors.referenceNowIso).toInstant().toEpochMilli()

        for (case in vectors.offlineParseCases) {
            val plan = OfflineNaturalLanguageParser.parse(
                inputText = case.input,
                nowMs = nowMs,
                timezone = vectors.timezone,
                existingTimerTitles = vectors.existingTimerTitles,
                defaultAckMode = AckMode.NOTIFY,
                defaultCalendarMode = CalendarMode.DISPLAY,
            )

            assertTrue("case=${case.id} must report usedOfflineFallback=true", plan.usedOfflineFallback)
            assertEquals(
                "case=${case.id} input=\"${case.input}\" opCount mismatch; actual=${plan.operations}",
                case.expectedOperations.size,
                plan.operations.size,
            )

            case.expectedOperations.forEachIndexed { idx, expected ->
                val actual = plan.operations[idx]
                assertExpectedOp("offlineCase=${case.id}[$idx]", expected, actual)
            }
        }
    }

    @Test
    fun toolCallNormalizationGoldenVectorsPass100Percent() {
        val vectors = loadVectors()
        assertEquals("Expected all 3 tool call normalization cases", 3, vectors.toolCallNormalizationCases.size)

        for (case in vectors.toolCallNormalizationCases) {
            val actual = OfflineNaturalLanguageParser.normalizeToolCall(
                toolName = case.toolName,
                argumentsJson = case.argumentsJson,
                defaultAckMode = AckMode.NOTIFY,
                defaultCalendarMode = CalendarMode.DISPLAY,
            )
            assertNotNull("toolCase=${case.id} must produce non-null operation", actual)
            assertExpectedOp("toolCase=${case.id}", case.expected, actual!!)
        }
    }

    @Test
    fun voiceStyleChineseNumeralsAndEdgeCases() {
        val nowMs = OffsetDateTime.parse("2026-11-29T10:00:00+08:00").toInstant().toEpochMilli()

        // Typical ASR output with Chinese numerals
        val plan = OfflineNaturalLanguageParser.parse(
            inputText = "每周三晚上八点倒垃圾，需要确认",
            nowMs = nowMs,
            timezone = "Asia/Shanghai",
            existingTimerTitles = listOf("洗衣服"),
        )
        assertEquals(1, plan.operations.size)
        val op = plan.operations.first()
        assertEquals(AiOperationKind.CREATE_TASK, op.kind)
        assertEquals("倒垃圾", op.title)
        assertEquals(TriggerType.RRULE, op.triggerType)
        assertEquals("FREQ=WEEKLY;BYDAY=WE", op.rrule)
        assertEquals("2026-12-02T20:00:00+08:00", op.dueAtIso)
        assertEquals(1200, op.timeOfDayMinutes)
        assertEquals(AckMode.CONFIRM, op.ackMode)

        // Blank input produces zero operations safely
        val emptyPlan = OfflineNaturalLanguageParser.parse(
            inputText = "   \n\t  ",
            nowMs = nowMs,
            timezone = "Asia/Shanghai",
        )
        assertTrue(emptyPlan.operations.isEmpty())

        // Snooze to explicit clock time produces snoozeUntilIso
        val snoozePlan = OfflineNaturalLanguageParser.parse(
            inputText = "把开会推到明天下午3点",
            nowMs = nowMs,
            timezone = "Asia/Shanghai",
        )
        assertEquals(1, snoozePlan.operations.size)
        assertEquals(AiOperationKind.SNOOZE_OCCURRENCE, snoozePlan.operations.first().kind)
        assertEquals("开会", snoozePlan.operations.first().taskTitleHint)
        assertEquals("2026-11-30T15:00:00+08:00", snoozePlan.operations.first().snoozeUntilIso)
    }

    private fun assertExpectedOp(
        label: String,
        expected: ExpectedOp,
        actual: com.todoassistant.domain.ai.AiOperation,
    ) {
        assertEquals("$label kind", expected.kind, actual.kind.wireName)
        expected.risk?.let { assertEquals("$label risk", AiActionRisk.fromWireName(it), actual.risk) }
        expected.title?.let { assertEquals("$label title", it, actual.title) }
        expected.triggerType?.let { assertEquals("$label triggerType", it, actual.triggerType?.wireName) }
        expected.dueAtIso?.let { assertEquals("$label dueAtIso", it, actual.dueAtIso) }
        expected.rrule?.let { assertEquals("$label rrule", it, actual.rrule) }
        expected.intervalDays?.let { assertEquals("$label intervalDays", it, actual.intervalDays) }
        expected.timerMinutes?.let { assertEquals("$label timerMinutes", it, actual.timerMinutes) }
        expected.timeOfDayMinutes?.let { assertEquals("$label timeOfDayMinutes", it, actual.timeOfDayMinutes) }
        expected.leadReminders?.let { assertEquals("$label leadReminders", it, actual.leadReminders) }
        expected.lunarMonth?.let { assertEquals("$label lunarMonth", it, actual.lunarMonth) }
        expected.lunarDay?.let { assertEquals("$label lunarDay", it, actual.lunarDay) }
        expected.lunarIsLeap?.let { assertEquals("$label lunarIsLeap", it, actual.lunarIsLeap) }
        expected.ackMode?.let { assertEquals("$label ackMode", it, actual.ackMode?.wireName) }
        expected.calendarMode?.let { assertEquals("$label calendarMode", it, actual.calendarMode?.wireName) }
        expected.tags?.let { assertEquals("$label tags", it, actual.tags) }
        expected.taskTitleHint?.let { assertEquals("$label taskTitleHint", it, actual.taskTitleHint) }
        expected.action?.let { assertEquals("$label action", it, actual.action) }
        expected.snoozeMinutes?.let { assertEquals("$label snoozeMinutes", it, actual.snoozeMinutes) }
        expected.snoozeUntilIso?.let { assertEquals("$label snoozeUntilIso", it, actual.snoozeUntilIso) }
        expected.preset?.let { assertEquals("$label preset", it, actual.preset) }
        expected.scope?.let { assertEquals("$label scope", it, actual.scope) }
        expected.keyword?.let { assertEquals("$label keyword", it, actual.keyword) }
        expected.daysAhead?.let { assertEquals("$label daysAhead", it, actual.daysAhead) }
    }
}
