package com.todoassistant.domain

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SyncMergeVectorTest {

    @Serializable
    private data class MergeVectorsFile(
        val version: Int,
        val digestCases: List<DigestCase>,
        val lwwDecisionCases: List<LwwDecisionCase>,
    )

    @Serializable
    private data class DigestRowJson(
        val id: String,
        val hlc: String,
        val deleted: Boolean,
    )

    @Serializable
    private data class DigestTaskTagJson(
        val taskId: String,
        val tagId: String,
        val hlc: String,
        val deleted: Boolean,
    )

    @Serializable
    private data class DigestActionLogJson(
        val id: String,
    )

    @Serializable
    private data class DigestCase(
        val name: String,
        val tasks: List<DigestRowJson>,
        val occurrences: List<DigestRowJson>,
        val tags: List<DigestRowJson>,
        val taskTags: List<DigestTaskTagJson>,
        val actionLogs: List<DigestActionLogJson>,
        val expectedCanonical: String,
        val expectedDigestHex: String,
    )

    @Serializable
    private data class LwwDecisionCase(
        val name: String,
        val localHlc: String? = null,
        val remoteHlc: String,
        val expectedAction: String,
    )

    private val json = Json { ignoreUnknownKeys = true }

    private fun loadVectors(): MergeVectorsFile {
        val file = HlcVectorTest.resolveSpecFile("vectors/sync_merge_vectors.json")
        return json.decodeFromString(file.readText(Charsets.UTF_8))
    }

    @Test
    fun canonicalDigestGoldenVectors() {
        val vectors = loadVectors()
        assertTrue(vectors.digestCases.isNotEmpty())
        for (case in vectors.digestCases) {
            val tasks = case.tasks.map { DigestRecordRow(it.id, it.hlc, it.deleted) }
            val occurrences = case.occurrences.map { DigestRecordRow(it.id, it.hlc, it.deleted) }
            val tags = case.tags.map { DigestRecordRow(it.id, it.hlc, it.deleted) }
            val taskTags = case.taskTags.map { DigestTaskTagRow(it.taskId, it.tagId, it.hlc, it.deleted) }
            val actionLogs = case.actionLogs.map { it.id }

            val canonical = SyncDigest.buildCanonicalString(
                tasks = tasks,
                occurrences = occurrences,
                tags = tags,
                taskTags = taskTags,
                actionLogs = actionLogs,
            )
            assertEquals("canonical ${case.name}", case.expectedCanonical, canonical)

            val digest = SyncDigest.compute(
                tasks = tasks,
                occurrences = occurrences,
                tags = tags,
                taskTags = taskTags,
                actionLogs = actionLogs,
            )
            assertEquals("digest ${case.name}", case.expectedDigestHex, digest)

            // Reversed input order must yield identical canonical string & digest (commutativity).
            val reversedDigest = SyncDigest.compute(
                tasks = tasks.reversed(),
                occurrences = occurrences.reversed(),
                tags = tags.reversed(),
                taskTags = taskTags.reversed(),
                actionLogs = actionLogs.reversed(),
            )
            assertEquals("orderIndependent ${case.name}", case.expectedDigestHex, reversedDigest)
        }
    }

    @Test
    fun lwwDecisionGoldenVectors() {
        val vectors = loadVectors()
        assertTrue(vectors.lwwDecisionCases.isNotEmpty())
        for (case in vectors.lwwDecisionCases) {
            val expectedApply = when (case.expectedAction) {
                "apply" -> true
                "ignore" -> false
                else -> error("Unexpected expectedAction '${case.expectedAction}' in ${case.name}")
            }
            val actualApply = SyncMergeRules.shouldApplyLww(
                localHlc = case.localHlc,
                remoteHlc = case.remoteHlc,
            )
            assertEquals("lwwCase=${case.name}", expectedApply, actualApply)
        }
    }
}
