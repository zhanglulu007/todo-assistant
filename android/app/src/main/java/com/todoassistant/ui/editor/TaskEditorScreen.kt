package com.todoassistant.ui.editor

import androidx.activity.compose.BackHandler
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
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Archive
import androidx.compose.material.icons.rounded.ArrowDownward
import androidx.compose.material.icons.rounded.ArrowUpward
import androidx.compose.material.icons.rounded.CalendarToday
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.NotificationsActive
import androidx.compose.material.icons.rounded.Repeat
import androidx.compose.material.icons.rounded.Schedule
import androidx.compose.material.icons.rounded.Unarchive
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DatePicker
import androidx.compose.material3.DatePickerDefaults
import androidx.compose.material3.DatePickerDialog
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SelectableDates
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberDatePickerState
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.todoassistant.domain.AckMode
import com.todoassistant.domain.CalendarMode
import com.todoassistant.domain.Tag
import com.todoassistant.domain.TriggerType
import com.todoassistant.ui.common.rememberTodoHaptics
import com.todoassistant.ui.components.CreateTagDialog
import com.todoassistant.ui.components.IosCircularCheckbox
import com.todoassistant.ui.components.IosGroupedCard
import com.todoassistant.ui.components.IosInsetDivider
import com.todoassistant.ui.components.IosNumericStepper
import com.todoassistant.ui.components.IosSectionHeader
import com.todoassistant.ui.components.IosSegmentedControl
import com.todoassistant.ui.components.IosSubPageTopBar
import com.todoassistant.ui.components.TagPill
import com.todoassistant.ui.components.TodoFormatting
import com.todoassistant.ui.components.TodoMotion
import com.todoassistant.ui.components.WheelTimePickerSheet
import com.todoassistant.ui.theme.TodoTheme
import com.todoassistant.ui.theme.tnumTextStyle
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.temporal.TemporalAdjusters

private val LEAD_PRESET_OPTIONS = listOf(
    15 to "15 分钟前",
    60 to "1 小时前",
    120 to "2 小时前",
    1440 to "1 天前",
    4320 to "3 天前",
)

private val NAG_INTERVAL_PRESETS = listOf(5, 10, 15, 30)
private val NAG_COUNT_PRESETS = listOf(3, 6, 10)

/**
 * T-E3 / `02-交互与易用性改造.md` §6.2:
 * Layered iOS Reminders-style Task Editor:
 * - Basic: auto-focused Title (inline error only, E-09) + Notes.
 * - Time: Date switch + quick chips, Time row -> WheelTimePicker, Repeat row -> Repeat Sub-Sheet (E-04),
 *   Deadline switch -> Lead reminder chips + custom lead dialog (E-06), Past-time inline warning (E-05).
 * - Alert: Summary row -> Alert Sub-Sheet with inline Full-Screen Intent check for ALARM.
 * - Organize: Subtasks (inline edit + reorder) & Selected Tags + Tag Picker Sheet.
 * - Advanced (collapsible): Calendar sync & Timezone (shown only when differing from system).
 * - Danger (edit mode): Archive (checks unsaved edits, E-08) & Delete (Undo).
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun TaskEditorScreen(
    onBack: () -> Unit,
    viewModel: TaskEditorViewModel = hiltViewModel(),
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val tags by viewModel.availableTags.collectAsStateWithLifecycle()
    val colors = TodoTheme.colors
    val haptics = rememberTodoHaptics()
    val context = LocalContext.current
    val focusManager = LocalFocusManager.current
    val listState = rememberLazyListState()
    val snackbarHostState = remember { SnackbarHostState() }
    val titleFocusRequester = remember { FocusRequester() }

    var showDatePicker by remember { mutableStateOf(false) }
    var showTimeWheel by remember { mutableStateOf(false) }
    var showRepeatSheet by remember { mutableStateOf(false) }
    var showAlertSheet by remember { mutableStateOf(false) }
    var showTagPickerSheet by remember { mutableStateOf(false) }
    var showCreateTagDialog by remember { mutableStateOf(false) }
    var showCustomLeadDialog by remember { mutableStateOf(false) }
    var showAdvancedSection by remember { mutableStateOf(false) }
    var showDeleteConfirm by remember { mutableStateOf(false) }
    var showDiscardConfirm by remember { mutableStateOf(false) }
    var showUnsavedArchiveDialog by remember { mutableStateOf(false) }
    var newSubtaskText by remember { mutableStateOf("") }

    // E-10: Navigate back cleanly if edited task no longer exists
    LaunchedEffect(state.taskNotFound) {
        if (state.taskNotFound) onBack()
    }

    // Auto-focus title on new task creation
    LaunchedEffect(state.isLoading, state.isEditing) {
        if (!state.isLoading && !state.isEditing) {
            runCatching { titleFocusRequester.requestFocus() }
        }
    }

    // E-09: Scroll to top & focus title on validation error (no Snackbar!)
    LaunchedEffect(state.titleErrorEventId) {
        if (state.titleErrorEventId > 0) {
            haptics.reject()
            listState.animateScrollToItem(0)
            runCatching { titleFocusRequester.requestFocus() }
        }
    }

    LaunchedEffect(state.saveErrorEventId) {
        val msg = state.saveError
        if (state.saveErrorEventId > 0 && !msg.isNullOrBlank()) {
            haptics.reject()
            snackbarHostState.showSnackbar(msg)
        }
    }

    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        viewModel.refreshFullScreenPermission()
    }

    fun handleBackRequest() {
        if (state.hasUnsavedChanges && !state.isSaving) {
            showDiscardConfirm = true
        } else {
            onBack()
        }
    }

    BackHandler(enabled = state.hasUnsavedChanges && !state.isSaving) {
        showDiscardConfirm = true
    }

    val today = remember { LocalDate.now() }
    val selectedTags = remember(tags, state.selectedTagIds) {
        tags.filter { it.id in state.selectedTagIds }
    }
    val systemZoneId = remember { ZoneId.systemDefault().id }
    val isPastWarning = state.isScheduledInPast()

    Scaffold(
        containerColor = colors.canvas,
        snackbarHost = { SnackbarHost(snackbarHostState) },
        topBar = {
            IosSubPageTopBar(
                title = if (state.isEditing) "编辑待办" else "新建待办",
                parentLabel = "取消",
                onBack = ::handleBackRequest,
                actions = {
                    Button(
                        onClick = { viewModel.save(onSuccess = onBack) },
                        enabled = !state.isSaving && !state.isLoading,
                        shape = RoundedCornerShape(10.dp),
                        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = colors.accent,
                            contentColor = colors.onAccent,
                        ),
                        modifier = Modifier.padding(end = 6.dp),
                    ) {
                        Text(if (state.isSaving) "保存中…" else "保存")
                    }
                },
            )
        },
    ) { innerPadding ->
        if (state.isLoading) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding),
                contentAlignment = Alignment.Center,
            ) {
                CircularProgressIndicator(color = colors.accent)
            }
            return@Scaffold
        }

        LazyColumn(
            state = listState,
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .imePadding(),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 36.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            // 1. Basic Info Card
            item(key = "basic") {
                IosGroupedCard(contentPadding = PaddingValues(14.dp)) {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        OutlinedTextField(
                            value = state.title,
                            onValueChange = viewModel::updateTitle,
                            label = { Text("标题") },
                            placeholder = { Text("例如：交周报 / 换床单 / 妈妈生日") },
                            isError = state.titleError != null,
                            supportingText = state.titleError?.let { msg -> { Text(msg) } },
                            singleLine = true,
                            shape = RoundedCornerShape(12.dp),
                            colors = OutlinedTextFieldDefaults.colors(
                                unfocusedContainerColor = colors.inputFill,
                                focusedContainerColor = colors.inputFill,
                                unfocusedBorderColor = Color.Transparent,
                                focusedBorderColor = colors.accent,
                            ),
                            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next),
                            keyboardActions = KeyboardActions(onNext = { focusManager.moveFocus(FocusDirection.Down) }),
                            modifier = Modifier
                                .fillMaxWidth()
                                .focusRequester(titleFocusRequester),
                        )
                        OutlinedTextField(
                            value = state.notes,
                            onValueChange = viewModel::updateNotes,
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
                    }
                }
            }

            // 2. Time & Schedule Card (Layered iOS Reminders switches)
            if (state.isTimerTask) {
                item(key = "timer_duration") {
                    IosGroupedCard(contentPadding = PaddingValues(14.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text("倒计时时长", style = MaterialTheme.typography.titleSmall, color = colors.textPrimary)
                            IosNumericStepper(
                                textValue = state.timerMinutesText,
                                onTextChange = viewModel::updateTimerMinutesText,
                                onDecrement = { viewModel.updateTimerMinutes(state.timerMinutes - 1) },
                                onIncrement = { viewModel.updateTimerMinutes(state.timerMinutes + 1) },
                                onLongDecrement = { viewModel.updateTimerMinutes(state.timerMinutes - 5) },
                                onLongIncrement = { viewModel.updateTimerMinutes(state.timerMinutes + 5) },
                                unitLabel = "分钟",
                                decrementEnabled = state.timerMinutes > 1,
                                incrementEnabled = state.timerMinutes < 1440,
                            )
                        }
                    }
                }
            } else {
                item(key = "time_schedule") {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        IosSectionHeader(title = "时间与重复")
                        IosGroupedCard(contentPadding = PaddingValues(vertical = 4.dp)) {
                            // Date Toggle Row
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 14.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                                ) {
                                    Icon(Icons.Rounded.CalendarToday, contentDescription = null, tint = colors.accent, modifier = Modifier.size(18.dp))
                                    Column {
                                        Text("日期与时间", style = MaterialTheme.typography.bodyLarge, color = colors.textPrimary)
                                        Text(
                                            text = if (state.dateEnabled) {
                                                if (state.repeatPreset == RepeatPresetKind.INTERVAL) {
                                                    "下次提醒：${TodoFormatting.formatSolarHeader(state.date)}"
                                                } else {
                                                    TodoFormatting.formatSolarHeader(state.date)
                                                }
                                            } else {
                                                "关闭即放入收件箱，暂不提醒"
                                            },
                                            style = MaterialTheme.typography.bodySmall,
                                            color = colors.textSecondary,
                                        )
                                    }
                                }
                                Switch(
                                    checked = state.dateEnabled,
                                    onCheckedChange = {
                                        haptics.segmentTick()
                                        viewModel.setDateEnabled(it)
                                    },
                                )
                            }

                            AnimatedVisibility(
                                visible = state.dateEnabled,
                                enter = expandVertically(TodoMotion.smoothTween(200)) + fadeIn(),
                                exit = shrinkVertically(TodoMotion.smoothTween(160)) + fadeOut(),
                            ) {
                                Column {
                                    // Quick Date Chips
                                    FlowRow(
                                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 6.dp),
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                        verticalArrangement = Arrangement.spacedBy(6.dp),
                                    ) {
                                        val nextWeekend = today.with(TemporalAdjusters.nextOrSame(DayOfWeek.SATURDAY))
                                        val nextMonday = today.with(TemporalAdjusters.next(DayOfWeek.MONDAY))
                                        EditorDateChip("今天", state.date == today) {
                                            haptics.segmentTick()
                                            viewModel.updateDate(today)
                                        }
                                        EditorDateChip("明天", state.date == today.plusDays(1)) {
                                            haptics.segmentTick()
                                            viewModel.updateDate(today.plusDays(1))
                                        }
                                        EditorDateChip("周末", state.date == nextWeekend) {
                                            haptics.segmentTick()
                                            viewModel.updateDate(nextWeekend)
                                        }
                                        EditorDateChip("下周一", state.date == nextMonday) {
                                            haptics.segmentTick()
                                            viewModel.updateDate(nextMonday)
                                        }
                                        EditorDateChip("选日期…", false) {
                                            showDatePicker = true
                                        }
                                    }

                                    IosInsetDivider(startIndent = 42.dp)

                                    // Time Row -> WheelTimePickerSheet
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .clickable { showTimeWheel = true }
                                            .padding(horizontal = 14.dp, vertical = 12.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                    ) {
                                        Row(
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                                        ) {
                                            Icon(Icons.Rounded.Schedule, contentDescription = null, tint = colors.accent, modifier = Modifier.size(18.dp))
                                            Text("提醒时刻", style = MaterialTheme.typography.bodyLarge, color = colors.textPrimary)
                                        }
                                        Row(verticalAlignment = Alignment.CenterVertically) {
                                            Text(
                                                text = String.format(java.util.Locale.US, "%02d:%02d", state.time.hour, state.time.minute),
                                                style = MaterialTheme.typography.titleMedium.tnumTextStyle(),
                                                color = colors.accent,
                                                fontWeight = FontWeight.SemiBold,
                                            )
                                            Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, contentDescription = null, tint = colors.textTertiary)
                                        }
                                    }

                                    // E-05: Inline past-time warning + 1-tap fix
                                    AnimatedVisibility(visible = isPastWarning) {
                                        Surface(
                                            color = colors.warningContainer,
                                            shape = RoundedCornerShape(10.dp),
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .padding(horizontal = 14.dp, vertical = 6.dp),
                                        ) {
                                            Row(
                                                modifier = Modifier
                                                    .fillMaxWidth()
                                                    .padding(horizontal = 10.dp, vertical = 8.dp),
                                                verticalAlignment = Alignment.CenterVertically,
                                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                            ) {
                                                Icon(Icons.Rounded.WarningAmber, contentDescription = null, tint = colors.onWarningContainer, modifier = Modifier.size(16.dp))
                                                Text(
                                                    text = "该时间已过去，保存后将立即提醒",
                                                    style = MaterialTheme.typography.bodySmall,
                                                    color = colors.onWarningContainer,
                                                    modifier = Modifier.weight(1f),
                                                )
                                                TextButton(
                                                    onClick = {
                                                        haptics.contextClick()
                                                        viewModel.moveToTomorrowSameTime()
                                                    },
                                                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 2.dp),
                                                ) {
                                                    Text("改到明天", style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold)
                                                }
                                            }
                                        }
                                    }

                                    IosInsetDivider(startIndent = 42.dp)

                                    // Repeat Row -> Sub-sheet
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .clickable { showRepeatSheet = true }
                                            .padding(horizontal = 14.dp, vertical = 12.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                    ) {
                                        Row(
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                                        ) {
                                            Icon(Icons.Rounded.Repeat, contentDescription = null, tint = colors.accent, modifier = Modifier.size(18.dp))
                                            Text("重复", style = MaterialTheme.typography.bodyLarge, color = colors.textPrimary)
                                        }
                                        Row(verticalAlignment = Alignment.CenterVertically) {
                                            Text(
                                                text = formatRepeatSummary(state),
                                                style = MaterialTheme.typography.bodyMedium,
                                                color = colors.textSecondary,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                            Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, contentDescription = null, tint = colors.textTertiary)
                                        }
                                    }

                                    IosInsetDivider(startIndent = 42.dp)

                                    // Deadline Switch + Lead Reminder Chips (E-06)
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(horizontal = 14.dp, vertical = 10.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                    ) {
                                        Column(modifier = Modifier.weight(1f)) {
                                            Text("设为截止日期（提前预警）", style = MaterialTheme.typography.bodyLarge, color = colors.textPrimary)
                                            Text("到截止前按设定提前量依次提醒", style = MaterialTheme.typography.bodySmall, color = colors.textSecondary)
                                        }
                                        Switch(
                                            checked = state.deadlineEnabled,
                                            onCheckedChange = {
                                                haptics.segmentTick()
                                                viewModel.setDeadlineEnabled(it)
                                            },
                                        )
                                    }

                                    AnimatedVisibility(visible = state.deadlineEnabled) {
                                        Column(
                                            modifier = Modifier.padding(start = 14.dp, end = 14.dp, bottom = 12.dp),
                                            verticalArrangement = Arrangement.spacedBy(8.dp),
                                        ) {
                                            Text("提前提醒点", style = MaterialTheme.typography.labelMedium, color = colors.textSecondary)
                                            val allLeadMinutes = (LEAD_PRESET_OPTIONS.map { it.first } + state.leadReminders).distinct().sorted()
                                            FlowRow(
                                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                                verticalArrangement = Arrangement.spacedBy(8.dp),
                                            ) {
                                                allLeadMinutes.forEach { mins ->
                                                    val label = LEAD_PRESET_OPTIONS.firstOrNull { it.first == mins }?.second
                                                        ?: formatCustomLeadMinutes(mins)
                                                    val selected = mins in state.leadReminders
                                                    EditorDateChip(label = label, selected = selected) {
                                                        haptics.segmentTick()
                                                        viewModel.toggleLeadReminder(mins)
                                                    }
                                                }
                                                EditorDateChip(label = "+ 自定义", selected = false) {
                                                    showCustomLeadDialog = true
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // 3. Alert Row -> Alert Sub-Sheet
            if (state.derivedTriggerType != TriggerType.INBOX) {
                item(key = "alert_section") {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        IosSectionHeader(title = "提醒方式")
                        IosGroupedCard(contentPadding = PaddingValues(vertical = 4.dp)) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable { showAlertSheet = true }
                                    .padding(horizontal = 14.dp, vertical = 12.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                                ) {
                                    Icon(Icons.Rounded.NotificationsActive, contentDescription = null, tint = colors.accent, modifier = Modifier.size(18.dp))
                                    Text("提醒强度", style = MaterialTheme.typography.bodyLarge, color = colors.textPrimary)
                                }
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    val alertText = when (state.ackMode) {
                                        AckMode.NOTIFY -> "仅通知"
                                        AckMode.CONFIRM -> {
                                            val countPart = if (state.nagMaxCount == 0) "不限次数" else "${state.nagMaxCount} 次"
                                            "需确认 · 每 ${state.nagIntervalMinutes} 分 · $countPart"
                                        }
                                        AckMode.ALARM -> "强提醒 · 每 ${state.nagIntervalMinutes} 分"
                                    }
                                    Text(text = alertText, style = MaterialTheme.typography.bodySmall, color = colors.textSecondary)
                                    Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, contentDescription = null, tint = colors.textTertiary)
                                }
                            }

                            // Inline Full-Screen Intent permission warning when ALARM is selected (02 §3.2)
                            AnimatedVisibility(visible = state.ackMode == AckMode.ALARM && !state.canUseFullScreenIntent) {
                                Surface(
                                    color = colors.dangerContainer,
                                    shape = RoundedCornerShape(10.dp),
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 14.dp, vertical = 8.dp),
                                ) {
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(horizontal = 10.dp, vertical = 8.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    ) {
                                        Icon(Icons.Rounded.WarningAmber, contentDescription = null, tint = colors.onDangerContainer, modifier = Modifier.size(16.dp))
                                        Text(
                                            text = "未开启全屏通知权限，锁屏时将退化为普通通知",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = colors.onDangerContainer,
                                            modifier = Modifier.weight(1f),
                                        )
                                        TextButton(
                                            onClick = {
                                                runCatching { context.startActivity(viewModel.createFullScreenIntentSettingsIntent()) }
                                            },
                                            contentPadding = PaddingValues(horizontal = 6.dp, vertical = 2.dp),
                                        ) {
                                            Text("去开启", color = colors.danger, fontWeight = FontWeight.SemiBold)
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // 4. Organize: Subtasks (inline edit + reorder) & Compact Tags
            item(key = "organize_section") {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    IosSectionHeader(title = "整理")
                    IosGroupedCard(contentPadding = PaddingValues(14.dp)) {
                        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            // Subtasks
                            Text("子任务", style = MaterialTheme.typography.labelLarge, color = colors.textSecondary)
                            state.subtasks.forEachIndexed { idx, sub ->
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    IosCircularCheckbox(
                                        checked = sub.done,
                                        onCheckedChange = { viewModel.toggleSubtaskDraft(sub.id) },
                                    )
                                    BasicTextField(
                                        value = sub.title,
                                        onValueChange = { viewModel.updateSubtaskTitle(sub.id, it) },
                                        textStyle = MaterialTheme.typography.bodyMedium.copy(
                                            color = if (sub.done) colors.textTertiary else colors.textPrimary,
                                            textDecoration = if (sub.done) TextDecoration.LineThrough else TextDecoration.None,
                                        ),
                                        cursorBrush = SolidColor(colors.accent),
                                        singleLine = true,
                                        modifier = Modifier.weight(1f),
                                    )
                                    if (state.subtasks.size > 1) {
                                        IconButton(
                                            onClick = { viewModel.moveSubtask(sub.id, -1) },
                                            enabled = idx > 0,
                                            modifier = Modifier.size(30.dp),
                                        ) {
                                            Icon(Icons.Rounded.ArrowUpward, contentDescription = "上移", modifier = Modifier.size(16.dp))
                                        }
                                        IconButton(
                                            onClick = { viewModel.moveSubtask(sub.id, 1) },
                                            enabled = idx < state.subtasks.lastIndex,
                                            modifier = Modifier.size(30.dp),
                                        ) {
                                            Icon(Icons.Rounded.ArrowDownward, contentDescription = "下移", modifier = Modifier.size(16.dp))
                                        }
                                    }
                                    IconButton(
                                        onClick = { viewModel.removeSubtaskDraft(sub.id) },
                                        modifier = Modifier.size(30.dp),
                                    ) {
                                        Icon(Icons.Rounded.Close, contentDescription = "移除子任务", tint = colors.textTertiary, modifier = Modifier.size(16.dp))
                                    }
                                }
                            }
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                OutlinedTextField(
                                    value = newSubtaskText,
                                    onValueChange = { newSubtaskText = it },
                                    placeholder = { Text("添加子任务…", color = colors.textTertiary) },
                                    singleLine = true,
                                    shape = RoundedCornerShape(10.dp),
                                    colors = OutlinedTextFieldDefaults.colors(
                                        unfocusedContainerColor = colors.inputFill,
                                        focusedContainerColor = colors.inputFill,
                                        unfocusedBorderColor = Color.Transparent,
                                        focusedBorderColor = colors.accent,
                                    ),
                                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                                    keyboardActions = KeyboardActions(
                                        onDone = {
                                            if (newSubtaskText.isNotBlank()) {
                                                viewModel.addSubtask(newSubtaskText)
                                                newSubtaskText = ""
                                            }
                                        },
                                    ),
                                    modifier = Modifier.weight(1f),
                                )
                                FilledTonalButton(
                                    onClick = {
                                        if (newSubtaskText.isNotBlank()) {
                                            haptics.contextClick()
                                            viewModel.addSubtask(newSubtaskText)
                                            newSubtaskText = ""
                                        }
                                    },
                                    enabled = newSubtaskText.isNotBlank(),
                                    shape = RoundedCornerShape(10.dp),
                                ) {
                                    Icon(Icons.Rounded.Add, contentDescription = "添加子任务", modifier = Modifier.size(18.dp))
                                }
                            }

                            IosInsetDivider(startIndent = 0.dp)

                            // Compact Tags (only shows selected tags + "添加标签" picker button!)
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Text("标签", style = MaterialTheme.typography.labelLarge, color = colors.textSecondary)
                                TextButton(
                                    onClick = { showTagPickerSheet = true },
                                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                                ) {
                                    Text(if (selectedTags.isEmpty()) "+ 添加标签" else "管理标签", color = colors.accent)
                                }
                            }
                            if (selectedTags.isNotEmpty()) {
                                FlowRow(
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    verticalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    selectedTags.forEach { tag -> TagPill(tag) }
                                }
                            }
                        }
                    }
                }
            }

            // 5. Collapsible Advanced Section (Calendar & Timezone)
            if (state.derivedTriggerType != TriggerType.INBOX && state.derivedTriggerType != TriggerType.TIMER) {
                item(key = "advanced_section") {
                    IosGroupedCard(contentPadding = PaddingValues(vertical = 4.dp)) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { showAdvancedSection = !showAdvancedSection }
                                .padding(horizontal = 14.dp, vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text("高级选项（系统日历）", style = MaterialTheme.typography.bodyLarge, color = colors.textSecondary)
                            Icon(
                                imageVector = if (showAdvancedSection) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                                contentDescription = null,
                                tint = colors.textTertiary,
                            )
                        }
                        AnimatedVisibility(visible = showAdvancedSection) {
                            Column(
                                modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                                verticalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                Text("系统日历同步方式", style = MaterialTheme.typography.labelMedium, color = colors.textSecondary)
                                IosSegmentedControl(
                                    options = CalendarMode.entries,
                                    selectedOption = state.calendarMode,
                                    onSelect = viewModel::selectCalendarMode,
                                    labelProvider = { it.labelZh },
                                )
                                if (state.timezone != systemZoneId) {
                                    Text(
                                        text = "任务时区：${state.timezone}（当前设备：$systemZoneId）",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = colors.textSecondary,
                                    )
                                }
                            }
                        }
                    }
                }
            }

            // 6. Danger Zone (Edit mode only — E-08 checks unsaved edits before archiving!)
            if (state.isEditing) {
                item(key = "danger_zone") {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        OutlinedButton(
                            onClick = {
                                if (state.hasUnsavedChanges) {
                                    showUnsavedArchiveDialog = true
                                } else {
                                    haptics.contextClick()
                                    viewModel.archiveTask(saveChangesFirst = false, onDone = onBack)
                                }
                            },
                            shape = RoundedCornerShape(12.dp),
                            border = BorderStroke(0.5.dp, colors.hairline),
                            modifier = Modifier.weight(1f),
                        ) {
                            Icon(
                                imageVector = if (state.archived) Icons.Rounded.Unarchive else Icons.Rounded.Archive,
                                contentDescription = null,
                                tint = colors.textSecondary,
                                modifier = Modifier.size(17.dp),
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(if (state.archived) "取消归档" else "归档", color = colors.textSecondary)
                        }
                        OutlinedButton(
                            onClick = { showDeleteConfirm = true },
                            shape = RoundedCornerShape(12.dp),
                            border = BorderStroke(0.5.dp, colors.danger.copy(alpha = 0.35f)),
                            modifier = Modifier.weight(1f),
                        ) {
                            Icon(Icons.Rounded.DeleteOutline, contentDescription = null, tint = colors.danger, modifier = Modifier.size(17.dp))
                            Spacer(modifier = Modifier.width(6.dp))
                            Text("删除", color = colors.danger)
                        }
                    }
                }
            }
        }
    }

    // DatePicker Dialog (blocks past dates on new creation per 02 §6.2)
    if (showDatePicker) {
        val todayUtcStart = remember(today) { today.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli() }
        val pickerState = rememberDatePickerState(
            initialSelectedDateMillis = state.date.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli(),
            selectableDates = object : SelectableDates {
                override fun isSelectableDate(utcTimeMillis: Long): Boolean =
                    state.isEditing || utcTimeMillis >= todayUtcStart
            },
        )
        DatePickerDialog(
            onDismissRequest = { showDatePicker = false },
            confirmButton = {
                TextButton(
                    onClick = {
                        pickerState.selectedDateMillis?.let { ms ->
                            viewModel.updateDate(Instant.ofEpochMilli(ms).atZone(ZoneOffset.UTC).toLocalDate())
                        }
                        showDatePicker = false
                    },
                ) {
                    Text("确定", color = colors.accent, fontWeight = FontWeight.SemiBold)
                }
            },
            dismissButton = {
                TextButton(onClick = { showDatePicker = false }) {
                    Text("取消", color = colors.textSecondary)
                }
            },
            colors = DatePickerDefaults.colors(containerColor = colors.elevatedSurface),
        ) {
            DatePicker(
                state = pickerState,
                colors = DatePickerDefaults.colors(
                    containerColor = colors.elevatedSurface,
                    selectedDayContainerColor = colors.accent,
                    selectedDayContentColor = colors.onAccent,
                    todayDateBorderColor = colors.accent,
                    todayContentColor = colors.accent,
                ),
            )
        }
    }

    if (showTimeWheel) {
        WheelTimePickerSheet(
            title = "选择提醒时间",
            initialTime = state.time,
            onConfirm = { picked ->
                showTimeWheel = false
                viewModel.updateTime(picked)
            },
            onDismiss = { showTimeWheel = false },
        )
    }

    if (showRepeatSheet) {
        RepeatConfigSheet(
            state = state,
            viewModel = viewModel,
            onDismiss = { showRepeatSheet = false },
        )
    }

    if (showAlertSheet) {
        AlertConfigSheet(
            state = state,
            viewModel = viewModel,
            onDismiss = { showAlertSheet = false },
        )
    }

    if (showTagPickerSheet) {
        TagPickerSheet(
            tags = tags,
            selectedIds = state.selectedTagIds,
            onToggleTag = viewModel::toggleTag,
            onOpenCreateTag = {
                showTagPickerSheet = false
                showCreateTagDialog = true
            },
            onDismiss = { showTagPickerSheet = false },
        )
    }

    if (showCreateTagDialog) {
        CreateTagDialog(
            onDismiss = { showCreateTagDialog = false },
            onConfirm = { name, colorHex ->
                showCreateTagDialog = false
                viewModel.createAndSelectTag(name, colorHex)
            },
        )
    }

    if (showCustomLeadDialog) {
        CustomLeadReminderDialog(
            onConfirm = { mins ->
                showCustomLeadDialog = false
                viewModel.addCustomLeadReminder(mins)
            },
            onDismiss = { showCustomLeadDialog = false },
        )
    }

    if (showDiscardConfirm) {
        AlertDialog(
            onDismissRequest = { showDiscardConfirm = false },
            containerColor = colors.elevatedSurface,
            title = { Text("放弃未保存的改动？", color = colors.textPrimary) },
            text = { Text("当前编辑内容尚未保存。", color = colors.textSecondary) },
            confirmButton = {
                TextButton(
                    onClick = {
                        showDiscardConfirm = false
                        onBack()
                    },
                ) {
                    Text("放弃", color = colors.danger, fontWeight = FontWeight.SemiBold)
                }
            },
            dismissButton = {
                TextButton(onClick = { showDiscardConfirm = false }) {
                    Text("继续编辑", color = colors.accent)
                }
            },
        )
    }

    if (showUnsavedArchiveDialog) {
        AlertDialog(
            onDismissRequest = { showUnsavedArchiveDialog = false },
            containerColor = colors.elevatedSurface,
            title = { Text("有未保存的改动", color = colors.textPrimary) },
            text = { Text("要在归档前先保存刚才的修改吗？", color = colors.textSecondary) },
            confirmButton = {
                TextButton(
                    onClick = {
                        showUnsavedArchiveDialog = false
                        viewModel.archiveTask(saveChangesFirst = true, onDone = onBack)
                    },
                ) {
                    Text("保存并归档", color = colors.accent, fontWeight = FontWeight.SemiBold)
                }
            },
            dismissButton = {
                TextButton(
                    onClick = {
                        showUnsavedArchiveDialog = false
                        viewModel.archiveTask(saveChangesFirst = false, onDone = onBack)
                    },
                ) {
                    Text("仅归档", color = colors.textSecondary)
                }
            },
        )
    }

    if (showDeleteConfirm) {
        AlertDialog(
            onDismissRequest = { showDeleteConfirm = false },
            containerColor = colors.elevatedSurface,
            title = { Text("删除此待办？", color = colors.textPrimary) },
            text = { Text("删除后可在底部提示中 5 秒内撤销。", color = colors.textSecondary) },
            confirmButton = {
                TextButton(
                    onClick = {
                        showDeleteConfirm = false
                        haptics.reject()
                        viewModel.deleteTask(onDone = onBack)
                    },
                ) {
                    Text("删除", color = colors.danger, fontWeight = FontWeight.SemiBold)
                }
            },
            dismissButton = {
                TextButton(onClick = { showDeleteConfirm = false }) {
                    Text("取消", color = colors.textSecondary)
                }
            },
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun RepeatConfigSheet(
    state: TaskEditorUiState,
    viewModel: TaskEditorViewModel,
    onDismiss: () -> Unit,
) {
    val colors = TodoTheme.colors
    val haptics = rememberTodoHaptics()
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)

    val availablePresets = remember(state.originalUnsupportedRrule) {
        RepeatPresetKind.entries.filter {
            it != RepeatPresetKind.CUSTOM_RAW || !state.originalUnsupportedRrule.isNullOrBlank()
        }
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = colors.canvas,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .navigationBarsPadding()
                .padding(horizontal = 20.dp)
                .padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("重复规则", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, color = colors.textPrimary)
                TextButton(onClick = onDismiss) {
                    Text("完成", color = colors.accent, fontWeight = FontWeight.SemiBold)
                }
            }

            if (!state.originalUnsupportedRrule.isNullOrBlank() && !state.rruleEditedByUser) {
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = colors.accentContainer,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text = "当前保留自定义规则：${TodoFormatting.formatRruleSummary(state.originalUnsupportedRrule)}（${state.originalUnsupportedRrule}）。未改动时将原样保存。",
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.onAccentContainer,
                        modifier = Modifier.padding(10.dp),
                    )
                }
            }

            IosGroupedCard(
                containerColor = colors.groupedSurface,
                contentPadding = PaddingValues(vertical = 2.dp),
            ) {
                availablePresets.forEachIndexed { idx, preset ->
                    if (idx > 0) IosInsetDivider(startIndent = 48.dp)
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable {
                                haptics.segmentTick()
                                viewModel.selectRepeatPreset(preset)
                            }
                            .padding(horizontal = 10.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        RadioButton(
                            selected = state.repeatPreset == preset,
                            onClick = {
                                haptics.segmentTick()
                                viewModel.selectRepeatPreset(preset)
                            },
                        )
                        Text(text = preset.labelZh, style = MaterialTheme.typography.bodyLarge, color = colors.textPrimary)
                    }
                }
            }

            // Contextual repeat details
            when (state.repeatPreset) {
                RepeatPresetKind.DAILY, RepeatPresetKind.WEEKLY, RepeatPresetKind.MONTHLY, RepeatPresetKind.YEARLY -> {
                    IosGroupedCard(containerColor = colors.groupedSurface, contentPadding = PaddingValues(14.dp)) {
                        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text("每隔", style = MaterialTheme.typography.bodyMedium, color = colors.textPrimary)
                                IosNumericStepper(
                                    textValue = state.rruleIntervalText,
                                    onTextChange = viewModel::updateRruleIntervalText,
                                    onDecrement = { viewModel.updateRruleInterval(state.rruleInterval - 1) },
                                    onIncrement = { viewModel.updateRruleInterval(state.rruleInterval + 1) },
                                    unitLabel = state.rruleFrequency.unitZh,
                                )
                            }
                            if (state.repeatPreset == RepeatPresetKind.WEEKLY) {
                                Text("重复星期", style = MaterialTheme.typography.labelMedium, color = colors.textSecondary)
                                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                    RruleWeekday.entries.forEach { day ->
                                        EditorDateChip("周${day.labelZh}", day in state.rruleWeekdays) {
                                            haptics.segmentTick()
                                            viewModel.toggleRruleWeekday(day)
                                        }
                                    }
                                }
                            }
                            if (state.repeatPreset == RepeatPresetKind.MONTHLY) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    EditorDateChip("每月最后一天", state.rruleMonthDay == -1) {
                                        haptics.segmentTick()
                                        viewModel.updateRruleMonthDay(if (state.rruleMonthDay == -1) state.date.dayOfMonth else -1)
                                    }
                                    if (state.rruleMonthDay != -1) {
                                        IosNumericStepper(
                                            textValue = state.rruleMonthDayText,
                                            onTextChange = viewModel::updateRruleMonthDayText,
                                            onDecrement = { viewModel.updateRruleMonthDay(state.rruleMonthDay - 1) },
                                            onIncrement = { viewModel.updateRruleMonthDay(state.rruleMonthDay + 1) },
                                            unitLabel = "号",
                                        )
                                    }
                                }
                            }
                        }
                    }
                }

                RepeatPresetKind.INTERVAL -> {
                    IosGroupedCard(containerColor = colors.groupedSurface, contentPadding = PaddingValues(14.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text("完成后间隔", style = MaterialTheme.typography.bodyMedium, color = colors.textPrimary)
                                Text("每次完成勾选后，按天数推算下一次", style = MaterialTheme.typography.bodySmall, color = colors.textSecondary)
                            }
                            IosNumericStepper(
                                textValue = state.intervalDaysText,
                                onTextChange = viewModel::updateIntervalDaysText,
                                onDecrement = { viewModel.updateIntervalDays(state.intervalDays - 1) },
                                onIncrement = { viewModel.updateIntervalDays(state.intervalDays + 1) },
                                unitLabel = "天",
                            )
                        }
                    }
                }

                RepeatPresetKind.LUNAR -> {
                    IosGroupedCard(containerColor = colors.groupedSurface, contentPadding = PaddingValues(14.dp)) {
                        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text("农历月份", style = MaterialTheme.typography.bodyMedium, color = colors.textPrimary)
                                IosNumericStepper(
                                    textValue = state.lunarMonth.toString(),
                                    onTextChange = { it.toIntOrNull()?.let(viewModel::updateLunarMonth) },
                                    onDecrement = { viewModel.updateLunarMonth(state.lunarMonth - 1) },
                                    onIncrement = { viewModel.updateLunarMonth(state.lunarMonth + 1) },
                                    unitLabel = "月",
                                )
                            }
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text("农历日期", style = MaterialTheme.typography.bodyMedium, color = colors.textPrimary)
                                IosNumericStepper(
                                    textValue = state.lunarDay.toString(),
                                    onTextChange = { it.toIntOrNull()?.let(viewModel::updateLunarDay) },
                                    onDecrement = { viewModel.updateLunarDay(state.lunarDay - 1) },
                                    onIncrement = { viewModel.updateLunarDay(state.lunarDay + 1) },
                                    unitLabel = "日",
                                )
                            }
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text("闰月", style = MaterialTheme.typography.bodyMedium, color = colors.textPrimary)
                                Switch(checked = state.lunarIsLeap, onCheckedChange = viewModel::updateLunarIsLeap)
                            }
                        }
                    }
                }

                else -> Unit
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun AlertConfigSheet(
    state: TaskEditorUiState,
    viewModel: TaskEditorViewModel,
    onDismiss: () -> Unit,
) {
    val colors = TodoTheme.colors
    val haptics = rememberTodoHaptics()
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = colors.canvas,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = 20.dp)
                .padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("提醒方式", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, color = colors.textPrimary)
                TextButton(onClick = onDismiss) {
                    Text("完成", color = colors.accent, fontWeight = FontWeight.SemiBold)
                }
            }

            IosSegmentedControl(
                options = AckMode.entries,
                selectedOption = state.ackMode,
                onSelect = viewModel::selectAckMode,
                labelProvider = { it.labelZh },
            )

            Text(
                text = when (state.ackMode) {
                    AckMode.NOTIFY -> "到点发送一次普通通知，不反复催办。"
                    AckMode.CONFIRM -> "到点提醒后若未标记完成，将按间隔持续催办。"
                    AckMode.ALARM -> "到点播放闹钟铃声并在锁屏全屏弹出，直到确认或稍后。"
                },
                style = MaterialTheme.typography.bodySmall,
                color = colors.textSecondary,
            )

            if (state.ackMode != AckMode.NOTIFY) {
                var showCustomNagCountDialog by remember { mutableStateOf(false) }
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("催办间隔", style = MaterialTheme.typography.labelLarge, color = colors.textSecondary)
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        NAG_INTERVAL_PRESETS.forEach { mins ->
                            EditorDateChip("每 $mins 分钟", state.nagIntervalMinutes == mins) {
                                haptics.segmentTick()
                                viewModel.updateNagInterval(mins)
                            }
                        }
                    }
                }
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("最多催办次数", style = MaterialTheme.typography.labelLarge, color = colors.textSecondary)
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        NAG_COUNT_PRESETS.forEach { count ->
                            EditorDateChip("$count 次", state.nagMaxCount == count) {
                                haptics.segmentTick()
                                viewModel.updateNagMaxCount(count)
                            }
                        }
                        EditorDateChip("不限次数", state.nagMaxCount == 0) {
                            haptics.segmentTick()
                            viewModel.updateNagMaxCount(0)
                        }
                        val isCustomCount = state.nagMaxCount > 0 && state.nagMaxCount !in NAG_COUNT_PRESETS
                        EditorDateChip(
                            label = if (isCustomCount) "自定义（${state.nagMaxCount} 次）" else "自定义…",
                            selected = isCustomCount,
                        ) {
                            haptics.segmentTick()
                            showCustomNagCountDialog = true
                        }
                    }
                }
                if (showCustomNagCountDialog) {
                    var customVal by remember(state.nagMaxCount) {
                        mutableIntStateOf(if (state.nagMaxCount > 0) state.nagMaxCount else 5)
                    }
                    var customText by remember(state.nagMaxCount) {
                        mutableStateOf(customVal.toString())
                    }
                    AlertDialog(
                        onDismissRequest = { showCustomNagCountDialog = false },
                        containerColor = colors.elevatedSurface,
                        title = { Text("自定义最多催办次数", color = colors.textPrimary) },
                        text = {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text("催办上限（1–30）", style = MaterialTheme.typography.bodyMedium, color = colors.textPrimary)
                                IosNumericStepper(
                                    textValue = customText,
                                    onTextChange = { raw ->
                                        customText = raw.filter { it.isDigit() }.take(2)
                                        customText.toIntOrNull()?.let { if (it in 1..30) customVal = it }
                                    },
                                    onDecrement = {
                                        customVal = (customVal - 1).coerceAtLeast(1)
                                        customText = customVal.toString()
                                    },
                                    onIncrement = {
                                        customVal = (customVal + 1).coerceAtMost(30)
                                        customText = customVal.toString()
                                    },
                                    unitLabel = "次",
                                )
                            }
                        },
                        confirmButton = {
                            Button(
                                onClick = {
                                    val finalCount = (customText.toIntOrNull() ?: customVal).coerceIn(1, 30)
                                    viewModel.updateNagMaxCount(finalCount)
                                    showCustomNagCountDialog = false
                                },
                                shape = RoundedCornerShape(10.dp),
                            ) {
                                Text("确定")
                            }
                        },
                        dismissButton = {
                            TextButton(onClick = { showCustomNagCountDialog = false }) {
                                Text("取消", color = colors.textSecondary)
                            }
                        },
                    )
                }
            }
        }
    }
}

@Composable
private fun TagPickerSheet(
    tags: List<Tag>,
    selectedIds: Set<String>,
    onToggleTag: (String) -> Unit,
    onOpenCreateTag: () -> Unit,
    onDismiss: () -> Unit,
) {
    val colors = TodoTheme.colors
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = colors.canvas,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = 20.dp)
                .padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("选择标签", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, color = colors.textPrimary)
                TextButton(onClick = onOpenCreateTag) {
                    Text("+ 新建标签", color = colors.accent, fontWeight = FontWeight.SemiBold)
                }
            }
            if (tags.isEmpty()) {
                Text("还没有标签，点击右上角新建。", style = MaterialTheme.typography.bodySmall, color = colors.textSecondary)
            } else {
                IosGroupedCard(containerColor = colors.groupedSurface, contentPadding = PaddingValues(vertical = 4.dp)) {
                    tags.forEachIndexed { idx, tag ->
                        if (idx > 0) IosInsetDivider(startIndent = 48.dp)
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { onToggleTag(tag.id) }
                                .padding(horizontal = 10.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Checkbox(
                                checked = tag.id in selectedIds,
                                onCheckedChange = { onToggleTag(tag.id) },
                            )
                            TagPill(tag)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun CustomLeadReminderDialog(
    onConfirm: (Int) -> Unit,
    onDismiss: () -> Unit,
) {
    val colors = TodoTheme.colors
    var value by remember { mutableIntStateOf(30) }
    var text by remember { mutableStateOf("30") }
    var unit by remember { mutableStateOf("分钟") }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = colors.elevatedSurface,
        title = { Text("自定义提前预警", color = colors.textPrimary) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                IosSegmentedControl(
                    options = listOf("分钟", "小时", "天"),
                    selectedOption = unit,
                    onSelect = { unit = it },
                    labelProvider = { it },
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("提前", style = MaterialTheme.typography.bodyMedium, color = colors.textPrimary)
                    IosNumericStepper(
                        textValue = text,
                        onTextChange = { raw ->
                            text = raw
                            raw.toIntOrNull()?.let { if (it in 1..999) value = it }
                        },
                        onDecrement = {
                            value = (value - 1).coerceAtLeast(1)
                            text = value.toString()
                        },
                        onIncrement = {
                            value = (value + 1).coerceAtMost(999)
                            text = value.toString()
                        },
                        unitLabel = unit,
                    )
                }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    val v = (text.toIntOrNull() ?: value).coerceAtLeast(1)
                    val totalMinutes = when (unit) {
                        "小时" -> v * 60
                        "天" -> v * 1440
                        else -> v
                    }
                    onConfirm(totalMinutes)
                },
                shape = RoundedCornerShape(10.dp),
            ) {
                Text("添加")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("取消", color = colors.textSecondary)
            }
        },
    )
}

@Composable
private fun EditorDateChip(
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

private fun formatRepeatSummary(state: TaskEditorUiState): String = when (state.repeatPreset) {
    RepeatPresetKind.NEVER -> "永不"
    RepeatPresetKind.WORKDAY -> "法定工作日"
    RepeatPresetKind.LUNAR -> "农历 ${if (state.lunarIsLeap) "闰" else ""}${state.lunarMonth}月${state.lunarDay}日"
    RepeatPresetKind.INTERVAL -> "完成后每隔 ${state.intervalDays} 天"
    RepeatPresetKind.CUSTOM_RAW -> TodoFormatting.formatRruleSummary(state.originalUnsupportedRrule)
    else -> TodoFormatting.formatRruleSummary(state.buildRruleString())
}

private fun formatCustomLeadMinutes(minutes: Int): String = when {
    minutes % 1440 == 0 -> "${minutes / 1440} 天前"
    minutes % 60 == 0 -> "${minutes / 60} 小时前"
    else -> "$minutes 分钟前"
}
