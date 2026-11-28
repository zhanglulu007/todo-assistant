package com.todoassistant.domain

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class HlcVectorTest {

    @Serializable
    private data class HlcVectorsFile(
        val version: Int,
        val formatCases: List<FormatCase>,
        val orderingCases: List<OrderingCase>,
        val sequenceCases: List<SequenceCase>,
    )

    @Serializable
    private data class FormatCase(
        val name: String,
        val physicalMs: Long,
        val counter: Int,
        val deviceId: String,
        val expected: String,
    )

    @Serializable
    private data class OrderingCase(
        val name: String,
        val a: String,
        val b: String,
        val expectedSign: Int,
    )

    @Serializable
    private data class SequenceCase(
        val name: String,
        val deviceId: String,
        val initialPhysicalMs: Long,
        val initialCounter: Int,
        val steps: List<SequenceStep>,
    )

    @Serializable
    private data class SequenceStep(
        val op: String,
        val nowMs: Long,
        val remoteHlc: String? = null,
        val expected: String,
    )

    private val json = Json { ignoreUnknownKeys = true }

    private fun loadVectors(): HlcVectorsFile {
        val file = resolveSpecFile("vectors/hlc_vectors.json")
        return json.decodeFromString(file.readText(Charsets.UTF_8))
    }

    @Test
    fun formatAndParseGoldenVectors() {
        val vectors = loadVectors()
        assertTrue(vectors.formatCases.isNotEmpty())
        for (case in vectors.formatCases) {
            val formatted = HlcClock.format(case.physicalMs, case.counter, case.deviceId)
            assertEquals("formatCase=${case.name}", case.expected, formatted)

            val parsed = HlcClock.parse(formatted)
            assertEquals("parse.physicalMs ${case.name}", case.physicalMs, parsed.physicalMs)
            assertEquals("parse.counter ${case.name}", case.counter, parsed.counter)
            assertEquals("parse.deviceId ${case.name}", case.deviceId, parsed.deviceId)
        }
    }

    @Test
    fun orderingGoldenVectors() {
        val vectors = loadVectors()
        assertTrue(vectors.orderingCases.isNotEmpty())
        for (case in vectors.orderingCases) {
            val actualSign = Integer.signum(HlcClock.compare(case.a, case.b))
            assertEquals("orderingCase=${case.name}", case.expectedSign, actualSign)
            assertEquals("reverse ${case.name}", -case.expectedSign, Integer.signum(HlcClock.compare(case.b, case.a)))
        }
    }

    @Test
    fun sequenceGoldenVectors() {
        val vectors = loadVectors()
        assertTrue(vectors.sequenceCases.isNotEmpty())
        for (case in vectors.sequenceCases) {
            val clock = HlcClock(
                deviceId = case.deviceId,
                initialPhysicalMs = case.initialPhysicalMs,
                initialCounter = case.initialCounter,
            )
            case.steps.forEachIndexed { index, step ->
                val actual = when (step.op) {
                    "tick" -> clock.tick(step.nowMs)
                    "receive" -> clock.receive(requireNotNull(step.remoteHlc), step.nowMs)
                    else -> error("Unsupported op '${step.op}' in ${case.name}")
                }
                assertEquals("sequence=${case.name} step=$index (${step.op})", step.expected, actual)
            }
        }
    }

    @Test
    fun seedFromExistingAdvancesStateMonotonically() {
        val deviceId = "0192f0c4-6f1e-7c3a-9b2d-4a5e6f708192"
        val clock = HlcClock(deviceId = deviceId)
        clock.seedFromExisting("001764316805000-000A-0192f0c4-6f1e-7c3a-9b2d-4a5e6f708199")
        val next = clock.tick(1764316800000L)
        assertEquals("001764316805000-000B-$deviceId", next)
    }

    companion object {
        fun resolveSpecFile(relativePath: String): File {
            val candidates = listOf(
                File("../../spec/$relativePath"),
                File("../spec/$relativePath"),
                File("spec/$relativePath"),
            )
            return candidates.firstOrNull { it.isFile }
                ?: error("Could not find spec/$relativePath from cwd=${File(".").absolutePath}")
        }
    }
}
