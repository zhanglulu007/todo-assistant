package com.todoassistant.ai

import com.todoassistant.data.ai.AsrClient
import com.todoassistant.domain.TodoJson
import com.todoassistant.domain.ai.AiConfig
import com.todoassistant.domain.ai.AsrProvider
import kotlinx.coroutines.test.runTest
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test

/**
 * Verifies A-02: when `preferOfflineParser == true`, `AsrClient` must refuse network ASR
 * immediately and send zero HTTP requests.
 */
class OfflineAsrPolicyTest {

    private lateinit var server: MockWebServer
    private lateinit var asrClient: AsrClient

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        asrClient = AsrClient(OkHttpClient(), TodoJson.json)
    }

    @After
    fun tearDown() {
        server.close()
    }

    @Test
    fun `preferOfflineParser blocks cloud ASR and sends zero network requests`() = runTest {
        server.enqueue(MockResponse(code = 200, body = """{"text":"不应被请求"}"""))

        val fakeWav = ByteArray(128) { 1 }
        val offlineDeepSeekConfig = AiConfig(
            llmBaseUrl = "http://${server.hostName}:${server.port}",
            asrProvider = AsrProvider.DEEPSEEK,
            preferOfflineParser = true,
            hasLlmApiKey = true,
        )

        try {
            asrClient.transcribeBytes(
                wavBytes = fakeWav,
                config = offlineDeepSeekConfig,
                llmApiKey = "sk-test",
                asrApiKey = "sk-asr-test",
            )
            fail("Expected IllegalStateException when preferOfflineParser=true")
        } catch (e: IllegalStateException) {
            assertTrue(e.message.orEmpty().contains("离线"))
        }

        val offlineOpenAiConfig = AiConfig(
            asrProvider = AsrProvider.OPENAI_COMPATIBLE,
            asrBaseUrl = "http://${server.hostName}:${server.port}/v1/audio/transcriptions",
            asrModel = "whisper-1",
            preferOfflineParser = true,
            hasAsrApiKey = true,
        )

        try {
            asrClient.transcribeBytes(
                wavBytes = fakeWav,
                config = offlineOpenAiConfig,
                llmApiKey = null,
                asrApiKey = "sk-asr-test",
            )
            fail("Expected IllegalStateException for OpenAI-compatible ASR when preferOfflineParser=true")
        } catch (e: IllegalStateException) {
            assertTrue(e.message.orEmpty().contains("离线"))
        }

        assertEquals("No HTTP requests may be issued in offline mode", 0, server.requestCount)
    }
}
