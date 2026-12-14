package com.todoassistant.ui.ai

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.todoassistant.data.ai.AiOperationExecutor
import com.todoassistant.data.ai.AsrClient
import com.todoassistant.data.ai.LlmTodoClient
import com.todoassistant.data.ai.WavVoiceRecorder
import com.todoassistant.data.preferences.DevicePreferencesRepository
import com.todoassistant.domain.UuidV7
import com.todoassistant.domain.ai.AiConfig
import com.todoassistant.domain.ai.AiExecutionSummary
import com.todoassistant.domain.ai.AiOperation
import com.todoassistant.domain.ai.AiPlanResult
import com.todoassistant.domain.ai.AiQueryMatch
import com.todoassistant.domain.ai.AsrProvider
import com.todoassistant.ui.common.ErrorText
import com.todoassistant.ui.common.UiEventBus
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.io.File
import javax.inject.Inject

data class AiTurnHistoryItem(
    val id: String = UuidV7.generate(),
    val inputText: String,
    val assistantReply: String,
    val summaryText: String? = null,
    val timestampMs: Long = System.currentTimeMillis(),
)

data class AiAssistantUiState(
    val inputText: String = "",
    val focusInputTrigger: Int = 0,
    val isPlanning: Boolean = false,
    val isTranscribing: Boolean = false,
    val isExecuting: Boolean = false,
    val plan: AiPlanResult? = null,
    val selectedOperationIds: Set<String> = emptySet(),
    /** A-01: Operations already succeeded in this plan are locked and cannot execute twice. */
    val executedOperationIds: Set<String> = emptySet(),
    val queryResults: List<Pair<AiOperation, List<AiQueryMatch>>> = emptyList(),
    val executionSummary: AiExecutionSummary? = null,
    val turnHistory: List<AiTurnHistoryItem> = emptyList(),
    val errorMessage: String? = null,
    val hasRetainedAudio: Boolean = false,
)

@HiltViewModel
class AiAssistantViewModel @Inject constructor(
    private val preferencesRepository: DevicePreferencesRepository,
    private val llmTodoClient: LlmTodoClient,
    private val asrClient: AsrClient,
    private val wavVoiceRecorder: WavVoiceRecorder,
    private val executor: AiOperationExecutor,
    val uiEventBus: UiEventBus,
) : ViewModel() {

    val aiConfig: StateFlow<AiConfig> = preferencesRepository.aiConfigFlow.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000L),
        initialValue = AiConfig(),
    )

    /** Emits `null` until real DataStore value loads so cold-start voice deep links never race synthetic defaults. */
    val aiConfigLoaded: StateFlow<AiConfig?> = preferencesRepository.aiConfigFlow.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000L),
        initialValue = null,
    )

    val isRecording: StateFlow<Boolean> = wavVoiceRecorder.isRecording
    val amplitude: StateFlow<Float> = wavVoiceRecorder.amplitude
    val elapsedSeconds: StateFlow<Int> = wavVoiceRecorder.elapsedSeconds

    private val _uiState = MutableStateFlow(AiAssistantUiState())
    val uiState: StateFlow<AiAssistantUiState> = _uiState.asStateFlow()

    private var retainedAudioFile: File? = null

    /** A-02: Offline mode strictly uses system speech, never cloud ASR. */
    fun shouldUseSystemSpeech(config: AiConfig): Boolean =
        config.preferOfflineParser || config.asrProvider == AsrProvider.SYSTEM

    fun needsAsrKeyPrompt(config: AiConfig): Boolean {
        if (shouldUseSystemSpeech(config)) return false
        return when (config.asrProvider) {
            AsrProvider.DEEPSEEK -> !config.hasLlmApiKey && !config.hasAsrApiKey
            AsrProvider.OPENAI_COMPATIBLE ->
                config.asrBaseUrl.isBlank() || (!config.hasAsrApiKey && !config.hasLlmApiKey)
            AsrProvider.SYSTEM -> false
        }
    }

    fun updateInputText(text: String) {
        _uiState.update { it.copy(inputText = text, errorMessage = null) }
    }

    fun clearInput() {
        deleteRetainedAudio()
        _uiState.update {
            it.copy(
                inputText = "",
                errorMessage = null,
                hasRetainedAudio = false,
            )
        }
    }

    fun setPreferOfflineParser(preferOffline: Boolean) {
        viewModelScope.launch {
            preferencesRepository.setPreferOfflineParser(preferOffline)
            uiEventBus.showMessage(if (preferOffline) "已切换至离线规则引擎" else "已切换至在线模型模式")
        }
    }

    /** A-03: Quick examples only populate input & focus the field without auto-planning. */
    fun fillQuickExample(example: String) {
        _uiState.update {
            it.copy(
                inputText = example,
                errorMessage = null,
                focusInputTrigger = it.focusInputTrigger + 1,
            )
        }
    }

    fun clearHistory() {
        _uiState.update { it.copy(turnHistory = emptyList()) }
    }

    fun planInput(overrideText: String? = null) {
        val text = (overrideText ?: _uiState.value.inputText).trim()
        if (text.isEmpty()) {
            _uiState.update { it.copy(errorMessage = "请输入或说出需要处理的待办指令") }
            return
        }
        if (_uiState.value.isPlanning || _uiState.value.isExecuting) return

        viewModelScope.launch {
            _uiState.update {
                it.copy(
                    inputText = text,
                    isPlanning = true,
                    errorMessage = null,
                    executionSummary = null,
                )
            }
            try {
                val config = preferencesRepository.getAiConfig()
                val apiKey = preferencesRepository.getLlmApiKey()
                val context = executor.buildContextSnapshot()
                val plan = llmTodoClient.plan(
                    inputText = text,
                    config = config,
                    apiKey = apiKey,
                    context = context,
                )

                val readResults = ArrayList<Pair<AiOperation, List<AiQueryMatch>>>()
                for (readOp in plan.readOperations) {
                    val matches = executor.executeQuery(readOp)
                    readResults.add(readOp to matches)
                }

                val defaultSelected = plan.writeOperations.map { it.id }.toSet()

                _uiState.update { state ->
                    val nextHistory = if (plan.writeOperations.isEmpty()) {
                        appendHistory(
                            existing = state.turnHistory,
                            item = AiTurnHistoryItem(
                                inputText = text,
                                assistantReply = plan.assistantReply,
                                summaryText = if (readResults.isNotEmpty()) {
                                    "查询到 ${readResults.sumOf { it.second.size }} 项"
                                } else {
                                    null
                                },
                            ),
                        )
                    } else {
                        state.turnHistory
                    }
                    state.copy(
                        isPlanning = false,
                        plan = plan,
                        selectedOperationIds = defaultSelected,
                        executedOperationIds = emptySet(),
                        queryResults = readResults,
                        turnHistory = nextHistory,
                    )
                }
            } catch (t: Throwable) {
                _uiState.update {
                    it.copy(
                        isPlanning = false,
                        errorMessage = ErrorText.from(t, "解析失败，请稍后重试"),
                    )
                }
            }
        }
    }

    fun toggleOperationSelection(operationId: String) {
        _uiState.update { state ->
            // A-01: Locked succeeded ops cannot be toggled again.
            if (operationId in state.executedOperationIds) return@update state
            val next = if (operationId in state.selectedOperationIds) {
                state.selectedOperationIds - operationId
            } else {
                state.selectedOperationIds + operationId
            }
            state.copy(selectedOperationIds = next)
        }
    }

    fun selectAllOperations() {
        _uiState.update { state ->
            val pendingIds = state.plan?.writeOperations
                ?.map { it.id }
                ?.filterNot { it in state.executedOperationIds }
                ?.toSet()
                .orEmpty()
            state.copy(selectedOperationIds = pendingIds)
        }
    }

    fun deselectAllOperations() {
        _uiState.update { state ->
            state.copy(selectedOperationIds = emptySet())
        }
    }

    fun dismissExecutionSummary() {
        _uiState.update { it.copy(executionSummary = null) }
    }

    fun clearPlan() {
        _uiState.update {
            it.copy(
                plan = null,
                selectedOperationIds = emptySet(),
                executedOperationIds = emptySet(),
                queryResults = emptyList(),
                executionSummary = null,
                errorMessage = null,
            )
        }
    }

    fun executeSelectedOperations() {
        val currentState = _uiState.value
        val currentPlan = currentState.plan ?: return
        val selectedIds = currentState.selectedOperationIds - currentState.executedOperationIds
        val toExecute = currentPlan.writeOperations.filter { it.id in selectedIds }
        if (toExecute.isEmpty() || currentState.isExecuting) return

        viewModelScope.launch {
            _uiState.update { it.copy(isExecuting = true, errorMessage = null) }
            try {
                val summary = executor.executeOperations(toExecute)
                val succeededIds = summary.results
                    .filter { it.success }
                    .map { it.operationId }
                    .toSet()
                val failedIds = summary.results
                    .filter { !it.success }
                    .map { it.operationId }
                    .toSet()

                val snackText = buildString {
                    append("已完成 ${summary.succeededCount}/${summary.results.size} 项操作")
                    if (summary.failedCount > 0) {
                        append("（${summary.failedCount} 项失败）")
                    }
                    summary.syncStatusMessage?.let { syncMsg ->
                        append(" · $syncMsg")
                    }
                }

                uiEventBus.showMessage(
                    message = snackText,
                    undoToken = summary.batchUndoToken,
                    actionLabel = if (summary.batchUndoToken != null) "撤销本次全部操作" else null,
                )

                _uiState.update { state ->
                    val mergedExecuted = state.executedOperationIds + succeededIds
                    val allDone = summary.failedCount == 0
                    val nextHistory = appendHistory(
                        existing = state.turnHistory,
                        item = AiTurnHistoryItem(
                            inputText = currentPlan.inputText,
                            assistantReply = currentPlan.assistantReply,
                            summaryText = "已执行 ${summary.succeededCount} 项${if (summary.failedCount > 0) "，${summary.failedCount} 项失败" else ""}",
                        ),
                    )
                    if (allDone) {
                        state.copy(
                            inputText = "",
                            isExecuting = false,
                            plan = null,
                            selectedOperationIds = emptySet(),
                            executedOperationIds = emptySet(),
                            executionSummary = summary,
                            turnHistory = nextHistory,
                        )
                    } else {
                        // A-01: Keep plan open, lock succeeded ops, leave only failed ops checked for retry.
                        state.copy(
                            isExecuting = false,
                            plan = state.plan,
                            selectedOperationIds = failedIds,
                            executedOperationIds = mergedExecuted,
                            executionSummary = summary,
                            turnHistory = nextHistory,
                        )
                    }
                }
            } catch (t: Throwable) {
                _uiState.update {
                    it.copy(
                        isExecuting = false,
                        errorMessage = ErrorText.from(t, "执行失败，请重试"),
                    )
                }
            }
        }
    }

    fun startVoiceRecording() {
        if (wavVoiceRecorder.isRecording.value) return
        if (_uiState.value.isTranscribing || _uiState.value.isPlanning) return
        // A-02 safety guard in ViewModel too
        val currentCfg = aiConfigLoaded.value ?: aiConfig.value
        if (currentCfg.preferOfflineParser) {
            _uiState.update { it.copy(errorMessage = "离线模式下请使用系统语音输入") }
            return
        }
        _uiState.update { it.copy(errorMessage = null) }
        val started = wavVoiceRecorder.start(
            scope = viewModelScope,
            onAutoStop = { file ->
                transcribeAndPlanFile(file)
            },
        )
        started.onFailure { err ->
            _uiState.update {
                it.copy(errorMessage = ErrorText.from(err, "无法启动麦克风录音"))
            }
        }
    }

    fun stopVoiceRecordingAndTranscribe() {
        if (!wavVoiceRecorder.isRecording.value) return
        viewModelScope.launch {
            val file = wavVoiceRecorder.stop()
            if (file == null) {
                _uiState.update { it.copy(errorMessage = "录音时间太短，请按住稍长一点再说") }
                return@launch
            }
            transcribeAndPlanFile(file)
        }
    }

    fun cancelVoiceRecording() {
        wavVoiceRecorder.cancel()
    }

    fun retryRetainedAudio() {
        val file = retainedAudioFile
        if (file == null || !file.exists()) {
            _uiState.update { it.copy(hasRetainedAudio = false, errorMessage = "音频文件已过期，请重新录音") }
            return
        }
        transcribeAndPlanFile(file)
    }

    fun onSystemSpeechResult(transcript: String) {
        val clean = transcript.trim()
        if (clean.isEmpty()) {
            _uiState.update { it.copy(errorMessage = "未识别到语音内容") }
            return
        }
        deleteRetainedAudio()
        _uiState.update { it.copy(inputText = clean, errorMessage = null, hasRetainedAudio = false) }
        planInput(clean)
    }

    fun onVoicePermissionDenied() {
        _uiState.update { it.copy(errorMessage = "未授予麦克风权限，无法录音（可使用系统语音或文字输入）") }
    }

    fun onSystemSpeechUnavailable() {
        _uiState.update { it.copy(errorMessage = "当前设备未安装系统语音识别服务，请使用内置录音或文字输入") }
    }

    private fun transcribeAndPlanFile(wavFile: File) {
        viewModelScope.launch {
            _uiState.update { it.copy(isTranscribing = true, errorMessage = null) }
            try {
                val config = preferencesRepository.getAiConfig()
                val llmKey = preferencesRepository.getLlmApiKey()
                val asrKey = preferencesRepository.getAsrApiKey()
                val result = asrClient.transcribe(
                    wavFile = wavFile,
                    config = config,
                    llmApiKey = llmKey,
                    asrApiKey = asrKey,
                )
                deleteRetainedAudio()
                runCatching { wavFile.delete() }
                _uiState.update {
                    it.copy(
                        isTranscribing = false,
                        inputText = result.text,
                        hasRetainedAudio = false,
                    )
                }
                planInput(result.text)
            } catch (t: Throwable) {
                // Keep audio file so user can tap "重试识别" without re-recording
                if (retainedAudioFile != null && retainedAudioFile != wavFile) {
                    runCatching { retainedAudioFile?.delete() }
                }
                retainedAudioFile = wavFile
                _uiState.update {
                    it.copy(
                        isTranscribing = false,
                        hasRetainedAudio = wavFile.exists(),
                        errorMessage = ErrorText.from(t, "语音识别失败，请检查网络或配置"),
                    )
                }
            }
        }
    }

    private fun deleteRetainedAudio() {
        retainedAudioFile?.let { file ->
            runCatching { file.delete() }
        }
        retainedAudioFile = null
    }

    private fun appendHistory(
        existing: List<AiTurnHistoryItem>,
        item: AiTurnHistoryItem,
    ): List<AiTurnHistoryItem> = (listOf(item) + existing).take(MAX_TURN_HISTORY)

    override fun onCleared() {
        wavVoiceRecorder.cancel()
        deleteRetainedAudio()
    }

    companion object {
        private const val MAX_TURN_HISTORY = 10
    }
}
