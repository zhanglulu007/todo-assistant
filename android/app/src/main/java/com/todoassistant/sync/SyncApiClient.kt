package com.todoassistant.sync

import com.todoassistant.domain.EncryptedEnvelope
import com.todoassistant.domain.PairRequest
import com.todoassistant.domain.PairResponse
import com.todoassistant.domain.SyncCrypto
import com.todoassistant.domain.SyncErrorResponse
import com.todoassistant.domain.SyncProtocolJson
import com.todoassistant.domain.SyncPullRequest
import com.todoassistant.domain.SyncPullResponse
import com.todoassistant.domain.SyncPushRequest
import com.todoassistant.domain.SyncPushResponse
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.serialization.KSerializer
import kotlinx.serialization.serializer
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.io.IOException
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

class SyncClockSkewException(
    val serverTimeMs: Long,
    message: String = "Clock skew exceeded 5-minute replay window (serverTime=$serverTimeMs)",
) : IOException(message)

class SyncAuthException(
    val errorCode: String,
    message: String = "Sync authentication failed: $errorCode",
) : IOException(message)

class SyncHttpException(
    val httpCode: Int,
    message: String = "Sync HTTP error $httpCode",
) : IOException(message)

/**
 * Authenticated, AES-256-GCM encrypted HTTP & WebSocket client implementing `spec/protocol.md` §3 & §5.
 */
@Singleton
class SyncApiClient private constructor(
    private val okHttpClient: OkHttpClient,
    private val clockMs: () -> Long,
) {
    @Inject
    constructor(okHttpClient: OkHttpClient) : this(okHttpClient, System::currentTimeMillis)

    suspend fun pair(
        host: String,
        port: Int,
        deviceId: String,
        sharedSecret: ByteArray,
        request: PairRequest,
        callTimeoutMs: Long = DEFAULT_PAIR_TIMEOUT_MS,
    ): PairResponse = postEncrypted(
        host = host,
        port = port,
        path = PATH_PAIR,
        deviceId = deviceId,
        sharedSecret = sharedSecret,
        requestPayload = request,
        requestSerializer = serializer(),
        responseSerializer = serializer(),
        callTimeoutMs = callTimeoutMs,
    )

    suspend fun pull(
        host: String,
        port: Int,
        deviceId: String,
        sharedSecret: ByteArray,
        request: SyncPullRequest,
        callTimeoutMs: Long = DEFAULT_PULL_TIMEOUT_MS,
    ): SyncPullResponse = postEncrypted(
        host = host,
        port = port,
        path = PATH_SYNC_PULL,
        deviceId = deviceId,
        sharedSecret = sharedSecret,
        requestPayload = request,
        requestSerializer = serializer(),
        responseSerializer = serializer(),
        callTimeoutMs = callTimeoutMs,
    )

    suspend fun push(
        host: String,
        port: Int,
        deviceId: String,
        sharedSecret: ByteArray,
        request: SyncPushRequest,
        callTimeoutMs: Long = DEFAULT_PUSH_TIMEOUT_MS,
    ): SyncPushResponse = postEncrypted(
        host = host,
        port = port,
        path = PATH_SYNC_PUSH,
        deviceId = deviceId,
        sharedSecret = sharedSecret,
        requestPayload = request,
        requestSerializer = serializer(),
        responseSerializer = serializer(),
        callTimeoutMs = callTimeoutMs,
    )

    fun openWebSocket(
        host: String,
        port: Int,
        deviceId: String,
        sharedSecret: ByteArray,
        listener: WebSocketListener,
    ): WebSocket {
        val keys = SyncCrypto.deriveKeys(sharedSecret)
        val ts = clockMs()
        val sig = SyncCrypto.sign(
            hmacKey = keys.hmacKey,
            method = "GET",
            pathAndQuery = PATH_WS,
            deviceId = deviceId,
            timestampMs = ts,
            bodyBytes = ByteArray(0),
        )
        val url = "ws://${formatHostForUrl(host)}:$port$PATH_WS"
        val request = Request.Builder()
            .url(url)
            .header(HEADER_DEVICE, deviceId)
            .header(HEADER_TS, ts.toString())
            .header(HEADER_SIG, sig)
            .build()

        // WebSockets must disable call/read timeouts so long-lived connections are not cut off.
        val wsClient = okHttpClient.newBuilder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .writeTimeout(5, TimeUnit.SECONDS)
            .callTimeout(0, TimeUnit.MILLISECONDS)
            .build()
        return wsClient.newWebSocket(request, listener)
    }

    private suspend fun <Req, Resp> postEncrypted(
        host: String,
        port: Int,
        path: String,
        deviceId: String,
        sharedSecret: ByteArray,
        requestPayload: Req,
        requestSerializer: KSerializer<Req>,
        responseSerializer: KSerializer<Resp>,
        callTimeoutMs: Long,
    ): Resp = withContext(Dispatchers.IO) {
        val keys = SyncCrypto.deriveKeys(sharedSecret)
        val ts = clockMs()

        val plaintextJson = SyncProtocolJson.json.encodeToString(requestSerializer, requestPayload)
        val envelope = SyncCrypto.encryptEnvelope(
            encKey = keys.encKey,
            deviceId = deviceId,
            timestampMs = ts,
            plaintext = plaintextJson.toByteArray(Charsets.UTF_8),
        )
        val rawRequestBytes = SyncProtocolJson.json.encodeToString(EncryptedEnvelope.serializer(), envelope)
            .toByteArray(Charsets.UTF_8)
        val signature = SyncCrypto.sign(
            hmacKey = keys.hmacKey,
            method = "POST",
            pathAndQuery = path,
            deviceId = deviceId,
            timestampMs = ts,
            bodyBytes = rawRequestBytes,
        )

        val url = "http://${formatHostForUrl(host)}:$port$path"
        val httpRequest = Request.Builder()
            .url(url)
            .header("Accept", "application/json")
            .header(HEADER_DEVICE, deviceId)
            .header(HEADER_TS, ts.toString())
            .header(HEADER_SIG, signature)
            .post(rawRequestBytes.toRequestBody(JSON_MEDIA_TYPE))
            .build()

        val client = okHttpClient.newBuilder()
            .connectTimeout(callTimeoutMs, TimeUnit.MILLISECONDS)
            .readTimeout(callTimeoutMs, TimeUnit.MILLISECONDS)
            .writeTimeout(callTimeoutMs, TimeUnit.MILLISECONDS)
            .callTimeout(callTimeoutMs, TimeUnit.MILLISECONDS)
            .build()

        val call = client.newCall(httpRequest)
        val response = awaitCall(call)

        response.use { resp ->
            val rawResponseBytes = resp.body.bytes()
            if (!resp.isSuccessful) {
                val bodyText = rawResponseBytes.toString(Charsets.UTF_8)
                if (resp.code == 401) {
                    val errObj = runCatching {
                        SyncProtocolJson.json.decodeFromString<SyncErrorResponse>(bodyText)
                    }.getOrNull()
                    if (errObj?.error == "clock_skew" && errObj.serverTime != null) {
                        throw SyncClockSkewException(errObj.serverTime)
                    }
                    throw SyncAuthException(
                        errorCode = errObj?.error ?: "unauthorized",
                        message = "HTTP 401: ${errObj?.error ?: bodyText.take(120)}",
                    )
                }
                throw SyncHttpException(
                    httpCode = resp.code,
                    message = "HTTP ${resp.code} ${resp.message}: ${bodyText.take(160)}",
                )
            }

            val respDevice = resp.header(HEADER_DEVICE)
                ?: throw SyncAuthException("missing_response_device", "Missing $HEADER_DEVICE response header")
            val respTs = resp.header(HEADER_TS)?.toLongOrNull()
                ?: throw SyncAuthException("missing_response_ts", "Missing/invalid $HEADER_TS response header")
            val respSig = resp.header(HEADER_SIG)
                ?: throw SyncAuthException("missing_response_sig", "Missing $HEADER_SIG response header")

            val sigValid = SyncCrypto.verifySignature(
                hmacKey = keys.hmacKey,
                method = "RESP",
                pathAndQuery = path,
                deviceId = respDevice,
                timestampMs = respTs,
                bodyBytes = rawResponseBytes,
                signatureHex = respSig,
            )
            if (!sigValid) {
                throw SyncAuthException("invalid_response_signature", "Response HMAC signature verification failed")
            }

            val respEnvelope = SyncProtocolJson.json.decodeFromString(
                EncryptedEnvelope.serializer(),
                rawResponseBytes.toString(Charsets.UTF_8),
            )
            val decryptedBytes = SyncCrypto.decryptEnvelope(
                encKey = keys.encKey,
                deviceId = respDevice,
                timestampMs = respTs,
                envelope = respEnvelope,
            )
            SyncProtocolJson.json.decodeFromString(
                responseSerializer,
                decryptedBytes.toString(Charsets.UTF_8),
            )
        }
    }

    private suspend fun awaitCall(call: Call): Response = suspendCancellableCoroutine { cont ->
        cont.invokeOnCancellation {
            call.cancel()
        }
        call.enqueue(
            object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (cont.isActive) {
                        cont.resumeWithException(e)
                    }
                }

                override fun onResponse(call: Call, response: Response) {
                    if (cont.isActive) {
                        cont.resume(response)
                    } else {
                        response.close()
                    }
                }
            },
        )
    }

    companion object {
        const val HEADER_DEVICE = "X-TA-Device"
        const val HEADER_TS = "X-TA-Ts"
        const val HEADER_SIG = "X-TA-Sig"

        const val PATH_PAIR = "/api/v1/pair"
        const val PATH_SYNC_PULL = "/api/v1/sync/pull"
        const val PATH_SYNC_PUSH = "/api/v1/sync/push"
        const val PATH_WS = "/api/v1/ws"

        const val DEFAULT_PAIR_TIMEOUT_MS = 5_000L
        const val DEFAULT_PULL_TIMEOUT_MS = 8_000L
        const val DEFAULT_PUSH_TIMEOUT_MS = 10_000L

        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

        fun formatHostForUrl(host: String): String =
            if (host.contains(':') && !host.startsWith("[")) "[$host]" else host

        fun forTesting(
            okHttpClient: OkHttpClient,
            clockMs: () -> Long = System::currentTimeMillis,
        ): SyncApiClient = SyncApiClient(okHttpClient, clockMs)
    }
}
