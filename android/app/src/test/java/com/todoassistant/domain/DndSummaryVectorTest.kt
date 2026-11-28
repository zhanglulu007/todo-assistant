package com.todoassistant.domain

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.OffsetDateTime

class DndSummaryVectorTest {

    @Serializable
    private data class DndSummaryVectorsFile(
        val version: Int,
        val quietHoursCases: List<QuietHoursCase>,
        val suppressionCases: List<SuppressionCase>,
        val digestScheduleCases: List<DigestScheduleCase>,
    )

    @Serializable
    private data class QuietHoursCase(
        val name: String,
        val policy: QuietHoursPolicy,
        val timezone: String,
        val nowIso: String,
        val expectInQuietHours: Boolean,
        val expectQuietEndIso: String,
    )

    @Serializable
    private data class SuppressionCase(
        val name: String,
        val policy: QuietHoursPolicy,
        val timezone: String,
        val nowIso: String,
        val ackMode: String,
        val isLeadReminder: Boolean,
        val expectSuppress: Boolean,
    )

    @Serializable
    private data class DigestScheduleCase(
        val name: String,
        val timezone: String,
        val summaryTimeMinutes: Int,
        val lastDigestDateIso: String? = null,
        val nowIso: String,
        val expectDueNow: Boolean,
        val expectNextFireIso: String,
    )

    private val json = Json { ignoreUnknownKeys = true }

    private fun isoToMs(iso: String): Long = OffsetDateTime.parse(iso).toInstant().toEpochMilli()

    private fun loadVectors(): DndSummaryVectorsFile {
        val file = HlcVectorTest.resolveSpecFile("vectors/dnd_summary_vectors.json")
        return json.decodeFromString(file.readText(Charsets.UTF_8))
    }

    @Test
    fun quietHoursGoldenVectors() {
        val vectors = loadVectors()
        assertEquals(8, vectors.quietHoursCases.size)
        for (case in vectors.quietHoursCases) {
            val nowMs = isoToMs(case.nowIso)
            val actualQuiet = QuietHoursEngine.isInQuietHours(
                nowMs = nowMs,
                timezone = case.timezone,
                policy = case.policy,
            )
            assertEquals("quietHoursCase.isInQuietHours=${case.name}", case.expectInQuietHours, actualQuiet)

            val actualEndMs = QuietHoursEngine.computeQuietHoursEndMs(
                nowMs = nowMs,
                timezone = case.timezone,
                policy = case.policy,
            )
            assertEquals(
                "quietHoursCase.computeQuietHoursEndMs=${case.name}",
                isoToMs(case.expectQuietEndIso),
                actualEndMs,
            )
        }
    }

    @Test
    fun suppressionGoldenVectors() {
        val vectors = loadVectors()
        assertEquals(5, vectors.suppressionCases.size)
        for (case in vectors.suppressionCases) {
            val actual = QuietHoursEngine.shouldSuppressNotification(
                nowMs = isoToMs(case.nowIso),
                timezone = case.timezone,
                ackMode = AckMode.fromWireName(case.ackMode),
                isLeadReminder = case.isLeadReminder,
                policy = case.policy,
            )
            assertEquals("suppressionCase=${case.name}", case.expectSuppress, actual)
        }
    }

    @Test
    fun digestScheduleGoldenVectors() {
        val vectors = loadVectors()
        assertEquals(4, vectors.digestScheduleCases.size)
        for (case in vectors.digestScheduleCases) {
            val nowMs = isoToMs(case.nowIso)
            val actualDue = QuietHoursEngine.isDigestDueNow(
                nowMs = nowMs,
                timezone = case.timezone,
                summaryTimeMinutes = case.summaryTimeMinutes,
                lastDigestDateIso = case.lastDigestDateIso,
            )
            assertEquals("digestCase.isDigestDueNow=${case.name}", case.expectDueNow, actualDue)

            val actualNextMs = QuietHoursEngine.computeNextDigestFireMs(
                nowMs = nowMs,
                timezone = case.timezone,
                summaryTimeMinutes = case.summaryTimeMinutes,
                lastDigestDateIso = case.lastDigestDateIso,
            )
            assertEquals(
                "digestCase.computeNextDigestFireMs=${case.name}",
                isoToMs(case.expectNextFireIso),
                actualNextMs,
            )
        }
    }

    @Test
    fun formatLocalDateIsoUsesTargetTimezone() {
        val ms = isoToMs("2026-12-01T23:30:00+08:00")
        assertEquals("2026-12-01", QuietHoursEngine.formatLocalDateIso(ms, "Asia/Shanghai"))
        assertEquals("2026-12-01", QuietHoursEngine.formatLocalDateIso(ms, "UTC"))
        val earlyMorningShanghai = isoToMs("2026-12-02T01:30:00+08:00")
        assertEquals("2026-12-02", QuietHoursEngine.formatLocalDateIso(earlyMorningShanghai, "Asia/Shanghai"))
        assertEquals("2026-12-01", QuietHoursEngine.formatLocalDateIso(earlyMorningShanghai, "UTC"))
    }
}
