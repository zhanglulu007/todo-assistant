package com.todoassistant.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random
import java.util.UUID

class UuidV7Test {

    private val uuidV7Regex = Regex(
        "^[0-9a-f]{8}-[0-9a-f]{4}-7[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$",
    )

    @Test
    fun generatedUuidMatchesRfc9562FormatVersionAndVariant() {
        val fixedTs = 1764316800123L
        val generator = UuidV7Generator(clockMs = { fixedTs }, random = Random(42L))

        repeat(100) {
            val id = generator.nextString()
            assertTrue("UUID '$id' does not match RFC 9562 v7 regex", uuidV7Regex.matches(id))

            val parsed = UUID.fromString(id)
            assertEquals(7, parsed.version())
            assertEquals(2, parsed.variant())
            assertEquals(fixedTs, UuidV7Generator.extractTimestampMs(id))
        }
    }

    @Test
    fun monotonicWithinSameMillisecondIncludingCounterOverflow() {
        val fixedTs = 1764316800000L
        val generator = UuidV7Generator(clockMs = { fixedTs }, random = Random(1234L))

        // Generate > 4096 IDs in the exact same millisecond to exercise both counter increment
        // and 12-bit counter overflow carry into timestamp.
        val generated = List(5_000) { generator.nextString() }

        for (i in 1 until generated.size) {
            assertTrue(
                "Expected strictly increasing order at index $i: ${generated[i - 1]} < ${generated[i]}",
                generated[i - 1] < generated[i],
            )
        }
        assertEquals(generated.size, generated.toSet().size)
    }

    @Test
    fun remainsStrictlyMonotonicWhenClockMovesBackward() {
        val timestamps = longArrayOf(1764316805000L, 1764316804900L, 1764316800000L, 1764316806000L)
        var idx = 0
        val generator = UuidV7Generator(
            clockMs = { timestamps[idx.coerceAtMost(timestamps.lastIndex)].also { idx++ } },
            random = Random(99L),
        )

        val ids = List(4) { generator.nextString() }
        for (i in 1 until ids.size) {
            assertTrue(
                "Expected monotonic order across backward clock jump: ${ids[i - 1]} < ${ids[i]}",
                ids[i - 1] < ids[i],
            )
        }
        assertEquals(1764316805000L, UuidV7Generator.extractTimestampMs(ids[0]))
        assertEquals(1764316805000L, UuidV7Generator.extractTimestampMs(ids[1]))
        assertEquals(1764316805000L, UuidV7Generator.extractTimestampMs(ids[2]))
        assertEquals(1764316806000L, UuidV7Generator.extractTimestampMs(ids[3]))
    }

    @Test
    fun defaultSingletonGeneratesUniqueMonotonicIds() {
        val ids = List(1_000) { UuidV7.generate() }
        assertEquals(1_000, ids.toSet().size)
        for (i in 1 until ids.size) {
            assertTrue(uuidV7Regex.matches(ids[i]))
            assertTrue(ids[i - 1] < ids[i])
        }
    }
}
