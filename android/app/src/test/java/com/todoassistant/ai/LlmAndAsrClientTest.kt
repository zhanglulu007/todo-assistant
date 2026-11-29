package com.todoassistant.ai

import com.todoassistant.data.ai.AsrClient
import com.todoassistant.data.ai.LlmTodoClient
import com.todoassistant.data.ai.WavHeaderWriter
import com.todoassistant.domain.AckMode
import com.todoassistant.domain.HolidayCalendar
import com.todoassistant.domain.Occurrence
import com.todoassistant.domain.OccurrenceState
import com.todoassistant.domain.OccurrenceWithTask
import com.todoassistant.domain.Task
import com.todoassistant.domain.TaskWithDetails
import com.todoassistant.domain.TodoJson
import com.todoassistant.domain.TriggerType
import com.todoassistant.domain.ai.AiActionRisk
import com.todoassistant.domain.ai.AiConfig
import com.todoassistant.domain.ai.AiContextSnapshot
import com.todoassistant.domain.ai.AiOperationKind
import com.todoassistant.domain.ai.AsrProvider
import kotlinx.coroutines.test.runTest
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.time.LocalDate
import java.time.OffsetDateTime

class LlmAndAsrClientTest {

    private lateinit var server: MockWebServer
    private lateinit var llmClient: LlmTodoClient
    private lateinit var asrClient: AsrClient

    private val refNowMs = OffsetDateTime.parse("2026-11-29T10:00:00+08:00").toInstant().toEpochMilli()

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        val okHttp = OkHttpClient()
        llmClient = LlmTodoClient(okHttp, TodoJson.json)
        asrClient = AsrClient(okHttp, TodoJson.json)
    }

    @After
    fun tearDown() {
        server.close()
    }

    private fun baseUrl(suffix: String = ""): String =
        "http://${server.hostName}:${server.port}$suffix"

    private fun sampleContext(): AiContextSnapshot {
        val timerTask = Task(
            id = "task-timer-wash",
            title = "洗衣服",
            triggerType = TriggerType.TIMER,
            timerMinutes = 45,
            ackMode = AckMode.CONFIRM,
        )
        val trashTask = Task(
            id = "task-trash",
            title = "倒垃圾",
            triggerType = TriggerType.RRULE,
            rrule = "FREQ=WEEKLY;BYDAY=WE",
            ackMode = AckMode.CONFIRM,
        )
        val trashOcc = Occurrence(
            id = "task-trash@1796212800000",
            taskId = trashTask.id,
            scheduledAtMs = OffsetDateTime.parse("2026-12-02T20:00:00+08:00").toInstant().toEpochMilli(),
            state = OccurrenceState.PENDING,
        )
        val holidays = HolidayCalendar(
            coveredYears = setOf(2026),
            restDates = setOf(LocalDate.of(2026, 12, 1)),
            workDates = setOf(LocalDate.of(2026, 12, 5)),
        )
        return AiContextSnapshot(
            nowMs = refNowMs,
            timezone = "Asia/Shanghai",
            activeTasks = listOf(TaskWithDetails(task = trashTask, nextOccurrence = trashOcc)),
            activeOccurrences = listOf(OccurrenceWithTask(occurrence = trashOcc, task = trashTask)),
            timerTemplates = listOf(timerTask),
            holidayCalendar = holidays,
        )
    }

    @Test
    fun llmClientParsesDeepSeekToolCallsAndStripsRrulePrefix() = runTest {
        val mockResponseJson = """
            {
              "id": "chatcmpl-test-1",
              "choices": [
                {
                  "index": 0,
                  "message": {
                    "role": "assistant",
                    "content": "好的，已规划新建每周倒垃圾并删除旧测试任务。",
                    "tool_calls": [
                      {
                        "id": "call_1",
                        "type": "function",
                        "function": {
                          "name": "create_task",
                          "arguments": "{\"title\":\"倒垃圾\",\"triggerType\":\"rrule\",\"rrule\":\"RRULE:FREQ=WEEKLY;BYDAY=WE\",\"dueAtIso\":\"2026-12-02T20:00:00+08:00\",\"ackMode\":\"confirm\",\"tags\":[\"家务\"]}"
                        }
                      },
                      {
                        "id": "call_2",
                        "type": "function",
                        "function": {
                          "name": "delete_task",
                          "arguments": "{\"taskTitleHint\":\"旧测试提醒\",\"reason\":\"用户要求清理\"}"
                        }
                      }
                    ]
                  }
                }
              ]
            }
        """.trimIndent()

        server.enqueue(
            MockResponse.Builder()
                .code(200)
                .addHeader("Content-Type", "application/json")
                .body(mockResponseJson)
                .build(),
        )

        val config = AiConfig(
            llmBaseUrl = baseUrl("/v1/"),
            llmModel = "deepseek-flash",
            preferOfflineParser = false,
            hasLlmApiKey = true,
        )
        val result = llmClient.plan(
            inputText = "每周三晚上8点倒垃圾，要确认，顺便删掉旧测试提醒",
            config = config,
            apiKey = "sk-test-dummy-token-000",
            context = sampleContext(),
        )

        assertFalse("Online LLM plan must not mark offline fallback", result.usedOfflineFallback)
        assertEquals("deepseek-flash", result.modelUsed)
        assertEquals(2, result.operations.size)

        val createOp = result.operations[0]
        assertEquals(AiOperationKind.CREATE_TASK, createOp.kind)
        assertEquals(AiActionRisk.NORMAL, createOp.risk)
        assertEquals("倒垃圾", createOp.title)
        assertEquals("FREQ=WEEKLY;BYDAY=WE", createOp.rrule)
        assertEquals(AckMode.CONFIRM, createOp.ackMode)
        assertEquals(listOf("家务"), createOp.tags)

        val deleteOp = result.operations[1]
        assertEquals(AiOperationKind.DELETE_TASK, deleteOp.kind)
        assertEquals(AiActionRisk.DESTRUCTIVE, deleteOp.risk)
        assertEquals("旧测试提醒", deleteOp.taskTitleHint)

        val recorded = server.takeRequest()
        assertEquals("POST", recorded.method)
        assertEquals("/v1/chat/completions", recorded.target)
        assertEquals("Bearer sk-test-dummy-token-000", recorded.headers["Authorization"])
        val bodyStr = recorded.body?.utf8().orEmpty()
        assertTrue("Request must include 7 tool definitions", bodyStr.contains("\"create_task\"") && bodyStr.contains("\"query_tasks\""))
        assertTrue("System prompt must inject lunar date", bodyStr.contains("农历"))
        assertTrue("System prompt must inject holiday context", bodyStr.contains("2026-12-01(休)") && bodyStr.contains("2026-12-05(调休补班)"))
        assertTrue("System prompt must inject active tasks & timers", bodyStr.contains("task-trash") && bodyStr.contains("洗衣服"))
    }

    @Test
    fun llmClientFallsBackToOfflineParserOnHttpErrorAndOfflineFlag() = runTest {
        server.enqueue(
            MockResponse.Builder()
                .code(503)
                .body("""{"error":{"message":"service overloaded"}}""")
                .build(),
        )

        val config = AiConfig(
            llmBaseUrl = baseUrl(),
            llmModel = "deepseek-flash",
            preferOfflineParser = false,
            hasLlmApiKey = true,
        )
        val fallbackResult = llmClient.plan(
            inputText = "明天下午3点开会",
            config = config,
            apiKey = "sk-test-dummy-token-000",
            context = sampleContext(),
        )

        assertTrue("HTTP 503 must automatically fall back to offline parser", fallbackResult.usedOfflineFallback)
        assertTrue(fallbackResult.fallbackReason.orEmpty().contains("503"))
        assertEquals(1, fallbackResult.operations.size)
        assertEquals("开会", fallbackResult.operations.first().title)
        assertEquals("2026-11-30T15:00:00+08:00", fallbackResult.operations.first().dueAtIso)

        val recorded = server.takeRequest()
        assertEquals("/v1/chat/completions", recorded.target)

        // When preferOfflineParser == true, no network call should be made
        val offlineOnly = llmClient.plan(
            inputText = "10分钟后关火，强提醒",
            config = config.copy(preferOfflineParser = true),
            apiKey = "sk-test-dummy-token-000",
            context = sampleContext(),
        )
        assertTrue(offlineOnly.usedOfflineFallback)
        assertEquals(0, server.requestCount - 1)
        assertEquals(AckMode.ALARM, offlineOnly.operations.first().ackMode)
    }

    @Test
    fun llmTestConnectionCallsModelsEndpoint() = runTest {
        server.enqueue(
            MockResponse.Builder()
                .code(200)
                .body("""{"object":"list","data":[{"id":"deepseek-flash"},{"id":"deepseek-chat"}]}""")
                .build(),
        )

        val okRes = llmClient.testConnection(
            config = AiConfig(llmBaseUrl = baseUrl()),
            apiKey = "sk-test-dummy-token-000",
        )
        assertTrue(okRes.ok)
        assertEquals(2, okRes.modelCount)

        val req = server.takeRequest()
        assertEquals("GET", req.method)
        assertEquals("/v1/models", req.target)
        assertEquals("Bearer sk-test-dummy-token-000", req.headers["Authorization"])

        server.enqueue(MockResponse.Builder().code(401).body("""{"error":{"message":"invalid key"}}""").build())
        val failRes = llmClient.testConnection(
            config = AiConfig(llmBaseUrl = baseUrl("/v1")),
            apiKey = "sk-bad-dummy-key",
        )
        assertFalse(failRes.ok)
        assertTrue(failRes.message.contains("401"))
        assertEquals("/v1/models", server.takeRequest().target)
    }

    @Test
    fun asrClientSendsDeepSeekMultipartAndParsesTranscript() = runTest {
        server.enqueue(
            MockResponse.Builder()
                .code(200)
                .addHeader("Content-Type", "application/json")
                .body("""{"request_id":"req-123","text":"每周三晚上八点倒垃圾，需要确认","duration_ms":3200}""")
                .build(),
        )

        val fakeWav = WavHeaderWriter.buildHeader(4) + byteArrayOf(1, 0, 2, 0)
        val config = AiConfig(
            llmBaseUrl = baseUrl("/v1/"),
            asrProvider = AsrProvider.DEEPSEEK,
            hasLlmApiKey = true,
        )

        val res = asrClient.transcribeBytes(
            wavBytes = fakeWav,
            config = config,
            llmApiKey = "sk-test-asr-dummy-000",
            asrApiKey = null,
        )

        assertEquals("每周三晚上八点倒垃圾，需要确认", res.text)
        assertEquals(3200L, res.durationMs)
        assertEquals(AsrProvider.DEEPSEEK, res.provider)

        val recorded = server.takeRequest()
        assertEquals("POST", recorded.method)
        assertEquals("/v1/tools/asr", recorded.target)
        assertEquals("Bearer sk-test-asr-dummy-000", recorded.headers["Authorization"])
        val contentType = recorded.headers["Content-Type"].orEmpty()
        assertTrue("Expected multipart/form-data, got $contentType", contentType.startsWith("multipart/form-data"))
        val rawBody = recorded.body?.utf8().orEmpty()
        assertTrue("Must contain file form-data part", rawBody.contains("name=\"file\"; filename=\"speech.wav\""))
        assertTrue("Must specify audio/wav media type", rawBody.contains("audio/wav"))
    }

    @Test
    fun asrClientSendsOpenAiCompatibleMultipartWithModelField() = runTest {
        server.enqueue(
            MockResponse.Builder()
                .code(200)
                .addHeader("Content-Type", "application/json")
                .body("""{"text":"明天下午三点开会"}""")
                .build(),
        )

        val fakeWav = WavHeaderWriter.buildHeader(4) + byteArrayOf(0, 0, 0, 0)
        val config = AiConfig(
            asrProvider = AsrProvider.OPENAI_COMPATIBLE,
            asrBaseUrl = baseUrl(),
            asrModel = "FunAudioLLM/SenseVoiceSmall",
            hasAsrApiKey = true,
        )

        val res = asrClient.transcribeBytes(
            wavBytes = fakeWav,
            config = config,
            llmApiKey = null,
            asrApiKey = "sk-openai-compat-dummy",
        )

        assertEquals("明天下午三点开会", res.text)
        assertEquals(AsrProvider.OPENAI_COMPATIBLE, res.provider)

        val recorded = server.takeRequest()
        assertEquals("POST", recorded.method)
        assertEquals("/v1/audio/transcriptions", recorded.target)
        assertEquals("Bearer sk-openai-compat-dummy", recorded.headers["Authorization"])
        val rawBody = recorded.body?.utf8().orEmpty()
        assertTrue(rawBody.contains("name=\"file\"; filename=\"speech.wav\""))
        assertTrue(rawBody.contains("name=\"model\""))
        assertTrue(rawBody.contains("FunAudioLLM/SenseVoiceSmall"))
    }

    @Test
    fun wavHeaderWriterProducesValid16kMono16BitRiffHeader() {
        val pcmSize = 32_000 // 1 second of 16kHz 16-bit mono PCM
        val header = WavHeaderWriter.buildHeader(pcmSize)
        assertEquals(44, header.size)
        assertEquals("RIFF", String(header, 0, 4, Charsets.US_ASCII))
        assertEquals("WAVE", String(header, 8, 4, Charsets.US_ASCII))
        assertEquals("fmt ", String(header, 12, 4, Charsets.US_ASCII))
        assertEquals("data", String(header, 36, 4, Charsets.US_ASCII))

        val buf = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(36 + pcmSize, buf.getInt(4))
        assertEquals(16, buf.getInt(16))
        assertEquals(1.toShort(), buf.getShort(20)) // PCM
        assertEquals(1.toShort(), buf.getShort(22)) // Mono
        assertEquals(16_000, buf.getInt(24)) // 16kHz
        assertEquals(32_000, buf.getInt(28)) // Byte rate
        assertEquals(2.toShort(), buf.getShort(32)) // Block align
        assertEquals(16.toShort(), buf.getShort(34)) // 16-bit
        assertEquals(pcmSize, buf.getInt(40))
    }

    @Test
    fun urlNormalizationHandlesTrailingSlashesAndV1() {
        assertEquals("https://api.deepseek.com/v1/chat/completions", LlmTodoClient.buildChatCompletionsUrl("https://api.deepseek.com"))
        assertEquals("https://api.deepseek.com/v1/chat/completions", LlmTodoClient.buildChatCompletionsUrl("https://api.deepseek.com/"))
        assertEquals("https://api.deepseek.com/v1/chat/completions", LlmTodoClient.buildChatCompletionsUrl("https://api.deepseek.com/v1"))
        assertEquals("https://api.deepseek.com/v1/chat/completions", LlmTodoClient.buildChatCompletionsUrl("https://api.deepseek.com/v1/"))

        assertEquals("https://api.deepseek.com/v1/tools/asr", AsrClient.buildDeepSeekAsrUrl("https://api.deepseek.com"))
        assertEquals("https://api.deepseek.com/v1/tools/asr", AsrClient.buildDeepSeekAsrUrl("https://api.deepseek.com/v1/"))
        assertEquals("https://api.deepseek.com/v1/tools/asr", AsrClient.buildDeepSeekAsrUrl("https://api.deepseek.com/v1"))
    }
}
