package com.todoassistant.ui.quickadd

import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AddTask
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.todoassistant.calendar.CalendarSyncManager
import com.todoassistant.data.ApplicationScope
import com.todoassistant.data.TaskDraft
import com.todoassistant.data.TodoRepository
import com.todoassistant.data.ai.AiOperationExecutor
import com.todoassistant.data.preferences.DevicePreferencesRepository
import com.todoassistant.domain.AckMode
import com.todoassistant.domain.CalendarMode
import com.todoassistant.domain.DefaultReminderSettings
import com.todoassistant.domain.QuickAddTextParser
import com.todoassistant.domain.RecurrenceEngine
import com.todoassistant.domain.TriggerType
import com.todoassistant.domain.ai.AiOperationKind
import com.todoassistant.domain.ai.OfflineNaturalLanguageParser
import com.todoassistant.sync.SyncEngine
import com.todoassistant.ui.components.IosSegmentedControl
import com.todoassistant.ui.components.TodoFormatting
import com.todoassistant.ui.components.TodoMotion
import com.todoassistant.ui.theme.TodoAssistantTheme
import com.todoassistant.ui.theme.TodoTheme
import com.todoassistant.ui.theme.resolveDarkTheme
import com.todoassistant.widget.WidgetUpdater
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.time.Instant
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime
import javax.inject.Inject

private enum class QuickTimePreset(val label: String) {
    IN_10_MIN("10分钟后"),
    IN_1_HOUR("1小时后"),
    TONIGHT_20("今晚20:00"),
    TOMORROW_09("明天09:00"),
    INBOX("收件箱"),
}

private data class ParsedQuickSchedule(
    val triggerType: TriggerType,
    val dueAtMs: Long? = null,
    val rrule: String? = null,
    val intervalDays: Int? = null,
    val timerMinutes: Int? = null,
    val timeOfDayMinutes: Int? = null,
    val leadReminders: List<Int> = emptyList(),
    val lunarMonth: Int? = null,
    val lunarDay: Int? = null,
    val lunarIsLeap: Boolean = false,
    val summaryLabel: String,
)

@AndroidEntryPoint
class QuickAddActivity : ComponentActivity() {

    @Inject
    lateinit var todoRepository: TodoRepository

    @Inject
    lateinit var preferencesRepository: DevicePreferencesRepository

    @Inject
    lateinit var calendarSyncManager: CalendarSyncManager

    @Inject
    lateinit var widgetUpdater: WidgetUpdater

    @Inject
    lateinit var syncEngine: SyncEngine

    @Inject
    @ApplicationScope
    lateinit var appScope: CoroutineScope

    private val parsedInputState = mutableStateOf(QuickAddTextParser.parse(null, null))

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        parsedInputState.value = extractInitialText(intent)

        setContent {
            val themeMode by preferencesRepository.themeModeFlow.collectAsStateWithLifecycle(
                initialValue = DevicePreferencesRepository.THEME_MODE_SYSTEM,
            )
            TodoAssistantTheme(darkTheme = resolveDarkTheme(themeMode)) {
                var defaultSettings by remember { mutableStateOf(DefaultReminderSettings()) }
                var settingsLoaded by remember { mutableStateOf(false) }
                val parsed = parsedInputState.value

                LaunchedEffect(Unit) {
                    defaultSettings = preferencesRepository.getDefaultReminderSettings()
                    settingsLoaded = true
                }

                QuickAddSheetContent(
                    initialTitle = parsed.title,
                    initialNotes = parsed.notes,
                    defaultAckMode = defaultSettings.defaultAckMode,
                    defaultCalendarMode = defaultSettings.defaultCalendarMode,
                    settingsLoaded = settingsLoaded,
                    onDismiss = { finish() },
                    onSave = { title, notes, preset, ackMode, parsedSchedule ->
                        saveTaskAndFinish(
                            title = title,
                            notes = notes,
                            preset = preset,
                            ackMode = ackMode,
                            parsedSchedule = parsedSchedule,
                            defaults = defaultSettings,
                        )
                    },
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        parsedInputState.value = extractInitialText(intent)
    }

    private fun extractInitialText(intent: Intent?): com.todoassistant.domain.ParsedQuickAddText {
        if (intent == null) return QuickAddTextParser.parse(null, null)
        return when (intent.action) {
            Intent.ACTION_SEND -> {
                val text = intent.getStringExtra(Intent.EXTRA_TEXT)
                val subject = intent.getStringExtra(Intent.EXTRA_SUBJECT)
                QuickAddTextParser.parse(rawText = text, subject = subject)
            }

            Intent.ACTION_PROCESS_TEXT -> {
                val selected = intent.getCharSequenceExtra(Intent.EXTRA_PROCESS_TEXT)?.toString()
                QuickAddTextParser.parse(rawText = selected, subject = null)
            }

            else -> {
                val extraText = intent.getStringExtra(Intent.EXTRA_TEXT)
                QuickAddTextParser.parse(rawText = extraText, subject = null)
            }
        }
    }

    private fun saveTaskAndFinish(
        title: String,
        notes: String,
        preset: QuickTimePreset,
        ackMode: AckMode,
        parsedSchedule: ParsedQuickSchedule?,
        defaults: DefaultReminderSettings,
    ) {
        val trimmedTitle = title.trim()
        if (trimmedTitle.isEmpty()) return

        val nowMs = System.currentTimeMillis()
        val zoneId = ZoneId.systemDefault()
        val draft = if (parsedSchedule != null) {
            val resolvedDueAtMs = if (parsedSchedule.triggerType == TriggerType.INTERVAL && parsedSchedule.dueAtMs == null) {
                RecurrenceEngine.computeNextIntervalMs(
                    intervalDays = parsedSchedule.intervalDays ?: 1,
                    timeOfDayMinutes = parsedSchedule.timeOfDayMinutes ?: 540,
                    timezone = zoneId.id,
                    completedAtMs = nowMs,
                )
            } else {
                parsedSchedule.dueAtMs
            }
            TaskDraft(
                title = trimmedTitle,
                notes = notes.trim(),
                triggerType = parsedSchedule.triggerType,
                rrule = parsedSchedule.rrule,
                intervalDays = parsedSchedule.intervalDays,
                timerMinutes = parsedSchedule.timerMinutes,
                dueAtMs = resolvedDueAtMs,
                timeOfDayMinutes = parsedSchedule.timeOfDayMinutes,
                timezone = zoneId.id,
                leadReminders = parsedSchedule.leadReminders,
                lunarMonth = parsedSchedule.lunarMonth,
                lunarDay = parsedSchedule.lunarDay,
                lunarIsLeap = parsedSchedule.lunarIsLeap,
                ackMode = ackMode,
                nagPolicy = defaults.toNagPolicy(),
                calendarMode = if (parsedSchedule.triggerType == TriggerType.TIMER) {
                    CalendarMode.OFF
                } else {
                    defaults.defaultCalendarMode
                },
            )
        } else {
            val (triggerType, dueAtMs) = resolvePreset(preset, nowMs, zoneId)
            TaskDraft(
                title = trimmedTitle,
                notes = notes.trim(),
                triggerType = triggerType,
                dueAtMs = dueAtMs,
                timezone = zoneId.id,
                ackMode = ackMode,
                nagPolicy = defaults.toNagPolicy(),
                calendarMode = defaults.defaultCalendarMode,
            )
        }

        appScope.launch {
            runCatching {
                val created = todoRepository.createTask(draft, nowMs)
                if (draft.triggerType == TriggerType.TIMER) {
                    todoRepository.startTimer(created.id, nowMs)
                }
                widgetUpdater.updateAllWidgets()
                calendarSyncManager.syncAllToCalendar(nowMs)
                if (syncEngine.isPaired()) {
                    withTimeoutOrNull(4_000L) {
                        syncEngine.syncNow("quick_add")
                    }
                }
            }.onSuccess {
                withContext(Dispatchers.Main) {
                    Toast.makeText(
                        applicationContext,
                        "已添加待办：$trimmedTitle",
                        Toast.LENGTH_SHORT,
                    ).show()
                }
            }.onFailure { err ->
                withContext(Dispatchers.Main) {
                    Toast.makeText(
                        applicationContext,
                        "保存失败：${err.message ?: "未知错误"}",
                        Toast.LENGTH_SHORT,
                    ).show()
                }
            }
        }
        finish()
    }

    private fun resolvePreset(
        preset: QuickTimePreset,
        nowMs: Long,
        zoneId: ZoneId,
    ): Pair<TriggerType, Long?> {
        val nowZdt = Instant.ofEpochMilli(nowMs).atZone(zoneId)
        val today = nowZdt.toLocalDate()
        return when (preset) {
            QuickTimePreset.IN_10_MIN -> TriggerType.ONCE to (nowMs + 10L * 60_000L)
            QuickTimePreset.IN_1_HOUR -> TriggerType.ONCE to (nowMs + 60L * 60_000L)
            QuickTimePreset.TONIGHT_20 -> {
                val tonight = ZonedDateTime.of(today, LocalTime.of(20, 0), zoneId)
                val target = if (nowZdt.isBefore(tonight)) {
                    tonight
                } else {
                    ZonedDateTime.of(today.plusDays(1), LocalTime.of(20, 0), zoneId)
                }
                TriggerType.ONCE to target.toInstant().toEpochMilli()
            }

            QuickTimePreset.TOMORROW_09 -> {
                val target = ZonedDateTime.of(today.plusDays(1), LocalTime.of(9, 0), zoneId)
                TriggerType.ONCE to target.toInstant().toEpochMilli()
            }

            QuickTimePreset.INBOX -> TriggerType.INBOX to null
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun QuickAddSheetContent(
    initialTitle: String,
    initialNotes: String,
    defaultAckMode: AckMode,
    defaultCalendarMode: CalendarMode,
    settingsLoaded: Boolean,
    onDismiss: () -> Unit,
    onSave: (
        title: String,
        notes: String,
        preset: QuickTimePreset,
        ackMode: AckMode,
        parsedSchedule: ParsedQuickSchedule?,
    ) -> Unit,
) {
    val colors = TodoTheme.colors
    val scope = rememberCoroutineScope()
    val titleFocusRequester = remember { FocusRequester() }

    var visible by remember { mutableStateOf(false) }
    var title by remember { mutableStateOf(initialTitle) }
    var notes by remember { mutableStateOf(initialNotes) }
    var selectedPreset by remember { mutableStateOf(QuickTimePreset.IN_1_HOUR) }
    var selectedAckMode by remember { mutableStateOf(defaultAckMode) }
    var ackModeInitialized by remember { mutableStateOf(false) }
    var parsedSchedule by remember { mutableStateOf<ParsedQuickSchedule?>(null) }
    var smartParseHint by remember { mutableStateOf<String?>(null) }

    fun dismissAnimated() {
        scope.launch {
            visible = false
            delay(200L)
            onDismiss()
        }
    }

    BackHandler { dismissAnimated() }

    LaunchedEffect(Unit) {
        visible = true
        if (initialTitle.isBlank()) {
            delay(140L)
            runCatching { titleFocusRequester.requestFocus() }
        }
    }

    LaunchedEffect(initialTitle, initialNotes) {
        title = initialTitle
        notes = initialNotes
        parsedSchedule = null
        smartParseHint = null
    }

    LaunchedEffect(settingsLoaded, defaultAckMode) {
        if (settingsLoaded && !ackModeInitialized) {
            selectedAckMode = defaultAckMode
            ackModeInitialized = true
        }
    }

    fun runSmartParse() {
        val raw = title.trim()
        if (raw.isEmpty()) return
        val zoneId = ZoneId.systemDefault()
        val plan = OfflineNaturalLanguageParser.parse(
            inputText = raw,
            nowMs = System.currentTimeMillis(),
            timezone = zoneId.id,
            defaultAckMode = selectedAckMode,
            defaultCalendarMode = defaultCalendarMode,
        )
        val op = plan.operations.firstOrNull {
            it.kind == AiOperationKind.CREATE_TASK || it.kind == AiOperationKind.START_TIMER
        }
        if (op == null) {
            smartParseHint = "未识别出时间或提醒规则，可手动选择下方预设"
            return
        }

        if (op.kind == AiOperationKind.START_TIMER) {
            val mins = op.timerMinutes ?: 20
            title = op.taskTitleHint?.ifBlank { null } ?: raw
            selectedAckMode = AckMode.CONFIRM
            parsedSchedule = ParsedQuickSchedule(
                triggerType = TriggerType.TIMER,
                timerMinutes = mins,
                summaryLabel = "倒计时 $mins 分钟 · 需确认",
            )
            smartParseHint = null
            return
        }

        val cleanTitle = op.title?.trim()?.ifBlank { null } ?: raw
        val trigger = op.triggerType ?: TriggerType.INBOX
        val dueMs = op.dueAtIso?.let { AiOperationExecutor.parseIsoToEpochMs(it, zoneId) }
        val ack = op.ackMode ?: selectedAckMode

        title = cleanTitle
        selectedAckMode = ack

        if (trigger == TriggerType.INBOX) {
            selectedPreset = QuickTimePreset.INBOX
            parsedSchedule = null
            smartParseHint = "已解析为收件箱待办（无固定时间）"
        } else {
            val scheduleLabel = when (trigger) {
                TriggerType.ONCE -> dueMs?.let { TodoFormatting.formatEpochDateTime(it, zoneId) } ?: "一次性"
                TriggerType.RRULE -> TodoFormatting.formatRruleSummary(op.rrule, dueMs, zoneId)
                TriggerType.INTERVAL -> "完成后每隔 ${op.intervalDays ?: 1} 天 · ${TodoFormatting.formatTimeOfDay(op.timeOfDayMinutes)}"
                TriggerType.WORKDAY -> "法定工作日 · ${TodoFormatting.formatTimeOfDay(op.timeOfDayMinutes)}"
                TriggerType.LUNAR -> {
                    val m = TodoFormatting.LUNAR_MONTH_NAMES.getOrElse((op.lunarMonth ?: 1) - 1) { "正月" }
                    val d = TodoFormatting.LUNAR_DAY_NAMES.getOrElse((op.lunarDay ?: 1) - 1) { "初一" }
                    val leap = if (op.lunarIsLeap) "闰" else ""
                    "农历 $leap$m$d · ${TodoFormatting.formatTimeOfDay(op.timeOfDayMinutes)}"
                }
                TriggerType.DEADLINE -> "截止 ${dueMs?.let { TodoFormatting.formatEpochDateTime(it, zoneId) }.orEmpty()}".trim()
                TriggerType.TIMER -> "倒计时 ${op.timerMinutes ?: 1} 分钟"
                TriggerType.INBOX -> "收件箱"
            }
            parsedSchedule = ParsedQuickSchedule(
                triggerType = trigger,
                dueAtMs = dueMs,
                rrule = op.rrule,
                intervalDays = op.intervalDays,
                timerMinutes = op.timerMinutes,
                timeOfDayMinutes = op.timeOfDayMinutes,
                leadReminders = op.leadReminders,
                lunarMonth = op.lunarMonth,
                lunarDay = op.lunarDay,
                lunarIsLeap = op.lunarIsLeap,
                summaryLabel = "$scheduleLabel · ${ack.labelZh}",
            )
            smartParseHint = null
        }
    }

    val scrimAlpha by animateFloatAsState(
        targetValue = if (visible) 0.44f else 0f,
        animationSpec = TodoMotion.smoothTween(220),
        label = "quick_add_scrim",
    )

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.scrim.copy(alpha = scrimAlpha))
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = ::dismissAnimated,
            ),
        contentAlignment = Alignment.BottomCenter,
    ) {
        AnimatedVisibility(
            visible = visible,
            enter = slideInVertically(TodoMotion.NavSlideTween) { it } + fadeIn(TodoMotion.smoothTween(180)),
            exit = slideOutVertically(TodoMotion.smoothTween(200)) { it } + fadeOut(TodoMotion.smoothTween(160)),
        ) {
            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .statusBarsPadding()
                    .padding(top = 12.dp)
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClick = {},
                    ),
                shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp),
                color = colors.elevatedSurface,
                tonalElevation = 0.dp,
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .navigationBarsPadding()
                        .imePadding()
                        .verticalScroll(rememberScrollState())
                        .padding(horizontal = 20.dp)
                        .padding(top = 10.dp, bottom = 20.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    // iOS Drag Handle Pill
                    Box(
                        modifier = Modifier
                            .align(Alignment.CenterHorizontally)
                            .width(36.dp)
                            .height(4.dp)
                            .clip(RoundedCornerShape(2.dp))
                            .background(colors.textDisabled),
                    )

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
                                imageVector = Icons.Rounded.AddTask,
                                contentDescription = null,
                                tint = colors.accent,
                            )
                            Text(
                                text = "快速添加",
                                style = MaterialTheme.typography.titleLarge,
                                fontWeight = FontWeight.Bold,
                                color = colors.textPrimary,
                            )
                        }
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Button(
                                onClick = { onSave(title, notes, selectedPreset, selectedAckMode, parsedSchedule) },
                                enabled = title.isNotBlank(),
                                shape = RoundedCornerShape(999.dp),
                                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 6.dp),
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = colors.accent,
                                    contentColor = Color.White,
                                ),
                            ) {
                                Text("保存", style = MaterialTheme.typography.labelLarge)
                            }
                            IconButton(onClick = ::dismissAnimated) {
                                Icon(
                                    imageVector = Icons.Rounded.Close,
                                    contentDescription = "关闭",
                                    tint = colors.textSecondary,
                                )
                            }
                        }
                    }

                    OutlinedTextField(
                        value = title,
                        onValueChange = { title = it },
                        label = { Text("待办标题或自然语言") },
                        placeholder = { Text("如：明天下午3点开会，要确认") },
                        singleLine = true,
                        shape = RoundedCornerShape(12.dp),
                        colors = OutlinedTextFieldDefaults.colors(
                            unfocusedContainerColor = colors.inputFill,
                            focusedContainerColor = colors.inputFill,
                            unfocusedBorderColor = Color.Transparent,
                            focusedBorderColor = colors.accent,
                        ),
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                        keyboardActions = KeyboardActions(
                            onDone = {
                                if (title.isNotBlank()) {
                                    onSave(title, notes, selectedPreset, selectedAckMode, parsedSchedule)
                                }
                            },
                        ),
                        modifier = Modifier
                            .fillMaxWidth()
                            .focusRequester(titleFocusRequester),
                    )

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Surface(
                            onClick = ::runSmartParse,
                            enabled = title.isNotBlank(),
                            shape = RoundedCornerShape(999.dp),
                            color = if (title.isNotBlank()) colors.aiAccentContainer else colors.inputFill,
                            contentColor = if (title.isNotBlank()) colors.onAiAccentContainer else colors.textDisabled,
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(5.dp),
                            ) {
                                Icon(Icons.Rounded.AutoAwesome, contentDescription = null, modifier = Modifier.size(15.dp))
                                Text("智能解析时间与周期", style = MaterialTheme.typography.labelMedium)
                            }
                        }
                    }

                    AnimatedVisibility(
                        visible = parsedSchedule != null,
                        enter = expandVertically(TodoMotion.smoothTween(220)) + fadeIn(),
                        exit = shrinkVertically(TodoMotion.smoothTween(180)) + fadeOut(),
                    ) {
                        parsedSchedule?.let { schedule ->
                            Surface(
                                color = colors.aiAccentContainer,
                                contentColor = colors.onAiAccentContainer,
                                shape = RoundedCornerShape(12.dp),
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 12.dp, vertical = 8.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                ) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                                        modifier = Modifier.weight(1f),
                                    ) {
                                        Icon(Icons.Rounded.AutoAwesome, contentDescription = null, modifier = Modifier.size(16.dp))
                                        Text(
                                            text = "已解析：${schedule.summaryLabel}",
                                            style = MaterialTheme.typography.bodySmall,
                                            fontWeight = FontWeight.Medium,
                                        )
                                    }
                                    IconButton(
                                        onClick = { parsedSchedule = null },
                                        modifier = Modifier.size(28.dp),
                                    ) {
                                        Icon(
                                            imageVector = Icons.Rounded.Close,
                                            contentDescription = "清除智能解析时间",
                                            modifier = Modifier.size(16.dp),
                                        )
                                    }
                                }
                            }
                        }
                    }

                    smartParseHint?.let { hint ->
                        Text(
                            text = hint,
                            style = MaterialTheme.typography.bodySmall,
                            color = colors.textSecondary,
                        )
                    }

                    OutlinedTextField(
                        value = notes,
                        onValueChange = { notes = it },
                        label = { Text("备注（可选）") },
                        minLines = 2,
                        maxLines = 4,
                        shape = RoundedCornerShape(12.dp),
                        colors = OutlinedTextFieldDefaults.colors(
                            unfocusedContainerColor = colors.inputFill,
                            focusedContainerColor = colors.inputFill,
                            unfocusedBorderColor = Color.Transparent,
                            focusedBorderColor = colors.accent,
                        ),
                        modifier = Modifier.fillMaxWidth(),
                    )

                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            text = "提醒时间",
                            style = MaterialTheme.typography.labelLarge,
                            color = colors.textSecondary,
                        )
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            QuickTimePreset.entries.forEach { preset ->
                                val selected = parsedSchedule == null && selectedPreset == preset
                                Surface(
                                    onClick = {
                                        parsedSchedule = null
                                        smartParseHint = null
                                        selectedPreset = preset
                                    },
                                    shape = RoundedCornerShape(10.dp),
                                    color = if (selected) colors.accent else colors.inputFill,
                                    contentColor = if (selected) Color.White else colors.textPrimary,
                                ) {
                                    Text(
                                        text = preset.label,
                                        style = MaterialTheme.typography.labelMedium,
                                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                                    )
                                }
                            }
                        }
                    }

                    AnimatedVisibility(
                        visible = parsedSchedule != null || selectedPreset != QuickTimePreset.INBOX,
                        enter = expandVertically(TodoMotion.smoothTween(220)) + fadeIn(),
                        exit = shrinkVertically(TodoMotion.smoothTween(180)) + fadeOut(),
                    ) {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(
                                text = "提醒强度",
                                style = MaterialTheme.typography.labelLarge,
                                color = colors.textSecondary,
                            )
                            IosSegmentedControl(
                                options = AckMode.entries,
                                selectedOption = selectedAckMode,
                                onSelect = { selectedAckMode = it },
                                labelProvider = { it.labelZh },
                            )
                        }
                    }

                    Button(
                        onClick = { onSave(title, notes, selectedPreset, selectedAckMode, parsedSchedule) },
                        enabled = title.isNotBlank(),
                        shape = RoundedCornerShape(14.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = colors.accent,
                            contentColor = Color.White,
                        ),
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(50.dp),
                    ) {
                        Text("保存待办", style = MaterialTheme.typography.titleMedium)
                    }
                }
            }
        }
    }
}
