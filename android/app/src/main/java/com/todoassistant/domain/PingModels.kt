package com.todoassistant.domain

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Serializable
data class PingResponse(
    val app: String,
    val protocol: Int,
    val deviceId: String,
    val deviceName: String,
    val platform: String,
    val serverTime: Long,
)

data class PingMetrics(
    val rttMs: Long,
    val clockOffsetMs: Long,
)

data class PingResult(
    val host: String,
    val port: Int,
    val response: PingResponse,
    val sendTimeMs: Long,
    val receiveTimeMs: Long,
    val rttMs: Long,
    val clockOffsetMs: Long,
)

object PingProtocol {
    const val EXPECTED_APP = "todoassistant"
    const val PROTOCOL_VERSION = 1
    const val DEFAULT_PORT = 52817
    const val MDNS_SERVICE_TYPE = "_todoassist._tcp"

    val json: Json = Json {
        ignoreUnknownKeys = true
    }

    fun parsePingResponse(rawJson: String): PingResponse {
        val parsed = json.decodeFromString<PingResponse>(rawJson)
        require(parsed.app == EXPECTED_APP) {
            "Unexpected app identifier: '${parsed.app}' (expected '$EXPECTED_APP')"
        }
        require(parsed.protocol >= 1) {
            "Invalid protocol version: ${parsed.protocol}"
        }
        require(parsed.deviceId.isNotBlank()) {
            "deviceId must not be blank"
        }
        return parsed
    }

    /**
     * Per spec/protocol.md:
     * `rtt = receiveTime - sendTime`
     * `offset = serverTime - (sendTime + rtt / 2)`
     */
    fun calculateMetrics(
        sendTimeMs: Long,
        receiveTimeMs: Long,
        serverTimeMs: Long,
    ): PingMetrics {
        val rtt = (receiveTimeMs - sendTimeMs).coerceAtLeast(0L)
        val offset = serverTimeMs - (sendTimeMs + rtt / 2L)
        return PingMetrics(rttMs = rtt, clockOffsetMs = offset)
    }

    /**
     * Parses `host:port`, `[ipv6]:port`, or bare `host` (using [defaultPort]).
     * Strips optional `http://` prefix and trailing path/slash.
     */
    fun parseHostPort(raw: String, defaultPort: Int = DEFAULT_PORT): Pair<String, Int>? {
        var cleaned = raw.trim()
        if (cleaned.isEmpty()) return null
        if (cleaned.startsWith("http://", ignoreCase = true)) {
            cleaned = cleaned.substring(7)
        } else if (cleaned.startsWith("https://", ignoreCase = true)) {
            cleaned = cleaned.substring(8)
        }
        cleaned = cleaned.substringBefore('/').trim()
        if (cleaned.isEmpty()) return null

        return if (cleaned.startsWith("[")) {
            val closeIdx = cleaned.indexOf(']')
            if (closeIdx <= 1) return null
            val host = cleaned.substring(1, closeIdx)
            val rest = cleaned.substring(closeIdx + 1)
            val port = when {
                rest.isEmpty() -> defaultPort
                rest.startsWith(":") -> rest.substring(1).toIntOrNull() ?: return null
                else -> return null
            }
            if (port !in 1..65535) null else host to port
        } else {
            val lastColon = cleaned.lastIndexOf(':')
            if (lastColon > 0 && cleaned.indexOf(':') == lastColon) {
                val host = cleaned.substring(0, lastColon).trim()
                val port = cleaned.substring(lastColon + 1).toIntOrNull() ?: return null
                if (host.isEmpty() || port !in 1..65535) null else host to port
            } else {
                cleaned to defaultPort
            }
        }
    }
}
