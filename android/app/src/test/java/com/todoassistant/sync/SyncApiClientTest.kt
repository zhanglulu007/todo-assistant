package com.todoassistant.sync

import com.todoassistant.domain.EncryptedEnvelope
import com.todoassistant.domain.PairRequest
import com.todoassistant.domain.PairResponse
import com.todoassistant.domain.SyncActionLogDto
import com.todoassistant.domain.SyncChangeset
import com.todoassistant.domain.SyncCrypto
import com.todoassistant.domain.SyncOccurrenceDto
import com.todoassistant.domain.SyncProtocolJson
import com.todoassistant.domain.SyncPullRequest
import com.todoassistant.domain.SyncPullResponse
import com.todoassistant.domain.SyncPushRequest
import com.todoassistant.domain.SyncPushResponse
import com.todoassistant.domain.SyncTagDto
import com.todoassistant.domain.SyncTaskDto
import com.todoassistant.domain.SyncTaskTagDto
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.KSerializer
import kotlinx.serialization.serializer
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.io.IOException
import java.util.concurrent.TimeUnit
import javax.crypto.AEADBadTagException

class SyncApiClientTest {

    private lateinit var server: MockWebServer
    private lateinit var client: SyncApiClient

    private val sharedSecret = ByteArray(32) { it.toByte() }
    private val derivedKeys = SyncCrypto.deriveKeys(sharedSecret)
    private val clientDeviceId = "0192f0c4-6f1e-7c3a-9b2d-4a5e6f708199"
    private val serverDeviceId = "0192f0c4-6f1e-7c3a-9b2d-4a5e6f708192"
    private val fixedClientTs = 1764316800000L
    private val fixedServerTs = 1764316800250L

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        client = SyncApiClient.forTesting(
            okHttpClient = OkHttpClient(),
            clockMs = { fixedClientTs },
        )
    }

    @After
    fun tearDown() {
        server.close()
    }

    @Test
    fun encryptedPairRoundTripVerifiesRequestAndResponse() = runTest {
        val serverResp = PairResponse(
            paired = true,
            serverDeviceId = serverDeviceId,
            serverDeviceName = "DESKTOP-WIN",
            serverTime = fixedServerTs,
        )
        server.enqueue(
            buildSignedEncryptedResponse(
                path = SyncApiClient.PATH_PAIR,
                payload = serverResp,
                serializer = serializer(),
            ),
        )

        val actual = client.pair(
            host = server.hostName,
            port = server.port,
            deviceId = clientDeviceId,
            sharedSecret = sharedSecret,
            request = PairRequest(
                pairingToken = "0123456789abcdef0123456789abcdef",
                deviceId = clientDeviceId,
                deviceName = "Xiaomi 15",
            ),
        )

        assertEquals(serverResp, actual)

        val recorded = server.takeRequest()
        assertEquals("POST", recorded.method)
        assertEquals(SyncApiClient.PATH_PAIR, recorded.target)
        val decodedReq = verifyAndDecryptRequest(
            recordedMethod = recorded.method,
            recordedTarget = recorded.target,
            headers = recorded.headers,
            bodyBytes = recorded.body?.toByteArray() ?: ByteArray(0),
            serializer = serializer<PairRequest>(),
        )
        assertEquals("0123456789abcdef0123456789abcdef", decodedReq.pairingToken)
        assertEquals(clientDeviceId, decodedReq.deviceId)
        assertEquals("Xiaomi 15", decodedReq.deviceName)
        assertEquals("android", decodedReq.platform)
    }

    @Test
    fun encryptedPullAndPushRoundTrip() = runTest {
        val sampleChangeset = SyncChangeset(
            tasks = listOf(
                SyncTaskDto(
                    id = "0192f0c4-0001-7000-8000-000000000001",
                    title = "倒垃圾",
                    notes = "每周三晚8点",
                    triggerType = "rrule",
                    rrule = "FREQ=WEEKLY;BYDAY=WE",
                    ackMode = "confirm",
                    hlc = "001764316800000-0000-$serverDeviceId",
                ),
            ),
            occurrences = listOf(
                SyncOccurrenceDto(
                    id = "0192f0c4-0001-7000-8000-000000000001@1796086800000",
                    taskId = "0192f0c4-0001-7000-8000-000000000001",
                    scheduledAtMs = 1796086800000L,
                    state = "pending",
                    nextFireAtMs = 1796086800000L,
                    hlc = "001764316800001-0000-$serverDeviceId",
                ),
            ),
            tags = listOf(
                SyncTagDto(
                    id = "0192f0c4-0010-7000-8000-000000000010",
                    name = "家务",
                    colorHex = "#2563EB",
                    hlc = "001764316800002-0000-$serverDeviceId",
                ),
            ),
            taskTags = listOf(
                SyncTaskTagDto(
                    taskId = "0192f0c4-0001-7000-8000-000000000001",
                    tagId = "0192f0c4-0010-7000-8000-000000000010",
                    hlc = "001764316800003-0000-$serverDeviceId",
                ),
            ),
            actionLogs = listOf(
                SyncActionLogDto(
                    id = "0192f0c4-0099-7000-8000-000000000099",
                    occurrenceId = "0192f0c4-0001-7000-8000-000000000001@1796086800000",
                    taskId = "0192f0c4-0001-7000-8000-000000000001",
                    action = "done",
                    deviceId = serverDeviceId,
                    atMs = 1764316800100L,
                ),
            ),
        )

        val expectedPullResp = SyncPullResponse(
            serverSeq = 42L,
            serverDigest = "7fe924a623cdcf7fb5543a4695bd8151f9771af0bda08ad57277d81ce6310bbb",
            serverTime = fixedServerTs,
            isFull = false,
            changes = sampleChangeset,
        )
        server.enqueue(
            buildSignedEncryptedResponse(
                path = SyncApiClient.PATH_SYNC_PULL,
                payload = expectedPullResp,
                serializer = serializer(),
            ),
        )

        val pullResp = client.pull(
            host = server.hostName,
            port = server.port,
            deviceId = clientDeviceId,
            sharedSecret = sharedSecret,
            request = SyncPullRequest(
                sinceSeq = 10L,
                clientDigest = "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
                full = false,
            ),
        )
        assertEquals(expectedPullResp, pullResp)

        val pullRecorded = server.takeRequest()
        val decodedPullReq = verifyAndDecryptRequest(
            recordedMethod = pullRecorded.method,
            recordedTarget = pullRecorded.target,
            headers = pullRecorded.headers,
            bodyBytes = pullRecorded.body?.toByteArray() ?: ByteArray(0),
            serializer = serializer<SyncPullRequest>(),
        )
        assertEquals(10L, decodedPullReq.sinceSeq)
        assertEquals(false, decodedPullReq.full)

        val expectedPushResp = SyncPushResponse(
            accepted = true,
            prePushServerSeq = 42L,
            serverSeq = 45L,
            serverDigest = "7fe924a623cdcf7fb5543a4695bd8151f9771af0bda08ad57277d81ce6310bbb",
            serverTime = fixedServerTs + 100L,
            appliedCount = 3,
            digestMatched = true,
        )
        server.enqueue(
            buildSignedEncryptedResponse(
                path = SyncApiClient.PATH_SYNC_PUSH,
                payload = expectedPushResp,
                serializer = serializer(),
            ),
        )

        val pushResp = client.push(
            host = server.hostName,
            port = server.port,
            deviceId = clientDeviceId,
            sharedSecret = sharedSecret,
            request = SyncPushRequest(
                clientSeq = 18L,
                clientDigest = expectedPushResp.serverDigest,
                changes = sampleChangeset,
            ),
        )
        assertEquals(expectedPushResp, pushResp)

        val pushRecorded = server.takeRequest()
        val decodedPushReq = verifyAndDecryptRequest(
            recordedMethod = pushRecorded.method,
            recordedTarget = pushRecorded.target,
            headers = pushRecorded.headers,
            bodyBytes = pushRecorded.body?.toByteArray() ?: ByteArray(0),
            serializer = serializer<SyncPushRequest>(),
        )
        assertEquals(18L, decodedPushReq.clientSeq)
        assertEquals(5, decodedPushReq.changes.totalCount)
    }

    @Test
    fun rejectsTamperedResponseSignature() = runTest {
        val respPayload = SyncPullResponse(
            serverSeq = 1L,
            serverDigest = "abc",
            serverTime = fixedServerTs,
            isFull = false,
            changes = SyncChangeset(),
        )
        val rawBody = SyncProtocolJson.json.encodeToString(
            EncryptedEnvelope.serializer(),
            SyncCrypto.encryptEnvelope(
                encKey = derivedKeys.encKey,
                deviceId = serverDeviceId,
                timestampMs = fixedServerTs,
                plaintext = SyncProtocolJson.json.encodeToString(SyncPullResponse.serializer(), respPayload)
                    .toByteArray(Charsets.UTF_8),
            ),
        )
        server.enqueue(
            MockResponse.Builder()
                .code(200)
                .addHeader(SyncApiClient.HEADER_DEVICE, serverDeviceId)
                .addHeader(SyncApiClient.HEADER_TS, fixedServerTs.toString())
                .addHeader(SyncApiClient.HEADER_SIG, "0".repeat(64))
                .body(rawBody)
                .build(),
        )

        try {
            client.pull(
                host = server.hostName,
                port = server.port,
                deviceId = clientDeviceId,
                sharedSecret = sharedSecret,
                request = SyncPullRequest(sinceSeq = 0L, clientDigest = "abc", full = false),
            )
            fail("Expected SyncAuthException for invalid response signature")
        } catch (e: SyncAuthException) {
            assertEquals("invalid_response_signature", e.errorCode)
        }
    }

    @Test
    fun rejectsTamperedCiphertextEvenWithValidSignature() = runTest {
        val respPayload = SyncPullResponse(
            serverSeq = 1L,
            serverDigest = "abc",
            serverTime = fixedServerTs,
            isFull = false,
            changes = SyncChangeset(),
        )
        val env = SyncCrypto.encryptEnvelope(
            encKey = derivedKeys.encKey,
            deviceId = serverDeviceId,
            timestampMs = fixedServerTs,
            plaintext = SyncProtocolJson.json.encodeToString(SyncPullResponse.serializer(), respPayload)
                .toByteArray(Charsets.UTF_8),
        )
        val ctBytes = SyncCrypto.decodeBase64(env.ciphertext)
        ctBytes[0] = (ctBytes[0].toInt() xor 0xFF).toByte()
        val tamperedRaw = SyncProtocolJson.json.encodeToString(
            EncryptedEnvelope.serializer(),
            env.copy(ciphertext = SyncCrypto.encodeBase64(ctBytes)),
        ).toByteArray(Charsets.UTF_8)
        val sig = SyncCrypto.sign(
            hmacKey = derivedKeys.hmacKey,
            method = "RESP",
            pathAndQuery = SyncApiClient.PATH_SYNC_PULL,
            deviceId = serverDeviceId,
            timestampMs = fixedServerTs,
            bodyBytes = tamperedRaw,
        )
        server.enqueue(
            MockResponse.Builder()
                .code(200)
                .addHeader(SyncApiClient.HEADER_DEVICE, serverDeviceId)
                .addHeader(SyncApiClient.HEADER_TS, fixedServerTs.toString())
                .addHeader(SyncApiClient.HEADER_SIG, sig)
                .body(tamperedRaw.toString(Charsets.UTF_8))
                .build(),
        )

        try {
            client.pull(
                host = server.hostName,
                port = server.port,
                deviceId = clientDeviceId,
                sharedSecret = sharedSecret,
                request = SyncPullRequest(sinceSeq = 0L, clientDigest = "abc", full = false),
            )
            fail("Expected AEADBadTagException for tampered ciphertext")
        } catch (_: AEADBadTagException) {
            // expected
        }
    }

    @Test
    fun handlesHttp401ClockSkewError() = runTest {
        server.enqueue(
            MockResponse.Builder()
                .code(401)
                .body("""{"error":"clock_skew","serverTime":1764319999000}""")
                .build(),
        )

        try {
            client.pull(
                host = server.hostName,
                port = server.port,
                deviceId = clientDeviceId,
                sharedSecret = sharedSecret,
                request = SyncPullRequest(sinceSeq = 0L, clientDigest = "abc", full = false),
            )
            fail("Expected SyncClockSkewException")
        } catch (e: SyncClockSkewException) {
            assertEquals(1764319999000L, e.serverTimeMs)
        }
    }

    @Test
    fun enforcesPreFireShortTimeoutFallback() = runTest {
        server.enqueue(
            MockResponse.Builder()
                .code(200)
                .headersDelay(3_000L, TimeUnit.MILLISECONDS)
                .body("{}")
                .build(),
        )

        val startMs = System.currentTimeMillis()
        try {
            client.pull(
                host = server.hostName,
                port = server.port,
                deviceId = clientDeviceId,
                sharedSecret = sharedSecret,
                request = SyncPullRequest(sinceSeq = 0L, clientDigest = "abc", full = false),
                callTimeoutMs = 450L,
            )
            fail("Expected timeout IOException")
        } catch (_: IOException) {
            val elapsed = System.currentTimeMillis() - startMs
            assertTrue("Expected fast timeout under 1500ms, got ${elapsed}ms", elapsed < 1_500L)
        }
    }

    @Test
    fun parsesUdpOnlineAnnouncementMessages() {
        val valid = UdpDiscoveryClient.parseOnlineAnnouncement(
            host = "192.168.50.118",
            rawMessage = "TODOASSIST_ONLINE 1 $serverDeviceId 52817",
        )
        assertNotNull(valid)
        assertEquals("192.168.50.118", valid!!.host)
        assertEquals(serverDeviceId, valid.serverDeviceId)
        assertEquals(52817, valid.port)

        assertNull(UdpDiscoveryClient.parseOnlineAnnouncement("192.168.50.118", "TODOASSIST_DISCOVER 1"))
        assertNull(UdpDiscoveryClient.parseOnlineAnnouncement("192.168.50.118", "TODOASSIST_ONLINE 2 $serverDeviceId 52817"))
        assertNull(UdpDiscoveryClient.parseOnlineAnnouncement("192.168.50.118", "TODOASSIST_ONLINE 1 $serverDeviceId 99999"))
    }

    private fun <T> buildSignedEncryptedResponse(
        path: String,
        payload: T,
        serializer: KSerializer<T>,
    ): MockResponse {
        val plain = SyncProtocolJson.json.encodeToString(serializer, payload).toByteArray(Charsets.UTF_8)
        val envelope = SyncCrypto.encryptEnvelope(
            encKey = derivedKeys.encKey,
            deviceId = serverDeviceId,
            timestampMs = fixedServerTs,
            plaintext = plain,
        )
        val rawBodyBytes = SyncProtocolJson.json.encodeToString(EncryptedEnvelope.serializer(), envelope)
            .toByteArray(Charsets.UTF_8)
        val sig = SyncCrypto.sign(
            hmacKey = derivedKeys.hmacKey,
            method = "RESP",
            pathAndQuery = path,
            deviceId = serverDeviceId,
            timestampMs = fixedServerTs,
            bodyBytes = rawBodyBytes,
        )
        return MockResponse.Builder()
            .code(200)
            .addHeader("Content-Type", "application/json; charset=utf-8")
            .addHeader(SyncApiClient.HEADER_DEVICE, serverDeviceId)
            .addHeader(SyncApiClient.HEADER_TS, fixedServerTs.toString())
            .addHeader(SyncApiClient.HEADER_SIG, sig)
            .body(rawBodyBytes.toString(Charsets.UTF_8))
            .build()
    }

    private fun <T> verifyAndDecryptRequest(
        recordedMethod: String,
        recordedTarget: String,
        headers: okhttp3.Headers,
        bodyBytes: ByteArray,
        serializer: KSerializer<T>,
    ): T {
        val device = headers[SyncApiClient.HEADER_DEVICE]
            ?: error("Missing X-TA-Device")
        val ts = headers[SyncApiClient.HEADER_TS]?.toLongOrNull()
            ?: error("Missing X-TA-Ts")
        val sig = headers[SyncApiClient.HEADER_SIG]
            ?: error("Missing X-TA-Sig")
        assertEquals(clientDeviceId, device)
        assertEquals(fixedClientTs, ts)
        assertTrue(
            "Client request signature must verify",
            SyncCrypto.verifySignature(
                hmacKey = derivedKeys.hmacKey,
                method = recordedMethod,
                pathAndQuery = recordedTarget,
                deviceId = device,
                timestampMs = ts,
                bodyBytes = bodyBytes,
                signatureHex = sig,
            ),
        )
        val envelope = SyncProtocolJson.json.decodeFromString(
            EncryptedEnvelope.serializer(),
            bodyBytes.toString(Charsets.UTF_8),
        )
        val decrypted = SyncCrypto.decryptEnvelope(
            encKey = derivedKeys.encKey,
            deviceId = device,
            timestampMs = ts,
            envelope = envelope,
        )
        return SyncProtocolJson.json.decodeFromString(serializer, decrypted.toString(Charsets.UTF_8))
    }
}
