package com.todoassistant.domain

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.time.Instant
import java.time.OffsetDateTime

class RecurrenceVectorTest {

    @Serializable
    private data class RecurrenceVectorsFile(
        val version: Int,
        val occurrenceIdCases: List<OccurrenceIdCase>,
        val expandCases: List<ExpandCase>,
        val intervalNextCases: List<IntervalNextCase>,
        val deadlineLeadCases: List<DeadlineLeadCase>,
    )

    @Serializable
    private data class OccurrenceIdCase(
        val name: String,
        val taskId: String,
        val triggerType: String,
        val scheduledAtIso: String? = null,
        val expectedId: String,
    )

    @Serializable
    private data class TaskVectorSpec(
        val triggerType: String,
        val dueAtIso: String? = null,
        val rrule: String? = null,
        val intervalDays: Int? = null,
        val timerMinutes: Int? = null,
        val lunarMonth: Int? = null,
        val lunarDay: Int? = null,
        val lunarIsLeap: Boolean = false,
        val timeOfDayMinutes: Int? = null,
        val timezone: String = "Asia/Shanghai",
    )

    @Serializable
    private data class ExpandCase(
        val name: String,
        val task: TaskVectorSpec,
        val windowStartIso: String,
        val windowEndIso: String,
        val expectedIso: List<String>,
    )

    @Serializable
    private data class IntervalNextCase(
        val name: String,
        val intervalDays: Int,
        val timeOfDayMinutes: Int?,
        val timezone: String,
        val completedAtIso: String,
        val expectedNextIso: String,
    )

    @Serializable
    private data class DeadlineLeadCase(
        val name: String,
        val dueAtIso: String,
        val leadRemindersMinutes: List<Int>,
        val expectedFireIso: List<String>,
    )

    private val json = Json { ignoreUnknownKeys = true }

    private fun isoToMs(iso: String): Long = OffsetDateTime.parse(iso).toInstant().toEpochMilli()

    private fun loadVectors(): RecurrenceVectorsFile {
        val file = HlcVectorTest.resolveSpecFile("vectors/recurrence_vectors.json")
        return json.decodeFromString(file.readText(Charsets.UTF_8))
    }

    private fun loadHolidayCalendar(): HolidayCalendar {
        val file = HlcVectorTest.resolveSpecFile("holidays_cn.json")
        return HolidayCalendar.fromJson(file.readText(Charsets.UTF_8))
    }

    @Test
    fun bundledHolidaysAssetMatchesSpecExactly() {
        val specFile = HlcVectorTest.resolveSpecFile("holidays_cn.json")
        val assetCandidates = listOf(
            File("src/main/assets/holidays_cn.json"),
            File("app/src/main/assets/holidays_cn.json"),
            File("android/app/src/main/assets/holidays_cn.json"),
        )
        val assetFile = assetCandidates.firstOrNull { it.isFile }
            ?: error("Could not find Android holidays_cn.json asset from cwd=${File(".").absolutePath}")

        assertEquals(
            "android/app/src/main/assets/holidays_cn.json drifted from spec/holidays_cn.json!",
            specFile.readText(Charsets.UTF_8).replace("\r\n", "\n"),
            assetFile.readText(Charsets.UTF_8).replace("\r\n", "\n"),
        )
    }

    @Test
    fun occurrenceIdGoldenVectors() {
        val vectors = loadVectors()
        assertTrue(vectors.occurrenceIdCases.isNotEmpty())
        for (case in vectors.occurrenceIdCases) {
            val actual = RecurrenceEngine.makeOccurrenceId(
                taskId = case.taskId,
                triggerType = TriggerType.fromWireName(case.triggerType),
                scheduledAtMs = case.scheduledAtIso?.let(::isoToMs),
            )
            assertEquals("occurrenceIdCase=${case.name}", case.expectedId, actual)
        }
    }

    @Test
    fun expandGoldenVectors() {
        val vectors = loadVectors()
        val holidays = loadHolidayCalendar()
        assertTrue(vectors.expandCases.isNotEmpty())
        for (case in vectors.expandCases) {
            val task = Task(
                id = "vector-${case.name}",
                title = case.name,
                triggerType = TriggerType.fromWireName(case.task.triggerType),
                dueAtMs = case.task.dueAtIso?.let(::isoToMs),
                rrule = case.task.rrule,
                intervalDays = case.task.intervalDays,
                timerMinutes = case.task.timerMinutes,
                lunarMonth = case.task.lunarMonth,
                lunarDay = case.task.lunarDay,
                lunarIsLeap = case.task.lunarIsLeap,
                timeOfDayMinutes = case.task.timeOfDayMinutes,
                timezone = case.task.timezone,
            )
            val actual = RecurrenceEngine.expand(
                task = task,
                windowStartMs = isoToMs(case.windowStartIso),
                windowEndMs = isoToMs(case.windowEndIso),
                holidays = holidays,
            )
            val expected = case.expectedIso.map(::isoToMs)
            assertEquals(
                "expandCase=${case.name}\nactual=${actual.map { Instant.ofEpochMilli(it) }}\nexpected=${expected.map { Instant.ofEpochMilli(it) }}",
                expected,
                actual,
            )
        }
    }

    @Test
    fun intervalNextGoldenVectors() {
        val vectors = loadVectors()
        assertTrue(vectors.intervalNextCases.isNotEmpty())
        for (case in vectors.intervalNextCases) {
            val actual = RecurrenceEngine.computeNextIntervalMs(
                intervalDays = case.intervalDays,
                timeOfDayMinutes = case.timeOfDayMinutes,
                timezone = case.timezone,
                completedAtMs = isoToMs(case.completedAtIso),
            )
            assertEquals("intervalNextCase=${case.name}", isoToMs(case.expectedNextIso), actual)
        }
    }

    @Test
    fun deadlineLeadGoldenVectors() {
        val vectors = loadVectors()
        assertTrue(vectors.deadlineLeadCases.isNotEmpty())
        for (case in vectors.deadlineLeadCases) {
            val actual = RecurrenceEngine.computeDeadlineFireTimes(
                dueAtMs = isoToMs(case.dueAtIso),
                leadRemindersMinutes = case.leadRemindersMinutes,
            )
            val expected = case.expectedFireIso.map(::isoToMs)
            assertEquals("deadlineLeadCase=${case.name}", expected, actual)
        }
    }

    @Test
    fun timerDueMsAlignsToWholeSeconds() {
        val start = 1764316800789L
        val expected = 1764316800000L + 45 * 60_000L
        assertEquals(expected, RecurrenceEngine.computeTimerDueMs(start, 45))
    }
}
