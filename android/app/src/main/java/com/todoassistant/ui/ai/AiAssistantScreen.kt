package com.todoassistant.ui.ai

import android.Manifest
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.speech.RecognizerIntent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material.icons.rounded.AddTask
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.DeleteForever
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.OfflineBolt
import androidx.compose.material.icons.rounded.RecordVoiceOver
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.Snooze
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material.icons.rounded.Timer
import androidx.compose.material.icons.rounded.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LargeTopAppBar
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.todoassistant.data.ai.AiOperationExecutor
import com.todoassistant.domain.AckMode
import com.todoassistant.domain.ai.AiConfig
import com.todoassistant.domain.ai.AiExecutionSummary
import com.todoassistant.domain.ai.AiOperation
import com.todoassistant.domain.ai.AiOperationKind
import com.todoassistant.domain.ai.AiQueryMatch
import com.todoassistant.domain.ai.AsrProvider
import com.todoassistant.ui.components.AckModeBadge
import com.todoassistant.ui.components.StatusPill
import com.todoassistant.ui.components.TodoFormatting
import java.util.Locale

private val QUICK_EXAMPLES = listOf(
    "每周三晚上8点倒垃圾，要确认",
    "把今晚倒垃圾推到明天，顺便洗衣服开始计时",
    "完成后每隔7天换床单",
    "今天有什么待办",
)

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun AiAssistantScreen(
    onOpenSettings: () -> Unit,
    viewModel: AiAssistantViewModel = hiltViewModel(),
) {
    val aiConfig by viewModel.aiConfig.collectAsStateWithLifecycle()
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val isRecording by viewModel.isRecording.collectAsStateWithLifecycle()
    val amplitude by viewModel.amplitude.collectAsStateWithLifecycle()
    val elapsedSeconds by viewModel.elapsedSeconds.collectAsStateWithLifecycle()

    val context = LocalContext.current
    val snackbarHostState = remember { SnackbarHostState() }
    val scrollBehavior = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()
    var showDeleteConfirmDialog by remember { mutableStateOf(false) }

    val recordAudioPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (granted) {
            viewModel.startVoiceRecording()
        } else {
            viewModel.onVoicePermissionDenied()
        }
    }

    val systemSpeechLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult(),
    ) { activityResult ->
        if (activityResult.resultCode == Activity.RESULT_OK) {
            val matches = activityResult.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)
            val best = matches?.firstOrNull().orEmpty()
            if (best.isNotBlank()) {
                viewModel.onSystemSpeechResult(best)
            }
        }
    }

    fun launchSystemSpeech() {
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, "zh-CN")
            putExtra(RecognizerIntent.EXTRA_PROMPT, "请说出待办或计时指令…")
        }
        try {
            systemSpeechLauncher.launch(intent)
        } catch (_: ActivityNotFoundException) {
            viewModel.onSystemSpeechUnavailable()
        }
    }

    fun onMicButtonClick() {
        if (isRecording) {
            viewModel.stopVoiceRecordingAndTranscribe()
            return
        }
        if (aiConfig.asrProvider == AsrProvider.SYSTEM) {
            launchSystemSpeech()
            return
        }
        val granted = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.RECORD_AUDIO,
        ) == PackageManager.PERMISSION_GRANTED
        if (granted) {
            viewModel.startVoiceRecording()
        } else {
            recordAudioPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
        }
    }

    LaunchedEffect(uiState.snackbarMessage) {
        val msg = uiState.snackbarMessage
        if (!msg.isNullOrBlank()) {
            snackbarHostState.showSnackbar(msg)
            viewModel.consumeSnackbarMessage()
        }
    }

    val currentPlan = uiState.plan
    val writeOps = currentPlan?.writeOperations.orEmpty()
    val selectedWriteOps = writeOps.filter { it.id in uiState.selectedOperationIds }
    val selectedDeleteOps = selectedWriteOps.filter { it.isDestructive }

    Scaffold(
        modifier = Modifier.nestedScroll(scrollBehavior.nestedScrollConnection),
        snackbarHost = { SnackbarHost(snackbarHostState) },
        topBar = {
            LargeTopAppBar(
                title = { Text("AI 助手") },
                actions = {
                    if (!aiConfig.hasLlmApiKey) {
                        IconButton(onClick = onOpenSettings) {
                            Icon(
                                imageVector = Icons.Rounded.Settings,
                                contentDescription = "配置 AI API Key",
                            )
                        }
                    }
                },
                scrollBehavior = scrollBehavior,
            )
        },
    ) { innerPadding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            // 1. Engine Status Bar + Offline Toggle
            item(key = "engine_status_bar") {
                AiEngineStatusCard(
                    config = aiConfig,
                    onToggleOffline = viewModel::setPreferOfflineParser,
                    onOpenSettings = onOpenSettings,
                )
            }

            // 2. Natural Language & Voice Input Card
            item(key = "input_card") {
                ElevatedCard(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.elevatedCardColors(
                        containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                    ),
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        OutlinedTextField(
                            value = uiState.inputText,
                            onValueChange = viewModel::updateInputText,
                            label = { Text("自然语言或语音指令") },
                            placeholder = { Text("例如：每周三晚上8点倒垃圾，要确认") },
                            minLines = 2,
                            maxLines = 5,
                            enabled = !isRecording && !uiState.isTranscribing,
                            trailingIcon = {
                                if (uiState.inputText.isNotEmpty() && !isRecording) {
                                    IconButton(onClick = viewModel::clearInput) {
                                        Icon(Icons.Rounded.Close, contentDescription = "清空输入")
                                    }
                                }
                            },
                            modifier = Modifier.fillMaxWidth(),
                        )

                        // Live WAV Recording Panel
                        AnimatedVisibility(visible = isRecording) {
                            VoiceRecordingPanel(
                                amplitude = amplitude,
                                elapsedSeconds = elapsedSeconds,
                                onStopAndTranscribe = viewModel::stopVoiceRecordingAndTranscribe,
                                onCancel = viewModel::cancelVoiceRecording,
                            )
                        }

                        // Transcribing Indicator
                        AnimatedVisibility(visible = uiState.isTranscribing) {
                            Surface(
                                color = MaterialTheme.colorScheme.secondaryContainer,
                                contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                                shape = RoundedCornerShape(12.dp),
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Row(
                                    modifier = Modifier.padding(12.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                                ) {
                                    CircularProgressIndicator(
                                        modifier = Modifier.size(18.dp),
                                        strokeWidth = 2.dp,
                                    )
                                    Text(
                                        text = "正在通过 ${aiConfig.asrProvider.labelZh} 识别语音并解析…",
                                        style = MaterialTheme.typography.bodyMedium,
                                    )
                                }
                            }
                        }

                        // Action Buttons Row
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Button(
                                onClick = { viewModel.planInput() },
                                enabled = uiState.inputText.isNotBlank() &&
                                    !uiState.isPlanning &&
                                    !uiState.isTranscribing &&
                                    !isRecording,
                                modifier = Modifier.weight(1f),
                            ) {
                                if (uiState.isPlanning) {
                                    CircularProgressIndicator(
                                        modifier = Modifier.size(16.dp),
                                        strokeWidth = 2.dp,
                                        color = MaterialTheme.colorScheme.onPrimary,
                                    )
                                } else {
                                    Icon(
                                        Icons.AutoMirrored.Rounded.Send,
                                        contentDescription = null,
                                        modifier = Modifier.size(18.dp),
                                    )
                                }
                                Spacer(modifier = Modifier.width(6.dp))
                                Text(if (uiState.isPlanning) "解析中…" else "解析指令")
                            }

                            FilledTonalButton(
                                onClick = ::onMicButtonClick,
                                enabled = !uiState.isTranscribing && !uiState.isPlanning,
                                colors = if (isRecording) {
                                    ButtonDefaults.filledTonalButtonColors(
                                        containerColor = MaterialTheme.colorScheme.errorContainer,
                                        contentColor = MaterialTheme.colorScheme.onErrorContainer,
                                    )
                                } else {
                                    ButtonDefaults.filledTonalButtonColors()
                                },
                            ) {
                                Icon(
                                    imageVector = if (isRecording) Icons.Rounded.Stop else Icons.Rounded.Mic,
                                    contentDescription = if (isRecording) "停止录音" else "语音输入",
                                    modifier = Modifier.size(18.dp),
                                )
                                Spacer(modifier = Modifier.width(4.dp))
                                Text(if (isRecording) "停止" else "语音")
                            }
                        }

                        // Compact System Speech Chip + Hint
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            AssistChip(
                                onClick = { launchSystemSpeech() },
                                enabled = !isRecording && !uiState.isTranscribing,
                                leadingIcon = {
                                    Icon(
                                        imageVector = Icons.Rounded.RecordVoiceOver,
                                        contentDescription = null,
                                        modifier = Modifier.size(16.dp),
                                    )
                                },
                                label = { Text("系统语音") },
                            )
                            Text(
                                text = "所有写入操作均先预览再执行",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }

                        if (!uiState.errorMessage.isNullOrBlank()) {
                            Surface(
                                color = MaterialTheme.colorScheme.errorContainer,
                                contentColor = MaterialTheme.colorScheme.onErrorContainer,
                                shape = RoundedCornerShape(10.dp),
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Row(
                                    modifier = Modifier.padding(10.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.ErrorOutline,
                                        contentDescription = null,
                                        modifier = Modifier.size(18.dp),
                                    )
                                    Text(
                                        text = uiState.errorMessage.orEmpty(),
                                        style = MaterialTheme.typography.bodySmall,
                                    )
                                }
                            }
                        }
                    }
                }
            }

            // 3. Quick Example Chips
            item(key = "quick_examples") {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        text = "快捷示例",
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        QUICK_EXAMPLES.forEach { example ->
                            AssistChip(
                                onClick = { viewModel.applyQuickExample(example) },
                                enabled = !isRecording && !uiState.isTranscribing && !uiState.isPlanning,
                                label = { Text(example) },
                            )
                        }
                    }
                }
            }

            // 4. Assistant Reply & Fallback Info
            if (currentPlan != null) {
                item(key = "assistant_reply") {
                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        colors = CardDefaults.cardColors(
                            containerColor = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.55f),
                        ),
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(14.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Icon(
                                    imageVector = if (currentPlan.usedOfflineFallback) {
                                        Icons.Rounded.OfflineBolt
                                    } else {
                                        Icons.Rounded.AutoAwesome
                                    },
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.size(18.dp),
                                )
                                Text(
                                    text = if (currentPlan.usedOfflineFallback) {
                                        "离线规则解析结果"
                                    } else {
                                        "在线模型规划 · ${currentPlan.modelUsed ?: aiConfig.llmModel}"
                                    },
                                    style = MaterialTheme.typography.labelLarge,
                                    fontWeight = FontWeight.SemiBold,
                                )
                            }
                            Text(
                                text = currentPlan.assistantReply,
                                style = MaterialTheme.typography.bodyMedium,
                            )
                            if (currentPlan.usedOfflineFallback && !currentPlan.fallbackReason.isNullOrBlank()) {
                                Text(
                                    text = currentPlan.fallbackReason,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                }
            }

            // 5. Read-Only Query Results Cards (Immediate Display)
            if (uiState.queryResults.isNotEmpty()) {
                items(
                    items = uiState.queryResults,
                    key = { (op, _) -> "query_${op.id}" },
                ) { (op, matches) ->
                    QueryResultsCard(op = op, matches = matches)
                }
            }

            // 6. Pending Write Operations Preview List
            if (writeOps.isNotEmpty()) {
                item(key = "preview_header") {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(
                            text = "待确认操作预览（已选 ${selectedWriteOps.size}/${writeOps.size}）",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.Bold,
                        )
                        TextButton(onClick = viewModel::clearPlan) {
                            Text("清空")
                        }
                    }
                }

                items(
                    items = writeOps,
                    key = { op -> "write_${op.id}" },
                ) { op ->
                    OperationPreviewCard(
                        operation = op,
                        checked = op.id in uiState.selectedOperationIds,
                        onToggle = { viewModel.toggleOperationSelection(op.id) },
                    )
                }

                item(key = "execute_bar") {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Button(
                            onClick = {
                                if (selectedDeleteOps.isNotEmpty()) {
                                    showDeleteConfirmDialog = true
                                } else {
                                    viewModel.executeSelectedOperations()
                                }
                            },
                            enabled = selectedWriteOps.isNotEmpty() && !uiState.isExecuting,
                            colors = if (selectedDeleteOps.isNotEmpty()) {
                                ButtonDefaults.buttonColors(
                                    containerColor = MaterialTheme.colorScheme.error,
                                    contentColor = MaterialTheme.colorScheme.onError,
                                )
                            } else {
                                ButtonDefaults.buttonColors()
                            },
                            modifier = Modifier.weight(1f),
                        ) {
                            if (uiState.isExecuting) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(16.dp),
                                    strokeWidth = 2.dp,
                                    color = MaterialTheme.colorScheme.onPrimary,
                                )
                            } else {
                                Icon(
                                    imageVector = if (selectedDeleteOps.isNotEmpty()) {
                                        Icons.Rounded.Warning
                                    } else {
                                        Icons.Rounded.CheckCircle
                                    },
                                    contentDescription = null,
                                    modifier = Modifier.size(18.dp),
                                )
                            }
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(
                                if (selectedDeleteOps.isNotEmpty()) {
                                    "确认执行（含 ${selectedDeleteOps.size} 项删除）"
                                } else {
                                    "确认执行 (${selectedWriteOps.size})"
                                },
                            )
                        }

                        OutlinedButton(
                            onClick = viewModel::clearPlan,
                            enabled = !uiState.isExecuting,
                        ) {
                            Text("取消")
                        }
                    }
                }
            }

            // 7. Execution Summary Feedback Card
            uiState.executionSummary?.let { summary ->
                item(key = "execution_summary") {
                    ExecutionSummaryCard(summary = summary)
                }
            }
        }
    }

    // Secondary Confirmation Dialog for Destructive `delete_task` Operations
    if (showDeleteConfirmDialog && selectedDeleteOps.isNotEmpty()) {
        AlertDialog(
            onDismissRequest = { showDeleteConfirmDialog = false },
            icon = {
                Icon(
                    imageVector = Icons.Rounded.DeleteForever,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.error,
                )
            },
            title = { Text("确认删除以下待办？") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = "本次执行包含删除操作。删除后将标记为软删除并同步到已配对设备：",
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    Surface(
                        color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.65f),
                        contentColor = MaterialTheme.colorScheme.onErrorContainer,
                        shape = RoundedCornerShape(10.dp),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(
                            modifier = Modifier.padding(12.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            selectedDeleteOps.forEach { delOp ->
                                val title = delOp.taskTitleHint?.ifBlank { null }
                                    ?: delOp.title?.ifBlank { null }
                                    ?: delOp.summary
                                Text(
                                    text = "• $title",
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.Bold,
                                )
                                if (!delOp.reason.isNullOrBlank()) {
                                    Text(
                                        text = "  原因：${delOp.reason}",
                                        style = MaterialTheme.typography.bodySmall,
                                    )
                                }
                            }
                        }
                    }
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        showDeleteConfirmDialog = false
                        viewModel.executeSelectedOperations()
                    },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.error,
                        contentColor = MaterialTheme.colorScheme.onError,
                    ),
                ) {
                    Text("确认删除并执行")
                }
            },
            dismissButton = {
                TextButton(onClick = { showDeleteConfirmDialog = false }) {
                    Text("取消")
                }
            },
        )
    }
}

@Composable
private fun AiEngineStatusCard(
    config: AiConfig,
    onToggleOffline: (Boolean) -> Unit,
    onOpenSettings: () -> Unit,
) {
    val onlineActive = config.isOnlineLlmReady
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = if (onlineActive) {
                MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.5f)
            } else {
                MaterialTheme.colorScheme.surfaceContainerHigh
            },
        ),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.weight(1f),
            ) {
                Icon(
                    imageVector = if (onlineActive) Icons.Rounded.AutoAwesome else Icons.Rounded.OfflineBolt,
                    contentDescription = null,
                    tint = if (onlineActive) {
                        MaterialTheme.colorScheme.primary
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                    modifier = Modifier.size(20.dp),
                )
                Column {
                    Text(
                        text = if (onlineActive) {
                            "DeepSeek 在线 · ${config.llmModel}"
                        } else {
                            "离线规则引擎"
                        },
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        text = when {
                            onlineActive -> "语音：${config.asrProvider.labelZh}"
                            !config.hasLlmApiKey -> "未配置 API Key，已启用本地规则解析"
                            else -> "已手动切换离线模式"
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                FilterChip(
                    selected = config.preferOfflineParser,
                    onClick = { onToggleOffline(!config.preferOfflineParser) },
                    label = { Text("离线模式") },
                )
                if (!config.hasLlmApiKey) {
                    IconButton(onClick = onOpenSettings) {
                        Icon(
                            imageVector = Icons.Rounded.Settings,
                            contentDescription = "前往设置配置 Key",
                            tint = MaterialTheme.colorScheme.primary,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun VoiceRecordingPanel(
    amplitude: Float,
    elapsedSeconds: Int,
    onStopAndTranscribe: () -> Unit,
    onCancel: () -> Unit,
) {
    val barMultipliers = remember {
        listOf(0.35f, 0.55f, 0.8f, 1.0f, 0.7f, 0.95f, 0.6f, 0.9f, 0.75f, 0.5f, 0.85f, 0.4f)
    }
    val formattedTime = String.format(
        Locale.US,
        "%02d:%02d / 02:00",
        elapsedSeconds / 60,
        elapsedSeconds % 60,
    )

    Surface(
        color = MaterialTheme.colorScheme.tertiaryContainer,
        contentColor = MaterialTheme.colorScheme.onTertiaryContainer,
        shape = RoundedCornerShape(14.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Mic,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.error,
                        modifier = Modifier.size(18.dp),
                    )
                    Text(
                        text = "正在录音 (16kHz WAV)…",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold,
                    )
                }
                Text(
                    text = formattedTime,
                    style = MaterialTheme.typography.labelLarge,
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.SemiBold,
                )
            }

            // Live Animated Amplitude Waveform
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(34.dp),
                horizontalArrangement = Arrangement.spacedBy(5.dp, Alignment.CenterHorizontally),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                barMultipliers.forEach { weight ->
                    val targetFraction = (0.18f + amplitude * weight * 0.82f).coerceIn(0.15f, 1f)
                    val animatedHeight by animateFloatAsState(
                        targetValue = targetFraction,
                        animationSpec = tween(durationMillis = 120),
                        label = "voice_bar",
                    )
                    Box(
                        modifier = Modifier
                            .width(7.dp)
                            .height((32f * animatedHeight).dp)
                            .clip(RoundedCornerShape(4.dp))
                            .background(MaterialTheme.colorScheme.tertiary),
                    )
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Button(
                    onClick = onStopAndTranscribe,
                    modifier = Modifier.weight(1f),
                ) {
                    Icon(Icons.Rounded.Stop, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("停止并识别")
                }
                TextButton(onClick = onCancel) {
                    Text("取消")
                }
            }
        }
    }
}

@Composable
private fun QueryResultsCard(
    op: AiOperation,
    matches: List<AiQueryMatch>,
) {
    ElevatedCard(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.elevatedCardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
        ),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Search,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                    )
                    Text(
                        text = op.summary,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
                StatusPill(
                    text = "${matches.size} 项",
                    containerColor = MaterialTheme.colorScheme.primaryContainer,
                    contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                )
            }

            if (matches.isEmpty()) {
                Text(
                    text = "没有找到符合条件的待办事项。",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                matches.take(20).forEachIndexed { idx, item ->
                    if (idx > 0) {
                        HorizontalDivider()
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(2.dp),
                        ) {
                            Text(
                                text = item.title,
                                style = MaterialTheme.typography.bodyLarge,
                                fontWeight = FontWeight.Medium,
                            )
                            Text(
                                text = item.subtitle,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        if (item.ackMode != AckMode.NOTIFY) {
                            AckModeBadge(ackMode = item.ackMode)
                        }
                    }
                }
                if (matches.size > 20) {
                    Text(
                        text = "仅显示前 20 项，共 ${matches.size} 项",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun OperationPreviewCard(
    operation: AiOperation,
    checked: Boolean,
    onToggle: () -> Unit,
) {
    val isDelete = operation.isDestructive
    val containerColor = when {
        isDelete -> MaterialTheme.colorScheme.errorContainer
        checked -> MaterialTheme.colorScheme.surfaceContainerLow
        else -> MaterialTheme.colorScheme.surfaceContainerLowest
    }
    val contentColor = if (isDelete) {
        MaterialTheme.colorScheme.onErrorContainer
    } else {
        MaterialTheme.colorScheme.onSurface
    }

    val badgeColors = when (operation.kind) {
        AiOperationKind.CREATE_TASK -> MaterialTheme.colorScheme.primaryContainer to MaterialTheme.colorScheme.onPrimaryContainer
        AiOperationKind.UPDATE_TASK -> MaterialTheme.colorScheme.secondaryContainer to MaterialTheme.colorScheme.onSecondaryContainer
        AiOperationKind.COMPLETE_OCCURRENCE -> MaterialTheme.colorScheme.tertiaryContainer to MaterialTheme.colorScheme.onTertiaryContainer
        AiOperationKind.SNOOZE_OCCURRENCE -> MaterialTheme.colorScheme.secondaryContainer to MaterialTheme.colorScheme.onSecondaryContainer
        AiOperationKind.START_TIMER -> MaterialTheme.colorScheme.tertiaryContainer to MaterialTheme.colorScheme.onTertiaryContainer
        AiOperationKind.DELETE_TASK -> MaterialTheme.colorScheme.error to MaterialTheme.colorScheme.onError
        AiOperationKind.QUERY_TASKS -> MaterialTheme.colorScheme.surfaceContainerHighest to MaterialTheme.colorScheme.onSurfaceVariant
    }

    val icon = when (operation.kind) {
        AiOperationKind.CREATE_TASK -> Icons.Rounded.AddTask
        AiOperationKind.UPDATE_TASK -> Icons.Rounded.Edit
        AiOperationKind.COMPLETE_OCCURRENCE -> Icons.Rounded.CheckCircle
        AiOperationKind.SNOOZE_OCCURRENCE -> Icons.Rounded.Snooze
        AiOperationKind.START_TIMER -> Icons.Rounded.Timer
        AiOperationKind.DELETE_TASK -> Icons.Rounded.DeleteForever
        AiOperationKind.QUERY_TASKS -> Icons.Rounded.Search
    }

    ElevatedCard(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onToggle),
        colors = CardDefaults.elevatedCardColors(
            containerColor = containerColor,
            contentColor = contentColor,
        ),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 12.dp),
            verticalAlignment = Alignment.Top,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Checkbox(
                checked = checked,
                onCheckedChange = { onToggle() },
            )
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    StatusPill(
                        text = operation.kind.labelZh,
                        containerColor = badgeColors.first,
                        contentColor = badgeColors.second,
                    )
                    Icon(
                        imageVector = icon,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                    )
                    if (isDelete) {
                        Text(
                            text = "高风险 · 需二次确认",
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                }

                Text(
                    text = operation.title
                        ?: operation.newTitle
                        ?: operation.taskTitleHint
                        ?: operation.summary,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                )

                val detailLines = buildOperationDetailLines(operation)
                if (detailLines.isNotEmpty()) {
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        detailLines.forEach { detail ->
                            StatusPill(
                                text = detail,
                                containerColor = if (isDelete) {
                                    MaterialTheme.colorScheme.surface.copy(alpha = 0.65f)
                                } else {
                                    MaterialTheme.colorScheme.surfaceContainerHighest
                                },
                                contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }
        }
    }
}

private fun buildOperationDetailLines(op: AiOperation): List<String> {
    val lines = ArrayList<String>()
    op.triggerType?.let { lines.add(it.labelZh) }
    op.dueAtIso?.let { iso ->
        val ms = AiOperationExecutor.parseIsoToEpochMs(iso)
        lines.add(if (ms != null) TodoFormatting.formatEpochDateTime(ms) else iso)
    }
    op.rrule?.let { lines.add(it) }
    op.intervalDays?.let { lines.add("每隔 $it 天") }
    op.timerMinutes?.let { lines.add("倒计时 $it 分钟") }
    if (op.lunarMonth != null && op.lunarDay != null) {
        val m = TodoFormatting.LUNAR_MONTH_NAMES.getOrElse(op.lunarMonth - 1) { "${op.lunarMonth}月" }
        val d = TodoFormatting.LUNAR_DAY_NAMES.getOrElse(op.lunarDay - 1) { "${op.lunarDay}日" }
        val leap = if (op.lunarIsLeap) "闰" else ""
        lines.add("农历 $leap$m$d")
    }
    if (op.timeOfDayMinutes != null && op.dueAtIso == null) {
        lines.add(TodoFormatting.formatTimeOfDay(op.timeOfDayMinutes))
    }
    if (op.leadReminders.isNotEmpty()) {
        val formatted = op.leadReminders.joinToString("、") { mins ->
            when {
                mins % 1440 == 0 -> "${mins / 1440}天"
                mins % 60 == 0 -> "${mins / 60}小时"
                else -> "${mins}分钟"
            }
        }
        lines.add("提前 $formatted 预警")
    }
    op.ackMode?.let { lines.add(it.labelZh) }
    op.action?.let { act -> lines.add(if (act == "skip") "跳过本次" else "标记完成") }
    op.snoozeMinutes?.let { lines.add("推迟 $it 分钟") }
    op.preset?.let { preset ->
        val label = when (preset) {
            "10m" -> "推迟 10 分钟"
            "1h" -> "推迟 1 小时"
            "tonight" -> "推到今晚"
            "tomorrow_morning" -> "推到明早"
            else -> preset
        }
        lines.add(label)
    }
    op.snoozeUntilIso?.let { iso ->
        val ms = AiOperationExecutor.parseIsoToEpochMs(iso)
        lines.add("推迟至 ${if (ms != null) TodoFormatting.formatEpochDateTime(ms) else iso}")
    }
    if (op.tags.isNotEmpty()) {
        lines.add("标签：${op.tags.joinToString("、")}")
    }
    if (op.subtasks.isNotEmpty()) {
        lines.add("${op.subtasks.size} 项子任务")
    }
    if (!op.reason.isNullOrBlank()) {
        lines.add("原因：${op.reason}")
    }
    return lines
}

@Composable
private fun ExecutionSummaryCard(summary: AiExecutionSummary) {
    val allOk = summary.failedCount == 0
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = if (allOk) {
                MaterialTheme.colorScheme.tertiaryContainer.copy(alpha = 0.6f)
            } else {
                MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.6f)
            },
        ),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Icon(
                    imageVector = if (allOk) Icons.Rounded.CheckCircle else Icons.Rounded.Warning,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                )
                Text(
                    text = "执行结果（成功 ${summary.succeededCount} / 失败 ${summary.failedCount}）",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Bold,
                )
            }
            summary.results.forEach { item ->
                Text(
                    text = "${if (item.success) "✓" else "✗"} ${item.message}",
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            if (!summary.syncStatusMessage.isNullOrBlank()) {
                Text(
                    text = "同步状态：${summary.syncStatusMessage}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}
