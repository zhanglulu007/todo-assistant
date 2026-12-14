package com.todoassistant.ui.ai

import android.Manifest
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color as AndroidColor
import android.net.Uri
import android.os.Bundle
import android.speech.RecognizerIntent
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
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
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.rounded.Undo
import androidx.compose.material.icons.rounded.AddTask
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.DeleteForever
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.RecordVoiceOver
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Snooze
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material.icons.rounded.Timer
import androidx.compose.material.icons.rounded.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.todoassistant.MainActivity
import com.todoassistant.data.ApplicationScope
import com.todoassistant.data.TodoRepository
import com.todoassistant.data.preferences.DevicePreferencesRepository
import com.todoassistant.data.undo.UndoToken
import com.todoassistant.domain.AckMode
import com.todoassistant.domain.ai.AiConfig
import com.todoassistant.domain.ai.AiExecutionSummary
import com.todoassistant.domain.ai.AiOperation
import com.todoassistant.domain.ai.AiOperationKind
import com.todoassistant.domain.ai.AiQueryMatch
import com.todoassistant.reminder.TimerLiveUpdateController
import com.todoassistant.ui.common.rememberTodoHaptics
import com.todoassistant.ui.components.AckModeBadge
import com.todoassistant.ui.components.IosBadgePill
import com.todoassistant.ui.components.IosCircularCheckbox
import com.todoassistant.ui.components.TodoMotion
import com.todoassistant.ui.theme.TodoAssistantTheme
import com.todoassistant.ui.theme.TodoTheme
import com.todoassistant.ui.theme.resolveDarkTheme
import com.todoassistant.ui.theme.tnumTextStyle
import com.todoassistant.widget.WidgetUpdater
import dagger.Lazy
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale
import javax.inject.Inject
import kotlin.math.roundToInt

/**
 * Top-anchored translucent notification-card voice overlay launched by the HyperOS 4 physical AI Key.
 *
 * Slides down right beneath the status bar (matching [com.todoassistant.ui.island.IslandOverlayActivity])
 * without leaving the user's current foreground app, handles recording -> ASR -> LLM planning ->
 * 1-tap confirmation / undo right inside the floating card, and supports swipe-up or tap-outside dismiss.
 */
@AndroidEntryPoint
class AiVoiceOverlayActivity : ComponentActivity() {

    private val viewModel: AiAssistantViewModel by viewModels()

    @Inject
    lateinit var preferencesRepository: DevicePreferencesRepository

    @Inject
    lateinit var todoRepository: Lazy<TodoRepository>

    @Inject
    lateinit var timerLiveUpdateController: Lazy<TimerLiveUpdateController>

    @Inject
    lateinit var widgetUpdater: Lazy<WidgetUpdater>

    @Inject
    @ApplicationScope
    lateinit var appScope: CoroutineScope

    private val startVoiceTrigger = mutableIntStateOf(0)
    private val stopVoiceTrigger = mutableIntStateOf(0)
    private val holdToStopHint = mutableStateOf(true)
    private var awaitingExternalResult = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        overrideActivityTransition(OVERRIDE_TRANSITION_OPEN, 0, 0)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(AndroidColor.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.auto(AndroidColor.TRANSPARENT, AndroidColor.TRANSPARENT),
        )

        val initialAction = intent?.getStringExtra(EXTRA_VOICE_ACTION).orEmpty()
        // If a stale "stop" intent arrives after the overlay already closed, exit quietly without flashing UI.
        if (initialAction.equals(VOICE_ACTION_STOP, ignoreCase = true)) {
            finishCleanly()
            return
        }
        applyOverlayIntent(intent, isInitial = true)

        setContent {
            val themeMode by preferencesRepository.themeModeFlow.collectAsStateWithLifecycle(
                initialValue = preferencesRepository.cachedThemeMode,
            )
            val hapticsEnabled by preferencesRepository.hapticsEnabledFlow.collectAsStateWithLifecycle(
                initialValue = true,
            )
            val isDark = resolveDarkTheme(themeMode)

            TodoAssistantTheme(
                darkTheme = isDark,
                hapticsEnabled = hapticsEnabled,
                lightStatusBarIcons = true,
            ) {
                AiVoiceFloatingCardHost(
                    viewModel = viewModel,
                    isDark = isDark,
                    startVoiceTrigger = startVoiceTrigger.intValue,
                    stopVoiceTrigger = stopVoiceTrigger.intValue,
                    holdToStopHint = holdToStopHint.value,
                    onConsumeStartTrigger = { startVoiceTrigger.intValue = 0 },
                    onConsumeStopTrigger = { stopVoiceTrigger.intValue = 0 },
                    onAwaitingExternalChange = { awaitingExternalResult = it },
                    onUndoBatch = ::performBatchUndo,
                    onOpenFullAssistant = ::openFullAssistantAndFinish,
                    onOpenAiSettings = ::openAiSettingsAndFinish,
                    onOpenTask = ::openTaskAndFinish,
                    onDismissFinished = ::finishCleanly,
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        applyOverlayIntent(intent, isInitial = false)
    }

    override fun onStop() {
        super.onStop()
        val state = viewModel.uiState.value
        val busy = viewModel.isRecording.value ||
            state.isTranscribing ||
            state.isPlanning ||
            state.isExecuting
        if (!awaitingExternalResult && !isChangingConfigurations && !busy) {
            finishCleanly()
        }
    }

    override fun onDestroy() {
        if (!isChangingConfigurations) {
            viewModel.cancelVoiceRecording()
        }
        super.onDestroy()
    }

    private fun applyOverlayIntent(intent: Intent?, isInitial: Boolean) {
        if (intent == null) {
            if (isInitial) startVoiceTrigger.intValue += 1
            return
        }
        if (intent.hasExtra(EXTRA_HOLD_TO_STOP_HINT)) {
            holdToStopHint.value = intent.getBooleanExtra(EXTRA_HOLD_TO_STOP_HINT, true)
        }
        when (intent.getStringExtra(EXTRA_VOICE_ACTION)?.lowercase(Locale.US)) {
            VOICE_ACTION_STOP -> stopVoiceTrigger.intValue += 1
            VOICE_ACTION_START, null, "" -> startVoiceTrigger.intValue += 1
        }
    }

    private fun performBatchUndo(token: UndoToken) {
        val appCtx = applicationContext
        appScope.launch {
            val restored = runCatching {
                val ok = todoRepository.get().restore(token)
                if (ok) {
                    timerLiveUpdateController.get().syncLiveTimerState()
                    widgetUpdater.get().updateAllWidgets()
                }
                ok
            }.getOrDefault(false)
            withContext(Dispatchers.Main) {
                Toast.makeText(
                    appCtx,
                    if (restored) "已撤销本次操作" else "撤销失败，请在应用内查看",
                    Toast.LENGTH_SHORT,
                ).show()
            }
        }
    }

    private fun openFullAssistantAndFinish() {
        val intent = Intent(
            Intent.ACTION_VIEW,
            Uri.parse("todoassistant://tab/ai"),
            this,
            MainActivity::class.java,
        ).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        runCatching { startActivity(intent) }
        finishCleanly()
    }

    private fun openAiSettingsAndFinish() {
        val intent = Intent(
            Intent.ACTION_VIEW,
            Uri.parse("todoassistant://tab/settings"),
            this,
            MainActivity::class.java,
        ).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        runCatching { startActivity(intent) }
        finishCleanly()
    }

    private fun openTaskAndFinish(taskId: String) {
        val intent = Intent(
            Intent.ACTION_VIEW,
            Uri.parse("todoassistant://task/${Uri.encode(taskId)}"),
            this,
            MainActivity::class.java,
        ).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        runCatching { startActivity(intent) }
        finishCleanly()
    }

    private fun finishCleanly() {
        if (!isFinishing) {
            finish()
            overrideActivityTransition(OVERRIDE_TRANSITION_CLOSE, 0, 0)
        }
    }

    companion object {
        const val EXTRA_VOICE_ACTION = "extra_voice_action"
        const val EXTRA_HOLD_TO_STOP_HINT = "extra_hold_to_stop_hint"
        const val VOICE_ACTION_START = "start"
        const val VOICE_ACTION_STOP = "stop"
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun AiVoiceFloatingCardHost(
    viewModel: AiAssistantViewModel,
    isDark: Boolean,
    startVoiceTrigger: Int,
    stopVoiceTrigger: Int,
    holdToStopHint: Boolean,
    onConsumeStartTrigger: () -> Unit,
    onConsumeStopTrigger: () -> Unit,
    onAwaitingExternalChange: (Boolean) -> Unit,
    onUndoBatch: (UndoToken) -> Unit,
    onOpenFullAssistant: () -> Unit,
    onOpenAiSettings: () -> Unit,
    onOpenTask: (String) -> Unit,
    onDismissFinished: () -> Unit,
) {
    val aiConfig by viewModel.aiConfig.collectAsStateWithLifecycle()
    val aiConfigLoaded by viewModel.aiConfigLoaded.collectAsStateWithLifecycle()
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val isRecording by viewModel.isRecording.collectAsStateWithLifecycle()
    val amplitude by viewModel.amplitude.collectAsStateWithLifecycle()
    val elapsedSeconds by viewModel.elapsedSeconds.collectAsStateWithLifecycle()

    val colors = TodoTheme.colors
    val haptics = rememberTodoHaptics()
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var visible by remember { mutableStateOf(false) }
    var dragOffsetY by remember { mutableFloatStateOf(0f) }
    var showDeleteConfirmDialog by remember { mutableStateOf(false) }
    var missingAsrKeyBanner by remember { mutableStateOf(false) }
    var autoDismissPaused by remember { mutableStateOf(false) }

    val latestIsRecording by rememberUpdatedState(isRecording)
    val latestAiConfig by rememberUpdatedState(aiConfig)

    LaunchedEffect(Unit) {
        visible = true
    }

    fun dismissWithAnimation() {
        if (latestIsRecording) {
            viewModel.cancelVoiceRecording()
        }
        scope.launch {
            visible = false
            delay(130L)
            onDismissFinished()
        }
    }

    BackHandler {
        dismissWithAnimation()
    }

    val recordAudioPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
    ) { granted ->
        onAwaitingExternalChange(false)
        if (granted) {
            viewModel.startVoiceRecording()
        } else {
            viewModel.onVoicePermissionDenied()
        }
    }

    val systemSpeechLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult(),
    ) { activityResult ->
        onAwaitingExternalChange(false)
        if (activityResult.resultCode == Activity.RESULT_OK) {
            val matches = activityResult.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)
            val best = matches?.firstOrNull().orEmpty()
            if (best.isNotBlank()) {
                viewModel.onSystemSpeechResult(best)
            }
        }
    }

    fun launchSystemSpeech() {
        missingAsrKeyBanner = false
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, "zh-CN")
            putExtra(RecognizerIntent.EXTRA_PROMPT, "请说出待办或计时指令…")
        }
        try {
            onAwaitingExternalChange(true)
            systemSpeechLauncher.launch(intent)
        } catch (_: ActivityNotFoundException) {
            onAwaitingExternalChange(false)
            viewModel.onSystemSpeechUnavailable()
        }
    }

    fun startRecordingOrPrompt(cfg: AiConfig = latestAiConfig, withUiHaptic: Boolean) {
        missingAsrKeyBanner = false
        autoDismissPaused = false
        viewModel.clearPlan()
        if (viewModel.shouldUseSystemSpeech(cfg)) {
            launchSystemSpeech()
            return
        }
        if (viewModel.needsAsrKeyPrompt(cfg)) {
            missingAsrKeyBanner = true
            return
        }
        val granted = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.RECORD_AUDIO,
        ) == PackageManager.PERMISSION_GRANTED
        if (granted) {
            if (withUiHaptic) {
                haptics.contextClick()
            }
            viewModel.startVoiceRecording()
        } else {
            onAwaitingExternalChange(true)
            recordAudioPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
        }
    }

    // Trigger recording once real DataStore config finishes loading (skip redundant UI haptic since daemon vibrated).
    LaunchedEffect(startVoiceTrigger, aiConfigLoaded) {
        val loaded = aiConfigLoaded
        if (startVoiceTrigger > 0 && loaded != null) {
            onConsumeStartTrigger()
            if (!latestIsRecording && !uiState.isTranscribing && !uiState.isPlanning) {
                startRecordingOrPrompt(loaded, withUiHaptic = false)
            }
        }
    }

    // Trigger stop & transcribe when user releases AI key after hold-to-talk.
    LaunchedEffect(stopVoiceTrigger) {
        if (stopVoiceTrigger > 0) {
            onConsumeStopTrigger()
            if (latestIsRecording) {
                viewModel.stopVoiceRecordingAndTranscribe()
            }
        }
    }

    // Auto-collapse smoothly 3s after a clean execution (unless user taps or interacts).
    val cleanSuccessSummary = uiState.executionSummary?.takeIf {
        it.failedCount == 0 && uiState.plan == null && !isRecording && !uiState.isTranscribing && !uiState.isPlanning
    }
    LaunchedEffect(cleanSuccessSummary, autoDismissPaused) {
        if (cleanSuccessSummary != null && !autoDismissPaused) {
            delay(3_000L)
            dismissWithAnimation()
        }
    }

    val currentPlan = uiState.plan
    val writeOps = currentPlan?.writeOperations.orEmpty()
    val pendingWriteOps = writeOps.filterNot { it.id in uiState.executedOperationIds }
    val selectedWriteOps = pendingWriteOps.filter { it.id in uiState.selectedOperationIds }
    val selectedDeleteOps = selectedWriteOps.filter { it.isDestructive }

    val scrimAlpha by animateFloatAsState(
        targetValue = if (visible) 0.24f else 0f,
        animationSpec = tween(durationMillis = 160),
        label = "voice_overlay_scrim",
    )

    val cardBg = if (isDark) Color(0xFF1F1F24) else Color(0xFFFFFFFF)
    val cardBorder = when {
        !uiState.errorMessage.isNullOrBlank() || missingAsrKeyBanner ->
            colors.danger.copy(alpha = if (isDark) 0.42f else 0.28f)
        cleanSuccessSummary != null ->
            colors.success.copy(alpha = if (isDark) 0.42f else 0.28f)
        isRecording ->
            colors.aiAccent.copy(alpha = if (isDark) 0.45f else 0.30f)
        else ->
            if (isDark) Color(0x24FFFFFF) else Color(0x14000000)
    }
    val secondaryBtnBg = if (isDark) Color(0x26FFFFFF) else Color(0x111C1C1E)
    val secondaryBtnFg = if (isDark) Color(0xFFF5F5F7) else Color(0xFF1C1C1E)

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black.copy(alpha = scrimAlpha))
            .clickable(
                indication = null,
                interactionSource = remember { MutableInteractionSource() },
                onClick = { dismissWithAnimation() },
            ),
        contentAlignment = Alignment.TopCenter,
    ) {
        AnimatedVisibility(
            visible = visible,
            enter = fadeIn(tween(130)) +
                slideInVertically(
                    animationSpec = spring(
                        dampingRatio = 0.82f,
                        stiffness = Spring.StiffnessMedium,
                    ),
                ) { -it / 2 } +
                scaleIn(
                    animationSpec = spring(
                        dampingRatio = 0.82f,
                        stiffness = Spring.StiffnessMedium,
                    ),
                    initialScale = 0.94f,
                    transformOrigin = TransformOrigin(0.5f, 0f),
                ),
            exit = fadeOut(tween(110)) + slideOutVertically(tween(120)) { -it / 2 },
        ) {
            Surface(
                color = cardBg,
                shape = RoundedCornerShape(28.dp),
                shadowElevation = 16.dp,
                border = BorderStroke(0.75.dp, cardBorder),
                modifier = Modifier
                    .fillMaxWidth()
                    .statusBarsPadding()
                    .padding(horizontal = 12.dp, vertical = 6.dp)
                    .offset { IntOffset(0, dragOffsetY.roundToInt().coerceAtMost(0)) }
                    .pointerInput(Unit) {
                        detectVerticalDragGestures(
                            onDragStart = { dragOffsetY = 0f },
                            onVerticalDrag = { _, dragAmount ->
                                dragOffsetY = (dragOffsetY + dragAmount).coerceAtMost(0f)
                            },
                            onDragEnd = {
                                if (dragOffsetY < -84f) {
                                    dismissWithAnimation()
                                } else {
                                    dragOffsetY = 0f
                                }
                            },
                            onDragCancel = { dragOffsetY = 0f },
                        )
                    }
                    .clickable(
                        indication = null,
                        interactionSource = remember { MutableInteractionSource() },
                        onClick = { autoDismissPaused = true },
                    ),
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .animateContentSize(
                            animationSpec = spring(
                                dampingRatio = 0.85f,
                                stiffness = Spring.StiffnessMediumLow,
                            ),
                        )
                        .padding(start = 16.dp, end = 16.dp, top = 14.dp, bottom = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    // 1. Notification-Card Hero Header
                    OverlayHeaderRow(
                        isRecording = isRecording,
                        isTranscribing = uiState.isTranscribing,
                        isPlanning = uiState.isPlanning,
                        hasPlan = currentPlan != null,
                        hasWriteOps = writeOps.isNotEmpty(),
                        successSummary = cleanSuccessSummary,
                        hasError = (!uiState.errorMessage.isNullOrBlank() && currentPlan == null) || missingAsrKeyBanner,
                        isMissingAsrKey = missingAsrKeyBanner,
                        hasRetainedAudio = uiState.hasRetainedAudio,
                        inputText = uiState.inputText,
                        elapsedSeconds = elapsedSeconds,
                        holdToStopHint = holdToStopHint,
                        secondaryBtnBg = secondaryBtnBg,
                        onClose = { dismissWithAnimation() },
                    )

                    // 2. Dynamic Card Body by Stage
                    when {
                        isRecording -> {
                            OverlayRecordingBody(
                                amplitude = amplitude,
                                secondaryBtnBg = secondaryBtnBg,
                                secondaryBtnFg = secondaryBtnFg,
                                onCancel = {
                                    haptics.reject()
                                    viewModel.cancelVoiceRecording()
                                    dismissWithAnimation()
                                },
                                onStopAndTranscribe = {
                                    haptics.confirm()
                                    viewModel.stopVoiceRecordingAndTranscribe()
                                },
                            )
                        }

                        uiState.isTranscribing || uiState.isPlanning -> {
                            OverlayProcessingBody(
                                isTranscribing = uiState.isTranscribing,
                                recognizedText = uiState.inputText,
                            )
                        }

                        currentPlan != null -> {
                            OverlayPlanPreviewBody(
                                assistantReply = currentPlan.assistantReply,
                                usedOfflineFallback = currentPlan.usedOfflineFallback,
                                writeOps = writeOps,
                                selectedIds = uiState.selectedOperationIds,
                                executedIds = uiState.executedOperationIds,
                                queryResults = uiState.queryResults,
                                inlineErrorMessage = uiState.errorMessage
                                    ?: uiState.executionSummary
                                        ?.takeIf { it.failedCount > 0 }
                                        ?.let { s ->
                                            s.results.firstOrNull { !it.success }?.message
                                                ?: "有 ${s.failedCount} 项执行失败，可重试"
                                        },
                                isExecuting = uiState.isExecuting,
                                secondaryBtnBg = secondaryBtnBg,
                                secondaryBtnFg = secondaryBtnFg,
                                onToggleOp = { opId ->
                                    haptics.segmentTick()
                                    viewModel.toggleOperationSelection(opId)
                                },
                                onOpenTask = onOpenTask,
                                onRecordAgain = {
                                    startRecordingOrPrompt(withUiHaptic = true)
                                },
                                onExecute = {
                                    if (selectedDeleteOps.isNotEmpty()) {
                                        showDeleteConfirmDialog = true
                                    } else {
                                        haptics.confirm()
                                        viewModel.executeSelectedOperations()
                                    }
                                },
                                onDoneQueryOnly = { dismissWithAnimation() },
                            )
                        }

                        cleanSuccessSummary != null -> {
                            OverlaySuccessBody(
                                summary = cleanSuccessSummary,
                                autoDismissPaused = autoDismissPaused,
                                secondaryBtnBg = secondaryBtnBg,
                                secondaryBtnFg = secondaryBtnFg,
                                onUndo = { token ->
                                    autoDismissPaused = true
                                    haptics.reject()
                                    onUndoBatch(token)
                                    dismissWithAnimation()
                                },
                                onRecordAgain = {
                                    startRecordingOrPrompt(withUiHaptic = true)
                                },
                                onClose = { dismissWithAnimation() },
                            )
                        }

                        missingAsrKeyBanner -> {
                            OverlayMissingKeyBody(
                                providerLabel = aiConfig.asrProvider.labelZh,
                                secondaryBtnBg = secondaryBtnBg,
                                secondaryBtnFg = secondaryBtnFg,
                                onUseSystemSpeech = { launchSystemSpeech() },
                                onOpenSettings = onOpenAiSettings,
                            )
                        }

                        !uiState.errorMessage.isNullOrBlank() -> {
                            OverlayErrorBody(
                                message = uiState.errorMessage.orEmpty(),
                                hasRetainedAudio = uiState.hasRetainedAudio,
                                showSystemSpeechButton = !viewModel.shouldUseSystemSpeech(aiConfig),
                                secondaryBtnBg = secondaryBtnBg,
                                secondaryBtnFg = secondaryBtnFg,
                                onRetryAudio = {
                                    haptics.contextClick()
                                    viewModel.retryRetainedAudio()
                                },
                                onRecordAgain = { startRecordingOrPrompt(withUiHaptic = true) },
                                onUseSystemSpeech = { launchSystemSpeech() },
                                onClose = { dismissWithAnimation() },
                            )
                        }

                        else -> {
                            // Idle state (e.g. system speech canceled without text)
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                Button(
                                    onClick = { startRecordingOrPrompt(withUiHaptic = true) },
                                    shape = RoundedCornerShape(22.dp),
                                    elevation = ButtonDefaults.buttonElevation(0.dp, 0.dp, 0.dp, 0.dp, 0.dp),
                                    colors = ButtonDefaults.buttonColors(
                                        containerColor = colors.aiAccent,
                                        contentColor = colors.onAccent,
                                    ),
                                    modifier = Modifier
                                        .weight(1f)
                                        .height(44.dp),
                                ) {
                                    Icon(Icons.Rounded.Mic, contentDescription = null, modifier = Modifier.size(18.dp))
                                    Spacer(Modifier.width(6.dp))
                                    Text("开始说话", fontWeight = FontWeight.Bold)
                                }
                            }
                        }
                    }

                    // 3. Subtle Footer (matching IslandOverlayActivity style)
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        val modeChip = when {
                            aiConfig.preferOfflineParser -> "离线规则"
                            aiConfig.isOnlineLlmReady -> aiConfig.friendlyLlmModelLabel
                            else -> "离线规则（未配密钥）"
                        }
                        val showFooterSystemSpeech = !viewModel.shouldUseSystemSpeech(aiConfig) &&
                            (isRecording || (!uiState.errorMessage.isNullOrBlank() && uiState.hasRetainedAudio))
                        if (showFooterSystemSpeech) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(4.dp),
                                modifier = Modifier
                                    .clip(RoundedCornerShape(8.dp))
                                    .clickable {
                                        if (isRecording) viewModel.cancelVoiceRecording()
                                        launchSystemSpeech()
                                    }
                                    .padding(horizontal = 4.dp, vertical = 3.dp),
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.RecordVoiceOver,
                                    contentDescription = null,
                                    tint = colors.textSecondary,
                                    modifier = Modifier.size(14.dp),
                                )
                                Text(
                                    text = "改用系统语音",
                                    fontSize = 12.5.sp,
                                    fontWeight = FontWeight.Medium,
                                    color = colors.textSecondary,
                                )
                            }
                        } else {
                            Text(
                                text = "$modeChip · 上滑收起",
                                fontSize = 12.sp,
                                color = colors.textTertiary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f, fill = false),
                            )
                        }

                        Text(
                            text = "完整助手 ›",
                            fontSize = 12.5.sp,
                            fontWeight = FontWeight.Medium,
                            color = colors.accent,
                            modifier = Modifier
                                .clip(RoundedCornerShape(8.dp))
                                .clickable {
                                    haptics.contextClick()
                                    if (isRecording) viewModel.cancelVoiceRecording()
                                    onOpenFullAssistant()
                                }
                                .padding(horizontal = 6.dp, vertical = 3.dp),
                        )
                    }
                }
            }
        }
    }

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
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        text = "本次执行包含删除操作，确认后将同步到已配对设备：",
                        style = MaterialTheme.typography.bodyMedium,
                        color = colors.textSecondary,
                    )
                    selectedDeleteOps.forEach { delOp ->
                        val title = delOp.taskTitleHint?.ifBlank { null }
                            ?: delOp.title?.ifBlank { null }
                            ?: delOp.summary
                        Text(
                            text = "• $title",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                            color = colors.danger,
                        )
                    }
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        showDeleteConfirmDialog = false
                        haptics.confirm()
                        viewModel.executeSelectedOperations()
                    },
                    shape = RoundedCornerShape(10.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = colors.danger,
                        contentColor = colors.onDanger,
                    ),
                ) {
                    Text("确认删除")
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
private fun OverlayHeaderRow(
    isRecording: Boolean,
    isTranscribing: Boolean,
    isPlanning: Boolean,
    hasPlan: Boolean,
    hasWriteOps: Boolean,
    successSummary: AiExecutionSummary?,
    hasError: Boolean,
    isMissingAsrKey: Boolean,
    hasRetainedAudio: Boolean,
    inputText: String,
    elapsedSeconds: Int,
    holdToStopHint: Boolean,
    secondaryBtnBg: Color,
    onClose: () -> Unit,
) {
    val colors = TodoTheme.colors

    val pulseScale = if (isRecording) {
        val transition = rememberInfiniteTransition(label = "overlay_mic_pulse")
        val s by transition.animateFloat(
            initialValue = 1.0f,
            targetValue = 1.18f,
            animationSpec = infiniteRepeatable(
                animation = tween(760, easing = TodoMotion.EaseOutQuart),
                repeatMode = RepeatMode.Reverse,
            ),
            label = "overlay_mic_scale",
        )
        s
    } else {
        1f
    }

    val title = when {
        isRecording -> "正在聆听"
        isTranscribing -> "正在识别语音…"
        isPlanning -> "正在整理待办…"
        hasPlan && hasWriteOps -> "待确认操作"
        hasPlan -> "助手回复"
        successSummary != null -> "已完成 ${successSummary.succeededCount} 项操作"
        isMissingAsrKey -> "尚未配置语音密钥"
        hasError && hasRetainedAudio -> "语音识别失败"
        hasError -> "未完成语音录入"
        else -> "待办语音助手"
    }

    val subtitle = when {
        isRecording && holdToStopHint -> "松手或停顿自动识别"
        isRecording -> "说完停顿自动识别"
        isTranscribing -> "正在转写刚才的语音指令"
        isPlanning -> inputText.ifBlank { "正在解析日程与提醒意图" }
        hasPlan -> inputText.takeIf { it.isNotBlank() }?.let { "“$it”" } ?: "请确认以下变更"
        successSummary != null -> successSummary.syncStatusMessage
            ?: successSummary.results.firstOrNull()?.message
            ?: "已写入待办列表"
        isMissingAsrKey -> "可先改用系统语音或前往配置"
        hasError && hasRetainedAudio -> "已保留刚才的录音，可直接重试"
        hasError -> "请重试或切换输入方式"
        else -> "轻点下方按钮开始说话"
    }

    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // Left: Avatar badge
        Box(
            modifier = Modifier.size(42.dp),
            contentAlignment = Alignment.Center,
        ) {
            if (isRecording) {
                Box(
                    modifier = Modifier
                        .size(40.dp)
                        .scale(pulseScale)
                        .clip(RoundedCornerShape(14.dp))
                        .background(colors.aiAccent.copy(alpha = 0.24f)),
                )
            }
            val iconTint = when {
                isMissingAsrKey -> colors.warning
                hasError -> colors.danger
                else -> Color.White
            }
            val badgeModifier = when {
                isMissingAsrKey -> Modifier
                    .size(40.dp)
                    .clip(RoundedCornerShape(13.dp))
                    .background(colors.warningContainer)
                hasError -> Modifier
                    .size(40.dp)
                    .clip(RoundedCornerShape(13.dp))
                    .background(colors.dangerContainer)
                successSummary != null -> Modifier
                    .size(40.dp)
                    .clip(RoundedCornerShape(13.dp))
                    .background(Brush.linearGradient(listOf(Color(0xFF34C759), Color(0xFF10B981))))
                else -> Modifier
                    .size(40.dp)
                    .clip(RoundedCornerShape(13.dp))
                    .background(Brush.linearGradient(listOf(Color(0xFF6366F1), Color(0xFF8B5CF6))))
            }
            Box(
                modifier = badgeModifier,
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = when {
                        isMissingAsrKey -> Icons.Rounded.Warning
                        hasError -> Icons.Rounded.ErrorOutline
                        successSummary != null -> Icons.Rounded.Check
                        isRecording -> Icons.Rounded.Mic
                        else -> Icons.Rounded.AutoAwesome
                    },
                    contentDescription = null,
                    tint = iconTint,
                    modifier = Modifier.size(21.dp),
                )
            }
        }

        Spacer(modifier = Modifier.width(12.dp))

        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                text = title,
                fontSize = 17.sp,
                lineHeight = 22.sp,
                fontWeight = FontWeight.Bold,
                color = colors.textPrimary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = subtitle,
                fontSize = 12.5.sp,
                lineHeight = 16.sp,
                color = colors.textSecondary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }

        Spacer(modifier = Modifier.width(8.dp))

        if (isRecording) {
            val formatted = String.format(
                Locale.US,
                "%02d:%02d",
                elapsedSeconds / 60,
                elapsedSeconds % 60,
            )
            Surface(
                shape = RoundedCornerShape(10.dp),
                color = colors.aiAccentContainer,
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .size(6.dp)
                            .clip(CircleShape)
                            .background(colors.danger),
                    )
                    Text(
                        text = formatted,
                        style = MaterialTheme.typography.labelMedium.tnumTextStyle(),
                        fontWeight = FontWeight.Bold,
                        color = colors.aiAccent,
                    )
                }
            }
            Spacer(modifier = Modifier.width(6.dp))
        }

        Surface(
            onClick = onClose,
            shape = CircleShape,
            color = secondaryBtnBg,
            modifier = Modifier.size(30.dp),
        ) {
            Box(contentAlignment = Alignment.Center) {
                Icon(
                    imageVector = Icons.Rounded.Close,
                    contentDescription = "关闭",
                    tint = colors.textSecondary,
                    modifier = Modifier.size(16.dp),
                )
            }
        }
    }
}

@Composable
private fun OverlayRecordingBody(
    amplitude: Float,
    secondaryBtnBg: Color,
    secondaryBtnFg: Color,
    onCancel: () -> Unit,
    onStopAndTranscribe: () -> Unit,
) {
    val colors = TodoTheme.colors
    val barWeights = remember {
        listOf(0.24f, 0.42f, 0.68f, 0.88f, 1.0f, 0.78f, 0.96f, 0.64f, 0.86f, 0.94f, 0.72f, 0.88f, 0.62f, 0.44f, 0.28f)
    }
    val breathTransition = rememberInfiniteTransition(label = "wave_idle_breath")
    val breath by breathTransition.animateFloat(
        initialValue = 0.08f,
        targetValue = 0.20f,
        animationSpec = infiniteRepeatable(
            animation = tween(900),
            repeatMode = RepeatMode.Reverse,
        ),
        label = "wave_breath",
    )

    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        // Live symmetrical audio visualizer inside a tinted capsule
        Surface(
            color = colors.aiAccentContainer.copy(alpha = if (colors.isDark) 0.45f else 0.72f),
            shape = RoundedCornerShape(16.dp),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(42.dp)
                    .padding(horizontal = 16.dp),
                horizontalArrangement = Arrangement.spacedBy(5.dp, Alignment.CenterHorizontally),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                val effectiveAmp = maxOf(amplitude, breath)
                barWeights.forEach { weight ->
                    val targetFraction = (0.16f + effectiveAmp * weight * 0.84f).coerceIn(0.14f, 1f)
                    val animatedHeight by animateFloatAsState(
                        targetValue = targetFraction,
                        animationSpec = tween(durationMillis = 95),
                        label = "overlay_bar",
                    )
                    Box(
                        modifier = Modifier
                            .width(5.dp)
                            .height((30f * animatedHeight).dp)
                            .clip(RoundedCornerShape(3.dp))
                            .background(
                                Brush.verticalGradient(
                                    listOf(Color(0xFF6366F1), Color(0xFF8B5CF6)),
                                ),
                            ),
                    )
                }
            }
        }

        // Sleek capsule controls (matching IslandOverlayActivity)
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Button(
                onClick = onCancel,
                shape = RoundedCornerShape(22.dp),
                elevation = ButtonDefaults.buttonElevation(0.dp, 0.dp, 0.dp, 0.dp, 0.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = secondaryBtnBg,
                    contentColor = secondaryBtnFg,
                ),
                contentPadding = PaddingValues(vertical = 0.dp),
                modifier = Modifier
                    .weight(0.38f)
                    .height(44.dp),
            ) {
                Text("取消", fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
            }

            Button(
                onClick = onStopAndTranscribe,
                shape = RoundedCornerShape(22.dp),
                elevation = ButtonDefaults.buttonElevation(0.dp, 0.dp, 0.dp, 0.dp, 0.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = colors.aiAccent,
                    contentColor = colors.onAccent,
                ),
                contentPadding = PaddingValues(vertical = 0.dp),
                modifier = Modifier
                    .weight(0.62f)
                    .height(44.dp),
            ) {
                Icon(Icons.Rounded.Stop, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(5.dp))
                Text("停止并识别", fontSize = 15.sp, fontWeight = FontWeight.Bold)
            }
        }
    }
}

@Composable
private fun OverlayProcessingBody(
    isTranscribing: Boolean,
    recognizedText: String,
) {
    val colors = TodoTheme.colors
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        if (!isTranscribing && recognizedText.isNotBlank()) {
            Surface(
                color = colors.inputFill,
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    text = "“$recognizedText”",
                    style = MaterialTheme.typography.bodyMedium,
                    color = colors.textPrimary,
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                )
            }
        }
        LinearProgressIndicator(
            color = colors.aiAccent,
            trackColor = colors.aiAccentContainer,
            strokeCap = StrokeCap.Round,
            modifier = Modifier
                .fillMaxWidth()
                .height(6.dp)
                .clip(RoundedCornerShape(3.dp)),
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun OverlayPlanPreviewBody(
    assistantReply: String,
    usedOfflineFallback: Boolean,
    writeOps: List<AiOperation>,
    selectedIds: Set<String>,
    executedIds: Set<String>,
    queryResults: List<Pair<AiOperation, List<AiQueryMatch>>>,
    inlineErrorMessage: String?,
    isExecuting: Boolean,
    secondaryBtnBg: Color,
    secondaryBtnFg: Color,
    onToggleOp: (String) -> Unit,
    onOpenTask: (String) -> Unit,
    onRecordAgain: () -> Unit,
    onExecute: () -> Unit,
    onDoneQueryOnly: () -> Unit,
) {
    val colors = TodoTheme.colors
    val pendingOps = writeOps.filterNot { it.id in executedIds }
    val selectedPendingOps = pendingOps.filter { it.id in selectedIds }
    val hasDeleteSelected = selectedPendingOps.any { it.isDestructive }

    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        if (!inlineErrorMessage.isNullOrBlank()) {
            Surface(
                color = colors.dangerContainer.copy(alpha = if (colors.isDark) 0.55f else 0.72f),
                shape = RoundedCornerShape(14.dp),
                border = BorderStroke(0.75.dp, colors.danger.copy(alpha = 0.20f)),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 9.dp),
                    verticalAlignment = Alignment.Top,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.ErrorOutline,
                        contentDescription = null,
                        tint = colors.danger,
                        modifier = Modifier
                            .padding(top = 1.dp)
                            .size(16.dp),
                    )
                    Text(
                        text = inlineErrorMessage,
                        fontSize = 13.sp,
                        lineHeight = 18.sp,
                        color = colors.onDangerContainer,
                        maxLines = 3,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }

        if (assistantReply.isNotBlank()) {
            Surface(
                color = colors.aiAccentContainer.copy(alpha = if (colors.isDark) 0.40f else 0.65f),
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    text = assistantReply,
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.textPrimary,
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 9.dp),
                )
            }
        }

        if (writeOps.isNotEmpty() || queryResults.isNotEmpty()) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 260.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                writeOps.forEach { op ->
                    val executed = op.id in executedIds
                    val checked = !executed && op.id in selectedIds
                    CompactOverlayOperationRow(
                        operation = op,
                        checked = checked,
                        executed = executed,
                        onToggle = { onToggleOp(op.id) },
                    )
                }

                queryResults.forEach { (_, matches) ->
                    if (matches.isEmpty()) {
                        Text(
                            text = "没有找到符合条件的待办事项。",
                            style = MaterialTheme.typography.bodySmall,
                            color = colors.textSecondary,
                            modifier = Modifier.padding(horizontal = 4.dp, vertical = 4.dp),
                        )
                    } else {
                        matches.take(8).forEach { match ->
                            Surface(
                                onClick = { onOpenTask(match.taskId) },
                                shape = RoundedCornerShape(14.dp),
                                color = colors.inputFill,
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 12.dp, vertical = 9.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = match.title,
                                            style = MaterialTheme.typography.bodyMedium,
                                            fontWeight = FontWeight.Medium,
                                            color = colors.textPrimary,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                        if (match.subtitle.isNotBlank()) {
                                            Text(
                                                text = match.subtitle,
                                                style = MaterialTheme.typography.labelSmall.tnumTextStyle(),
                                                color = colors.textSecondary,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                        }
                                    }
                                    if (match.ackMode != AckMode.NOTIFY) {
                                        AckModeBadge(ackMode = match.ackMode)
                                    }
                                    Icon(
                                        imageVector = Icons.AutoMirrored.Rounded.KeyboardArrowRight,
                                        contentDescription = null,
                                        tint = colors.textTertiary,
                                        modifier = Modifier.size(16.dp),
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }

        // Action Bar
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Button(
                onClick = onRecordAgain,
                enabled = !isExecuting,
                shape = RoundedCornerShape(22.dp),
                elevation = ButtonDefaults.buttonElevation(0.dp, 0.dp, 0.dp, 0.dp, 0.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = secondaryBtnBg,
                    contentColor = secondaryBtnFg,
                ),
                contentPadding = PaddingValues(vertical = 0.dp),
                modifier = Modifier
                    .weight(0.36f)
                    .height(44.dp),
            ) {
                Icon(Icons.Rounded.Mic, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(4.dp))
                Text(if (pendingOps.isNotEmpty()) "重录" else "继续说", fontSize = 14.5.sp, fontWeight = FontWeight.SemiBold)
            }

            if (pendingOps.isNotEmpty()) {
                Button(
                    onClick = onExecute,
                    enabled = selectedPendingOps.isNotEmpty() && !isExecuting,
                    shape = RoundedCornerShape(22.dp),
                    elevation = ButtonDefaults.buttonElevation(0.dp, 0.dp, 0.dp, 0.dp, 0.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = if (hasDeleteSelected) colors.danger else colors.accent,
                        contentColor = if (hasDeleteSelected) colors.onDanger else colors.onAccent,
                    ),
                    contentPadding = PaddingValues(vertical = 0.dp),
                    modifier = Modifier
                        .weight(0.64f)
                        .height(44.dp),
                ) {
                    if (isExecuting) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(16.dp),
                            strokeWidth = 2.dp,
                            color = LocalContentColor.current,
                        )
                    } else {
                        Icon(
                            imageVector = if (hasDeleteSelected) Icons.Rounded.Warning else Icons.Rounded.CheckCircle,
                            contentDescription = null,
                            modifier = Modifier.size(17.dp),
                        )
                    }
                    Spacer(Modifier.width(6.dp))
                    Text(
                        text = if (hasDeleteSelected) {
                            "确认删除 (${selectedPendingOps.size})"
                        } else {
                            "确认执行 (${selectedPendingOps.size})"
                        },
                        fontSize = 15.sp,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            } else {
                Button(
                    onClick = onDoneQueryOnly,
                    shape = RoundedCornerShape(22.dp),
                    elevation = ButtonDefaults.buttonElevation(0.dp, 0.dp, 0.dp, 0.dp, 0.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = colors.accent,
                        contentColor = colors.onAccent,
                    ),
                    contentPadding = PaddingValues(vertical = 0.dp),
                    modifier = Modifier
                        .weight(0.64f)
                        .height(44.dp),
                ) {
                    Text("完成", fontSize = 15.sp, fontWeight = FontWeight.Bold)
                }
            }
        }
        if (usedOfflineFallback) {
            Text(
                text = "当前由本地离线规则解析",
                style = MaterialTheme.typography.labelSmall,
                color = colors.textTertiary,
                modifier = Modifier.padding(horizontal = 4.dp),
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun CompactOverlayOperationRow(
    operation: AiOperation,
    checked: Boolean,
    executed: Boolean,
    onToggle: () -> Unit,
) {
    val colors = TodoTheme.colors
    val isDelete = operation.isDestructive

    val containerColor by animateColorAsState(
        targetValue = when {
            executed -> colors.successContainer.copy(alpha = 0.55f)
            isDelete && checked -> colors.dangerContainer
            else -> colors.inputFill
        },
        animationSpec = TodoMotion.smoothTween(180),
        label = "overlay_op_bg",
    )
    val borderColor by animateColorAsState(
        targetValue = when {
            executed -> colors.success.copy(alpha = 0.45f)
            isDelete && checked -> colors.danger.copy(alpha = 0.55f)
            checked -> colors.accent.copy(alpha = 0.40f)
            else -> Color.Transparent
        },
        animationSpec = TodoMotion.smoothTween(180),
        label = "overlay_op_border",
    )

    val badgeColors = when (operation.kind) {
        AiOperationKind.CREATE_TASK -> colors.accentContainer to colors.onAccentContainer
        AiOperationKind.UPDATE_TASK -> colors.aiAccentContainer to colors.onAiAccentContainer
        AiOperationKind.COMPLETE_OCCURRENCE -> colors.successContainer to colors.onSuccessContainer
        AiOperationKind.SNOOZE_OCCURRENCE -> colors.warningContainer to colors.onWarningContainer
        AiOperationKind.START_TIMER -> colors.warningContainer to colors.onWarningContainer
        AiOperationKind.DELETE_TASK -> colors.danger to colors.onDanger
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
            .then(if (executed) Modifier else Modifier.clickable(onClick = onToggle)),
        shape = RoundedCornerShape(16.dp),
        color = containerColor,
        border = BorderStroke(if (checked || executed) 1.dp else 0.dp, borderColor),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 4.dp, end = 12.dp, top = 8.dp, bottom = 10.dp),
            verticalAlignment = Alignment.Top,
            horizontalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            if (executed) {
                Box(
                    modifier = Modifier.size(40.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = Icons.Rounded.CheckCircle,
                        contentDescription = "已执行",
                        tint = colors.success,
                        modifier = Modifier.size(20.dp),
                    )
                }
            } else {
                IosCircularCheckbox(
                    checked = checked,
                    onCheckedChange = onToggle,
                    accentColor = if (isDelete) colors.danger else colors.accent,
                    checkedColor = if (isDelete) colors.danger else colors.accent,
                    contentDescriptionText = if (checked) "取消选中" else "选中",
                )
            }
            Column(
                modifier = Modifier
                    .weight(1f)
                    .padding(top = 4.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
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
                    if (executed) {
                        IosBadgePill(
                            text = "已执行",
                            containerColor = colors.successContainer,
                            contentColor = colors.onSuccessContainer,
                        )
                    }
                }
                Text(
                    text = operation.title
                        ?: operation.newTitle
                        ?: operation.taskTitleHint
                        ?: operation.summary,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = if (executed) colors.textSecondary else colors.textPrimary,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                val details = buildOperationDetailLines(operation)
                if (details.isNotEmpty()) {
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        details.forEach { detail ->
                            IosBadgePill(
                                text = detail,
                                containerColor = colors.groupedSurface.copy(alpha = 0.85f),
                                contentColor = colors.textSecondary,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun OverlaySuccessBody(
    summary: AiExecutionSummary,
    autoDismissPaused: Boolean,
    secondaryBtnBg: Color,
    secondaryBtnFg: Color,
    onUndo: (UndoToken) -> Unit,
    onRecordAgain: () -> Unit,
    onClose: () -> Unit,
) {
    val colors = TodoTheme.colors
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Surface(
            color = colors.successContainer.copy(alpha = if (colors.isDark) 0.50f else 0.85f),
            shape = RoundedCornerShape(14.dp),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                summary.results.take(4).forEach { item ->
                    Text(
                        text = "${if (item.success) "✓" else "✗"} ${item.message}",
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.textPrimary,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (!autoDismissPaused) {
                    Text(
                        text = "3 秒后自动收起（轻点卡片可停留）",
                        style = MaterialTheme.typography.labelSmall,
                        color = colors.textSecondary,
                    )
                }
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            summary.batchUndoToken?.let { token ->
                Button(
                    onClick = { onUndo(token) },
                    shape = RoundedCornerShape(22.dp),
                    elevation = ButtonDefaults.buttonElevation(0.dp, 0.dp, 0.dp, 0.dp, 0.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = secondaryBtnBg,
                        contentColor = secondaryBtnFg,
                    ),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 0.dp),
                    modifier = Modifier.height(42.dp),
                ) {
                    Icon(Icons.AutoMirrored.Rounded.Undo, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("撤销", fontSize = 14.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, softWrap = false)
                }
            }

            Button(
                onClick = onRecordAgain,
                shape = RoundedCornerShape(22.dp),
                elevation = ButtonDefaults.buttonElevation(0.dp, 0.dp, 0.dp, 0.dp, 0.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = secondaryBtnBg,
                    contentColor = secondaryBtnFg,
                ),
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 0.dp),
                modifier = Modifier
                    .weight(1f)
                    .height(42.dp),
            ) {
                Icon(Icons.Rounded.Mic, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(4.dp))
                Text("继续说", fontSize = 14.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, softWrap = false)
            }

            Button(
                onClick = onClose,
                shape = RoundedCornerShape(22.dp),
                elevation = ButtonDefaults.buttonElevation(0.dp, 0.dp, 0.dp, 0.dp, 0.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = colors.accent,
                    contentColor = colors.onAccent,
                ),
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 0.dp),
                modifier = Modifier
                    .weight(1f)
                    .height(42.dp),
            ) {
                Text("完成", fontSize = 14.5.sp, fontWeight = FontWeight.Bold, maxLines = 1, softWrap = false)
            }
        }
    }
}

@Composable
private fun OverlayMissingKeyBody(
    providerLabel: String,
    secondaryBtnBg: Color,
    secondaryBtnFg: Color,
    onUseSystemSpeech: () -> Unit,
    onOpenSettings: () -> Unit,
) {
    val colors = TodoTheme.colors
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Surface(
            color = colors.warningContainer.copy(alpha = if (colors.isDark) 0.55f else 0.78f),
            shape = RoundedCornerShape(14.dp),
            border = BorderStroke(0.75.dp, colors.warning.copy(alpha = 0.22f)),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(
                text = "当前语音识别服务为「$providerLabel」，尚未配置 API Key。可先改用系统语音或前往配置。",
                fontSize = 13.5.sp,
                lineHeight = 19.sp,
                color = colors.onWarningContainer,
                modifier = Modifier.padding(horizontal = 13.dp, vertical = 10.dp),
            )
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Button(
                onClick = onUseSystemSpeech,
                shape = RoundedCornerShape(22.dp),
                elevation = ButtonDefaults.buttonElevation(0.dp, 0.dp, 0.dp, 0.dp, 0.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = secondaryBtnBg,
                    contentColor = secondaryBtnFg,
                ),
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 0.dp),
                modifier = Modifier
                    .weight(1f)
                    .height(44.dp),
            ) {
                Text(
                    text = "改用系统语音",
                    fontSize = 14.5.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    softWrap = false,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Button(
                onClick = onOpenSettings,
                shape = RoundedCornerShape(22.dp),
                elevation = ButtonDefaults.buttonElevation(0.dp, 0.dp, 0.dp, 0.dp, 0.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = colors.accent,
                    contentColor = colors.onAccent,
                ),
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 0.dp),
                modifier = Modifier
                    .weight(1f)
                    .height(44.dp),
            ) {
                Text(
                    text = "去配置密钥",
                    fontSize = 14.5.sp,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    softWrap = false,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
private fun OverlayErrorBody(
    message: String,
    hasRetainedAudio: Boolean,
    showSystemSpeechButton: Boolean,
    secondaryBtnBg: Color,
    secondaryBtnFg: Color,
    onRetryAudio: () -> Unit,
    onRecordAgain: () -> Unit,
    onUseSystemSpeech: () -> Unit,
    onClose: () -> Unit,
) {
    val colors = TodoTheme.colors
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Surface(
            color = colors.dangerContainer.copy(alpha = if (colors.isDark) 0.50f else 0.68f),
            shape = RoundedCornerShape(14.dp),
            border = BorderStroke(0.75.dp, colors.danger.copy(alpha = 0.18f)),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                verticalAlignment = Alignment.Top,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(
                    imageVector = Icons.Rounded.ErrorOutline,
                    contentDescription = null,
                    tint = colors.danger,
                    modifier = Modifier
                        .padding(top = 1.dp)
                        .size(16.dp),
                )
                Text(
                    text = message,
                    fontSize = 13.5.sp,
                    lineHeight = 19.sp,
                    color = colors.onDangerContainer,
                    maxLines = 4,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }

        // Always keep a clean, balanced 2-pill action bar (zero 3-button text wrapping or footer duplication)
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            if (hasRetainedAudio) {
                Button(
                    onClick = onRecordAgain,
                    shape = RoundedCornerShape(22.dp),
                    elevation = ButtonDefaults.buttonElevation(0.dp, 0.dp, 0.dp, 0.dp, 0.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = secondaryBtnBg,
                        contentColor = secondaryBtnFg,
                    ),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 0.dp),
                    modifier = Modifier
                        .weight(0.42f)
                        .height(44.dp),
                ) {
                    Icon(Icons.Rounded.Mic, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(4.dp))
                    Text(
                        text = "重新录音",
                        fontSize = 14.5.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        softWrap = false,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Button(
                    onClick = onRetryAudio,
                    shape = RoundedCornerShape(22.dp),
                    elevation = ButtonDefaults.buttonElevation(0.dp, 0.dp, 0.dp, 0.dp, 0.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = colors.aiAccent,
                        contentColor = colors.onAccent,
                    ),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 0.dp),
                    modifier = Modifier
                        .weight(0.58f)
                        .height(44.dp),
                ) {
                    Icon(Icons.Rounded.Refresh, contentDescription = null, modifier = Modifier.size(17.dp))
                    Spacer(Modifier.width(5.dp))
                    Text(
                        text = "重试识别",
                        fontSize = 15.sp,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        softWrap = false,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            } else {
                Button(
                    onClick = if (showSystemSpeechButton) onUseSystemSpeech else onClose,
                    shape = RoundedCornerShape(22.dp),
                    elevation = ButtonDefaults.buttonElevation(0.dp, 0.dp, 0.dp, 0.dp, 0.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = secondaryBtnBg,
                        contentColor = secondaryBtnFg,
                    ),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 0.dp),
                    modifier = Modifier
                        .weight(0.42f)
                        .height(44.dp),
                ) {
                    Text(
                        text = if (showSystemSpeechButton) "系统语音" else "关闭",
                        fontSize = 14.5.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        softWrap = false,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Button(
                    onClick = onRecordAgain,
                    shape = RoundedCornerShape(22.dp),
                    elevation = ButtonDefaults.buttonElevation(0.dp, 0.dp, 0.dp, 0.dp, 0.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = colors.aiAccent,
                        contentColor = colors.onAccent,
                    ),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 0.dp),
                    modifier = Modifier
                        .weight(0.58f)
                        .height(44.dp),
                ) {
                    Icon(Icons.Rounded.Mic, contentDescription = null, modifier = Modifier.size(17.dp))
                    Spacer(Modifier.width(5.dp))
                    Text(
                        text = "重新录音",
                        fontSize = 15.sp,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        softWrap = false,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}
