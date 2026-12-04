package com.todoassistant.ui.timer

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
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.todoassistant.domain.AckMode
import com.todoassistant.domain.Task
import com.todoassistant.domain.TimerEmojiGuesser
import com.todoassistant.ui.common.rememberTodoHaptics
import com.todoassistant.ui.components.IosNumericStepper
import com.todoassistant.ui.components.IosSegmentedControl
import com.todoassistant.ui.theme.TodoTheme

private val TIMER_EMOJIS = listOf("⏱", "🧺", "🍚", "🍅", "☕", "🍳", "🧘", "💊", "🏃", "📚", "🚿", "🍵")
private val DURATION_PRESETS = listOf(5, 10, 15, 25, 30, 45, 60)

/**
 * T-D3 / S2-07 / Q2-06: Dedicated compact ModalBottomSheet for creating & editing timer templates.
 * - Uses `colors.canvas` background (Q2-06), removes auto-focus keyboard hijack, keeps single Save CTA,
 *   and integrates [TimerEmojiGuesser] auto-suggestion when user hasn't manually chosen an emoji.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun TimerTemplateSheet(
    editingTask: Task? = null,
    initialEmoji: String = "⏱",
    defaultAckMode: AckMode = AckMode.CONFIRM,
    onSave: (title: String, emoji: String, minutes: Int, ackMode: AckMode, notes: String) -> Unit,
    onDismiss: () -> Unit,
) {
    val colors = TodoTheme.colors
    val haptics = rememberTodoHaptics()
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)

    var title by remember(editingTask?.id) { mutableStateOf(editingTask?.title.orEmpty()) }
    var emoji by remember(editingTask?.id, initialEmoji) {
        mutableStateOf(
            TimerEmojiGuesser.guess(editingTask?.title.orEmpty(), initialEmoji),
        )
    }
    var userPickedEmoji by remember(editingTask?.id) {
        mutableStateOf(initialEmoji.isNotBlank() && initialEmoji != TimerEmojiGuesser.DEFAULT_EMOJI)
    }
    var minutes by remember(editingTask?.id) { mutableIntStateOf((editingTask?.timerMinutes ?: 25).coerceIn(1, 1440)) }
    var minutesText by remember(editingTask?.id) { mutableStateOf(minutes.toString()) }
    var ackMode by remember(editingTask?.id) { mutableStateOf(editingTask?.ackMode ?: defaultAckMode) }
    var notes by remember(editingTask?.id) { mutableStateOf(editingTask?.notes.orEmpty()) }
    var titleError by remember { mutableStateOf<String?>(null) }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = colors.canvas,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .imePadding()
                .navigationBarsPadding()
                .padding(horizontal = 20.dp)
                .padding(bottom = 22.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                TextButton(onClick = onDismiss) {
                    Text("取消", color = colors.textSecondary)
                }
                Text(
                    text = if (editingTask != null) "编辑计时模板" else "新建计时模板",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = colors.textPrimary,
                )
                Spacer(modifier = Modifier.size(48.dp))
            }

            // Emoji Selector
            LazyRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                contentPadding = PaddingValues(vertical = 2.dp),
            ) {
                items(TIMER_EMOJIS, key = { it }) { item ->
                    val selected = emoji == item
                    Surface(
                        onClick = {
                            haptics.segmentTick()
                            emoji = item
                            userPickedEmoji = true
                        },
                        shape = CircleShape,
                        color = if (selected) colors.accentContainer else colors.inputFill,
                        border = BorderStroke(
                            width = if (selected) 1.5.dp else 0.5.dp,
                            color = if (selected) colors.accent else colors.hairline,
                        ),
                        modifier = Modifier.size(44.dp),
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Text(text = item, fontSize = 20.sp)
                        }
                    }
                }
            }

            // Name
            OutlinedTextField(
                value = title,
                onValueChange = {
                    title = it
                    titleError = null
                    if (!userPickedEmoji) {
                        emoji = TimerEmojiGuesser.guess(it)
                    }
                },
                label = { Text("名称") },
                placeholder = { Text("例如：洗衣服 / 泡茶 / 番茄钟") },
                isError = titleError != null,
                supportingText = titleError?.let { msg -> { Text(msg) } },
                singleLine = true,
                shape = RoundedCornerShape(12.dp),
                colors = OutlinedTextFieldDefaults.colors(
                    unfocusedContainerColor = colors.inputFill,
                    focusedContainerColor = colors.inputFill,
                    unfocusedBorderColor = Color.Transparent,
                    focusedBorderColor = colors.accent,
                ),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next),
                modifier = Modifier.fillMaxWidth(),
            )

            // Duration Presets + Stepper
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "时长",
                        style = MaterialTheme.typography.labelLarge,
                        color = colors.textSecondary,
                    )
                    IosNumericStepper(
                        textValue = minutesText,
                        onTextChange = { raw ->
                            minutesText = raw
                            raw.toIntOrNull()?.let { v ->
                                if (v in 1..1440) minutes = v
                            }
                        },
                        onDecrement = {
                            val next = (minutes - 1).coerceAtLeast(1)
                            minutes = next
                            minutesText = next.toString()
                        },
                        onIncrement = {
                            val next = (minutes + 1).coerceAtMost(1440)
                            minutes = next
                            minutesText = next.toString()
                        },
                        onLongDecrement = {
                            val next = (minutes - 5).coerceAtLeast(1)
                            minutes = next
                            minutesText = next.toString()
                        },
                        onLongIncrement = {
                            val next = (minutes + 5).coerceAtMost(1440)
                            minutes = next
                            minutesText = next.toString()
                        },
                        unitLabel = "分钟",
                        decrementEnabled = minutes > 1,
                        incrementEnabled = minutes < 1440,
                    )
                }
                val parsedVal = minutesText.toIntOrNull()
                if (minutesText.isNotEmpty() && (parsedVal == null || parsedVal !in 1..1440)) {
                    Text(
                        text = "请输入 1～1440 分钟之间的有效时长",
                        style = MaterialTheme.typography.labelSmall,
                        color = colors.danger,
                    )
                }

                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    DURATION_PRESETS.forEach { preset ->
                        val selected = minutes == preset
                        Surface(
                            onClick = {
                                haptics.segmentTick()
                                minutes = preset
                                minutesText = preset.toString()
                            },
                            shape = RoundedCornerShape(10.dp),
                            color = if (selected) colors.accent else colors.inputFill,
                        ) {
                            Text(
                                text = "$preset 分",
                                style = MaterialTheme.typography.labelLarge,
                                color = if (selected) colors.onAccent else colors.textPrimary,
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
                            )
                        }
                    }
                }
            }

            // Alert Mode
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = "到点提醒方式",
                    style = MaterialTheme.typography.labelLarge,
                    color = colors.textSecondary,
                )
                IosSegmentedControl(
                    options = AckMode.entries,
                    selectedOption = ackMode,
                    onSelect = { ackMode = it },
                    labelProvider = { it.labelZh },
                )
                val hint = when (ackMode) {
                    AckMode.NOTIFY -> "到点推送一条通知后自动完成"
                    AckMode.CONFIRM -> "到点持续提醒并支持超时催办，直到点击完成"
                    AckMode.ALARM -> "到点响铃并在锁屏弹出全屏提醒"
                }
                Text(
                    text = hint,
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.textSecondary,
                )
            }

            // Optional Notes
            OutlinedTextField(
                value = notes,
                onValueChange = { notes = it },
                label = { Text("备注（可选）") },
                minLines = 1,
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

            Button(
                onClick = {
                    val trimmed = title.trim()
                    if (trimmed.isEmpty()) {
                        haptics.reject()
                        titleError = "请输入计时名称"
                        return@Button
                    }
                    val safeMins = (minutesText.toIntOrNull() ?: minutes).coerceIn(1, 1440)
                    haptics.confirm()
                    onSave(trimmed, emoji, safeMins, ackMode, notes.trim())
                },
                shape = RoundedCornerShape(14.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = colors.accent,
                    contentColor = colors.onAccent,
                ),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(48.dp),
            ) {
                Text(if (editingTask != null) "保存修改" else "创建模板", style = MaterialTheme.typography.titleSmall)
            }
        }
    }
}
