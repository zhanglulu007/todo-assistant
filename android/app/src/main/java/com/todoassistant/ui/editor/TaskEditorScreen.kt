package com.todoassistant.ui.editor

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.Label
import androidx.compose.material.icons.rounded.AccessTime
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Archive
import androidx.compose.material.icons.rounded.CalendarToday
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Keyboard
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.Schedule
import androidx.compose.material.icons.rounded.Unarchive
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DatePicker
import androidx.compose.material3.DatePickerDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TimeInput
import androidx.compose.material3.TimePicker
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.rememberDatePickerState
import androidx.compose.material3.rememberTimePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.todoassistant.domain.AckMode
import com.todoassistant.domain.CalendarMode
import com.todoassistant.domain.RecurrenceEngine
import com.todoassistant.domain.TriggerType
import com.todoassistant.ui.components.CreateTagDialog
import com.todoassistant.ui.components.IosCircularCheckbox
import com.todoassistant.ui.components.IosGroupedCard
import com.todoassistant.ui.components.IosInsetDivider
import com.todoassistant.ui.components.IosNumericStepper
import com.todoassistant.ui.components.IosSectionHeader
import com.todoassistant.ui.components.IosSegmentedControl
import com.todoassistant.ui.components.TodoFormatting
import com.todoassistant.ui.components.TodoMotion
import com.todoassistant.ui.theme.TodoTheme
import com.todoassistant.ui.theme.tnumTextStyle
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneOffset
import java.time.ZonedDateTime

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun TaskEditorScreen(
    onBack: () -> Unit,
    viewModel: TaskEditorViewModel = hiltViewModel(),
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val tags by viewModel.availableTags.collectAsStateWithLifecycle()
    val colors = TodoTheme.colors
    val focusManager = LocalFocusManager.current
    val snackbarHostState = remember { SnackbarHostState() }

    var showDatePicker by remember { mutableStateOf(false) }
    var showTimePicker by remember { mutableStateOf(false) }
    var showCreateTagDialog by remember { mutableStateOf(false) }
    var showDeleteConfirm by remember { mutableStateOf(false) }
    var showDiscardConfirm by remember { mutableStateOf(false) }
    var newSubtaskText by remember { mutableStateOf("") }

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

    LaunchedEffect(state.errorEventId) {
        val msg = state.errorMessage
        if (state.errorEventId > 0 && !msg.isNullOrBlank()) {
            snackbarHostState.showSnackbar(msg)
        }
    }

    val showCalendarSection = state.triggerType != TriggerType.INBOX && state.triggerType != TriggerType.TIMER

    Scaffold(
        containerColor = colors.canvas,
        snackbarHost = { SnackbarHost(snackbarHostState) },
        topBar = {
            TopAppBar(
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = colors.canvas,
                    titleContentColor = colors.textPrimary,
                ),
                title = {
                    Text(
                        text = if (state.isEditing) "编辑待办" else "新建待办",
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.SemiBold,
                    )
                },
                navigationIcon = {
                    IconButton(onClick = ::handleBackRequest) {
                        Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = "返回")
                    }
                },
                actions = {
                    Button(
                        onClick = { viewModel.save(onSuccess = onBack) },
                        enabled = !state.isSaving && !state.isLoading,
                        shape = RoundedCornerShape(10.dp),
                        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 6.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = colors.accent,
                            contentColor = Color.White,
                        ),
                        modifier = Modifier.padding(end = 12.dp),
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
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .imePadding(),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 36.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            // 1. Basic Info Grouped Card
            item(key = "basic_info") {
                IosGroupedCard(contentPadding = PaddingValues(14.dp)) {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        OutlinedTextField(
                            value = state.title,
                            onValueChange = viewModel::updateTitle,
                            label = { Text("待办标题 *") },
                            placeholder = { Text("例如：周五交周报 / 换床单 / 妈妈农历生日") },
                            isError = state.errorMessage != null,
                            supportingText = state.errorMessage?.let { msg -> { Text(msg) } },
                            singleLine = true,
                            shape = RoundedCornerShape(12.dp),
                            colors = OutlinedTextFieldDefaults.colors(
                                unfocusedContainerColor = colors.inputFill,
                                focusedContainerColor = colors.inputFill,
                                unfocusedBorderColor = Color.Transparent,
                                focusedBorderColor = colors.accent,
                            ),
                            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next),
                            keyboardActions = KeyboardActions(
                                onNext = { focusManager.moveFocus(FocusDirection.Down) },
                            ),
                            modifier = Modifier.fillMaxWidth(),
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

            // 2. Trigger Type Selector
            item(key = "trigger_type") {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    IosSectionHeader(title = "提醒类型")
                    IosGroupedCard(contentPadding = PaddingValues(14.dp)) {
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            TriggerType.entries.forEach { type ->
                                EditorSelectPill(
                                    label = type.labelZh,
                                    selected = state.triggerType == type,
                                    onClick = { viewModel.selectTriggerType(type) },
                                )
                            }
                        }
                    }
                }
            }

            // 3. Schedule Details Card (animated smoothly on trigger type switch)
            item(key = "schedule_config") {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    IosSectionHeader(title = "时间与周期")
                    IosGroupedCard(
                        modifier = Modifier.animateContentSize(TodoMotion.smoothTween(260)),
                        contentPadding = PaddingValues(16.dp),
                    ) {
                        AnimatedContent(
                            targetState = state.triggerType,
                            transitionSpec = {
                                fadeIn(TodoMotion.smoothTween(200)) togetherWith fadeOut(TodoMotion.smoothTween(140))
                            },
                            label = "schedule_section",
                        ) { triggerType ->
                            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                                when (triggerType) {
                                    TriggerType.ONCE -> OnceScheduleSection(
                                        state = state,
                                        onPickDate = { showDatePicker = true },
                                        onPickTime = { showTimePicker = true },
                                        onQuickPreset = viewModel::applyQuickPreset,
                                    )

                                    TriggerType.RRULE -> RruleScheduleSection(
                                        state = state,
                                        onPickDate = { showDatePicker = true },
                                        onPickTime = { showTimePicker = true },
                                        onSelectFreq = viewModel::updateRruleFrequency,
                                        onUpdateIntervalText = viewModel::updateRruleIntervalText,
                                        onUpdateInterval = viewModel::updateRruleInterval,
                                        onToggleWeekday = viewModel::toggleRruleWeekday,
                                        onUpdateMonthDayText = viewModel::updateRruleMonthDayText,
                                        onUpdateMonthDay = viewModel::updateRruleMonthDay,
                                        onUpdateCountText = viewModel::updateRruleCountText,
                                    )

                                    TriggerType.INTERVAL -> IntervalScheduleSection(
                                        state = state,
                                        onPickDate = { showDatePicker = true },
                                        onPickTime = { showTimePicker = true },
                                        onUpdateIntervalDaysText = viewModel::updateIntervalDaysText,
                                        onUpdateIntervalDays = viewModel::updateIntervalDays,
                                    )

                                    TriggerType.TIMER -> TimerScheduleSection(
                                        state = state,
                                        onUpdateTimerMinutesText = viewModel::updateTimerMinutesText,
                                        onUpdateTimerMinutes = viewModel::updateTimerMinutes,
                                    )

                                    TriggerType.DEADLINE -> DeadlineScheduleSection(
                                        state = state,
                                        onPickDate = { showDatePicker = true },
                                        onPickTime = { showTimePicker = true },
                                        onToggleLead = viewModel::toggleLeadReminder,
                                    )

                                    TriggerType.LUNAR -> LunarScheduleSection(
                                        state = state,
                                        onSelectMonth = viewModel::updateLunarMonth,
                                        onSelectDay = viewModel::updateLunarDay,
                                        onToggleLeap = viewModel::updateLunarIsLeap,
                                        onPickTime = { showTimePicker = true },
                                    )

                                    TriggerType.WORKDAY -> WorkdayScheduleSection(
                                        state = state,
                                        onPickTime = { showTimePicker = true },
                                    )

                                    TriggerType.INBOX -> {
                                        Text(
                                            text = "收件箱待办不设定提醒时间，不会触发闹钟，可随时在「全部」中筛选整理。",
                                            style = MaterialTheme.typography.bodyMedium,
                                            color = colors.textSecondary,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // 4. Reminder Policy & Calendar Sync
            if (state.triggerType != TriggerType.INBOX) {
                item(key = "ack_and_calendar") {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        IosSectionHeader(title = "提醒强度与集成")
                        IosGroupedCard(
                            modifier = Modifier.animateContentSize(TodoMotion.smoothTween(240)),
                            contentPadding = PaddingValues(16.dp),
                        ) {
                            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                                Text(
                                    text = "提醒确认方式",
                                    style = MaterialTheme.typography.labelLarge,
                                    color = colors.textPrimary,
                                )
                                IosSegmentedControl(
                                    options = AckMode.entries,
                                    selectedOption = state.ackMode,
                                    onSelect = viewModel::selectAckMode,
                                    labelProvider = { it.labelZh },
                                )
                                Text(
                                    text = when (state.ackMode) {
                                        AckMode.NOTIFY -> "到点发送一次提醒通知，不重复追提醒。"
                                        AckMode.CONFIRM -> "未点「完成」或「稍后」时按间隔持续追提醒，确保不漏。"
                                        AckMode.ALARM -> "到点弹出全屏强提醒并响铃震动，未确认将按间隔重复提醒。"
                                    },
                                    style = MaterialTheme.typography.bodySmall,
                                    color = colors.textSecondary,
                                )

                                AnimatedVisibility(visible = state.ackMode != AckMode.NOTIFY) {
                                    Surface(
                                        shape = RoundedCornerShape(12.dp),
                                        color = colors.inputFill,
                                        modifier = Modifier.fillMaxWidth(),
                                    ) {
                                        Column(
                                            modifier = Modifier.padding(12.dp),
                                            verticalArrangement = Arrangement.spacedBy(10.dp),
                                        ) {
                                            Text(
                                                text = "追提醒间隔",
                                                style = MaterialTheme.typography.labelMedium,
                                                color = colors.textSecondary,
                                            )
                                            FlowRow(
                                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                                verticalArrangement = Arrangement.spacedBy(6.dp),
                                            ) {
                                                listOf(5, 10, 15, 30).forEach { min ->
                                                    EditorSelectPill(
                                                        label = "${min} 分钟",
                                                        selected = state.nagIntervalMinutes == min,
                                                        onClick = { viewModel.updateNagInterval(min) },
                                                    )
                                                }
                                            }

                                            Text(
                                                text = "最多提醒次数（含首次）",
                                                style = MaterialTheme.typography.labelMedium,
                                                color = colors.textSecondary,
                                            )
                                            FlowRow(
                                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                                verticalArrangement = Arrangement.spacedBy(6.dp),
                                            ) {
                                                listOf(3 to "3 次", 6 to "6 次", 10 to "10 次", 0 to "不限").forEach { (count, label) ->
                                                    EditorSelectPill(
                                                        label = label,
                                                        selected = state.nagMaxCount == count,
                                                        onClick = { viewModel.updateNagMaxCount(count) },
                                                    )
                                                }
                                            }

                                            if (state.nagMaxCount == 0) {
                                                Text(
                                                    text = "自动标记「已错过」宽限时长",
                                                    style = MaterialTheme.typography.labelMedium,
                                                    color = colors.textSecondary,
                                                )
                                                FlowRow(
                                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                                    verticalArrangement = Arrangement.spacedBy(6.dp),
                                                ) {
                                                    listOf(60 to "60 分钟", 120 to "120 分钟", 0 to "永不自动错过").forEach { (grace, label) ->
                                                        EditorSelectPill(
                                                            label = label,
                                                            selected = state.nagGraceMinutes == grace,
                                                            onClick = { viewModel.updateNagGrace(grace) },
                                                        )
                                                    }
                                                }
                                            }
                                        }
                                    }
                                }

                                if (showCalendarSection) {
                                    IosInsetDivider(startIndent = 0.dp)
                                    Text(
                                        text = "系统日历同步",
                                        style = MaterialTheme.typography.labelLarge,
                                        color = colors.textPrimary,
                                    )
                                    IosSegmentedControl(
                                        options = CalendarMode.entries,
                                        selectedOption = state.calendarMode,
                                        onSelect = viewModel::selectCalendarMode,
                                        labelProvider = { it.labelZh },
                                    )
                                }
                            }
                        }
                    }
                }
            }

            // 5. Subtasks Grouped Card
            item(key = "subtasks") {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    IosSectionHeader(title = "子任务", count = state.subtasks.size)
                    IosGroupedCard {
                        state.subtasks.forEachIndexed { idx, item ->
                            if (idx > 0) {
                                IosInsetDivider(startIndent = 50.dp)
                            }
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 4.dp, vertical = 2.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                IosCircularCheckbox(
                                    checked = item.done,
                                    onCheckedChange = { viewModel.toggleSubtaskDraft(item.id) },
                                    contentDescriptionText = item.title,
                                )
                                Text(
                                    text = item.title,
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = if (item.done) colors.textTertiary else colors.textPrimary,
                                    textDecoration = if (item.done) TextDecoration.LineThrough else TextDecoration.None,
                                    modifier = Modifier.weight(1f),
                                )
                                IconButton(onClick = { viewModel.removeSubtaskDraft(item.id) }) {
                                    Icon(
                                        imageVector = Icons.Rounded.Close,
                                        contentDescription = "删除子任务",
                                        tint = colors.textTertiary,
                                        modifier = Modifier.size(18.dp),
                                    )
                                }
                            }
                        }
                        if (state.subtasks.isNotEmpty()) {
                            IosInsetDivider(startIndent = 16.dp)
                        }
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            OutlinedTextField(
                                value = newSubtaskText,
                                onValueChange = { newSubtaskText = it },
                                placeholder = { Text("添加子任务…") },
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
                                        if (newSubtaskText.isNotBlank()) {
                                            viewModel.addSubtask(newSubtaskText)
                                            newSubtaskText = ""
                                        }
                                    },
                                ),
                                modifier = Modifier.weight(1f),
                            )
                            Surface(
                                onClick = {
                                    if (newSubtaskText.isNotBlank()) {
                                        viewModel.addSubtask(newSubtaskText)
                                        newSubtaskText = ""
                                    }
                                },
                                enabled = newSubtaskText.isNotBlank(),
                                shape = RoundedCornerShape(12.dp),
                                color = if (newSubtaskText.isNotBlank()) colors.accent else colors.inputFill,
                                contentColor = if (newSubtaskText.isNotBlank()) Color.White else colors.textDisabled,
                                modifier = Modifier.size(48.dp),
                            ) {
                                Box(contentAlignment = Alignment.Center) {
                                    Icon(Icons.Rounded.Add, contentDescription = "添加子任务")
                                }
                            }
                        }
                    }
                }
            }

            // 6. Tags Grouped Card
            item(key = "tags") {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    IosSectionHeader(title = "标签")
                    IosGroupedCard(contentPadding = PaddingValues(14.dp)) {
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            tags.forEach { tag ->
                                val raw = TodoFormatting.parseColorHex(tag.colorHex, colors.accent)
                                val adapted = TodoFormatting.adaptTagColorForTheme(raw, colors.isDark)
                                val selected = tag.id in state.selectedTagIds
                                Surface(
                                    onClick = { viewModel.toggleTag(tag.id) },
                                    shape = RoundedCornerShape(999.dp),
                                    color = if (selected) adapted.copy(alpha = if (colors.isDark) 0.28f else 0.16f) else colors.inputFill,
                                    border = BorderStroke(
                                        width = if (selected) 1.dp else 0.5.dp,
                                        color = if (selected) adapted else colors.hairline,
                                    ),
                                ) {
                                    Row(
                                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    ) {
                                        Box(
                                            modifier = Modifier
                                                .size(8.dp)
                                                .clip(CircleShape)
                                                .background(adapted),
                                        )
                                        Text(
                                            text = tag.name,
                                            style = MaterialTheme.typography.labelMedium,
                                            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                                            color = if (selected && !colors.isDark) adapted else colors.textPrimary,
                                        )
                                    }
                                }
                            }
                            Surface(
                                onClick = { showCreateTagDialog = true },
                                shape = RoundedCornerShape(999.dp),
                                color = Color.Transparent,
                                border = BorderStroke(0.5.dp, colors.divider),
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                                ) {
                                    Icon(
                                        imageVector = Icons.AutoMirrored.Rounded.Label,
                                        contentDescription = null,
                                        tint = colors.accent,
                                        modifier = Modifier.size(15.dp),
                                    )
                                    Text(
                                        text = "新建标签",
                                        style = MaterialTheme.typography.labelMedium,
                                        color = colors.accent,
                                    )
                                }
                            }
                        }
                    }
                }
            }

            // 7. Edit-mode Danger Zone Grouped Card
            if (state.isEditing) {
                item(key = "danger_zone") {
                    IosGroupedCard {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { viewModel.toggleArchive(onDone = onBack) }
                                .padding(horizontal = 16.dp, vertical = 14.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Icon(
                                imageVector = if (state.archived) Icons.Rounded.Unarchive else Icons.Rounded.Archive,
                                contentDescription = null,
                                tint = colors.accent,
                                modifier = Modifier.size(20.dp),
                            )
                            Text(
                                text = if (state.archived) "取消归档" else "归档此待办",
                                style = MaterialTheme.typography.bodyLarge,
                                color = colors.textPrimary,
                            )
                        }
                        IosInsetDivider(startIndent = 16.dp)
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { showDeleteConfirm = true }
                                .padding(horizontal = 16.dp, vertical = 14.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.DeleteOutline,
                                contentDescription = null,
                                tint = colors.danger,
                                modifier = Modifier.size(20.dp),
                            )
                            Text(
                                text = "删除待办",
                                style = MaterialTheme.typography.bodyLarge,
                                fontWeight = FontWeight.Medium,
                                color = colors.danger,
                            )
                        }
                    }
                }
            }

            item { Spacer(modifier = Modifier.height(16.dp)) }
        }
    }

    if (showDatePicker) {
        val initialMillis = state.date.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()
        val pickerState = rememberDatePickerState(initialSelectedDateMillis = initialMillis)
        DatePickerDialog(
            onDismissRequest = { showDatePicker = false },
            confirmButton = {
                TextButton(
                    onClick = {
                        pickerState.selectedDateMillis?.let { millis ->
                            val picked = Instant.ofEpochMilli(millis).atZone(ZoneOffset.UTC).toLocalDate()
                            viewModel.updateDate(picked)
                        }
                        showDatePicker = false
                    },
                ) {
                    Text("确定")
                }
            },
            dismissButton = {
                TextButton(onClick = { showDatePicker = false }) {
                    Text("取消")
                }
            },
        ) {
            DatePicker(state = pickerState)
        }
    }

    if (showTimePicker) {
        ResponsiveTimePickerDialog(
            title = "选择提醒时间",
            initialHour = state.time.hour,
            initialMinute = state.time.minute,
            onDismiss = { showTimePicker = false },
            onConfirm = { h, m ->
                viewModel.updateTime(h, m)
                showTimePicker = false
            },
        )
    }

    if (showCreateTagDialog) {
        CreateTagDialog(
            onDismiss = { showCreateTagDialog = false },
            onConfirm = { name, hex ->
                viewModel.createAndSelectTag(name, hex)
                showCreateTagDialog = false
            },
        )
    }

    if (showDeleteConfirm) {
        AlertDialog(
            onDismissRequest = { showDeleteConfirm = false },
            containerColor = colors.elevatedSurface,
            title = { Text("删除待办？") },
            text = { Text("将同时取消该待办尚未触发的所有闹钟提醒。", color = colors.textSecondary) },
            confirmButton = {
                Button(
                    onClick = {
                        showDeleteConfirm = false
                        viewModel.deleteTask(onDone = onBack)
                    },
                    shape = RoundedCornerShape(10.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = colors.danger,
                        contentColor = Color.White,
                    ),
                ) {
                    Text("确认删除")
                }
            },
            dismissButton = {
                TextButton(onClick = { showDeleteConfirm = false }) {
                    Text("取消")
                }
            },
        )
    }

    if (showDiscardConfirm) {
        AlertDialog(
            onDismissRequest = { showDiscardConfirm = false },
            containerColor = colors.elevatedSurface,
            title = { Text("放弃未保存的改动？") },
            text = { Text("当前编辑内容尚未保存，返回将会丢失修改。", color = colors.textSecondary) },
            confirmButton = {
                Button(
                    onClick = {
                        showDiscardConfirm = false
                        onBack()
                    },
                    shape = RoundedCornerShape(10.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = colors.danger,
                        contentColor = Color.White,
                    ),
                ) {
                    Text("放弃改动")
                }
            },
            dismissButton = {
                TextButton(onClick = { showDiscardConfirm = false }) {
                    Text("继续编辑")
                }
            },
        )
    }
}

@Composable
private fun ResponsiveTimePickerDialog(
    title: String,
    initialHour: Int,
    initialMinute: Int,
    onDismiss: () -> Unit,
    onConfirm: (hour: Int, minute: Int) -> Unit,
) {
    val colors = TodoTheme.colors
    val timeState = rememberTimePickerState(
        initialHour = initialHour,
        initialMinute = initialMinute,
        is24Hour = true,
    )
    var useKeyboardInput by remember { mutableStateOf(false) }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = colors.elevatedSurface,
        title = {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(title, style = MaterialTheme.typography.titleLarge)
                IconButton(onClick = { useKeyboardInput = !useKeyboardInput }) {
                    Icon(
                        imageVector = if (useKeyboardInput) Icons.Rounded.Schedule else Icons.Rounded.Keyboard,
                        contentDescription = if (useKeyboardInput) "切换表盘选择" else "切换键盘输入",
                        tint = colors.accent,
                    )
                }
            }
        },
        text = {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                contentAlignment = Alignment.Center,
            ) {
                if (useKeyboardInput) {
                    TimeInput(state = timeState)
                } else {
                    TimePicker(state = timeState)
                }
            }
        },
        confirmButton = {
            Button(
                onClick = { onConfirm(timeState.hour, timeState.minute) },
                shape = RoundedCornerShape(10.dp),
            ) {
                Text("确定")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("取消")
            }
        },
    )
}

@Composable
private fun EditorSelectPill(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
) {
    val colors = TodoTheme.colors
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(10.dp),
        color = if (selected) colors.accent else colors.inputFill,
        contentColor = if (selected) Color.White else colors.textPrimary,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelLarge,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
        )
    }
}

@Composable
private fun DateAndTimeRow(
    date: LocalDate,
    time: LocalTime,
    onPickDate: () -> Unit,
    onPickTime: () -> Unit,
    dateLabel: String = "日期",
    timeLabel: String = "时间",
) {
    val colors = TodoTheme.colors
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Surface(
            onClick = onPickDate,
            shape = RoundedCornerShape(12.dp),
            color = colors.inputFill,
            modifier = Modifier.weight(1.3f),
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(Icons.Rounded.CalendarToday, contentDescription = null, tint = colors.accent, modifier = Modifier.size(18.dp))
                Column(verticalArrangement = Arrangement.spacedBy(1.dp)) {
                    Text(
                        text = dateLabel,
                        style = MaterialTheme.typography.labelSmall,
                        color = colors.textSecondary,
                        maxLines = 1,
                    )
                    Text(
                        text = TodoFormatting.formatLocalDate(date),
                        style = MaterialTheme.typography.labelLarge.tnumTextStyle(),
                        color = colors.textPrimary,
                        maxLines = 1,
                    )
                }
            }
        }
        Surface(
            onClick = onPickTime,
            shape = RoundedCornerShape(12.dp),
            color = colors.inputFill,
            modifier = Modifier.weight(0.9f),
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(Icons.Rounded.AccessTime, contentDescription = null, tint = colors.accent, modifier = Modifier.size(18.dp))
                Column(verticalArrangement = Arrangement.spacedBy(1.dp)) {
                    Text(
                        text = timeLabel,
                        style = MaterialTheme.typography.labelSmall,
                        color = colors.textSecondary,
                        maxLines = 1,
                    )
                    Text(
                        text = "%02d:%02d".format(time.hour, time.minute),
                        style = MaterialTheme.typography.labelLarge.tnumTextStyle(),
                        color = colors.textPrimary,
                        maxLines = 1,
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun OnceScheduleSection(
    state: TaskEditorUiState,
    onPickDate: () -> Unit,
    onPickTime: () -> Unit,
    onQuickPreset: (LocalDate, LocalTime) -> Unit,
) {
    val colors = TodoTheme.colors
    DateAndTimeRow(state.date, state.time, onPickDate, onPickTime)
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        val today = LocalDate.now()
        listOf(
            "1 小时后" to {
                val target = ZonedDateTime.now().plusHours(1)
                onQuickPreset(target.toLocalDate(), LocalTime.of(target.hour, target.minute))
            },
            "今晚 20:00" to { onQuickPreset(today, LocalTime.of(20, 0)) },
            "明天 09:00" to { onQuickPreset(today.plusDays(1), LocalTime.of(9, 0)) },
        ).forEach { (label, action) ->
            Surface(
                onClick = action,
                shape = RoundedCornerShape(999.dp),
                color = colors.accentContainer.copy(alpha = 0.7f),
                contentColor = colors.onAccentContainer,
            ) {
                Text(
                    text = label,
                    style = MaterialTheme.typography.labelMedium.tnumTextStyle(),
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun RruleScheduleSection(
    state: TaskEditorUiState,
    onPickDate: () -> Unit,
    onPickTime: () -> Unit,
    onSelectFreq: (RruleFrequency) -> Unit,
    onUpdateIntervalText: (String) -> Unit,
    onUpdateInterval: (Int) -> Unit,
    onToggleWeekday: (RruleWeekday) -> Unit,
    onUpdateMonthDayText: (String) -> Unit,
    onUpdateMonthDay: (Int) -> Unit,
    onUpdateCountText: (String) -> Unit,
) {
    val colors = TodoTheme.colors
    DateAndTimeRow(state.date, state.time, onPickDate, onPickTime, dateLabel = "起始")

    IosSegmentedControl(
        options = RruleFrequency.entries,
        selectedOption = state.rruleFrequency,
        onSelect = onSelectFreq,
        labelProvider = { it.labelZh },
    )

    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(
            text = "重复间隔（${state.rruleFrequency.unitZh}）",
            style = MaterialTheme.typography.bodyMedium,
            color = colors.textPrimary,
        )
        IosNumericStepper(
            textValue = state.rruleIntervalText,
            onTextChange = onUpdateIntervalText,
            onDecrement = { onUpdateInterval(state.rruleInterval - 1) },
            onIncrement = { onUpdateInterval(state.rruleInterval + 1) },
            decrementEnabled = state.rruleInterval > 1,
            incrementEnabled = state.rruleInterval < 99,
            unitLabel = state.rruleFrequency.unitZh,
        )
    }

    if (state.rruleFrequency == RruleFrequency.WEEKLY) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            RruleWeekday.entries.forEach { day ->
                val selected = day in state.rruleWeekdays
                Surface(
                    onClick = { onToggleWeekday(day) },
                    shape = CircleShape,
                    color = if (selected) colors.accent else colors.inputFill,
                    contentColor = if (selected) Color.White else colors.textPrimary,
                    modifier = Modifier
                        .weight(1f)
                        .height(38.dp),
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Text(
                            text = day.labelZh,
                            style = MaterialTheme.typography.labelLarge,
                        )
                    }
                }
            }
        }
    }

    if (state.rruleFrequency == RruleFrequency.MONTHLY) {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            IosSegmentedControl(
                options = listOf(false, true),
                selectedOption = state.rruleMonthDay == -1,
                onSelect = { isLastDay ->
                    if (isLastDay) onUpdateMonthDay(-1) else onUpdateMonthDay(state.date.dayOfMonth)
                },
                labelProvider = { if (it) "每月最后一天" else "指定日期" },
            )
            if (state.rruleMonthDay != -1) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text = "每月第几天",
                        style = MaterialTheme.typography.bodyMedium,
                        color = colors.textPrimary,
                    )
                    IosNumericStepper(
                        textValue = state.rruleMonthDayText,
                        onTextChange = onUpdateMonthDayText,
                        onDecrement = { onUpdateMonthDay(state.rruleMonthDay - 1) },
                        onIncrement = { onUpdateMonthDay(state.rruleMonthDay + 1) },
                        decrementEnabled = state.rruleMonthDay > 1,
                        incrementEnabled = state.rruleMonthDay < 31,
                        unitLabel = "日",
                    )
                }
            }
        }
    }

    OutlinedTextField(
        value = state.rruleCountText,
        onValueChange = onUpdateCountText,
        label = { Text("总次数限制（可选，留空无限重复）") },
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Done),
        singleLine = true,
        shape = RoundedCornerShape(12.dp),
        colors = OutlinedTextFieldDefaults.colors(
            unfocusedContainerColor = colors.inputFill,
            focusedContainerColor = colors.inputFill,
            unfocusedBorderColor = Color.Transparent,
            focusedBorderColor = colors.accent,
        ),
        modifier = Modifier.fillMaxWidth(),
    )

    val zone = RecurrenceEngine.safeZoneId(state.timezone)
    val previewDueMs = ZonedDateTime.of(state.date, state.time, zone).toInstant().toEpochMilli()
    val humanSummary = TodoFormatting.formatRruleSummary(state.buildRruleString(), previewDueMs, zone)
    Surface(
        shape = RoundedCornerShape(10.dp),
        color = colors.accentContainer.copy(alpha = 0.6f),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Text(
            text = "重复规律：$humanSummary",
            style = MaterialTheme.typography.bodySmall.tnumTextStyle(),
            color = colors.onAccentContainer,
            fontWeight = FontWeight.Medium,
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun IntervalScheduleSection(
    state: TaskEditorUiState,
    onPickDate: () -> Unit,
    onPickTime: () -> Unit,
    onUpdateIntervalDaysText: (String) -> Unit,
    onUpdateIntervalDays: (Int) -> Unit,
) {
    val colors = TodoTheme.colors
    Text(
        text = "每次标记完成后，自动顺延指定天数生成下一次提醒（如换床单、浇花、换滤芯）。",
        style = MaterialTheme.typography.bodySmall,
        color = colors.textSecondary,
    )
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text("完成后每隔", style = MaterialTheme.typography.bodyMedium, color = colors.textPrimary)
        IosNumericStepper(
            textValue = state.intervalDaysText,
            onTextChange = onUpdateIntervalDaysText,
            onDecrement = { onUpdateIntervalDays(state.intervalDays - 1) },
            onIncrement = { onUpdateIntervalDays(state.intervalDays + 1) },
            decrementEnabled = state.intervalDays > 1,
            incrementEnabled = state.intervalDays < 365,
            unitLabel = "天",
        )
    }
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        listOf(3, 7, 14, 30).forEach { days ->
            EditorSelectPill(
                label = "${days} 天",
                selected = state.intervalDays == days,
                onClick = { onUpdateIntervalDays(days) },
            )
        }
    }
    DateAndTimeRow(state.date, state.time, onPickDate, onPickTime, dateLabel = "首次", timeLabel = "时刻")
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun TimerScheduleSection(
    state: TaskEditorUiState,
    onUpdateTimerMinutesText: (String) -> Unit,
    onUpdateTimerMinutes: (Int) -> Unit,
) {
    val colors = TodoTheme.colors
    Text(
        text = "计时模板不会自动触发，可在「计时」页一键开始倒计时。",
        style = MaterialTheme.typography.bodySmall,
        color = colors.textSecondary,
    )
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text("倒计时长", style = MaterialTheme.typography.bodyMedium, color = colors.textPrimary)
        IosNumericStepper(
            textValue = state.timerMinutesText,
            onTextChange = onUpdateTimerMinutesText,
            onDecrement = { onUpdateTimerMinutes(state.timerMinutes - 5) },
            onIncrement = { onUpdateTimerMinutes(state.timerMinutes + 5) },
            decrementEnabled = state.timerMinutes > 1,
            incrementEnabled = state.timerMinutes < 1440,
            unitLabel = "分钟",
        )
    }
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        listOf(5, 15, 25, 30, 45, 60).forEach { min ->
            EditorSelectPill(
                label = "${min} 分",
                selected = state.timerMinutes == min,
                onClick = { onUpdateTimerMinutes(min) },
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun DeadlineScheduleSection(
    state: TaskEditorUiState,
    onPickDate: () -> Unit,
    onPickTime: () -> Unit,
    onToggleLead: (Int) -> Unit,
) {
    val colors = TodoTheme.colors
    DateAndTimeRow(state.date, state.time, onPickDate, onPickTime, dateLabel = "截止")
    Text("提前预警提醒（可多选）", style = MaterialTheme.typography.labelLarge, color = colors.textPrimary)
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        listOf(
            4320 to "提前 3 天",
            1440 to "提前 1 天",
            120 to "提前 2 小时",
            30 to "提前 30 分钟",
        ).forEach { (minutes, label) ->
            EditorSelectPill(
                label = label,
                selected = minutes in state.leadReminders,
                onClick = { onToggleLead(minutes) },
            )
        }
    }
}

@Composable
private fun LunarScheduleSection(
    state: TaskEditorUiState,
    onSelectMonth: (Int) -> Unit,
    onSelectDay: (Int) -> Unit,
    onToggleLeap: (Boolean) -> Unit,
    onPickTime: () -> Unit,
) {
    val colors = TodoTheme.colors
    var showMonthDialog by remember { mutableStateOf(false) }
    var showDayDialog by remember { mutableStateOf(false) }

    val monthLabel = TodoFormatting.LUNAR_MONTH_NAMES.getOrElse(state.lunarMonth - 1) { "正月" }
    val dayLabel = TodoFormatting.LUNAR_DAY_NAMES.getOrElse(state.lunarDay - 1) { "初一" }

    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Surface(
            onClick = { showMonthDialog = true },
            shape = RoundedCornerShape(12.dp),
            color = colors.inputFill,
            modifier = Modifier.weight(1f),
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = "月份：${if (state.lunarIsLeap) "闰" else ""}$monthLabel",
                    style = MaterialTheme.typography.labelLarge,
                    color = colors.textPrimary,
                )
                Icon(Icons.Rounded.KeyboardArrowDown, contentDescription = null, tint = colors.textSecondary, modifier = Modifier.size(18.dp))
            }
        }
        Surface(
            onClick = { showDayDialog = true },
            shape = RoundedCornerShape(12.dp),
            color = colors.inputFill,
            modifier = Modifier.weight(1f),
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = "日期：$dayLabel",
                    style = MaterialTheme.typography.labelLarge,
                    color = colors.textPrimary,
                )
                Icon(Icons.Rounded.KeyboardArrowDown, contentDescription = null, tint = colors.textSecondary, modifier = Modifier.size(18.dp))
            }
        }
    }

    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text("闰月", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium, color = colors.textPrimary)
            Text(
                text = "若当年无此闰月自动回退常规月；小月自动顺延为廿九。",
                style = MaterialTheme.typography.bodySmall,
                color = colors.textSecondary,
            )
        }
        Switch(checked = state.lunarIsLeap, onCheckedChange = onToggleLeap)
    }

    Surface(
        onClick = onPickTime,
        shape = RoundedCornerShape(12.dp),
        color = colors.inputFill,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Icon(Icons.Rounded.AccessTime, contentDescription = null, tint = colors.accent, modifier = Modifier.size(17.dp))
            Text(
                text = "提醒时刻 ${"%02d:%02d".format(state.time.hour, state.time.minute)}",
                style = MaterialTheme.typography.labelLarge.tnumTextStyle(),
                color = colors.textPrimary,
            )
        }
    }

    val nextPreview = remember(state.lunarMonth, state.lunarDay, state.lunarIsLeap, state.time, state.timezone) {
        RecurrenceEngine.previewNextLunarDate(
            lunarMonth = state.lunarMonth,
            lunarDay = state.lunarDay,
            lunarIsLeap = state.lunarIsLeap,
            timeOfDayMinutes = state.timeOfDayMinutes,
            timezone = state.timezone,
            fromMs = System.currentTimeMillis(),
        )
    }
    if (nextPreview != null) {
        Surface(
            shape = RoundedCornerShape(10.dp),
            color = colors.accentContainer.copy(alpha = 0.6f),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(
                text = "下次公历日期：${TodoFormatting.formatLocalDate(nextPreview.toLocalDate())} ${"%02d:%02d".format(nextPreview.hour, nextPreview.minute)}",
                style = MaterialTheme.typography.bodySmall.tnumTextStyle(),
                color = colors.onAccentContainer,
                fontWeight = FontWeight.Medium,
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
            )
        }
    }

    if (showMonthDialog) {
        LunarGridPickerDialog(
            title = "选择农历月份",
            labels = TodoFormatting.LUNAR_MONTH_NAMES,
            selectedIndex = state.lunarMonth - 1,
            columns = 3,
            onSelect = { idx ->
                onSelectMonth(idx + 1)
                showMonthDialog = false
            },
            onDismiss = { showMonthDialog = false },
        )
    }

    if (showDayDialog) {
        LunarGridPickerDialog(
            title = "选择农历日期",
            labels = TodoFormatting.LUNAR_DAY_NAMES,
            selectedIndex = state.lunarDay - 1,
            columns = 5,
            onSelect = { idx ->
                onSelectDay(idx + 1)
                showDayDialog = false
            },
            onDismiss = { showDayDialog = false },
        )
    }
}

@Composable
private fun LunarGridPickerDialog(
    title: String,
    labels: List<String>,
    selectedIndex: Int,
    columns: Int,
    onSelect: (Int) -> Unit,
    onDismiss: () -> Unit,
) {
    val colors = TodoTheme.colors
    val rows = remember(labels, columns) { labels.withIndex().toList().chunked(columns) }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = colors.elevatedSurface,
        title = { Text(title, style = MaterialTheme.typography.titleLarge) },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                rows.forEach { rowItems ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        rowItems.forEach { (idx, label) ->
                            val isSelected = idx == selectedIndex
                            Surface(
                                onClick = { onSelect(idx) },
                                shape = RoundedCornerShape(10.dp),
                                color = if (isSelected) colors.accent else colors.inputFill,
                                contentColor = if (isSelected) Color.White else colors.textPrimary,
                                modifier = Modifier.weight(1f),
                            ) {
                                Text(
                                    text = label,
                                    style = MaterialTheme.typography.labelLarge,
                                    textAlign = TextAlign.Center,
                                    modifier = Modifier.padding(vertical = 10.dp),
                                )
                            }
                        }
                        repeat(columns - rowItems.size) {
                            Spacer(modifier = Modifier.weight(1f))
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text("关闭")
            }
        },
    )
}

@Composable
private fun WorkdayScheduleSection(
    state: TaskEditorUiState,
    onPickTime: () -> Unit,
) {
    val colors = TodoTheme.colors
    Surface(
        onClick = onPickTime,
        shape = RoundedCornerShape(12.dp),
        color = colors.inputFill,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Icon(Icons.Rounded.AccessTime, contentDescription = null, tint = colors.accent, modifier = Modifier.size(17.dp))
            Text(
                text = "工作日提醒时刻 ${"%02d:%02d".format(state.time.hour, state.time.minute)}",
                style = MaterialTheme.typography.labelLarge.tnumTextStyle(),
                color = colors.textPrimary,
            )
        }
    }
    Text(
        text = "自动跳过法定节假日，包含调休补班日（内置 2026–2027 年放假与调休安排）。",
        style = MaterialTheme.typography.bodySmall,
        color = colors.textSecondary,
    )
}
