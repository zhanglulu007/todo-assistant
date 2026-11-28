package com.todoassistant.sync

import com.todoassistant.domain.PingProtocol
import com.todoassistant.domain.PingResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class PingClient @Inject constructor(
    private val okHttpClient: OkHttpClient,
) {
    suspend fun ping(
        host: String,
        port: Int = PingProtocol.DEFAULT_PORT,
        clockMs: () -> Long = System::currentTimeMillis,
    ): Result<PingResult> = withContext(Dispatchers.IO) {
        runCatching {
            val formattedHost = if (host.contains(':') && !host.startsWith("[")) {
                "[$host]"
            } else {
                host
            }
            val url = "http://$formattedHost:$port/api/v1/ping"
            val request = Request.Builder()
                .url(url)
                .header("Accept", "application/json")
                .get()
                .build()

            val sendTimeMs = clockMs()
            okHttpClient.newCall(request).execute().use { response ->
                val receiveTimeMs = clockMs()
                if (!response.isSuccessful) {
                    throw IOException("HTTP ${response.code} ${response.message}")
                }
                val body = response.body.string()
                val parsed = PingProtocol.parsePingResponse(body)
                val metrics = PingProtocol.calculateMetrics(
                    sendTimeMs = sendTimeMs,
                    receiveTimeMs = receiveTimeMs,
                    serverTimeMs = parsed.serverTime,
                )
                PingResult(
                    host = host,
                    port = port,
                    response = parsed,
                    sendTimeMs = sendTimeMs,
                    receiveTimeMs = receiveTimeMs,
                    rttMs = metrics.rttMs,
                    clockOffsetMs = metrics.clockOffsetMs,
                )
            }
        }
    }
}
