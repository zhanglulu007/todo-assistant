package com.todoassistant.ui.editor

import androidx.compose.foundation.background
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.Label
import androidx.compose.material.icons.rounded.AccessTime
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Archive
import androidx.compose.material.icons.rounded.CalendarToday
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Unarchive
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DatePicker
import androidx.compose.material3.DatePickerDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.InputChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TimePicker
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.rememberDatePickerState
import androidx.compose.material3.rememberTimePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.todoassistant.domain.AckMode
import com.todoassistant.domain.CalendarMode
import com.todoassistant.domain.RecurrenceEngine
import com.todoassistant.domain.TriggerType
import com.todoassistant.ui.components.CreateTagDialog
import com.todoassistant.ui.components.TodoFormatting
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

    var showDatePicker by remember { mutableStateOf(false) }
    var showTimePicker by remember { mutableStateOf(false) }
    var showCreateTagDialog by remember { mutableStateOf(false) }
    var showDeleteConfirm by remember { mutableStateOf(false) }
    var newSubtaskText by remember { mutableStateOf("") }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(if (state.isEditing) "编辑待办" else "新建待办") },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = "返回")
                    }
                },
                actions = {
                    Button(
                        onClick = { viewModel.save(onSuccess = onBack) },
                        enabled = !state.isSaving && !state.isLoading,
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
                CircularProgressIndicator()
            }
            return@Scaffold
        }

        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            // 1. Title & Notes
            item(key = "basic_info") {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    OutlinedTextField(
                        value = state.title,
                        onValueChange = viewModel::updateTitle,
                        label = { Text("待办标题 *") },
                        placeholder = { Text("例如：周五交周报 / 换床单 / 妈妈农历生日") },
                        isError = state.errorMessage != null,
                        supportingText = state.errorMessage?.let { msg -> { Text(msg) } },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = state.notes,
                        onValueChange = viewModel::updateNotes,
                        label = { Text("备注（可选）") },
                        minLines = 2,
                        maxLines = 4,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }

            // 2. Trigger Type Selector (all 8 types)
            item(key = "trigger_type") {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    EditorSectionTitle("提醒类型")
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        TriggerType.entries.forEach { type ->
                            FilterChip(
                                selected = state.triggerType == type,
                                onClick = { viewModel.selectTriggerType(type) },
                                label = { Text(type.labelZh) },
                            )
                        }
                    }
                }
            }

            // 3. Tailored Schedule Card per Trigger Type
            item(key = "schedule_config") {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                    ),
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        when (state.triggerType) {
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
                                onUpdateInterval = viewModel::updateRruleInterval,
                                onToggleWeekday = viewModel::toggleRruleWeekday,
                                onUpdateMonthDay = viewModel::updateRruleMonthDay,
                                onUpdateCountText = viewModel::updateRruleCountText,
                            )

                            TriggerType.INTERVAL -> IntervalScheduleSection(
                                state = state,
                                onPickDate = { showDatePicker = true },
                                onPickTime = { showTimePicker = true },
                                onUpdateIntervalDays = viewModel::updateIntervalDays,
                            )

                            TriggerType.TIMER -> TimerScheduleSection(
                                state = state,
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
                                    text = "收件箱待办不设定提醒时间，不会触发闹钟，可随时在「全部 → 收件箱」中整理和安排时间。",
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                }
            }

            // 4. AckMode & Nag Policy (for non-inbox tasks)
            if (state.triggerType != TriggerType.INBOX) {
                item(key = "ack_mode") {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        EditorSectionTitle("提醒确认方式")
                        SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                            AckMode.entries.forEachIndexed { idx, mode ->
                                SegmentedButton(
                                    selected = state.ackMode == mode,
                                    onClick = { viewModel.selectAckMode(mode) },
                                    shape = SegmentedButtonDefaults.itemShape(idx, AckMode.entries.size),
                                    label = { Text(mode.labelZh) },
                                )
                            }
                        }

                        Text(
                            text = when (state.ackMode) {
                                AckMode.NOTIFY -> "到点发送一次提醒通知，不重复追提醒。"
                                AckMode.CONFIRM -> "未点「完成」或「稍后」时按间隔持续追提醒，确保不漏。"
                                AckMode.ALARM -> "到点弹出全屏强提醒并响铃震动，未确认将按间隔重复提醒。"
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )

                        if (state.ackMode == AckMode.CONFIRM || state.ackMode == AckMode.ALARM) {
                            Card(
                                modifier = Modifier.fillMaxWidth(),
                                colors = CardDefaults.cardColors(
                                    containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                                ),
                            ) {
                                Column(
                                    modifier = Modifier.padding(14.dp),
                                    verticalArrangement = Arrangement.spacedBy(10.dp),
                                ) {
                                    Text(
                                        text = "追提醒间隔（分钟）",
                                        style = MaterialTheme.typography.labelLarge,
                                    )
                                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        listOf(5, 10, 15, 30).forEach { min ->
                                            FilterChip(
                                                selected = state.nagIntervalMinutes == min,
                                                onClick = { viewModel.updateNagInterval(min) },
                                                label = { Text("${min} 分钟") },
                                            )
                                        }
                                    }

                                    Text(
                                        text = "最多提醒次数（含首次）",
                                        style = MaterialTheme.typography.labelLarge,
                                    )
                                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        listOf(3 to "3 次", 6 to "6 次", 10 to "10 次", 0 to "不限").forEach { (count, label) ->
                                            FilterChip(
                                                selected = state.nagMaxCount == count,
                                                onClick = { viewModel.updateNagMaxCount(count) },
                                                label = { Text(label) },
                                            )
                                        }
                                    }

                                    if (state.nagMaxCount == 0) {
                                        Text(
                                            text = "自动标记「已错过」宽限时长",
                                            style = MaterialTheme.typography.labelLarge,
                                        )
                                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                            listOf(60 to "60 分钟", 120 to "120 分钟", 0 to "永不自动错过").forEach { (grace, label) ->
                                                FilterChip(
                                                    selected = state.nagGraceMinutes == grace,
                                                    onClick = { viewModel.updateNagGrace(grace) },
                                                    label = { Text(label) },
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // 5. Calendar Mode (persisted for M3 CalendarContract)
            item(key = "calendar_mode") {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    EditorSectionTitle("系统日历同步（M3）")
                    SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                        CalendarMode.entries.forEachIndexed { idx, mode ->
                            SegmentedButton(
                                selected = state.calendarMode == mode,
                                onClick = { viewModel.selectCalendarMode(mode) },
                                shape = SegmentedButtonDefaults.itemShape(idx, CalendarMode.entries.size),
                                label = { Text(mode.labelZh) },
                            )
                        }
                    }
                }
            }

            // 6. Subtasks Editor
            item(key = "subtasks") {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    EditorSectionTitle("子任务 (${state.subtasks.size})")
                    state.subtasks.forEach { item ->
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Checkbox(
                                checked = item.done,
                                onCheckedChange = { viewModel.toggleSubtaskDraft(item.id) },
                            )
                            Text(
                                text = item.title,
                                style = MaterialTheme.typography.bodyMedium,
                                textDecoration = if (item.done) TextDecoration.LineThrough else TextDecoration.None,
                                modifier = Modifier.weight(1f),
                            )
                            IconButton(onClick = { viewModel.removeSubtaskDraft(item.id) }) {
                                Icon(Icons.Rounded.Close, contentDescription = "删除子任务", modifier = Modifier.size(18.dp))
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
                            placeholder = { Text("添加子任务…") },
                            singleLine = true,
                            modifier = Modifier.weight(1f),
                        )
                        OutlinedButton(
                            onClick = {
                                viewModel.addSubtask(newSubtaskText)
                                newSubtaskText = ""
                            },
                            enabled = newSubtaskText.isNotBlank(),
                        ) {
                            Icon(Icons.Rounded.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                            Text("添加")
                        }
                    }
                }
            }

            // 7. Tags Selector
            item(key = "tags") {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    EditorSectionTitle("标签")
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        tags.forEach { tag ->
                            val dotColor = TodoFormatting.parseColorHex(tag.colorHex)
                            FilterChip(
                                selected = tag.id in state.selectedTagIds,
                                onClick = { viewModel.toggleTag(tag.id) },
                                leadingIcon = {
                                    Box(
                                        modifier = Modifier
                                            .size(9.dp)
                                            .clip(CircleShape)
                                            .background(dotColor),
                                    )
                                },
                                label = { Text(tag.name) },
                            )
                        }
                        InputChip(
                            selected = false,
                            onClick = { showCreateTagDialog = true },
                            leadingIcon = {
                                Icon(Icons.AutoMirrored.Rounded.Label, contentDescription = null, modifier = Modifier.size(16.dp))
                            },
                            label = { Text("+ 新建标签") },
                        )
                    }
                }
            }

            // 8. Edit-mode Archive & Soft Delete
            if (state.isEditing) {
                item(key = "danger_zone") {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        HorizontalDivider()
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            OutlinedButton(
                                onClick = { viewModel.toggleArchive(onDone = onBack) },
                                modifier = Modifier.weight(1f),
                            ) {
                                Icon(
                                    imageVector = if (state.archived) Icons.Rounded.Unarchive else Icons.Rounded.Archive,
                                    contentDescription = null,
                                    modifier = Modifier.size(18.dp),
                                )
                                Spacer(modifier = Modifier.size(6.dp))
                                Text(if (state.archived) "取消归档" else "归档")
                            }
                            OutlinedButton(
                                onClick = { showDeleteConfirm = true },
                                colors = ButtonDefaults.outlinedButtonColors(
                                    contentColor = MaterialTheme.colorScheme.error,
                                ),
                                modifier = Modifier.weight(1f),
                            ) {
                                Icon(Icons.Rounded.DeleteOutline, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(modifier = Modifier.size(6.dp))
                                Text("删除待办")
                            }
                        }
                    }
                }
            }

            item { Spacer(modifier = Modifier.height(24.dp)) }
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
        val timeState = rememberTimePickerState(
            initialHour = state.time.hour,
            initialMinute = state.time.minute,
            is24Hour = true,
        )
        AlertDialog(
            onDismissRequest = { showTimePicker = false },
            title = { Text("选择提醒时间") },
            text = { TimePicker(state = timeState) },
            confirmButton = {
                TextButton(
                    onClick = {
                        viewModel.updateTime(timeState.hour, timeState.minute)
                        showTimePicker = false
                    },
                ) {
                    Text("确定")
                }
            },
            dismissButton = {
                TextButton(onClick = { showTimePicker = false }) {
                    Text("取消")
                }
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
            title = { Text("删除待办？") },
            text = { Text("将同时取消该待办尚未触发的所有闹钟提醒。") },
            confirmButton = {
                Button(
                    onClick = {
                        showDeleteConfirm = false
                        viewModel.deleteTask(onDone = onBack)
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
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
}

@Composable
private fun EditorSectionTitle(title: String) {
    Text(
        text = title,
        style = MaterialTheme.typography.labelLarge,
        color = MaterialTheme.colorScheme.primary,
        fontWeight = FontWeight.SemiBold,
    )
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
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        OutlinedButton(onClick = onPickDate, modifier = Modifier.weight(1.25f)) {
            Icon(Icons.Rounded.CalendarToday, contentDescription = null, modifier = Modifier.size(16.dp))
            Spacer(modifier = Modifier.size(6.dp))
            Text("$dateLabel ${TodoFormatting.formatLocalDate(date)}", style = MaterialTheme.typography.labelMedium)
        }
        OutlinedButton(onClick = onPickTime, modifier = Modifier.weight(0.85f)) {
            Icon(Icons.Rounded.AccessTime, contentDescription = null, modifier = Modifier.size(16.dp))
            Spacer(modifier = Modifier.size(6.dp))
            Text("$timeLabel ${"%02d:%02d".format(time.hour, time.minute)}", style = MaterialTheme.typography.labelMedium)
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
    DateAndTimeRow(state.date, state.time, onPickDate, onPickTime)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        val today = LocalDate.now()
        AssistChip(
            onClick = {
                val target = ZonedDateTime.now().plusHours(1)
                onQuickPreset(target.toLocalDate(), LocalTime.of(target.hour, target.minute))
            },
            label = { Text("1小时后") },
        )
        AssistChip(
            onClick = { onQuickPreset(today, LocalTime.of(20, 0)) },
            label = { Text("今晚 20:00") },
        )
        AssistChip(
            onClick = { onQuickPreset(today.plusDays(1), LocalTime.of(9, 0)) },
            label = { Text("明天 09:00") },
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun RruleScheduleSection(
    state: TaskEditorUiState,
    onPickDate: () -> Unit,
    onPickTime: () -> Unit,
    onSelectFreq: (RruleFrequency) -> Unit,
    onUpdateInterval: (Int) -> Unit,
    onToggleWeekday: (RruleWeekday) -> Unit,
    onUpdateMonthDay: (Int) -> Unit,
    onUpdateCountText: (String) -> Unit,
) {
    DateAndTimeRow(state.date, state.time, onPickDate, onPickTime, dateLabel = "起始")

    SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
        RruleFrequency.entries.forEachIndexed { idx, freq ->
            SegmentedButton(
                selected = state.rruleFrequency == freq,
                onClick = { onSelectFreq(freq) },
                shape = SegmentedButtonDefaults.itemShape(idx, RruleFrequency.entries.size),
                label = { Text(freq.labelZh) },
            )
        }
    }

    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text("每", style = MaterialTheme.typography.bodyMedium)
        OutlinedTextField(
            value = state.rruleInterval.toString(),
            onValueChange = { raw -> raw.toIntOrNull()?.let(onUpdateInterval) },
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            singleLine = true,
            modifier = Modifier.weight(0.35f),
        )
        Text("${state.rruleFrequency.unitZh}重复一次", style = MaterialTheme.typography.bodyMedium)
        Spacer(modifier = Modifier.weight(0.4f))
    }

    if (state.rruleFrequency == RruleFrequency.WEEKLY) {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            RruleWeekday.entries.forEach { day ->
                FilterChip(
                    selected = day in state.rruleWeekdays,
                    onClick = { onToggleWeekday(day) },
                    label = { Text(day.labelZh) },
                )
            }
        }
    }

    if (state.rruleFrequency == RruleFrequency.MONTHLY) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            FilterChip(
                selected = state.rruleMonthDay != -1,
                onClick = { onUpdateMonthDay(state.date.dayOfMonth) },
                label = { Text("指定日期") },
            )
            FilterChip(
                selected = state.rruleMonthDay == -1,
                onClick = { onUpdateMonthDay(-1) },
                label = { Text("每月最后一天") },
            )
            if (state.rruleMonthDay != -1) {
                OutlinedTextField(
                    value = state.rruleMonthDay.toString(),
                    onValueChange = { raw -> raw.toIntOrNull()?.let(onUpdateMonthDay) },
                    suffix = { Text("日") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    singleLine = true,
                    modifier = Modifier.weight(1f),
                )
            }
        }
    }

    OutlinedTextField(
        value = state.rruleCountText,
        onValueChange = onUpdateCountText,
        label = { Text("总次数限制（可选，留空表示无限重复）") },
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
        singleLine = true,
        modifier = Modifier.fillMaxWidth(),
    )

    Text(
        text = "RFC 5545 规则：${state.buildRruleString()}",
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun IntervalScheduleSection(
    state: TaskEditorUiState,
    onPickDate: () -> Unit,
    onPickTime: () -> Unit,
    onUpdateIntervalDays: (Int) -> Unit,
) {
    Text(
        text = "每次标记完成后，自动顺延指定天数生成下一次提醒（例如换床单、浇花、换滤芯）。",
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text("完成后每隔", style = MaterialTheme.typography.bodyMedium)
        OutlinedTextField(
            value = state.intervalDays.toString(),
            onValueChange = { raw -> raw.toIntOrNull()?.let(onUpdateIntervalDays) },
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            singleLine = true,
            modifier = Modifier.weight(0.4f),
        )
        Text("天提醒", style = MaterialTheme.typography.bodyMedium)
        Spacer(modifier = Modifier.weight(0.3f))
    }
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        listOf(3, 7, 14, 30).forEach { days ->
            FilterChip(
                selected = state.intervalDays == days,
                onClick = { onUpdateIntervalDays(days) },
                label = { Text("${days} 天") },
            )
        }
    }
    DateAndTimeRow(state.date, state.time, onPickDate, onPickTime, dateLabel = "首次", timeLabel = "时刻")
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun TimerScheduleSection(
    state: TaskEditorUiState,
    onUpdateTimerMinutes: (Int) -> Unit,
) {
    Text(
        text = "计时模板不会自动触发，可在「计时」标签页一键开始倒计时。",
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text("倒计时长", style = MaterialTheme.typography.bodyMedium)
        OutlinedTextField(
            value = state.timerMinutes.toString(),
            onValueChange = { raw -> raw.toIntOrNull()?.let(onUpdateTimerMinutes) },
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            suffix = { Text("分钟") },
            singleLine = true,
            modifier = Modifier.weight(1f),
        )
    }
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        listOf(15, 25, 30, 45, 60).forEach { min ->
            FilterChip(
                selected = state.timerMinutes == min,
                onClick = { onUpdateTimerMinutes(min) },
                label = { Text("${min} 分") },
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
    DateAndTimeRow(state.date, state.time, onPickDate, onPickTime, dateLabel = "截止")
    Text("提前预警提醒（可多选）", style = MaterialTheme.typography.labelLarge)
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
            FilterChip(
                selected = minutes in state.leadReminders,
                onClick = { onToggleLead(minutes) },
                label = { Text(label) },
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
    Text("农历月份", style = MaterialTheme.typography.labelLarge)
    LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        items((1..12).toList()) { month ->
            FilterChip(
                selected = state.lunarMonth == month,
                onClick = { onSelectMonth(month) },
                label = { Text(TodoFormatting.LUNAR_MONTH_NAMES[month - 1]) },
            )
        }
    }

    Text("农历日期", style = MaterialTheme.typography.labelLarge)
    LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        items((1..30).toList()) { day ->
            FilterChip(
                selected = state.lunarDay == day,
                onClick = { onSelectDay(day) },
                label = { Text(TodoFormatting.LUNAR_DAY_NAMES[day - 1]) },
            )
        }
    }

    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text("闰月", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
            Text(
                text = "若当年无此闰月自动回退至常规月份；小月（29天）自动顺延为廿九。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Switch(checked = state.lunarIsLeap, onCheckedChange = onToggleLeap)
    }

    OutlinedButton(onClick = onPickTime) {
        Icon(Icons.Rounded.AccessTime, contentDescription = null, modifier = Modifier.size(16.dp))
        Spacer(modifier = Modifier.size(6.dp))
        Text("提醒时刻 ${"%02d:%02d".format(state.time.hour, state.time.minute)}")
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
        Text(
            text = "下次公历日期预览：${TodoFormatting.formatLocalDate(nextPreview.toLocalDate())} ${"%02d:%02d".format(nextPreview.hour, nextPreview.minute)}",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.primary,
            fontWeight = FontWeight.Medium,
        )
    }
}

@Composable
private fun WorkdayScheduleSection(
    state: TaskEditorUiState,
    onPickTime: () -> Unit,
) {
    OutlinedButton(onClick = onPickTime) {
        Icon(Icons.Rounded.AccessTime, contentDescription = null, modifier = Modifier.size(16.dp))
        Spacer(modifier = Modifier.size(6.dp))
        Text("工作日提醒时刻 ${"%02d:%02d".format(state.time.hour, state.time.minute)}")
    }
    Text(
        text = "自动跳过法定节假日，包含调休补班日（内置 2026–2027 年国务院放假与调休安排）。",
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}
