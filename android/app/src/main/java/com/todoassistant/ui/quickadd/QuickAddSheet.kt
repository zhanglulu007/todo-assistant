package com.todoassistant.ui.quickadd

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Timer
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.todoassistant.data.TaskDraft
import com.todoassistant.data.preferences.DevicePreferencesRepository
import com.todoassistant.domain.AckMode
import com.todoassistant.domain.CalendarMode
import com.todoassistant.domain.DefaultReminderSettings
import com.todoassistant.domain.RecurrenceEngine
import com.todoassistant.domain.ReminderStateMachine
import com.todoassistant.domain.TriggerType
import com.todoassistant.domain.ai.AiOperationKind
import com.todoassistant.domain.ai.OfflineNaturalLanguageParser
import com.todoassistant.ui.common.rememberTodoHaptics
import com.todoassistant.ui.components.IosNumericStepper
import com.todoassistant.ui.components.IosSegmentedControl
import com.todoassistant.ui.components.RescheduleDateSheet
import com.todoassistant.ui.components.TodoFormatting
import com.todoassistant.ui.components.TodoMotion
import com.todoassistant.ui.theme.TodoTheme
import kotlinx.coroutines.delay
import kotlinx.serialization.Serializable
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.temporal.TemporalAdjusters

enum class QuickAddPresetKind(val prefWire: String) {
    ONE_HOUR(DevicePreferencesRepository.QUICK_ADD_PRESET_IN_1_HOUR),
    TONIGHT(DevicePreferencesRepository.QUICK_ADD_PRESET_TONIGHT),
    TOMORROW_MORNING(DevicePreferencesRepository.QUICK_ADD_PRESET_TOMORROW_9),
    WEEKEND("weekend"),
    INBOX(DevicePreferencesRepository.QUICK_ADD_PRESET_INBOX),
    CUSTOM("custom"),
    ;

    companion object {
        fun fromPrefWire(wire: String?): QuickAddPresetKind =
            entries.firstOrNull { it.prefWire.equals(wire, ignoreCase = true) } ?: ONE_HOUR
    }
}

data class QuickAddNlPreview(
    val cleanedTitle: String,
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
    val ackMode: AckMode? = null,
    val ackModeExplicit: Boolean = false,
    val summaryLabel: String,
)

/**
 * Pure state-resolution helpers for QuickAddSheet (unit-tested in `QuickAddSheetStateTest` for T-A3 / Q2-01..Q2-09).
 */
internal object QuickAddStateLogic {
    fun isTruncatedTitle(raw: String): Boolean {
        val trimmed = raw.trim()
        return trimmed.endsWith("…") || trimmed.endsWith("...")
    }

    fun resolveAckModeOnDefaultsEmission(
        currentAckMode: AckMode,
        newDefaultAckMode: AckMode,
        ackModeManuallyChosen: Boolean,
        nlPreview: QuickAddNlPreview?,
    ): AckMode = if (!ackModeManuallyChosen && nlPreview?.ackModeExplicit != true) {
        newDefaultAckMode
    } else {
        currentAckMode
    }

    fun resolveAckModeOnNlPreview(
        currentAckMode: AckMode,
        ackModeManuallyChosen: Boolean,
        nlPreview: QuickAddNlPreview?,
        defaultAckMode: AckMode = currentAckMode,
    ): AckMode = when {
        ackModeManuallyChosen -> currentAckMode
        nlPreview?.ackModeExplicit == true && nlPreview.ackMode != null -> nlPreview.ackMode
        else -> defaultAckMode
    }

    fun resolveSubmitAckMode(
        selectedAckMode: AckMode,
        isTimerMode: Boolean,
        ackModeManuallyChosen: Boolean,
        timerDefaultAckMode: AckMode,
        onDemandExplicitAckMode: AckMode? = null,
    ): AckMode = if (isTimerMode) {
        if (ackModeManuallyChosen) selectedAckMode else timerDefaultAckMode
    } else if (!ackModeManuallyChosen && onDemandExplicitAckMode != null) {
        // Fast-submit (< 300ms debounce) with explicit keyword (e.g. "强提醒") in text
        onDemandExplicitAckMode
    } else {
        // Q2-01: The visible selectedAckMode on screen is the single source of truth on save!
        selectedAckMode
    }
}

/**
 * Serializable handoff payload when user taps "更多选项 ›" to open full `TaskEditorScreen`.
 */
@Serializable
data class QuickAddDraftPayload(
    val title: String = "",
    val notes: String = "",
    val triggerTypeWire: String = TriggerType.ONCE.wireName,
    val dueAtMs: Long? = null,
    val rrule: String? = null,
    val intervalDays: Int? = null,
    val timerMinutes: Int? = null,
    val timeOfDayMinutes: Int? = null,
    val ackModeWire: String = AckMode.NOTIFY.wireName,
)

sealed interface QuickAddResult {
    data class CreateTask(val draft: TaskDraft, val feedbackLabel: String) : QuickAddResult
    data class StartAdhocTimer(val title: String, val minutes: Int, val ackMode: AckMode) : QuickAddResult
}

private val TIMER_QUICK_CHIPS = listOf(5, 10, 15, 25, 45)

/**
 * T-E2 / `02-交互与易用性改造.md` §6.1:
 * Shared QuickAddSheet UI used by both in-app FAB ModalBottomSheet and translucent `QuickAddActivity`.
 * - Q-01: 300ms debounced `OfflineNaturalLanguageParser` preview; Enter/Save applies latest parsed result
 *   unless user explicitly tapped a preset chip (preview then shows strikethrough).
 * - Q-03: Timer mode creates a temporary ad-hoc timer (does NOT pollute template list).
 * - Q-04: Source-aware default preset (SEND/PROCESS_TEXT -> Inbox; FAB/widget/tile -> DataStore default).
 * - Q-05: Dynamic "今晚 20:00 / 明早 9:00" label from `ReminderStateMachine.tonightSnoozeLabel`.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun QuickAddSheetBody(
    initialMode: String = QuickAddActivity.MODE_TASK,
    initialTitle: String = "",
    initialNotes: String = "",
    initialDate: LocalDate? = null,
    defaultPreset: QuickAddPresetKind = QuickAddPresetKind.ONE_HOUR,
    defaultSettings: DefaultReminderSettings = DefaultReminderSettings(),
    isShareSource: Boolean = false,
    timerDefaultAckMode: AckMode = AckMode.CONFIRM,
    onDismiss: () -> Unit,
    onSubmit: (QuickAddResult) -> Unit,
    onOpenFullEditor: ((QuickAddDraftPayload) -> Unit)? = null,
) {
    val colors = TodoTheme.colors
    val haptics = rememberTodoHaptics()
    val focusRequester = remember { FocusRequester() }
    val zone = remember { ZoneId.systemDefault() }
    val nowMs = remember { System.currentTimeMillis() }

    var isTimerMode by remember(initialMode) {
        mutableStateOf(initialMode.equals(QuickAddActivity.MODE_TIMER, ignoreCase = true))
    }
    var titleField by remember(initialTitle) {
        mutableStateOf(TextFieldValue(text = initialTitle, selection = TextRange(initialTitle.length)))
    }
    var notes by remember(initialNotes) { mutableStateOf(initialNotes) }
    var showNotesField by remember(initialNotes) { mutableStateOf(initialNotes.isNotBlank()) }

    // Timer mode state (Q2-04: +/- 1 min tap, +/- 5 min long-press, bounds feedback)
    var timerMinutes by remember { mutableIntStateOf(15) }
    var timerMinutesText by remember { mutableStateOf("15") }
    var timerBoundsWarning by remember { mutableStateOf<String?>(null) }

    // Task mode schedule state (Q2-07: NEVER key remember() on defaultPreset/defaultSettings!)
    var selectedPreset by remember(initialDate) {
        mutableStateOf(
            if (initialDate != null && initialDate != LocalDate.now(zone)) {
                QuickAddPresetKind.CUSTOM
            } else {
                defaultPreset
            },
        )
    }
    var customEpochMs by remember(initialDate) {
        mutableStateOf(
            initialDate?.takeIf { it != LocalDate.now(zone) }?.let { d ->
                ZonedDateTime.of(d, LocalTime.of(9, 0), zone).toInstant().toEpochMilli()
            },
        )
    }
    var customLabel by remember(initialDate) {
        mutableStateOf(
            initialDate?.takeIf { it != LocalDate.now(zone) }?.let { d ->
                "${TodoFormatting.formatSolarHeader(d)} 09:00"
            },
        )
    }
    var userManuallyPickedPreset by remember { mutableStateOf(false) }
    var shareNlApplied by remember { mutableStateOf(false) }
    var nlPreviewDismissed by remember { mutableStateOf(false) }
    var nlPreview by remember { mutableStateOf<QuickAddNlPreview?>(null) }
    var selectedAckMode by remember {
        mutableStateOf(
            if (isTimerMode) timerDefaultAckMode else defaultSettings.defaultAckMode,
        )
    }
    var ackModeManuallyChosen by remember { mutableStateOf(false) }
    var showCustomDateSheet by remember { mutableStateOf(false) }

    val tonightLabel = remember(nowMs) { ReminderStateMachine.tonightSnoozeLabel(nowMs, zone.id) }

    // Q2-07: Sync async DataStore emissions ONLY while user hasn't manually overridden!
    LaunchedEffect(defaultPreset, initialDate) {
        if (!userManuallyPickedPreset && (initialDate == null || initialDate == LocalDate.now(zone))) {
            selectedPreset = defaultPreset
        }
    }
    LaunchedEffect(defaultSettings.defaultAckMode, timerDefaultAckMode, isTimerMode) {
        val targetDefault = if (isTimerMode) timerDefaultAckMode else defaultSettings.defaultAckMode
        selectedAckMode = QuickAddStateLogic.resolveAckModeOnDefaultsEmission(
            currentAckMode = selectedAckMode,
            newDefaultAckMode = targetDefault,
            ackModeManuallyChosen = ackModeManuallyChosen,
            nlPreview = if (isTimerMode) null else nlPreview,
        )
    }

    LaunchedEffect(Unit) {
        delay(80L)
        runCatching { focusRequester.requestFocus() }
    }

    // Q-01 / Q2-01 / Q2-08: 300ms debounced OfflineNaturalLanguageParser live preview
    LaunchedEffect(titleField.text, isTimerMode, isShareSource) {
        val raw = titleField.text.trim()
        // Invalidate previous preview immediately on text edit so fast-submit never saves stale time!
        nlPreview = null
        if (isTimerMode || raw.length < 2 || QuickAddStateLogic.isTruncatedTitle(raw)) {
            if (!isShareSource && !isTimerMode) {
                selectedAckMode = QuickAddStateLogic.resolveAckModeOnNlPreview(
                    currentAckMode = selectedAckMode,
                    ackModeManuallyChosen = ackModeManuallyChosen,
                    nlPreview = null,
                    defaultAckMode = defaultSettings.defaultAckMode,
                )
            }
            return@LaunchedEffect
        }
        delay(300L)
        val parsed = runOfflineQuickParse(raw, System.currentTimeMillis(), zone, defaultSettings)
        nlPreview = parsed
        nlPreviewDismissed = false
        if (!isShareSource) {
            selectedAckMode = QuickAddStateLogic.resolveAckModeOnNlPreview(
                currentAckMode = selectedAckMode,
                ackModeManuallyChosen = ackModeManuallyChosen,
                nlPreview = parsed,
                defaultAckMode = defaultSettings.defaultAckMode,
            )
        }
    }

    fun resolveSubmitResult(): QuickAddResult? {
        val rawTitle = titleField.text.trim()
        if (isTimerMode) {
            val safeMins = (timerMinutesText.toIntOrNull() ?: timerMinutes).coerceIn(1, 1440)
            val label = rawTitle.ifBlank { "${safeMins} 分钟倒计时" }
            val resolvedTimerAck = QuickAddStateLogic.resolveSubmitAckMode(
                selectedAckMode = selectedAckMode,
                isTimerMode = true,
                ackModeManuallyChosen = ackModeManuallyChosen,
                timerDefaultAckMode = timerDefaultAckMode,
            )
            return QuickAddResult.StartAdhocTimer(
                title = label,
                minutes = safeMins,
                ackMode = resolvedTimerAck,
            )
        }

        if (rawTitle.isEmpty()) return null
        val submitNowMs = System.currentTimeMillis()

        // Q2-08: Share source keeps Inbox preset unless user explicitly clicked the suggestion chip
        val allowNlApply = !userManuallyPickedPreset &&
            !nlPreviewDismissed &&
            !QuickAddStateLogic.isTruncatedTitle(rawTitle) &&
            (!isShareSource || shareNlApplied)

        val effectiveNl = if (allowNlApply) {
            nlPreview ?: runOfflineQuickParse(rawTitle, submitNowMs, zone, defaultSettings)
        } else {
            null
        }

        if (effectiveNl != null) {
            // Q2-01: Visible selectedAckMode is source of truth; also honor explicit keyword on <300ms fast-submit.
            val onDemandExplicit = if (nlPreview == null && !isShareSource && effectiveNl.ackModeExplicit) {
                effectiveNl.ackMode
            } else {
                null
            }
            val finalAck = QuickAddStateLogic.resolveSubmitAckMode(
                selectedAckMode = selectedAckMode,
                isTimerMode = false,
                ackModeManuallyChosen = ackModeManuallyChosen,
                timerDefaultAckMode = timerDefaultAckMode,
                onDemandExplicitAckMode = onDemandExplicit,
            )
            if (effectiveNl.triggerType == TriggerType.TIMER && effectiveNl.timerMinutes != null) {
                return QuickAddResult.StartAdhocTimer(
                    title = effectiveNl.cleanedTitle.ifBlank { "${effectiveNl.timerMinutes} 分钟倒计时" },
                    minutes = effectiveNl.timerMinutes,
                    ackMode = if (ackModeManuallyChosen || effectiveNl.ackModeExplicit) finalAck else timerDefaultAckMode,
                )
            }
            val resolvedDue = if (effectiveNl.triggerType == TriggerType.INTERVAL && effectiveNl.dueAtMs == null) {
                RecurrenceEngine.computeNextIntervalMs(
                    intervalDays = effectiveNl.intervalDays ?: 1,
                    timeOfDayMinutes = effectiveNl.timeOfDayMinutes ?: 540,
                    timezone = zone.id,
                    completedAtMs = submitNowMs,
                )
            } else {
                effectiveNl.dueAtMs
            }
            val draft = TaskDraft(
                title = effectiveNl.cleanedTitle.ifBlank { rawTitle },
                notes = notes.trim(),
                triggerType = effectiveNl.triggerType,
                rrule = effectiveNl.rrule,
                intervalDays = effectiveNl.intervalDays,
                dueAtMs = resolvedDue,
                timeOfDayMinutes = effectiveNl.timeOfDayMinutes,
                timezone = zone.id,
                leadReminders = effectiveNl.leadReminders,
                lunarMonth = effectiveNl.lunarMonth,
                lunarDay = effectiveNl.lunarDay,
                lunarIsLeap = effectiveNl.lunarIsLeap,
                ackMode = finalAck,
                nagPolicy = defaultSettings.toNagPolicy(),
                calendarMode = if (effectiveNl.triggerType == TriggerType.INBOX) CalendarMode.OFF else defaultSettings.defaultCalendarMode,
            )
            return QuickAddResult.CreateTask(draft, effectiveNl.summaryLabel)
        }

        // Fallback to selected preset
        val (triggerType, dueAtMs, feedbackLabel) = resolvePresetSchedule(
            preset = selectedPreset,
            customEpochMs = customEpochMs,
            customLabel = customLabel,
            nowMs = submitNowMs,
            zone = zone,
        )
        val draft = TaskDraft(
            title = rawTitle,
            notes = notes.trim(),
            triggerType = triggerType,
            dueAtMs = dueAtMs,
            timezone = zone.id,
            ackMode = if (triggerType == TriggerType.INBOX) AckMode.NOTIFY else selectedAckMode,
            nagPolicy = defaultSettings.toNagPolicy(),
            calendarMode = if (triggerType == TriggerType.INBOX) CalendarMode.OFF else defaultSettings.defaultCalendarMode,
        )
        return QuickAddResult.CreateTask(draft, feedbackLabel)
    }

    fun buildEditorHandoffPayload(): QuickAddDraftPayload {
        val res = resolveSubmitResult()
        return when (res) {
            is QuickAddResult.CreateTask -> QuickAddDraftPayload(
                title = res.draft.title,
                notes = res.draft.notes,
                triggerTypeWire = res.draft.triggerType.wireName,
                dueAtMs = res.draft.dueAtMs,
                rrule = res.draft.rrule,
                intervalDays = res.draft.intervalDays,
                timeOfDayMinutes = res.draft.timeOfDayMinutes,
                ackModeWire = res.draft.ackMode.wireName,
            )

            is QuickAddResult.StartAdhocTimer -> QuickAddDraftPayload(
                title = res.title,
                notes = notes.trim(),
                triggerTypeWire = TriggerType.TIMER.wireName,
                timerMinutes = res.minutes,
                ackModeWire = res.ackMode.wireName,
            )

            null -> QuickAddDraftPayload(
                title = titleField.text.trim(),
                notes = notes.trim(),
                ackModeWire = selectedAckMode.wireName,
            )
        }
    }

    fun handleSave() {
        val result = resolveSubmitResult() ?: return
        haptics.confirm()
        onSubmit(result)
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .imePadding()
            .navigationBarsPadding()
            .padding(horizontal = 20.dp)
            .padding(top = 6.dp, bottom = 22.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f, fill = false)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
        // Header Row (Q2-03: Standard 2-segment control "待办 | 临时计时")
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            IosSegmentedControl(
                options = listOf(false, true),
                selectedOption = isTimerMode,
                onSelect = { timerSelected ->
                    isTimerMode = timerSelected
                },
                labelProvider = { if (it) "临时计时" else "待办" },
                modifier = Modifier.weight(1f),
            )
            IconButton(onClick = onDismiss) {
                Icon(Icons.Rounded.Close, contentDescription = "关闭", tint = colors.textSecondary)
            }
        }

        // Title / Natural Language Input
        OutlinedTextField(
            value = titleField,
            onValueChange = { next ->
                titleField = next
            },
            placeholder = {
                Text(
                    text = if (isTimerMode) "计时名称（可选，如：泡茶、敷面膜）" else "例如：明天下午3点开会，要确认",
                    color = colors.textTertiary,
                )
            },
            singleLine = true,
            shape = RoundedCornerShape(14.dp),
            colors = OutlinedTextFieldDefaults.colors(
                unfocusedContainerColor = colors.inputFill,
                focusedContainerColor = colors.inputFill,
                unfocusedBorderColor = Color.Transparent,
                focusedBorderColor = colors.accent,
            ),
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
            keyboardActions = KeyboardActions(onDone = { handleSave() }),
            modifier = Modifier
                .fillMaxWidth()
                .focusRequester(focusRequester),
        )

        if (isTimerMode) {
            // Timer Mode Controls (Q2-04: +/-1 tap, +/-5 long press, bounds feedback)
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("时长（长按 ±5 分）", style = MaterialTheme.typography.bodySmall, color = colors.textSecondary)
                    IosNumericStepper(
                        textValue = timerMinutesText,
                        onTextChange = { raw ->
                            timerMinutesText = raw
                            val parsed = raw.toIntOrNull()
                            when {
                                raw.isBlank() -> timerBoundsWarning = null
                                parsed == null -> timerBoundsWarning = "请输入 1–1440 分钟"
                                parsed < 1 -> {
                                    timerMinutes = 1
                                    timerBoundsWarning = "最小时长为 1 分钟"
                                }
                                parsed > 1440 -> {
                                    timerMinutes = 1440
                                    timerBoundsWarning = "最大支持 1440 分钟（24 小时）"
                                }
                                else -> {
                                    timerMinutes = parsed
                                    timerBoundsWarning = null
                                }
                            }
                        },
                        onDecrement = {
                            timerMinutes = (timerMinutes - 1).coerceAtLeast(1)
                            timerMinutesText = timerMinutes.toString()
                            timerBoundsWarning = null
                        },
                        onIncrement = {
                            timerMinutes = (timerMinutes + 1).coerceAtMost(1440)
                            timerMinutesText = timerMinutes.toString()
                            timerBoundsWarning = null
                        },
                        onLongDecrement = {
                            timerMinutes = (timerMinutes - 5).coerceAtLeast(1)
                            timerMinutesText = timerMinutes.toString()
                            timerBoundsWarning = null
                        },
                        onLongIncrement = {
                            timerMinutes = (timerMinutes + 5).coerceAtMost(1440)
                            timerMinutesText = timerMinutes.toString()
                            timerBoundsWarning = null
                        },
                        unitLabel = "分钟",
                    )
                }
                if (timerBoundsWarning != null) {
                    Text(
                        text = timerBoundsWarning!!,
                        style = MaterialTheme.typography.labelSmall,
                        color = colors.danger,
                    )
                }
            }
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                TIMER_QUICK_CHIPS.forEach { mins ->
                    val sel = timerMinutes == mins
                    Surface(
                        onClick = {
                            haptics.segmentTick()
                            timerMinutes = mins
                            timerMinutesText = mins.toString()
                            timerBoundsWarning = null
                        },
                        shape = RoundedCornerShape(10.dp),
                        color = if (sel) colors.warning else colors.inputFill,
                    ) {
                        Text(
                            text = "${mins}分",
                            style = MaterialTheme.typography.labelLarge,
                            color = if (sel) colors.onWarning else colors.textPrimary,
                            modifier = Modifier.padding(horizontal = 11.dp, vertical = 6.dp),
                        )
                    }
                }
            }
        } else {
            // Live Offline Natural Language Preview Bar (Q-01 / Q2-08 share suggestion chip)
            val preview = nlPreview
            AnimatedVisibility(
                visible = preview != null && !nlPreviewDismissed,
                enter = expandVertically(TodoMotion.smoothTween(180)) + fadeIn(),
                exit = shrinkVertically(TodoMotion.smoothTween(140)) + fadeOut(),
            ) {
                if (preview != null) {
                    val isShareSuggestionPending = isShareSource && !shareNlApplied
                    val overridden = userManuallyPickedPreset
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = if (overridden || isShareSuggestionPending) colors.inputFill else colors.aiAccentContainer,
                        border = BorderStroke(
                            0.5.dp,
                            if (overridden) colors.hairline else colors.aiAccent.copy(alpha = 0.25f),
                        ),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    if (isShareSuggestionPending) {
                                        haptics.segmentTick()
                                        shareNlApplied = true
                                        userManuallyPickedPreset = false
                                        if (preview.ackModeExplicit && preview.ackMode != null && !ackModeManuallyChosen) {
                                            selectedAckMode = preview.ackMode
                                        }
                                    } else if (overridden) {
                                        haptics.segmentTick()
                                        userManuallyPickedPreset = false
                                    }
                                }
                                .padding(start = 12.dp, end = 4.dp, top = 6.dp, bottom = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.AutoAwesome,
                                contentDescription = null,
                                tint = if (overridden) colors.textTertiary else colors.aiAccent,
                                modifier = Modifier.size(16.dp),
                            )
                            Text(
                                text = if (isShareSuggestionPending) {
                                    "📅 识别到：${preview.summaryLabel} · 点击应用"
                                } else {
                                    "${preview.summaryLabel} · 「${preview.cleanedTitle}」"
                                },
                                style = MaterialTheme.typography.labelMedium,
                                color = if (overridden) colors.textTertiary else colors.onAiAccentContainer,
                                textDecoration = if (overridden) TextDecoration.LineThrough else TextDecoration.None,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )
                            IconButton(
                                onClick = { nlPreviewDismissed = true },
                                modifier = Modifier.size(28.dp),
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.Close,
                                    contentDescription = "忽略识别",
                                    tint = colors.textTertiary,
                                    modifier = Modifier.size(14.dp),
                                )
                            }
                        }
                    }
                }
            }

            // Preset Time Chips (Q-05 dynamic tonight/tomorrow label, Q2-03 tighter spacing)
            val nlActive = preview != null && !nlPreviewDismissed && !userManuallyPickedPreset && (!isShareSource || shareNlApplied)
            val tonightRolledToTomorrow = tonightLabel.startsWith("明早")
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                QuickPresetChip("1 小时后", !nlActive && selectedPreset == QuickAddPresetKind.ONE_HOUR) {
                    haptics.segmentTick()
                    userManuallyPickedPreset = true
                    selectedPreset = QuickAddPresetKind.ONE_HOUR
                }
                QuickPresetChip(
                    label = tonightLabel,
                    selected = !nlActive && (
                        selectedPreset == QuickAddPresetKind.TONIGHT ||
                            (tonightRolledToTomorrow && selectedPreset == QuickAddPresetKind.TOMORROW_MORNING)
                        ),
                ) {
                    haptics.segmentTick()
                    userManuallyPickedPreset = true
                    selectedPreset = if (tonightRolledToTomorrow) {
                        QuickAddPresetKind.TOMORROW_MORNING
                    } else {
                        QuickAddPresetKind.TONIGHT
                    }
                }
                if (!tonightRolledToTomorrow) {
                    QuickPresetChip("明天 09:00", !nlActive && selectedPreset == QuickAddPresetKind.TOMORROW_MORNING) {
                        haptics.segmentTick()
                        userManuallyPickedPreset = true
                        selectedPreset = QuickAddPresetKind.TOMORROW_MORNING
                    }
                }
                QuickPresetChip("周末", !nlActive && selectedPreset == QuickAddPresetKind.WEEKEND) {
                    haptics.segmentTick()
                    userManuallyPickedPreset = true
                    selectedPreset = QuickAddPresetKind.WEEKEND
                }
                QuickPresetChip("收件箱", !nlActive && selectedPreset == QuickAddPresetKind.INBOX) {
                    haptics.segmentTick()
                    userManuallyPickedPreset = true
                    selectedPreset = QuickAddPresetKind.INBOX
                }
                QuickPresetChip(
                    label = if (selectedPreset == QuickAddPresetKind.CUSTOM && customLabel != null) customLabel!! else "自定义…",
                    selected = !nlActive && selectedPreset == QuickAddPresetKind.CUSTOM,
                ) {
                    haptics.segmentTick()
                    showCustomDateSheet = true
                }
            }
        }

        // Alert Mode Selector (hidden only when purely Inbox)
        val effectiveIsInbox = !isTimerMode &&
            (nlPreview == null || nlPreviewDismissed || userManuallyPickedPreset || (isShareSource && !shareNlApplied)) &&
            selectedPreset == QuickAddPresetKind.INBOX
        AnimatedVisibility(
            visible = !effectiveIsInbox,
            enter = expandVertically(TodoMotion.smoothTween(180)) + fadeIn(),
            exit = shrinkVertically(TodoMotion.smoothTween(140)) + fadeOut(),
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("提醒方式", style = MaterialTheme.typography.labelMedium, color = colors.textSecondary)
                IosSegmentedControl(
                    options = AckMode.entries,
                    selectedOption = selectedAckMode,
                    onSelect = {
                        ackModeManuallyChosen = true
                        selectedAckMode = it
                    },
                    labelProvider = { it.labelZh },
                )
            }
        }

        // Optional Notes Field
        AnimatedVisibility(visible = showNotesField && !isTimerMode) {
            OutlinedTextField(
                value = notes,
                onValueChange = { notes = it },
                placeholder = { Text("备注（可选）", color = colors.textTertiary) },
                minLines = 2,
                maxLines = 3,
                shape = RoundedCornerShape(12.dp),
                colors = OutlinedTextFieldDefaults.colors(
                    unfocusedContainerColor = colors.inputFill,
                    focusedContainerColor = colors.inputFill,
                    unfocusedBorderColor = Color.Transparent,
                    focusedBorderColor = colors.accent,
                ),
                modifier = Modifier.fillMaxWidth(),
            )
        }
        } // end scrollable content

        // P1-8: Pinned Bottom Bar stays visible above IME even when NL preview or notes expand
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (!isTimerMode && !showNotesField) {
                    TextButton(
                        onClick = { showNotesField = true },
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                    ) {
                        Text("+ 备注", color = colors.textSecondary)
                    }
                }
                if (onOpenFullEditor != null) {
                    TextButton(
                        onClick = { onOpenFullEditor(buildEditorHandoffPayload()) },
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                    ) {
                        Text("更多选项", color = colors.accent)
                        Icon(
                            imageVector = Icons.AutoMirrored.Rounded.KeyboardArrowRight,
                            contentDescription = null,
                            tint = colors.accent,
                            modifier = Modifier.size(16.dp),
                        )
                    }
                }
            }

            Button(
                onClick = ::handleSave,
                enabled = isTimerMode || titleField.text.isNotBlank(),
                shape = RoundedCornerShape(12.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = if (isTimerMode) colors.warning else colors.accent,
                    contentColor = if (isTimerMode) colors.onWarning else colors.onAccent,
                ),
                contentPadding = PaddingValues(horizontal = 22.dp, vertical = 10.dp),
            ) {
                Text(
                    text = if (isTimerMode) "开始计时" else "保存",
                    style = MaterialTheme.typography.titleSmall,
                )
            }
        }
    }

    if (showCustomDateSheet) {
        RescheduleDateSheet(
            title = "选择提醒时间",
            initialDateTimeMs = customEpochMs,
            onSelectEpochMs = { targetMs, label ->
                showCustomDateSheet = false
                customEpochMs = targetMs
                customLabel = label
                userManuallyPickedPreset = true
                selectedPreset = QuickAddPresetKind.CUSTOM
            },
            onDismiss = { showCustomDateSheet = false },
        )
    }
}

@Composable
private fun QuickPresetChip(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
) {
    val colors = TodoTheme.colors
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(10.dp),
        color = if (selected) colors.accent else colors.inputFill,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
            color = if (selected) colors.onAccent else colors.textPrimary,
            modifier = Modifier.padding(horizontal = 11.dp, vertical = 7.dp),
        )
    }
}

private fun resolvePresetSchedule(
    preset: QuickAddPresetKind,
    customEpochMs: Long?,
    customLabel: String?,
    nowMs: Long,
    zone: ZoneId,
): Triple<TriggerType, Long?, String> {
    val nowZdt = Instant.ofEpochMilli(nowMs).atZone(zone)
    val today = nowZdt.toLocalDate()
    return when (preset) {
        QuickAddPresetKind.ONE_HOUR -> {
            val target = nowMs + 60 * 60_000L
            Triple(TriggerType.ONCE, target, TodoFormatting.formatEpochDateTime(target, zone))
        }

        QuickAddPresetKind.TONIGHT -> {
            val target = ReminderStateMachine.computeSnoozeTonightMs(nowMs, zone.id)
            Triple(TriggerType.ONCE, target, ReminderStateMachine.tonightSnoozeLabel(nowMs, zone.id))
        }

        QuickAddPresetKind.TOMORROW_MORNING -> {
            val target = ReminderStateMachine.computeSnoozeTomorrowMorningMs(nowMs, zone.id)
            val label = if (nowZdt.hour < 5) "今天 09:00" else "明天 09:00"
            Triple(TriggerType.ONCE, target, label)
        }

        QuickAddPresetKind.WEEKEND -> {
            val nextSat = today.with(TemporalAdjusters.nextOrSame(DayOfWeek.SATURDAY))
            val weekendDate = if (nextSat == today && nowZdt.hour >= 10) {
                today.with(TemporalAdjusters.next(DayOfWeek.SUNDAY))
            } else {
                nextSat
            }
            val target = ZonedDateTime.of(weekendDate, LocalTime.of(10, 0), zone).toInstant().toEpochMilli()
            Triple(TriggerType.ONCE, target, "${TodoFormatting.formatSolarHeader(weekendDate)} 10:00")
        }

        QuickAddPresetKind.INBOX -> Triple(TriggerType.INBOX, null, "收件箱")

        QuickAddPresetKind.CUSTOM -> {
            val target = customEpochMs ?: (nowMs + 60 * 60_000L)
            Triple(TriggerType.ONCE, target, customLabel ?: TodoFormatting.formatEpochDateTime(target, zone))
        }
    }
}

internal fun runOfflineQuickParse(
    rawInput: String,
    nowMs: Long,
    zone: ZoneId,
    defaults: DefaultReminderSettings,
): QuickAddNlPreview? {
    val plan = OfflineNaturalLanguageParser.parse(
        inputText = rawInput,
        nowMs = nowMs,
        timezone = zone.id,
        defaultAckMode = defaults.defaultAckMode,
        defaultCalendarMode = defaults.defaultCalendarMode,
    )
    val op = plan.writeOperations.firstOrNull {
        it.kind == AiOperationKind.CREATE_TASK || it.kind == AiOperationKind.START_TIMER
    } ?: return null

    val dueMs = op.dueAtIso?.let { parseQuickIso(it, zone) }
    val triggerType = op.triggerType ?: when {
        op.kind == AiOperationKind.START_TIMER || op.timerMinutes != null -> TriggerType.TIMER
        !op.rrule.isNullOrBlank() -> TriggerType.RRULE
        op.intervalDays != null -> TriggerType.INTERVAL
        op.lunarMonth != null && op.lunarDay != null -> TriggerType.LUNAR
        op.leadReminders.isNotEmpty() -> TriggerType.DEADLINE
        dueMs != null -> TriggerType.ONCE
        else -> TriggerType.INBOX
    }

    // Only surface NL preview if the parser extracted an explicit schedule, timer, or explicit alert modifier
    val extractedSignal = triggerType != TriggerType.INBOX ||
        dueMs != null ||
        op.timerMinutes != null ||
        op.ackModeExplicit
    if (!extractedSignal) return null

    val summary = when (triggerType) {
        TriggerType.TIMER -> "临时计时 ${op.timerMinutes ?: 15} 分钟"
        TriggerType.RRULE -> TodoFormatting.formatRruleSummary(op.rrule, dueMs, zone)
        TriggerType.INTERVAL -> "完成后每隔 ${op.intervalDays ?: 1} 天"
        TriggerType.WORKDAY -> "法定工作日 ${TodoFormatting.formatTimeOfDay(op.timeOfDayMinutes)}"
        TriggerType.LUNAR -> "农历 ${op.lunarMonth ?: 1}月${op.lunarDay ?: 1}日"
        TriggerType.DEADLINE -> "截止 ${dueMs?.let { TodoFormatting.formatEpochDateTime(it, zone) }.orEmpty()}"
        TriggerType.ONCE -> dueMs?.let { TodoFormatting.formatEpochDateTime(it, zone) } ?: "单次提醒"
        TriggerType.INBOX -> "收件箱"
    }
    val ackSuffix = if (op.ackModeExplicit && op.ackMode != null) " · ${op.ackMode.labelZh}" else ""

    return QuickAddNlPreview(
        cleanedTitle = op.title?.trim()?.ifBlank { null } ?: op.taskTitleHint?.trim()?.ifBlank { null } ?: rawInput,
        triggerType = triggerType,
        dueAtMs = dueMs,
        rrule = op.rrule,
        intervalDays = op.intervalDays,
        timerMinutes = op.timerMinutes,
        timeOfDayMinutes = op.timeOfDayMinutes,
        leadReminders = op.leadReminders,
        lunarMonth = op.lunarMonth,
        lunarDay = op.lunarDay,
        lunarIsLeap = op.lunarIsLeap,
        ackMode = if (op.ackModeExplicit) op.ackMode else null,
        ackModeExplicit = op.ackModeExplicit,
        summaryLabel = summary + ackSuffix,
    )
}

private fun parseQuickIso(raw: String, zone: ZoneId): Long? {
    val clean = raw.trim()
    return runCatching { OffsetDateTime.parse(clean).toInstant().toEpochMilli() }.getOrNull()
        ?: runCatching { ZonedDateTime.parse(clean).toInstant().toEpochMilli() }.getOrNull()
        ?: runCatching { LocalDateTime.parse(clean).atZone(zone).toInstant().toEpochMilli() }.getOrNull()
        ?: runCatching { Instant.parse(clean).toEpochMilli() }.getOrNull()
}
