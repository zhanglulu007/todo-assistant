package com.todoassistant.sync

import kotlinx.coroutines.test.runTest
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class PingClientTest {

    private lateinit var server: MockWebServer
    private lateinit var client: PingClient

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        client = PingClient(OkHttpClient())
    }

    @After
    fun tearDown() {
        server.close()
    }

    @Test
    fun pingParsesResponseAndComputesClockOffset() = runTest {
        server.enqueue(
            MockResponse(
                code = 200,
                body = """
                    {
                      "app": "todoassistant",
                      "protocol": 1,
                      "deviceId": "0192f0c4-6f1e-7c3a-9b2d-4a5e6f708192",
                      "deviceName": "WIN-TEST-PC",
                      "platform": "windows",
                      "serverTime": 1764316800250
                    }
                """.trimIndent(),
            ),
        )

        var clockCall = 0
        val fakeClock = {
            when (clockCall++) {
                0 -> 1764316800000L // sendTime
                else -> 1764316800040L // receiveTime (rtt = 40ms)
            }
        }

        val result = client.ping(server.hostName, server.port, clockMs = fakeClock)
        assertTrue(result.isSuccess)
        val ping = result.getOrThrow()
        assertEquals("WIN-TEST-PC", ping.response.deviceName)
        assertEquals("windows", ping.response.platform)
        assertEquals(40L, ping.rttMs)
        // offset = 1764316800250 - (1764316800000 + 20) = +230ms
        assertEquals(230L, ping.clockOffsetMs)

        val recorded = server.takeRequest()
        assertEquals("GET", recorded.method)
        assertEquals("/api/v1/ping", recorded.target)
    }

    @Test
    fun pingReturnsFailureOnHttpError() = runTest {
        server.enqueue(MockResponse(code = 503, body = "unavailable"))

        val result = client.ping(server.hostName, server.port)
        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull()?.message?.contains("503") == true)
    }
}
