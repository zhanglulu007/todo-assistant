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
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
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
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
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
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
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
import com.todoassistant.ui.components.IosBadgePill
import com.todoassistant.ui.components.IosCircularCheckbox
import com.todoassistant.ui.components.IosGroupedCard
import com.todoassistant.ui.components.IosInsetDivider
import com.todoassistant.ui.components.IosPageHeader
import com.todoassistant.ui.components.IosSectionHeader
import com.todoassistant.ui.components.TodoFormatting
import com.todoassistant.ui.components.TodoMotion
import com.todoassistant.ui.theme.TodoTheme
import com.todoassistant.ui.theme.tnumTextStyle
import java.net.URI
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
    onEditTask: (String) -> Unit = {},
    scrollToTopTrigger: Int = 0,
    viewModel: AiAssistantViewModel = hiltViewModel(),
) {
    val aiConfig by viewModel.aiConfig.collectAsStateWithLifecycle()
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val isRecording by viewModel.isRecording.collectAsStateWithLifecycle()
    val amplitude by viewModel.amplitude.collectAsStateWithLifecycle()
    val elapsedSeconds by viewModel.elapsedSeconds.collectAsStateWithLifecycle()

    val colors = TodoTheme.colors
    val context = LocalContext.current
    val keyboardController = LocalSoftwareKeyboardController.current
    val snackbarHostState = remember { SnackbarHostState() }
    val listState = rememberLazyListState()
    var showDeleteConfirmDialog by remember { mutableStateOf(false) }

    val latestIsRecording by rememberUpdatedState(isRecording)
    DisposableEffect(Unit) {
        onDispose {
            if (latestIsRecording) {
                viewModel.cancelVoiceRecording()
            }
        }
    }

    val isScrolled by remember {
        derivedStateOf { listState.firstVisibleItemIndex > 0 || listState.firstVisibleItemScrollOffset > 8 }
    }

    LaunchedEffect(scrollToTopTrigger) {
        if (scrollToTopTrigger > 0) {
            listState.animateScrollToItem(0)
        }
    }

    // Auto-hide keyboard and scroll smoothly to preview/reply when a new plan arrives.
    LaunchedEffect(uiState.plan) {
        if (uiState.plan != null) {
            keyboardController?.hide()
            listState.animateScrollToItem(2)
        }
    }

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
        keyboardController?.hide()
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
    val allSelected = writeOps.isNotEmpty() && selectedWriteOps.size == writeOps.size

    Scaffold(
        containerColor = colors.canvas,
        snackbarHost = { SnackbarHost(snackbarHostState) },
        topBar = {
            IosPageHeader(
                title = "助手",
                showBottomDivider = isScrolled,
                subtitle = {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        val onlineActive = aiConfig.isOnlineLlmReady
                        val modeLabel = if (onlineActive) {
                            "${resolveProviderDisplayName(aiConfig.llmBaseUrl)} · ${aiConfig.llmModel}"
                        } else {
                            "离线规则引擎"
                        }
                        IosBadgePill(
                            text = modeLabel,
                            leadingIcon = if (onlineActive) Icons.Rounded.AutoAwesome else Icons.Rounded.OfflineBolt,
                            containerColor = if (onlineActive) colors.aiAccentContainer else colors.inputFill,
                            contentColor = if (onlineActive) colors.onAiAccentContainer else colors.textSecondary,
                        )
                        Surface(
                            onClick = { viewModel.setPreferOfflineParser(!aiConfig.preferOfflineParser) },
                            shape = RoundedCornerShape(999.dp),
                            color = if (aiConfig.preferOfflineParser) colors.accentContainer else Color.Transparent,
                            border = BorderStroke(0.5.dp, colors.hairline),
                        ) {
                            Text(
                                text = if (aiConfig.preferOfflineParser) "已切换离线" else "切换离线",
                                style = MaterialTheme.typography.labelSmall,
                                color = if (aiConfig.preferOfflineParser) colors.onAccentContainer else colors.textTertiary,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                            )
                        }
                    }
                },
                actions = {
                    IconButton(onClick = onOpenSettings) {
                        Icon(
                            imageVector = Icons.Rounded.Settings,
                            contentDescription = "助手设置",
                            tint = colors.textSecondary,
                        )
                    }
                },
            )
        },
    ) { innerPadding ->
        LazyColumn(
            state = listState,
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .imePadding(),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 32.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            // 1. Sleek Natural Language & Voice Composer Card
            item(key = "composer_card") {
                IosGroupedCard(
                    contentPadding = PaddingValues(16.dp),
                    modifier = Modifier.animateItem(),
                ) {
                    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        OutlinedTextField(
                            value = uiState.inputText,
                            onValueChange = viewModel::updateInputText,
                            placeholder = {
                                Text(
                                    text = "说一句话安排待办、修改日程或启动计时…",
                                    color = colors.textTertiary,
                                )
                            },
                            minLines = 2,
                            maxLines = 5,
                            enabled = !isRecording && !uiState.isTranscribing,
                            shape = RoundedCornerShape(12.dp),
                            colors = OutlinedTextFieldDefaults.colors(
                                unfocusedContainerColor = colors.inputFill,
                                focusedContainerColor = colors.inputFill,
                                unfocusedBorderColor = Color.Transparent,
                                focusedBorderColor = colors.aiAccent.copy(alpha = 0.65f),
                            ),
                            trailingIcon = {
                                if (uiState.inputText.isNotEmpty() && !isRecording) {
                                    IconButton(onClick = viewModel::clearInput) {
                                        Icon(
                                            imageVector = Icons.Rounded.Close,
                                            contentDescription = "清空输入",
                                            tint = colors.textTertiary,
                                        )
                                    }
                                }
                            },
                            modifier = Modifier.fillMaxWidth(),
                        )

                        // Live Animated Voice Recording Panel
                        AnimatedVisibility(
                            visible = isRecording,
                            enter = expandVertically(TodoMotion.smoothTween(240)) + fadeIn(),
                            exit = shrinkVertically(TodoMotion.smoothTween(200)) + fadeOut(),
                        ) {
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
                                color = colors.aiAccentContainer,
                                contentColor = colors.onAiAccentContainer,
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
                                        color = colors.aiAccent,
                                    )
                                    Text(
                                        text = "正在识别语音并整理待办…",
                                        style = MaterialTheme.typography.bodyMedium,
                                    )
                                }
                            }
                        }

                        // Primary Action Bar
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Button(
                                onClick = {
                                    keyboardController?.hide()
                                    viewModel.planInput()
                                },
                                enabled = uiState.inputText.isNotBlank() &&
                                    !uiState.isPlanning &&
                                    !uiState.isTranscribing &&
                                    !isRecording,
                                shape = RoundedCornerShape(12.dp),
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = colors.aiAccent,
                                    contentColor = Color.White,
                                ),
                                modifier = Modifier
                                    .weight(1f)
                                    .height(46.dp),
                            ) {
                                if (uiState.isPlanning) {
                                    CircularProgressIndicator(
                                        modifier = Modifier.size(16.dp),
                                        strokeWidth = 2.dp,
                                        color = LocalContentColor.current,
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

                            PulsingMicButton(
                                isRecording = isRecording,
                                enabled = !uiState.isTranscribing && !uiState.isPlanning,
                                onClick = ::onMicButtonClick,
                            )
                        }

                        // Footer Hint & Optional System Speech fallback (deduplicated!)
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            if (aiConfig.asrProvider != AsrProvider.SYSTEM) {
                                Surface(
                                    onClick = { launchSystemSpeech() },
                                    enabled = !isRecording && !uiState.isTranscribing,
                                    shape = RoundedCornerShape(999.dp),
                                    color = colors.inputFill,
                                    contentColor = colors.textSecondary,
                                ) {
                                    Row(
                                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                                    ) {
                                        Icon(
                                            imageVector = Icons.Rounded.RecordVoiceOver,
                                            contentDescription = null,
                                            modifier = Modifier.size(14.dp),
                                        )
                                        Text("系统语音", style = MaterialTheme.typography.labelMedium)
                                    }
                                }
                            } else {
                                Spacer(modifier = Modifier.width(1.dp))
                            }
                            Text(
                                text = "所有修改均先预览，确认后再执行",
                                style = MaterialTheme.typography.labelSmall,
                                color = colors.textTertiary,
                            )
                        }

                        if (!uiState.errorMessage.isNullOrBlank()) {
                            Surface(
                                color = colors.dangerContainer,
                                contentColor = colors.onDangerContainer,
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

            // 2. Quick Example Suggestions
            item(key = "quick_examples") {
                Column(
                    modifier = Modifier.animateItem(),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    IosSectionHeader(title = "试试这样说")
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        QUICK_EXAMPLES.forEach { example ->
                            Surface(
                                onClick = {
                                    keyboardController?.hide()
                                    viewModel.applyQuickExample(example)
                                },
                                enabled = !isRecording && !uiState.isTranscribing && !uiState.isPlanning,
                                shape = RoundedCornerShape(12.dp),
                                color = colors.groupedSurface,
                                border = BorderStroke(0.5.dp, colors.hairline),
                            ) {
                                Text(
                                    text = example,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = colors.textPrimary,
                                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                                )
                            }
                        }
                    }
                }
            }

            // 3. Assistant Reply Card
            if (currentPlan != null) {
                item(key = "assistant_reply") {
                    IosGroupedCard(
                        containerColor = colors.aiAccentContainer.copy(alpha = if (colors.isDark) 0.55f else 0.72f),
                        borderColor = colors.aiAccent.copy(alpha = 0.22f),
                        contentPadding = PaddingValues(14.dp),
                        modifier = Modifier.animateItem(),
                    ) {
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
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
                                    tint = colors.aiAccent,
                                    modifier = Modifier.size(17.dp),
                                )
                                Text(
                                    text = if (currentPlan.usedOfflineFallback) {
                                        "离线规则解析"
                                    } else {
                                        "智能规划 · ${currentPlan.modelUsed ?: aiConfig.llmModel}"
                                    },
                                    style = MaterialTheme.typography.labelLarge,
                                    color = colors.onAiAccentContainer,
                                )
                            }
                            Text(
                                text = currentPlan.assistantReply,
                                style = MaterialTheme.typography.bodyMedium,
                                color = colors.textPrimary,
                            )
                            if (currentPlan.usedOfflineFallback && !currentPlan.fallbackReason.isNullOrBlank()) {
                                Text(
                                    text = currentPlan.fallbackReason,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = colors.textSecondary,
                                )
                            }
                        }
                    }
                }
            }

            // 4. Read-Only Query Results Cards
            if (uiState.queryResults.isNotEmpty()) {
                items(
                    items = uiState.queryResults,
                    key = { (op, _) -> "query_${op.id}" },
                ) { (op, matches) ->
                    Box(modifier = Modifier.animateItem()) {
                        QueryResultsCard(
                            op = op,
                            matches = matches,
                            onEditTask = onEditTask,
                        )
                    }
                }
            }

            // 5. Pending Write Operations Preview List
            if (writeOps.isNotEmpty()) {
                item(key = "preview_header") {
                    IosSectionHeader(
                        title = "待确认操作（${selectedWriteOps.size}/${writeOps.size}）",
                        accentColor = colors.textPrimary,
                        modifier = Modifier.animateItem(),
                        trailing = {
                            if (writeOps.size > 1) {
                                TextButton(
                                    onClick = {
                                        if (allSelected) {
                                            viewModel.deselectAllOperations()
                                        } else {
                                            viewModel.selectAllOperations()
                                        }
                                    },
                                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                                ) {
                                    Text(if (allSelected) "取消全选" else "全选", style = MaterialTheme.typography.labelMedium)
                                }
                            }
                            TextButton(
                                onClick = viewModel::clearPlan,
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                            ) {
                                Text("清空", style = MaterialTheme.typography.labelMedium, color = colors.textSecondary)
                            }
                        },
                    )
                }

                items(
                    items = writeOps,
                    key = { op -> "write_${op.id}" },
                ) { op ->
                    Box(modifier = Modifier.animateItem()) {
                        OperationPreviewCard(
                            operation = op,
                            checked = op.id in uiState.selectedOperationIds,
                            onToggle = { viewModel.toggleOperationSelection(op.id) },
                        )
                    }
                }

                item(key = "execute_bar") {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .animateItem(),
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
                            shape = RoundedCornerShape(12.dp),
                            colors = if (selectedDeleteOps.isNotEmpty()) {
                                ButtonDefaults.buttonColors(
                                    containerColor = colors.danger,
                                    contentColor = Color.White,
                                )
                            } else {
                                ButtonDefaults.buttonColors(
                                    containerColor = colors.accent,
                                    contentColor = Color.White,
                                )
                            },
                            modifier = Modifier
                                .weight(1f)
                                .height(48.dp),
                        ) {
                            if (uiState.isExecuting) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(16.dp),
                                    strokeWidth = 2.dp,
                                    color = LocalContentColor.current,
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
                                text = if (selectedDeleteOps.isNotEmpty()) {
                                    "确认执行（含 ${selectedDeleteOps.size} 项删除）"
                                } else {
                                    "确认执行 (${selectedWriteOps.size})"
                                },
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }

                        OutlinedButton(
                            onClick = viewModel::clearPlan,
                            enabled = !uiState.isExecuting,
                            shape = RoundedCornerShape(12.dp),
                            border = BorderStroke(0.5.dp, colors.divider),
                            modifier = Modifier.height(48.dp),
                        ) {
                            Text("取消")
                        }
                    }
                }
            }

            // 6. Dismissible Execution Summary Feedback Card
            uiState.executionSummary?.let { summary ->
                item(key = "execution_summary") {
                    Box(modifier = Modifier.animateItem()) {
                        ExecutionSummaryCard(
                            summary = summary,
                            onDismiss = viewModel::dismissExecutionSummary,
                        )
                    }
                }
            }
        }
    }

    // Secondary Confirmation Dialog for Destructive `delete_task` Operations (spec/ai-assistant.md §3)
    if (showDeleteConfirmDialog && selectedDeleteOps.isNotEmpty()) {
        AlertDialog(
            onDismissRequest = { showDeleteConfirmDialog = false },
            containerColor = colors.elevatedSurface,
            icon = {
                Icon(
                    imageVector = Icons.Rounded.DeleteForever,
                    contentDescription = null,
                    tint = colors.danger,
                )
            },
            title = { Text("确认删除以下待办？") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = "本次执行包含删除操作。删除后将同步到已配对设备：",
                        style = MaterialTheme.typography.bodyMedium,
                        color = colors.textSecondary,
                    )
                    Surface(
                        color = colors.dangerContainer,
                        contentColor = colors.onDangerContainer,
                        shape = RoundedCornerShape(12.dp),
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
                    shape = RoundedCornerShape(10.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = colors.danger,
                        contentColor = Color.White,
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

private fun resolveProviderDisplayName(baseUrl: String): String {
    val lower = baseUrl.lowercase(Locale.US)
    if ("deepseek" in lower) return "DeepSeek"
    val host = runCatching { URI(baseUrl).host }.getOrNull().orEmpty()
    return host.removePrefix("api.").ifBlank { "在线模型" }
}

@Composable
private fun PulsingMicButton(
    isRecording: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    val colors = TodoTheme.colors
    val pulseScale = if (isRecording) {
        val transition = rememberInfiniteTransition(label = "mic_pulse")
        val s by transition.animateFloat(
            initialValue = 1f,
            targetValue = 1.18f,
            animationSpec = infiniteRepeatable(
                animation = tween(750, easing = TodoMotion.EaseOutQuart),
                repeatMode = RepeatMode.Reverse,
            ),
            label = "mic_pulse_scale",
        )
        s
    } else {
        1f
    }

    Box(
        modifier = Modifier.size(48.dp),
        contentAlignment = Alignment.Center,
    ) {
        if (isRecording) {
            Box(
                modifier = Modifier
                    .size(46.dp)
                    .scale(pulseScale)
                    .clip(CircleShape)
                    .background(colors.danger.copy(alpha = 0.24f)),
            )
        }
        Surface(
            onClick = onClick,
            enabled = enabled,
            shape = CircleShape,
            color = if (isRecording) colors.danger else colors.inputFill,
            contentColor = if (isRecording) Color.White else colors.aiAccent,
            modifier = Modifier.size(46.dp),
        ) {
            Box(contentAlignment = Alignment.Center) {
                Icon(
                    imageVector = if (isRecording) Icons.Rounded.Stop else Icons.Rounded.Mic,
                    contentDescription = if (isRecording) "停止录音" else "语音输入",
                    modifier = Modifier.size(22.dp),
                )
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
    val colors = TodoTheme.colors
    val barMultipliers = remember {
        listOf(0.32f, 0.56f, 0.82f, 1.0f, 0.72f, 0.94f, 0.62f, 0.9f, 0.76f, 0.5f, 0.84f, 0.42f, 0.68f, 0.36f)
    }
    val formattedTime = String.format(
        Locale.US,
        "%02d:%02d",
        elapsedSeconds / 60,
        elapsedSeconds % 60,
    )

    Surface(
        color = colors.aiAccentContainer,
        contentColor = colors.onAiAccentContainer,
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
                    Box(
                        modifier = Modifier
                            .size(8.dp)
                            .clip(CircleShape)
                            .background(colors.danger),
                    )
                    Text(
                        text = "正在聆听，点击停止",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = colors.textPrimary,
                    )
                }
                Text(
                    text = formattedTime,
                    style = MaterialTheme.typography.labelLarge.tnumTextStyle(),
                    color = colors.aiAccent,
                )
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(34.dp),
                horizontalArrangement = Arrangement.spacedBy(4.dp, Alignment.CenterHorizontally),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                barMultipliers.forEach { weight ->
                    val targetFraction = (0.18f + amplitude * weight * 0.82f).coerceIn(0.15f, 1f)
                    val animatedHeight by animateFloatAsState(
                        targetValue = targetFraction,
                        animationSpec = tween(durationMillis = 110),
                        label = "voice_bar",
                    )
                    Box(
                        modifier = Modifier
                            .width(6.dp)
                            .height((32f * animatedHeight).dp)
                            .clip(RoundedCornerShape(3.dp))
                            .background(colors.aiAccent),
                    )
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Button(
                    onClick = onStopAndTranscribe,
                    shape = RoundedCornerShape(10.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = colors.aiAccent,
                        contentColor = Color.White,
                    ),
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
    onEditTask: (String) -> Unit,
) {
    val colors = TodoTheme.colors
    IosGroupedCard {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Icon(
                imageVector = Icons.Rounded.Search,
                contentDescription = null,
                tint = colors.accent,
                modifier = Modifier.size(18.dp),
            )
            Text(
                text = op.summary,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                color = colors.textPrimary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            IosBadgePill(
                text = "${matches.size} 项",
                containerColor = colors.accentContainer,
                contentColor = colors.onAccentContainer,
            )
        }

        if (matches.isEmpty()) {
            IosInsetDivider(startIndent = 16.dp)
            Text(
                text = "没有找到符合条件的待办事项。",
                style = MaterialTheme.typography.bodyMedium,
                color = colors.textSecondary,
                modifier = Modifier.padding(16.dp),
            )
        } else {
            matches.take(20).forEach { item ->
                IosInsetDivider(startIndent = 16.dp)
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { onEditTask(item.taskId) }
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        Text(
                            text = item.title,
                            style = MaterialTheme.typography.bodyLarge,
                            fontWeight = FontWeight.Medium,
                            color = colors.textPrimary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        if (item.subtitle.isNotBlank()) {
                            Text(
                                text = item.subtitle,
                                style = MaterialTheme.typography.bodySmall.tnumTextStyle(),
                                color = colors.textSecondary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                    if (item.ackMode != AckMode.NOTIFY) {
                        AckModeBadge(ackMode = item.ackMode)
                    }
                    Icon(
                        imageVector = Icons.AutoMirrored.Rounded.KeyboardArrowRight,
                        contentDescription = "编辑",
                        tint = colors.textTertiary,
                        modifier = Modifier.size(18.dp),
                    )
                }
            }
            if (matches.size > 20) {
                IosInsetDivider(startIndent = 16.dp)
                Text(
                    text = "仅显示前 20 项，共 ${matches.size} 项",
                    style = MaterialTheme.typography.labelSmall,
                    color = colors.textTertiary,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
                )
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
    val colors = TodoTheme.colors
    val isDelete = operation.isDestructive

    val containerColor by animateColorAsState(
        targetValue = when {
            isDelete && checked -> colors.dangerContainer
            isDelete -> colors.groupedSurface
            checked -> colors.groupedSurface
            else -> colors.groupedSurface.copy(alpha = 0.65f)
        },
        animationSpec = TodoMotion.smoothTween(200),
        label = "op_container",
    )
    val borderColor by animateColorAsState(
        targetValue = when {
            isDelete && checked -> colors.danger.copy(alpha = 0.55f)
            checked -> colors.accent.copy(alpha = 0.45f)
            else -> colors.hairline
        },
        animationSpec = TodoMotion.smoothTween(200),
        label = "op_border",
    )

    val badgeColors = when (operation.kind) {
        AiOperationKind.CREATE_TASK -> colors.accentContainer to colors.onAccentContainer
        AiOperationKind.UPDATE_TASK -> colors.aiAccentContainer to colors.onAiAccentContainer
        AiOperationKind.COMPLETE_OCCURRENCE -> colors.successContainer to colors.onSuccessContainer
        AiOperationKind.SNOOZE_OCCURRENCE -> colors.warningContainer to colors.onWarningContainer
        AiOperationKind.START_TIMER -> colors.warningContainer to colors.onWarningContainer
        AiOperationKind.DELETE_TASK -> colors.danger to Color.White
        AiOperationKind.QUERY_TASKS -> colors.inputFill to colors.textSecondary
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

    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onToggle),
        shape = RoundedCornerShape(16.dp),
        color = containerColor,
        border = BorderStroke(if (checked) 1.dp else 0.5.dp, borderColor),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 6.dp, end = 14.dp, top = 10.dp, bottom = 12.dp),
            verticalAlignment = Alignment.Top,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            IosCircularCheckbox(
                checked = checked,
                onCheckedChange = onToggle,
                accentColor = if (isDelete) colors.danger else colors.accent,
                checkedColor = if (isDelete) colors.danger else colors.accent,
                contentDescriptionText = if (checked) "取消选中此操作" else "选中此操作",
            )
            Column(
                modifier = Modifier
                    .weight(1f)
                    .padding(top = 6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    IosBadgePill(
                        text = operation.kind.labelZh,
                        leadingIcon = icon,
                        containerColor = badgeColors.first,
                        contentColor = badgeColors.second,
                    )
                    if (isDelete) {
                        Text(
                            text = "需二次确认",
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.SemiBold,
                            color = colors.danger,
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
                    color = colors.textPrimary,
                )

                val detailLines = buildOperationDetailLines(operation)
                if (detailLines.isNotEmpty()) {
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(5.dp),
                    ) {
                        detailLines.forEach { detail ->
                            IosBadgePill(
                                text = detail,
                                containerColor = if (isDelete) {
                                    colors.groupedSurface.copy(alpha = 0.72f)
                                } else {
                                    colors.inputFill
                                },
                                contentColor = colors.textSecondary,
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
    op.triggerType?.let { if (it != com.todoassistant.domain.TriggerType.ONCE) lines.add(it.labelZh) }
    val dueMs = op.dueAtIso?.let { AiOperationExecutor.parseIsoToEpochMs(it) }
    if (op.rrule != null) {
        lines.add(TodoFormatting.formatRruleSummary(op.rrule, dueMs))
    } else if (op.dueAtIso != null) {
        lines.add(if (dueMs != null) TodoFormatting.formatEpochDateTime(dueMs) else op.dueAtIso)
    }
    op.intervalDays?.let { lines.add("完成后每隔 $it 天") }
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
    op.ackMode?.let { if (it != AckMode.NOTIFY) lines.add(it.labelZh) }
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
private fun ExecutionSummaryCard(
    summary: AiExecutionSummary,
    onDismiss: () -> Unit,
) {
    val colors = TodoTheme.colors
    val allOk = summary.failedCount == 0
    IosGroupedCard(
        containerColor = if (allOk) colors.successContainer else colors.dangerContainer,
        borderColor = (if (allOk) colors.success else colors.danger).copy(alpha = 0.28f),
        contentPadding = PaddingValues(14.dp),
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    modifier = Modifier.weight(1f),
                ) {
                    Icon(
                        imageVector = if (allOk) Icons.Rounded.CheckCircle else Icons.Rounded.Warning,
                        contentDescription = null,
                        tint = if (allOk) colors.onSuccessContainer else colors.onDangerContainer,
                        modifier = Modifier.size(18.dp),
                    )
                    Text(
                        text = "执行完成（成功 ${summary.succeededCount} · 失败 ${summary.failedCount}）",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = if (allOk) colors.onSuccessContainer else colors.onDangerContainer,
                    )
                }
                IconButton(
                    onClick = onDismiss,
                    modifier = Modifier.size(28.dp),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Close,
                        contentDescription = "关闭结果卡片",
                        tint = colors.textSecondary,
                        modifier = Modifier.size(16.dp),
                    )
                }
            }
            summary.results.forEach { item ->
                Text(
                    text = "${if (item.success) "✓" else "✗"} ${item.message}",
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.textPrimary,
                )
            }
            if (!summary.syncStatusMessage.isNullOrBlank()) {
                Text(
                    text = "同步状态：${summary.syncStatusMessage}",
                    style = MaterialTheme.typography.labelSmall,
                    color = colors.textSecondary,
                )
            }
        }
    }
}
