package com.todoassistant.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class PingProtocolTest {

    @Test
    fun parsesSpecExamplePingJson() {
        // Exact payload from spec/protocol.md section 4
        val payload = """
            {
              "app": "todoassistant",
              "protocol": 1,
              "deviceId": "0192f0c4-6f1e-7c3a-9b2d-4a5e6f708192",
              "deviceName": "DESKTOP-ABC",
              "platform": "windows",
              "serverTime": 1764316800000
            }
        """.trimIndent()

        val parsed = PingProtocol.parsePingResponse(payload)
        assertEquals("todoassistant", parsed.app)
        assertEquals(1, parsed.protocol)
        assertEquals("0192f0c4-6f1e-7c3a-9b2d-4a5e6f708192", parsed.deviceId)
        assertEquals("DESKTOP-ABC", parsed.deviceName)
        assertEquals("windows", parsed.platform)
        assertEquals(1764316800000L, parsed.serverTime)
    }

    @Test
    fun ignoresUnknownForwardCompatibleFields() {
        val payload = """
            {
              "app": "todoassistant",
              "protocol": 1,
              "deviceId": "0192f0c4-6f1e-7c3a-9b2d-4a5e6f708192",
              "deviceName": "PC-HOME",
              "platform": "windows",
              "serverTime": 1764316800000,
              "futureField": "ignored"
            }
        """.trimIndent()

        val parsed = PingProtocol.parsePingResponse(payload)
        assertEquals("PC-HOME", parsed.deviceName)
    }

    @Test
    fun rejectsUnexpectedAppIdentifier() {
        val payload = """
            {
              "app": "other-app",
              "protocol": 1,
              "deviceId": "0192f0c4-6f1e-7c3a-9b2d-4a5e6f708192",
              "deviceName": "PC",
              "platform": "windows",
              "serverTime": 1764316800000
            }
        """.trimIndent()

        assertThrows(IllegalArgumentException::class.java) {
            PingProtocol.parsePingResponse(payload)
        }
    }

    @Test
    fun calculatesRttAndClockOffsetPerSpec() {
        // Server ahead by 500ms, RTT = 20ms
        val ahead = PingProtocol.calculateMetrics(
            sendTimeMs = 1_000L,
            receiveTimeMs = 1_020L,
            serverTimeMs = 1_510L,
        )
        assertEquals(20L, ahead.rttMs)
        assertEquals(500L, ahead.clockOffsetMs)

        // Server behind by 100ms, RTT = 40ms
        val behind = PingProtocol.calculateMetrics(
            sendTimeMs = 1_000L,
            receiveTimeMs = 1_040L,
            serverTimeMs = 920L,
        )
        assertEquals(40L, behind.rttMs)
        assertEquals(-100L, behind.clockOffsetMs)

        // Synchronized clocks, odd RTT = 15ms -> 15 / 2 = 7
        val oddRtt = PingProtocol.calculateMetrics(
            sendTimeMs = 2_000L,
            receiveTimeMs = 2_015L,
            serverTimeMs = 2_007L,
        )
        assertEquals(15L, oddRtt.rttMs)
        assertEquals(0L, oddRtt.clockOffsetMs)

        // Backward wall-clock jump clamps RTT to 0
        val backward = PingProtocol.calculateMetrics(
            sendTimeMs = 5_000L,
            receiveTimeMs = 4_950L,
            serverTimeMs = 5_020L,
        )
        assertEquals(0L, backward.rttMs)
        assertEquals(20L, backward.clockOffsetMs)
    }

    @Test
    fun parsesHostAndPortVariants() {
        assertEquals("192.168.50.118" to 52817, PingProtocol.parseHostPort("192.168.50.118:52817"))
        assertEquals("192.168.50.118" to 52817, PingProtocol.parseHostPort("192.168.50.118"))
        assertEquals("192.168.50.118" to 8080, PingProtocol.parseHostPort("http://192.168.50.118:8080/api/v1/ping"))
        assertEquals("::1" to 52817, PingProtocol.parseHostPort("[::1]:52817"))
        assertNull(PingProtocol.parseHostPort(""))
        assertNull(PingProtocol.parseHostPort("192.168.50.118:99999"))
        assertNull(PingProtocol.parseHostPort("192.168.50.118:abc"))
    }
}
