package com.todoassistant.sync

import com.todoassistant.domain.DigestRecordRow
import com.todoassistant.domain.DigestTaskTagRow
import com.todoassistant.domain.HlcClock
import com.todoassistant.domain.PairRequest
import com.todoassistant.domain.PairingUri
import com.todoassistant.domain.SyncActionLogDto
import com.todoassistant.domain.SyncChangeset
import com.todoassistant.domain.SyncDigest
import com.todoassistant.domain.SyncOccurrenceDto
import com.todoassistant.domain.SyncProtocolJson
import com.todoassistant.domain.SyncPullRequest
import com.todoassistant.domain.SyncPushRequest
import com.todoassistant.domain.SyncTagDto
import com.todoassistant.domain.SyncTaskDto
import com.todoassistant.domain.SyncTaskTagDto
import com.todoassistant.domain.UuidV7
import com.todoassistant.domain.WsClientMessage
import com.todoassistant.domain.WsServerMessage
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * Live cross-language interop test: real Kotlin [SyncApiClient] + [SyncCrypto] + [SyncDigest]
 * talking over real TCP/HTTP/WebSocket to a live C# Kestrel [SyncProtocolProcessor] server.
 *
 * Skipped automatically unless environment variable `TODOASSIST_LIVE_PAIR_URI` is provided.
 */
class LiveServerInteropTest {

    @Test
    fun kotlinClientInteroperatesWithLiveCSharpServer() = runBlocking<Unit> {
        val uriFile = File(System.getProperty("java.io.tmpdir"), "todoassist_live_pair_uri.txt")
        val rawUri = System.getenv("TODOASSIST_LIVE_PAIR_URI")?.trim()?.ifEmpty { null }
            ?: uriFile.takeIf { it.isFile }?.readText(Charsets.UTF_8)?.trim()?.ifEmpty { null }
        assumeTrue("Set TODOASSIST_LIVE_PAIR_URI to run live C# <-> Kotlin interop test", rawUri != null)

        val parsed = PairingUri.parse(rawUri!!)
        val secret = parsed.secretBytes()
        val host = parsed.hosts.first()
        val port = parsed.port

        val clientDeviceId = UuidV7.generate()
        val apiClient = SyncApiClient.forTesting(OkHttpClient())

        // 1. Encrypted & signed POST /api/v1/pair
        val pairResp = apiClient.pair(
            host = host,
            port = port,
            deviceId = clientDeviceId,
            sharedSecret = secret,
            request = PairRequest(
                pairingToken = parsed.token,
                deviceId = clientDeviceId,
                deviceName = "Xiaomi-15-Interop",
                platform = "android",
            ),
        )
        assertTrue(pairResp.paired)
        assertEquals(parsed.serverDeviceId, pairResp.serverDeviceId)
        assertEquals(parsed.serverDeviceName, pairResp.serverDeviceName)

        // 2. Encrypted & signed POST /api/v1/sync/pull (receive C#-seeded Chinese task & tag)
        val emptyDigest = SyncDigest.compute(emptyList(), emptyList(), emptyList(), emptyList(), emptyList())
        val pullResp = apiClient.pull(
            host = host,
            port = port,
            deviceId = clientDeviceId,
            sharedSecret = secret,
            request = SyncPullRequest(sinceSeq = 0L, clientDigest = emptyDigest, full = true),
        )
        assertTrue("Expected seeded tasks from C# server", pullResp.changes.tasks.isNotEmpty())
        assertTrue("Expected seeded tags from C# server", pullResp.changes.tags.isNotEmpty())
        assertEquals("洗衣服 45 分钟", pullResp.changes.tasks.first().title)

        // Verify Kotlin computes the EXACT SAME SHA-256 canonical digest as C# for the pulled state!
        val kotlinDigestOfPulled = computeChangesetDigest(pullResp.changes)
        assertEquals(
            "Cross-language SHA-256 canonical digest mismatch after pull",
            pullResp.serverDigest,
            kotlinDigestOfPulled,
        )

        // 3. Encrypted & signed POST /api/v1/sync/push (push Kotlin-created records to C# server)
        val hlcClock = HlcClock(clientDeviceId)
        val nowMs = System.currentTimeMillis()
        val taskId = UuidV7.generate()
        val tagId = UuidV7.generate()
        val occId = "$taskId@${nowMs + 3_600_000L}"
        val logId = UuidV7.generate()

        val clientTask = SyncTaskDto(
            id = taskId,
            title = "每周三晚上8点倒垃圾",
            notes = "来自 Kotlin 客户端的跨端同步测试",
            triggerType = "rrule",
            rrule = "FREQ=WEEKLY;BYDAY=WE",
            dueAtMs = nowMs + 3_600_000L,
            timeOfDayMinutes = 1200,
            timezone = "Asia/Shanghai",
            ackMode = "confirm",
            nagPolicyJson = """{"intervalMinutes":10,"maxCount":6,"graceMinutes":120}""",
            calendarMode = "display",
            createdAtMs = nowMs,
            updatedAtMs = nowMs,
            hlc = hlcClock.tick(nowMs),
            deleted = false,
        )
        val clientOcc = SyncOccurrenceDto(
            id = occId,
            taskId = taskId,
            scheduledAtMs = nowMs + 3_600_000L,
            state = "pending",
            nextFireAtMs = nowMs + 3_600_000L,
            updatedAtMs = nowMs,
            hlc = hlcClock.tick(nowMs),
            deleted = false,
        )
        val clientTag = SyncTagDto(
            id = tagId,
            name = "家务", // Intentionally collides with C#'s tag name to prove offline same-name coexistence!
            colorHex = "#2563EB",
            hlc = hlcClock.tick(nowMs),
            deleted = false,
        )
        val clientTaskTag = SyncTaskTagDto(
            taskId = taskId,
            tagId = tagId,
            hlc = hlcClock.tick(nowMs),
            deleted = false,
        )
        val clientLog = SyncActionLogDto(
            id = logId,
            occurrenceId = occId,
            taskId = taskId,
            action = "fire",
            deviceId = clientDeviceId,
            atMs = nowMs,
            payloadJson = """{"nagCount":1}""",
        )

        val mergedLocal = SyncChangeset(
            tasks = pullResp.changes.tasks + clientTask,
            occurrences = pullResp.changes.occurrences + clientOcc,
            tags = pullResp.changes.tags + clientTag,
            taskTags = pullResp.changes.taskTags + clientTaskTag,
            actionLogs = pullResp.changes.actionLogs + clientLog,
        )
        val combinedKotlinDigest = computeChangesetDigest(mergedLocal)

        val pushResp = apiClient.push(
            host = host,
            port = port,
            deviceId = clientDeviceId,
            sharedSecret = secret,
            request = SyncPushRequest(
                clientSeq = 5L,
                clientDigest = combinedKotlinDigest,
                changes = SyncChangeset(
                    tasks = listOf(clientTask),
                    occurrences = listOf(clientOcc),
                    tags = listOf(clientTag),
                    taskTags = listOf(clientTaskTag),
                    actionLogs = listOf(clientLog),
                ),
            ),
        )
        assertTrue(pushResp.accepted)
        assertEquals(5, pushResp.appliedCount)
        assertEquals(
            "Cross-language SHA-256 canonical digest mismatch after bidirectional push",
            combinedKotlinDigest,
            pushResp.serverDigest,
        )
        assertTrue("Expected server digestMatched == true", pushResp.digestMatched)

        // 4. Authenticated GET /api/v1/ws (hello + ping/pong)
        val helloReceived = CompletableDeferred<WsServerMessage>()
        val pongReceived = CompletableDeferred<WsServerMessage>()
        val ws = apiClient.openWebSocket(
            host = host,
            port = port,
            deviceId = clientDeviceId,
            sharedSecret = secret,
            listener = object : WebSocketListener() {
                override fun onMessage(webSocket: WebSocket, text: String) {
                    val msg = SyncProtocolJson.json.decodeFromString(WsServerMessage.serializer(), text)
                    when (msg.type) {
                        "hello" -> {
                            helloReceived.complete(msg)
                            val pingText = SyncProtocolJson.json.encodeToString(
                                WsClientMessage.serializer(),
                                WsClientMessage(type = "ping", atMs = System.currentTimeMillis()),
                            )
                            webSocket.send(pingText)
                        }
                        "pong" -> pongReceived.complete(msg)
                    }
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    helloReceived.completeExceptionally(t)
                    pongReceived.completeExceptionally(t)
                }
            },
        )

        val hello = withTimeout(5_000L) { helloReceived.await() }
        assertEquals(parsed.serverDeviceId, hello.serverDeviceId)
        val pong = withTimeout(5_000L) { pongReceived.await() }
        assertEquals("pong", pong.type)
        ws.close(1000, "interop_done")
    }

    private fun computeChangesetDigest(cs: SyncChangeset): String = SyncDigest.compute(
        tasks = cs.tasks.map { DigestRecordRow(it.id, it.hlc, it.deleted) },
        occurrences = cs.occurrences.map { DigestRecordRow(it.id, it.hlc, it.deleted) },
        tags = cs.tags.map { DigestRecordRow(it.id, it.hlc, it.deleted) },
        taskTags = cs.taskTags.map { DigestTaskTagRow(it.taskId, it.tagId, it.hlc, it.deleted) },
        actionLogs = cs.actionLogs.map { it.id },
    )
}
