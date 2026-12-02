package com.todoassistant.data.ai

import com.todoassistant.domain.ai.AiConfig
import com.todoassistant.domain.ai.AsrProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton

data class AsrResult(
    val text: String,
    val durationMs: Long? = null,
    val provider: AsrProvider,
)

@Singleton
class AsrClient @Inject constructor(
    baseOkHttpClient: OkHttpClient,
    private val json: Json,
) {
    private val asrHttpClient: OkHttpClient = baseOkHttpClient.newBuilder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .writeTimeout(60, TimeUnit.SECONDS)
        .callTimeout(90, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build()

    suspend fun transcribe(
        wavFile: File,
        config: AiConfig,
        llmApiKey: String?,
        asrApiKey: String?,
    ): AsrResult {
        if (!wavFile.isFile) {
            throw IOException("录音文件不存在：${wavFile.name}")
        }
        val length = wavFile.length()
        if (length <= 44L) {
            throw IOException("录音时长过短，未采集到有效语音")
        }
        if (length > MAX_WAV_BYTES) {
            throw IOException("录音文件超过 8 MiB 上限，请缩短语音时长")
        }
        val bytes = withContext(Dispatchers.IO) { wavFile.readBytes() }
        return transcribeBytes(
            wavBytes = bytes,
            config = config,
            llmApiKey = llmApiKey,
            asrApiKey = asrApiKey,
        )
    }

    suspend fun transcribeBytes(
        wavBytes: ByteArray,
        config: AiConfig,
        llmApiKey: String?,
        asrApiKey: String?,
    ): AsrResult {
        // A-02: Hard privacy guard — never send network ASR requests while offline-only mode is enabled.
        if (config.preferOfflineParser) {
            throw IllegalStateException("当前处于离线模式，已禁止云端语音上传，请改用系统语音或切换在线模式")
        }
        if (wavBytes.isEmpty()) {
            throw IOException("音频数据为空")
        }
        if (wavBytes.size > MAX_WAV_BYTES) {
            throw IOException("录音大小超过 8 MiB 上限")
        }

        return when (config.asrProvider) {
            AsrProvider.DEEPSEEK -> transcribeDeepSeek(
                wavBytes = wavBytes,
                baseUrl = config.llmBaseUrl,
                apiKey = asrApiKey?.trim()?.ifBlank { null } ?: llmApiKey?.trim()?.ifBlank { null },
            )

            AsrProvider.OPENAI_COMPATIBLE -> transcribeOpenAiCompatible(
                wavBytes = wavBytes,
                asrBaseUrl = config.asrBaseUrl,
                asrModel = config.asrModel,
                apiKey = asrApiKey?.trim()?.ifBlank { null } ?: llmApiKey?.trim()?.ifBlank { null },
            )

            AsrProvider.SYSTEM -> throw IllegalStateException("当前设置为系统语音输入，请点击「系统语音」或切换云端语音识别")
        }
    }

    private suspend fun transcribeDeepSeek(
        wavBytes: ByteArray,
        baseUrl: String,
        apiKey: String?,
    ): AsrResult {
        val key = apiKey?.trim().orEmpty()
        if (key.isEmpty()) {
            throw IllegalStateException("请先在「设置」中配置 DeepSeek API Key")
        }

        val url = buildDeepSeekAsrUrl(baseUrl)
        val multipart = MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .addFormDataPart(
                "file",
                "speech.wav",
                wavBytes.toRequestBody(WAV_MEDIA_TYPE),
            )
            .build()

        val request = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer $key")
            .post(multipart)
            .build()

        return executeAsrRequest(request, AsrProvider.DEEPSEEK)
    }

    private suspend fun transcribeOpenAiCompatible(
        wavBytes: ByteArray,
        asrBaseUrl: String,
        asrModel: String,
        apiKey: String?,
    ): AsrResult {
        val cleanBase = asrBaseUrl.trim()
        if (cleanBase.isEmpty()) {
            throw IllegalStateException("请先在「设置」中填写 OpenAI 兼容 ASR Base URL")
        }
        val cleanModel = asrModel.trim()
        if (cleanModel.isEmpty()) {
            throw IllegalStateException("请先在「设置」中填写 ASR 模型名称")
        }

        val url = buildOpenAiAsrUrl(cleanBase)
        val multipart = MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .addFormDataPart(
                "file",
                "speech.wav",
                wavBytes.toRequestBody(WAV_MEDIA_TYPE),
            )
            .addFormDataPart("model", cleanModel)
            .build()

        val reqBuilder = Request.Builder()
            .url(url)
            .post(multipart)
        val cleanKey = apiKey?.trim().orEmpty()
        if (cleanKey.isNotEmpty()) {
            reqBuilder.header("Authorization", "Bearer $cleanKey")
        }

        return executeAsrRequest(reqBuilder.build(), AsrProvider.OPENAI_COMPATIBLE)
    }

    private suspend fun executeAsrRequest(
        request: Request,
        provider: AsrProvider,
    ): AsrResult = withContext(Dispatchers.IO) {
        asrHttpClient.newCall(request).execute().use { response ->
            val rawBody = response.body.string()
            if (!response.isSuccessful) {
                val errMsg = extractErrorMessage(rawBody)
                val suffix = if (errMsg != null) "：$errMsg" else ""
                throw IOException("语音识别服务返回 HTTP ${response.code}$suffix")
            }

            val root = runCatching { json.parseToJsonElement(rawBody).jsonObject }.getOrNull()
                ?: throw IOException("语音识别响应格式无效")
            val text = (root["text"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
            val durationMs = (root["duration_ms"] as? JsonPrimitive)?.longOrNull
            if (text.isEmpty()) {
                throw IOException("未识别出有效语音文字，请靠近麦克风重试")
            }
            AsrResult(
                text = text,
                durationMs = durationMs,
                provider = provider,
            )
        }
    }

    private fun extractErrorMessage(rawBody: String): String? = runCatching {
        val obj = json.parseToJsonElement(rawBody).jsonObject
        val errObj = obj["error"] as? JsonObject
        (errObj?.get("message") as? JsonPrimitive)?.contentOrNull?.take(120)
            ?: (obj["message"] as? JsonPrimitive)?.contentOrNull?.take(120)
    }.getOrNull()

    companion object {
        private val WAV_MEDIA_TYPE = "audio/wav".toMediaType()
        const val MAX_WAV_BYTES = 8 * 1024 * 1024L

        fun buildDeepSeekAsrUrl(baseUrl: String): String {
            var cleaned = baseUrl.trim().trimEnd('/').ifBlank { AiConfig.DEFAULT_LLM_BASE_URL }
            if (cleaned.endsWith("/v1", ignoreCase = true)) {
                cleaned = cleaned.dropLast(3).trimEnd('/')
            }
            return "$cleaned/v1/tools/asr"
        }

        fun buildOpenAiAsrUrl(asrBaseUrl: String): String {
            val cleaned = asrBaseUrl.trim().trimEnd('/')
            return if (cleaned.endsWith("/v1", ignoreCase = true)) {
                "$cleaned/audio/transcriptions"
            } else {
                "$cleaned/v1/audio/transcriptions"
            }
        }
    }
}
