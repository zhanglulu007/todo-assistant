package com.todoassistant.ui.editor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Verifies E-04: `TaskEditorRruleCodec` preserves advanced RFC 5545 RRULEs (`UNTIL`, `BYSETPOS`,
 * ordinal `BYDAY=2SU` / `-1FR`) losslessly unless explicitly modified, while cleanly round-tripping
 * standard editor rules.
 */
class EditorRruleRoundTripTest {

    @Test
    fun `unsupported RFC 5545 rules are detected and preserved verbatim when unedited`() {
        val advancedRules = listOf(
            "FREQ=MONTHLY;BYDAY=2SU",
            "FREQ=MONTHLY;BYDAY=-1FR",
            "FREQ=WEEKLY;BYDAY=MO,WE;UNTIL=20261231T235959Z",
            "FREQ=MONTHLY;BYDAY=MO,TU,WE,TH,FR;BYSETPOS=-1",
            "FREQ=MONTHLY;BYMONTHDAY=1,15",
        )

        for (raw in advancedRules) {
            val parsed = TaskEditorRruleCodec.parse(raw, defaultMonthDay = 10)
            assertTrue("Expected unsupported flag for $raw", parsed.hasUnsupportedFeatures)
            assertEquals(raw, parsed.rawOriginal)

            val rebuilt = TaskEditorRruleCodec.build(
                frequency = parsed.frequency,
                interval = parsed.interval,
                weekdays = parsed.weekdays,
                monthDay = parsed.monthDay,
                count = parsed.count,
                preserveRawOriginal = parsed.rawOriginal,
            )
            assertEquals("Unedited advanced rule must round-trip losslessly", raw, rebuilt)
        }
    }

    @Test
    fun `standard weekly, monthly last-day, daily with count rules round-trip cleanly`() {
        val weekly = TaskEditorRruleCodec.parse("FREQ=WEEKLY;INTERVAL=2;BYDAY=MO,WE,FR", defaultMonthDay = 1)
        assertFalse(weekly.hasUnsupportedFeatures)
        assertEquals(RruleFrequency.WEEKLY, weekly.frequency)
        assertEquals(2, weekly.interval)
        assertEquals(setOf(RruleWeekday.MO, RruleWeekday.WE, RruleWeekday.FR), weekly.weekdays)
        assertNull(weekly.count)
        assertEquals(
            "FREQ=WEEKLY;INTERVAL=2;BYDAY=MO,WE,FR",
            TaskEditorRruleCodec.build(weekly.frequency, weekly.interval, weekly.weekdays, weekly.monthDay, weekly.count),
        )

        val monthlyLast = TaskEditorRruleCodec.parse("FREQ=MONTHLY;BYMONTHDAY=-1", defaultMonthDay = 5)
        assertFalse(monthlyLast.hasUnsupportedFeatures)
        assertEquals(-1, monthlyLast.monthDay)
        assertEquals(
            "FREQ=MONTHLY;BYMONTHDAY=-1",
            TaskEditorRruleCodec.build(
                monthlyLast.frequency,
                monthlyLast.interval,
                monthlyLast.weekdays,
                monthlyLast.monthDay,
                monthlyLast.count,
            ),
        )

        val dailyCount = TaskEditorRruleCodec.parse("FREQ=DAILY;COUNT=14", defaultMonthDay = 1)
        assertFalse(dailyCount.hasUnsupportedFeatures)
        assertEquals(14, dailyCount.count)
        assertEquals(
            "FREQ=DAILY;COUNT=14",
            TaskEditorRruleCodec.build(
                dailyCount.frequency,
                dailyCount.interval,
                dailyCount.weekdays,
                dailyCount.monthDay,
                dailyCount.count,
            ),
        )
    }

    @Test
    fun `modifying an unsupported rule clears preservation and emits clean new rule`() {
        val parsed = TaskEditorRruleCodec.parse("FREQ=MONTHLY;BYDAY=2SU", defaultMonthDay = 15)
        assertTrue(parsed.hasUnsupportedFeatures)

        val replaced = TaskEditorRruleCodec.build(
            frequency = RruleFrequency.WEEKLY,
            interval = 1,
            weekdays = setOf(RruleWeekday.SU),
            monthDay = 15,
            count = null,
            preserveRawOriginal = null,
        )
        assertEquals("FREQ=WEEKLY;BYDAY=SU", replaced)
    }
}
