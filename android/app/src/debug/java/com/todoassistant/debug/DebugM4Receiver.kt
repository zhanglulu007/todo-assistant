package com.todoassistant.debug

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import com.todoassistant.data.ApplicationScope
import com.todoassistant.data.ai.AiOperationExecutor
import com.todoassistant.data.ai.AsrClient
import com.todoassistant.data.ai.LlmTodoClient
import com.todoassistant.data.preferences.DevicePreferencesRepository
import com.todoassistant.domain.ai.AsrProvider
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import java.io.File
import javax.inject.Inject

/**
 * Debug-only exported BroadcastReceiver for ADB-driven M4 AI & ASR verification.
 * NEVER logs any API key value.
 *
 * Examples:
 * - `adb shell am broadcast -a com.todoassistant.DEBUG_AI_SET_KEY -n com.todoassistant/.debug.DebugM4Receiver --es apiKey ... --es baseUrl https://api.deepseek.com --es model deepseek-flash --es asrProvider deepseek`
 * - `adb shell am broadcast -a com.todoassistant.DEBUG_AI_PARSE -n com.todoassistant/.debug.DebugM4Receiver --es text "每周三晚上8点倒垃圾，要确认" --ez offline false`
 * - `adb shell am broadcast -a com.todoassistant.DEBUG_AI_ASR -n com.todoassistant/.debug.DebugM4Receiver --es wavPath "/data/local/tmp/sample.wav"`
 */
@AndroidEntryPoint
class DebugM4Receiver : BroadcastReceiver() {

    @Inject
    lateinit var preferencesRepository: DevicePreferencesRepository

    @Inject
    lateinit var llmTodoClient: LlmTodoClient

    @Inject
    lateinit var asrClient: AsrClient

    @Inject
    lateinit var aiOperationExecutor: AiOperationExecutor

    @Inject
    @ApplicationScope
    lateinit var appScope: CoroutineScope

    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        when (action) {
            ACTION_DEBUG_AI_SET_KEY -> {
                val pendingResult = goAsync()
                appScope.launch {
                    try {
                        if (intent.hasExtra(EXTRA_API_KEY)) {
                            val raw = intent.getStringExtra(EXTRA_API_KEY).orEmpty()
                            if (raw == CLEAR_SENTINEL || raw.isBlank()) {
                                preferencesRepository.clearLlmApiKey()
                            } else {
                                preferencesRepository.saveLlmApiKey(raw)
                            }
                        }
                        if (intent.hasExtra(EXTRA_BASE_URL)) {
                            intent.getStringExtra(EXTRA_BASE_URL)?.let {
                                preferencesRepository.setLlmBaseUrl(it)
                            }
                        }
                        if (intent.hasExtra(EXTRA_MODEL)) {
                            intent.getStringExtra(EXTRA_MODEL)?.let {
                                preferencesRepository.setLlmModel(it)
                            }
                        }
                        if (intent.hasExtra(EXTRA_ASR_PROVIDER)) {
                            intent.getStringExtra(EXTRA_ASR_PROVIDER)?.let {
                                preferencesRepository.setAsrProvider(AsrProvider.fromWireName(it))
                            }
                        }
                        if (intent.hasExtra(EXTRA_ASR_BASE_URL)) {
                            intent.getStringExtra(EXTRA_ASR_BASE_URL)?.let {
                                preferencesRepository.setAsrBaseUrl(it)
                            }
                        }
                        if (intent.hasExtra(EXTRA_ASR_MODEL)) {
                            intent.getStringExtra(EXTRA_ASR_MODEL)?.let {
                                preferencesRepository.setAsrModel(it)
                            }
                        }
                        if (intent.hasExtra(EXTRA_ASR_API_KEY)) {
                            val rawAsr = intent.getStringExtra(EXTRA_ASR_API_KEY).orEmpty()
                            if (rawAsr == CLEAR_SENTINEL || rawAsr.isBlank()) {
                                preferencesRepository.clearAsrApiKey()
                            } else {
                                preferencesRepository.saveAsrApiKey(rawAsr)
                            }
                        }
                        if (intent.hasExtra(EXTRA_PREFER_OFFLINE)) {
                            preferencesRepository.setPreferOfflineParser(
                                intent.getBooleanExtra(EXTRA_PREFER_OFFLINE, false),
                            )
                        }

                        val updated = preferencesRepository.getAiConfig()
                        Log.i(
                            TAG,
                            "DEBUG_AI_SET_KEY_OK hasLlmApiKey=${updated.hasLlmApiKey} " +
                                "hasAsrApiKey=${updated.hasAsrApiKey} baseUrl=${updated.llmBaseUrl} " +
                                "model=${updated.llmModel} asrProvider=${updated.asrProvider.wireName} " +
                                "preferOffline=${updated.preferOfflineParser}",
                        )
                    } catch (t: Throwable) {
                        Log.e(TAG, "DEBUG_AI_SET_KEY_ERROR err=${t.message}", t)
                    } finally {
                        pendingResult.finish()
                    }
                }
            }

            ACTION_DEBUG_AI_PARSE -> {
                val text = intent.getStringExtra(EXTRA_TEXT).orEmpty()
                val hasOfflineExtra = intent.hasExtra(EXTRA_OFFLINE)
                val offlineOverride = intent.getBooleanExtra(EXTRA_OFFLINE, false)
                val pendingResult = goAsync()
                appScope.launch {
                    try {
                        val storedConfig = preferencesRepository.getAiConfig()
                        val effectiveConfig = if (hasOfflineExtra) {
                            storedConfig.copy(preferOfflineParser = offlineOverride)
                        } else {
                            storedConfig
                        }
                        val apiKey = if (effectiveConfig.preferOfflineParser) {
                            null
                        } else {
                            preferencesRepository.getLlmApiKey()
                        }
                        val snapshot = aiOperationExecutor.buildContextSnapshot()
                        val plan = llmTodoClient.plan(
                            inputText = text,
                            config = effectiveConfig,
                            apiKey = apiKey,
                            context = snapshot,
                        )
                        val kinds = plan.operations.joinToString(",") { it.kind.wireName }
                        val summaries = plan.operations.joinToString(" | ") { it.summary }
                        Log.i(
                            TAG,
                            "DEBUG_AI_PARSE_RESULT usedOffline=${plan.usedOfflineFallback} " +
                                "model=${plan.modelUsed ?: "offline"} opCount=${plan.operations.size} " +
                                "kinds=[$kinds] fallbackReason=${plan.fallbackReason ?: "none"} " +
                                "summaries=\"$summaries\"",
                        )
                    } catch (t: Throwable) {
                        Log.e(TAG, "DEBUG_AI_PARSE_ERROR err=${t.message}", t)
                    } finally {
                        pendingResult.finish()
                    }
                }
            }

            ACTION_DEBUG_AI_ASR -> {
                val wavPath = intent.getStringExtra(EXTRA_WAV_PATH).orEmpty()
                val pendingResult = goAsync()
                appScope.launch {
                    try {
                        val file = File(wavPath)
                        val config = preferencesRepository.getAiConfig()
                        val llmKey = preferencesRepository.getLlmApiKey()
                        val asrKey = preferencesRepository.getAsrApiKey()
                        val result = asrClient.transcribe(
                            wavFile = file,
                            config = config,
                            llmApiKey = llmKey,
                            asrApiKey = asrKey,
                        )
                        Log.i(
                            TAG,
                            "DEBUG_AI_ASR_RESULT ok=true provider=${result.provider.wireName} " +
                                "durationMs=${result.durationMs ?: -1} text=\"${result.text}\"",
                        )
                    } catch (t: Throwable) {
                        Log.e(TAG, "DEBUG_AI_ASR_RESULT ok=false err=${t.message}", t)
                    } finally {
                        pendingResult.finish()
                    }
                }
            }
        }
    }

    companion object {
        const val TAG = "TodoM4Debug"
        const val ACTION_DEBUG_AI_SET_KEY = "com.todoassistant.DEBUG_AI_SET_KEY"
        const val ACTION_DEBUG_AI_PARSE = "com.todoassistant.DEBUG_AI_PARSE"
        const val ACTION_DEBUG_AI_ASR = "com.todoassistant.DEBUG_AI_ASR"
        const val EXTRA_API_KEY = "apiKey"
        const val EXTRA_BASE_URL = "baseUrl"
        const val EXTRA_MODEL = "model"
        const val EXTRA_ASR_PROVIDER = "asrProvider"
        const val EXTRA_ASR_BASE_URL = "asrBaseUrl"
        const val EXTRA_ASR_MODEL = "asrModel"
        const val EXTRA_ASR_API_KEY = "asrApiKey"
        const val EXTRA_PREFER_OFFLINE = "preferOffline"
        const val EXTRA_TEXT = "text"
        const val EXTRA_OFFLINE = "offline"
        const val EXTRA_WAV_PATH = "wavPath"
        private const val CLEAR_SENTINEL = "__CLEAR__"
    }
}
