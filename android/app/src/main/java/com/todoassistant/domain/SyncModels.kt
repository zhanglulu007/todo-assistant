package com.todoassistant.domain

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

object SyncProtocolJson {
    val json: Json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        explicitNulls = true
    }
}

@Serializable
data class EncryptedEnvelope(
    val v: Int = SyncCrypto.PROTOCOL_VERSION,
    val nonce: String,
    val ciphertext: String,
)

@Serializable
data class PairRequest(
    val pairingToken: String,
    val deviceId: String,
    val deviceName: String,
    val platform: String = "android",
)

@Serializable
data class PairResponse(
    val paired: Boolean,
    val serverDeviceId: String,
    val serverDeviceName: String,
    val serverTime: Long,
)

@Serializable
data class SyncTaskDto(
    val id: String,
    val title: String,
    val notes: String = "",
    val triggerType: String,
    val rrule: String? = null,
    val intervalDays: Int? = null,
    val timerMinutes: Int? = null,
    val dueAtMs: Long? = null,
    val timeOfDayMinutes: Int? = null,
    val timezone: String = "Asia/Shanghai",
    val leadRemindersJson: String = "[]",
    val lunarMonth: Int? = null,
    val lunarDay: Int? = null,
    val lunarIsLeap: Boolean = false,
    val ackMode: String = "notify",
    val nagPolicyJson: String = "{\"intervalMinutes\":10,\"maxCount\":6,\"graceMinutes\":120}",
    val calendarMode: String = "display",
    val subtasksJson: String = "[]",
    val archived: Boolean = false,
    val createdAtMs: Long = 0L,
    val updatedAtMs: Long = 0L,
    val hlc: String,
    val deleted: Boolean = false,
)

@Serializable
data class SyncOccurrenceDto(
    val id: String,
    val taskId: String,
    val scheduledAtMs: Long? = null,
    val state: String,
    val snoozeUntilMs: Long? = null,
    val nagCount: Int = 0,
    val firedLeadIndicesJson: String = "[]",
    val nextFireAtMs: Long? = null,
    val lastFiredAtMs: Long? = null,
    val completedAtMs: Long? = null,
    val updatedAtMs: Long = 0L,
    val hlc: String,
    val deleted: Boolean = false,
)

@Serializable
data class SyncTagDto(
    val id: String,
    val name: String,
    val colorHex: String,
    val hlc: String,
    val deleted: Boolean = false,
)

@Serializable
data class SyncTaskTagDto(
    val taskId: String,
    val tagId: String,
    val hlc: String,
    val deleted: Boolean = false,
)

@Serializable
data class SyncActionLogDto(
    val id: String,
    val occurrenceId: String,
    val taskId: String,
    val action: String,
    val deviceId: String,
    val atMs: Long,
    val payloadJson: String? = null,
)

@Serializable
data class SyncChangeset(
    val tasks: List<SyncTaskDto> = emptyList(),
    val occurrences: List<SyncOccurrenceDto> = emptyList(),
    val tags: List<SyncTagDto> = emptyList(),
    val taskTags: List<SyncTaskTagDto> = emptyList(),
    val actionLogs: List<SyncActionLogDto> = emptyList(),
) {
    val totalCount: Int
        get() = tasks.size + occurrences.size + tags.size + taskTags.size + actionLogs.size

    val isEmpty: Boolean
        get() = totalCount == 0
}

@Serializable
data class SyncPullRequest(
    val sinceSeq: Long,
    val clientDigest: String,
    val full: Boolean = false,
)

@Serializable
data class SyncPullResponse(
    val serverSeq: Long,
    val serverDigest: String,
    val serverTime: Long,
    val isFull: Boolean = false,
    val changes: SyncChangeset = SyncChangeset(),
)

@Serializable
data class SyncPushRequest(
    val clientSeq: Long,
    val clientDigest: String,
    val changes: SyncChangeset,
)

@Serializable
data class SyncPushResponse(
    val accepted: Boolean,
    val prePushServerSeq: Long,
    val serverSeq: Long,
    val serverDigest: String,
    val serverTime: Long,
    val appliedCount: Int,
    val digestMatched: Boolean,
)

@Serializable
data class SyncErrorResponse(
    val error: String? = null,
    val serverTime: Long? = null,
)

@Serializable
data class WsServerMessage(
    val type: String,
    val serverDeviceId: String? = null,
    val serverSeq: Long? = null,
    val serverTime: Long? = null,
    val originDeviceId: String? = null,
)

@Serializable
data class WsClientMessage(
    val type: String = "ping",
    val atMs: Long,
)

@Serializable
data class UdpDiscoveryResponse(
    val app: String,
    val protocol: Int,
    val deviceId: String,
    val deviceName: String,
    val platform: String,
    val serverTime: Long,
    val port: Int,
)

data class SyncPeer(
    val serverDeviceId: String,
    val serverDeviceName: String,
    val lastKnownEndpoint: String?,
    val manualEndpoint: String?,
    val lastPulledServerSeq: Long,
    val lastPushedLocalSeq: Long,
    val lastSyncAtMs: Long?,
    val lastSyncStatus: String?,
    val lastSyncError: String?,
    val pairedAtMs: Long,
)

data class SyncUiState(
    val isPaired: Boolean = false,
    val serverDeviceId: String? = null,
    val serverDeviceName: String? = null,
    val lastKnownEndpoint: String? = null,
    val manualEndpoint: String? = null,
    val wsConnected: Boolean = false,
    val isSyncing: Boolean = false,
    val lastSyncAtMs: Long? = null,
    val lastSyncStatus: String? = null,
    val lastSyncSummary: String? = null,
    val lastError: String? = null,
)

data class DigestRecordRow(
    val id: String,
    val hlc: String,
    val deleted: Boolean,
)

data class DigestTaskTagRow(
    val taskId: String,
    val tagId: String,
    val hlc: String,
    val deleted: Boolean,
)

/**
 * Pure deterministic LWW decision helper matching `spec/protocol.md` §4.2.
 */
object SyncMergeRules {
    fun shouldApplyLww(localHlc: String?, remoteHlc: String): Boolean {
        if (localHlc == null) return true
        return HlcClock.compare(remoteHlc, localHlc) > 0
    }
}

/**
 * Pure canonical full-dataset digest matching `spec/protocol.md` §4.3.
 */
object SyncDigest {

    fun buildCanonicalString(
        tasks: List<DigestRecordRow>,
        occurrences: List<DigestRecordRow>,
        tags: List<DigestRecordRow>,
        taskTags: List<DigestTaskTagRow>,
        actionLogs: List<String>,
    ): String {
        val sb = StringBuilder()
        tasks.sortedBy { it.id }.forEach { row ->
            sb.append("T|")
                .append(row.id)
                .append('|')
                .append(row.hlc)
                .append('|')
                .append(if (row.deleted) '1' else '0')
                .append('\n')
        }
        occurrences.sortedBy { it.id }.forEach { row ->
            sb.append("O|")
                .append(row.id)
                .append('|')
                .append(row.hlc)
                .append('|')
                .append(if (row.deleted) '1' else '0')
                .append('\n')
        }
        tags.sortedBy { it.id }.forEach { row ->
            sb.append("G|")
                .append(row.id)
                .append('|')
                .append(row.hlc)
                .append('|')
                .append(if (row.deleted) '1' else '0')
                .append('\n')
        }
        taskTags.sortedWith(compareBy<DigestTaskTagRow> { it.taskId }.thenBy { it.tagId }).forEach { row ->
            sb.append("L|")
                .append(row.taskId)
                .append('|')
                .append(row.tagId)
                .append('|')
                .append(row.hlc)
                .append('|')
                .append(if (row.deleted) '1' else '0')
                .append('\n')
        }
        actionLogs.sorted().forEach { id ->
            sb.append("A|")
                .append(id)
                .append('\n')
        }
        return sb.toString()
    }

    fun compute(
        tasks: List<DigestRecordRow>,
        occurrences: List<DigestRecordRow>,
        tags: List<DigestRecordRow>,
        taskTags: List<DigestTaskTagRow>,
        actionLogs: List<String>,
    ): String {
        val canonical = buildCanonicalString(
            tasks = tasks,
            occurrences = occurrences,
            tags = tags,
            taskTags = taskTags,
            actionLogs = actionLogs,
        )
        return SyncCrypto.sha256Hex(canonical.toByteArray(Charsets.UTF_8))
    }
}
