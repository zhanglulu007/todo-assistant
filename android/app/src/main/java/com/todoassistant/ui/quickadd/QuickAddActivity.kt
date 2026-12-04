package com.todoassistant.ui.quickadd

import android.content.Intent
import android.graphics.Color as AndroidColor
import android.net.Uri
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.todoassistant.MainActivity
import com.todoassistant.data.ApplicationScope
import com.todoassistant.data.TodoRepository
import com.todoassistant.data.preferences.DevicePreferencesRepository
import com.todoassistant.domain.DefaultReminderSettings
import com.todoassistant.domain.ParsedQuickAddText
import com.todoassistant.domain.QuickAddTextParser
import com.todoassistant.domain.TodoJson
import com.todoassistant.reminder.notify.TimerNotifier
import com.todoassistant.ui.theme.TodoAssistantTheme
import com.todoassistant.ui.theme.TodoTheme
import com.todoassistant.ui.theme.resolveDarkTheme
import com.todoassistant.widget.WidgetUpdater
import dagger.Lazy
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.serialization.encodeToString
import javax.inject.Inject
import kotlin.math.roundToInt

/**
 * T-E2 / Q-02 / Q-04 / Q-06:
 * Lightweight translucent Quick-Add sheet activity for Share Target, Process Text, Home Widget, and QS Tile.
 * - Uses `dagger.Lazy` to minimize cold launch latency.
 * - Disables window enter transition (`overrideActivityTransition`) so Compose sheet animates cleanly on HyperOS.
 * - Finishes in `onStop()` if unsaved (Q-06) so re-launching always starts fresh.
 * - Shares [QuickAddSheetBody] with the in-app FAB modal sheet.
 */
@AndroidEntryPoint
class QuickAddActivity : ComponentActivity() {

    @Inject
    lateinit var todoRepository: Lazy<TodoRepository>

    @Inject
    lateinit var preferencesRepository: DevicePreferencesRepository

    @Inject
    lateinit var timerNotifier: Lazy<TimerNotifier>

    @Inject
    lateinit var widgetUpdater: Lazy<WidgetUpdater>

    @Inject
    @ApplicationScope
    lateinit var appScope: CoroutineScope

    private val parsedInputState = mutableStateOf(QuickAddTextParser.parse(null, null))
    private val initialModeState = mutableStateOf(MODE_TASK)
    private val isShareSourceState = mutableStateOf(false)
    private var didSave = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        overrideActivityTransition(OVERRIDE_TRANSITION_OPEN, 0, 0)
        // Q2-02: Dark scrim behind translucent sheet requires light status bar icons
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(AndroidColor.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.auto(AndroidColor.TRANSPARENT, AndroidColor.TRANSPARENT),
        )
        applyIntent(intent)

        setContent {
            val themeMode by preferencesRepository.themeModeFlow.collectAsStateWithLifecycle(
                initialValue = preferencesRepository.cachedThemeMode,
            )
            val hapticsEnabled by preferencesRepository.hapticsEnabledFlow.collectAsStateWithLifecycle(
                initialValue = true,
            )
            // T-A3 / Q2-01: Synchronous cached defaults eliminate cold-start NOTIFY fallback race
            val defaultSettings by preferencesRepository.defaultReminderSettingsFlow.collectAsStateWithLifecycle(
                initialValue = preferencesRepository.cachedDefaultReminderSettings,
            )
            val prefQuickPreset by preferencesRepository.quickAddDefaultPresetFlow.collectAsStateWithLifecycle(
                initialValue = preferencesRepository.cachedQuickAddDefaultPreset,
            )
            val timerDefaultAck by preferencesRepository.timerDefaultAckModeFlow.collectAsStateWithLifecycle(
                initialValue = preferencesRepository.cachedTimerDefaultAckMode,
            )

            TodoAssistantTheme(
                darkTheme = resolveDarkTheme(themeMode),
                hapticsEnabled = hapticsEnabled,
                lightStatusBarIcons = true,
            ) {
                BackHandler { finishCleanly() }
                val colors = TodoTheme.colors
                var dragOffsetPx by remember { mutableFloatStateOf(0f) }

                // Q-04: Share / ProcessText defaults to Inbox; blank FAB/widget/tile uses saved default
                val defaultPreset = if (isShareSourceState.value) {
                    QuickAddPresetKind.INBOX
                } else {
                    QuickAddPresetKind.fromPrefWire(prefQuickPreset)
                }

                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(MaterialTheme.colorScheme.scrim.copy(alpha = 0.40f))
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                            onClick = ::finishCleanly,
                        ),
                    contentAlignment = Alignment.BottomCenter,
                ) {
                    Surface(
                        shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp),
                        color = colors.canvas,
                        modifier = Modifier
                            .fillMaxWidth()
                            .statusBarsPadding()
                            .padding(top = 12.dp)
                            .offset { IntOffset(0, dragOffsetPx.roundToInt().coerceAtLeast(0)) }
                            .draggable(
                                orientation = Orientation.Vertical,
                                state = rememberDraggableState { delta ->
                                    dragOffsetPx = (dragOffsetPx + delta).coerceAtLeast(0f)
                                },
                                onDragStopped = {
                                    if (dragOffsetPx > 160f) {
                                        finishCleanly()
                                    } else {
                                        dragOffsetPx = 0f
                                    }
                                },
                            )
                            .clickable(
                                interactionSource = remember { MutableInteractionSource() },
                                indication = null,
                                onClick = {},
                            ),
                    ) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            Box(
                                modifier = Modifier
                                    .padding(top = 10.dp, bottom = 4.dp)
                                    .width(38.dp)
                                    .height(4.dp)
                                    .clip(RoundedCornerShape(999.dp))
                                    .background(colors.divider),
                            )
                            QuickAddSheetBody(
                                initialMode = initialModeState.value,
                                initialTitle = parsedInputState.value.title,
                                initialNotes = parsedInputState.value.notes,
                                defaultPreset = defaultPreset,
                                defaultSettings = defaultSettings,
                                isShareSource = isShareSourceState.value,
                                timerDefaultAckMode = timerDefaultAck,
                                onDismiss = ::finishCleanly,
                                onSubmit = ::submitAndFinish,
                                onOpenFullEditor = { payload ->
                                    val encoded = Uri.encode(TodoJson.json.encodeToString(payload))
                                    val mainIntent = Intent(
                                        Intent.ACTION_VIEW,
                                        Uri.parse("todoassistant://editor?draft=$encoded"),
                                        this@QuickAddActivity,
                                        MainActivity::class.java,
                                    ).apply {
                                        flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                                    }
                                    startActivity(mainIntent)
                                    finishCleanly()
                                },
                            )
                        }
                    }
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        applyIntent(intent)
    }

    override fun onStop() {
        super.onStop()
        // Q-06: Always finish when leaving without saving so next launch opens a fresh sheet
        if (!didSave && !isChangingConfigurations) {
            finish()
        }
    }

    private fun applyIntent(intent: Intent?) {
        val action = intent?.action
        isShareSourceState.value = action == Intent.ACTION_SEND || action == Intent.ACTION_PROCESS_TEXT
        initialModeState.value = intent?.getStringExtra(EXTRA_INITIAL_MODE)?.lowercase() ?: MODE_TASK
        parsedInputState.value = extractInitialText(intent)
    }

    private fun extractInitialText(intent: Intent?): ParsedQuickAddText {
        if (intent == null) return QuickAddTextParser.parse(null, null)
        return when (intent.action) {
            Intent.ACTION_SEND -> QuickAddTextParser.parse(
                rawText = intent.getStringExtra(Intent.EXTRA_TEXT),
                subject = intent.getStringExtra(Intent.EXTRA_SUBJECT),
            )

            Intent.ACTION_PROCESS_TEXT -> QuickAddTextParser.parse(
                rawText = intent.getCharSequenceExtra(Intent.EXTRA_PROCESS_TEXT)?.toString(),
                subject = null,
            )

            else -> QuickAddTextParser.parse(
                rawText = intent.getStringExtra(Intent.EXTRA_TEXT),
                subject = null,
            )
        }
    }

    private fun submitAndFinish(result: QuickAddResult) {
        didSave = true
        val appCtx = applicationContext
        // Q-02: Persist quickly and show immediate Toast; SystemIntegrationCoordinator handles sync/calendar asynchronously
        appScope.launch {
            runCatching {
                when (result) {
                    is QuickAddResult.CreateTask -> {
                        todoRepository.get().createTask(result.draft)
                        widgetUpdater.get().updateAllWidgets()
                        runOnUiThread {
                            Toast.makeText(appCtx, "已添加 · ${result.feedbackLabel}", Toast.LENGTH_SHORT).show()
                        }
                    }

                    is QuickAddResult.StartAdhocTimer -> {
                        todoRepository.get().startAdhocTimer(
                            title = result.title,
                            minutes = result.minutes,
                            ackMode = result.ackMode,
                        )
                        timerNotifier.get().sync()
                        widgetUpdater.get().updateAllWidgets()
                        runOnUiThread {
                            Toast.makeText(appCtx, "已开始临时计时：${result.title} (${result.minutes}分钟)", Toast.LENGTH_SHORT).show()
                        }
                    }
                }
            }.onFailure {
                runOnUiThread {
                    Toast.makeText(appCtx, "保存失败，请打开应用重试", Toast.LENGTH_SHORT).show()
                }
            }
        }
        finishCleanly()
    }

    private fun finishCleanly() {
        finish()
        overrideActivityTransition(OVERRIDE_TRANSITION_CLOSE, 0, 0)
    }

    companion object {
        const val EXTRA_INITIAL_MODE = "extra_initial_mode"
        const val MODE_TASK = "task"
        const val MODE_TIMER = "timer"
    }
}
