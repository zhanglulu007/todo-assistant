package com.todoassistant.ui.ai

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.todoassistant.data.ai.AiOperationExecutor
import com.todoassistant.data.ai.AsrClient
import com.todoassistant.data.ai.LlmTodoClient
import com.todoassistant.data.ai.WavVoiceRecorder
import com.todoassistant.data.preferences.DevicePreferencesRepository
import com.todoassistant.domain.ai.AiConfig
import com.todoassistant.domain.ai.AiExecutionSummary
import com.todoassistant.domain.ai.AiOperation
import com.todoassistant.domain.ai.AiPlanResult
import com.todoassistant.domain.ai.AiQueryMatch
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

data class AiAssistantUiState(
    val inputText: String = "",
    val isPlanning: Boolean = false,
    val isTranscribing: Boolean = false,
    val isExecuting: Boolean = false,
    val plan: AiPlanResult? = null,
    val selectedOperationIds: Set<String> = emptySet(),
    val queryResults: List<Pair<AiOperation, List<AiQueryMatch>>> = emptyList(),
    val executionSummary: AiExecutionSummary? = null,
    val snackbarMessage: String? = null,
    val errorMessage: String? = null,
)

@HiltViewModel
class AiAssistantViewModel @Inject constructor(
    private val preferencesRepository: DevicePreferencesRepository,
    private val llmTodoClient: LlmTodoClient,
    private val asrClient: AsrClient,
    private val wavVoiceRecorder: WavVoiceRecorder,
    private val executor: AiOperationExecutor,
) : ViewModel() {

    val aiConfig: StateFlow<AiConfig> = preferencesRepository.aiConfigFlow.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000L),
        initialValue = AiConfig(),
    )

    val isRecording: StateFlow<Boolean> = wavVoiceRecorder.isRecording
    val amplitude: StateFlow<Float> = wavVoiceRecorder.amplitude
    val elapsedSeconds: StateFlow<Int> = wavVoiceRecorder.elapsedSeconds

    private val _uiState = MutableStateFlow(AiAssistantUiState())
    val uiState: StateFlow<AiAssistantUiState> = _uiState.asStateFlow()

    fun updateInputText(text: String) {
        _uiState.update { it.copy(inputText = text, errorMessage = null) }
    }

    fun clearInput() {
        _uiState.update {
            it.copy(
                inputText = "",
                errorMessage = null,
            )
        }
    }

    fun setPreferOfflineParser(preferOffline: Boolean) {
        viewModelScope.launch {
            preferencesRepository.setPreferOfflineParser(preferOffline)
        }
    }

    fun applyQuickExample(example: String) {
        _uiState.update { it.copy(inputText = example, errorMessage = null) }
        planInput(example)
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

                _uiState.update {
                    it.copy(
                        isPlanning = false,
                        plan = plan,
                        selectedOperationIds = defaultSelected,
                        queryResults = readResults,
                    )
                }
            } catch (t: Throwable) {
                _uiState.update {
                    it.copy(
                        isPlanning = false,
                        errorMessage = "解析失败：${t.message ?: "未知错误"}",
                    )
                }
            }
        }
    }

    fun toggleOperationSelection(operationId: String) {
        _uiState.update { state ->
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
            val allIds = state.plan?.writeOperations?.map { it.id }?.toSet().orEmpty()
            state.copy(selectedOperationIds = allIds)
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
                queryResults = emptyList(),
                executionSummary = null,
                errorMessage = null,
            )
        }
    }

    fun executeSelectedOperations() {
        val currentPlan = _uiState.value.plan ?: return
        val selectedIds = _uiState.value.selectedOperationIds
        val toExecute = currentPlan.writeOperations.filter { it.id in selectedIds }
        if (toExecute.isEmpty() || _uiState.value.isExecuting) return

        viewModelScope.launch {
            _uiState.update { it.copy(isExecuting = true, errorMessage = null) }
            try {
                val summary = executor.executeOperations(toExecute)
                val snackText = buildString {
                    append("已完成 ${summary.succeededCount}/${summary.results.size} 项操作")
                    if (summary.failedCount > 0) {
                        append("（${summary.failedCount} 项失败）")
                    }
                    summary.syncStatusMessage?.let { syncMsg ->
                        append(" · $syncMsg")
                    }
                }
                _uiState.update { state ->
                    val remainingPlan = if (summary.failedCount == 0) null else state.plan
                    val remainingSelected = if (summary.failedCount == 0) {
                        emptySet()
                    } else {
                        val failedIds = summary.results.filter { !it.success }.map { it.operationId }.toSet()
                        state.selectedOperationIds.intersect(failedIds)
                    }
                    state.copy(
                        isExecuting = false,
                        plan = remainingPlan,
                        selectedOperationIds = remainingSelected,
                        executionSummary = summary,
                        snackbarMessage = snackText,
                    )
                }
            } catch (t: Throwable) {
                _uiState.update {
                    it.copy(
                        isExecuting = false,
                        errorMessage = "执行失败：${t.message ?: "未知错误"}",
                    )
                }
            }
        }
    }

    fun startVoiceRecording() {
        if (_uiState.value.isTranscribing || _uiState.value.isPlanning) return
        _uiState.update { it.copy(errorMessage = null) }
        val started = wavVoiceRecorder.start(
            scope = viewModelScope,
            onAutoStop = { file ->
                transcribeAndPlanFile(file)
            },
        )
        started.onFailure { err ->
            _uiState.update {
                it.copy(errorMessage = err.message ?: "无法启动麦克风录音")
            }
        }
    }

    fun stopVoiceRecordingAndTranscribe() {
        viewModelScope.launch {
            val file = wavVoiceRecorder.stop()
            if (file == null) {
                _uiState.update { it.copy(errorMessage = "录音时间过短，请重试") }
                return@launch
            }
            transcribeAndPlanFile(file)
        }
    }

    fun cancelVoiceRecording() {
        wavVoiceRecorder.cancel()
    }

    fun onSystemSpeechResult(transcript: String) {
        val clean = transcript.trim()
        if (clean.isEmpty()) {
            _uiState.update { it.copy(errorMessage = "未识别到语音内容") }
            return
        }
        _uiState.update { it.copy(inputText = clean, errorMessage = null) }
        planInput(clean)
    }

    fun onVoicePermissionDenied() {
        _uiState.update { it.copy(errorMessage = "未授予麦克风录音权限，无法录音（也可使用系统语音或文字输入）") }
    }

    fun onSystemSpeechUnavailable() {
        _uiState.update { it.copy(errorMessage = "当前设备未安装系统语音识别服务，请使用内置录音或文字输入") }
    }

    fun consumeSnackbarMessage() {
        _uiState.update { it.copy(snackbarMessage = null) }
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
                _uiState.update {
                    it.copy(
                        isTranscribing = false,
                        inputText = result.text,
                    )
                }
                planInput(result.text)
            } catch (t: Throwable) {
                _uiState.update {
                    it.copy(
                        isTranscribing = false,
                        errorMessage = "语音识别失败：${t.message ?: "请检查网络与 API Key"}",
                    )
                }
            } finally {
                runCatching { wavFile.delete() }
            }
        }
    }

    override fun onCleared() {
        wavVoiceRecorder.cancel()
        super.onCleared()
    }
}
