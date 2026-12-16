package com.todoassistant.ui.detail

import androidx.compose.animation.animateContentSize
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
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Archive
import androidx.compose.material.icons.rounded.CalendarMonth
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.EventRepeat
import androidx.compose.material.icons.rounded.NotificationsActive
import androidx.compose.material.icons.rounded.Replay
import androidx.compose.material.icons.rounded.Schedule
import androidx.compose.material.icons.rounded.SkipNext
import androidx.compose.material.icons.rounded.Timer
import androidx.compose.material.icons.rounded.Unarchive
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalUriHandler
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.todoassistant.domain.AckMode
import com.todoassistant.domain.CalendarMode
import com.todoassistant.domain.OccurrenceState
import com.todoassistant.domain.ReminderStateMachine
import com.todoassistant.domain.TriggerType
import com.todoassistant.domain.presentation.PresentationAccent
import com.todoassistant.domain.presentation.PresentationActionKind
import com.todoassistant.domain.presentation.ReminderPresentation
import kotlinx.coroutines.delay
import kotlin.math.abs
import com.todoassistant.ui.common.rememberTodoHaptics
import com.todoassistant.ui.components.IosBadgePill
import com.todoassistant.ui.components.IosCircularCheckbox
import com.todoassistant.ui.components.IosGroupedCard
import com.todoassistant.ui.components.IosInsetDivider
import com.todoassistant.ui.components.RescheduleDateSheet
import com.todoassistant.ui.components.TagPill
import com.todoassistant.ui.components.TodoFormatting
import com.todoassistant.ui.theme.TodoTheme
import com.todoassistant.ui.theme.tnumTextStyle
import java.time.ZoneId

private val URL_REGEX = Regex("""https?://[^\s\u4e00-\u9fff]+""")

/**
 * T-D2 / `02-交互与易用性改造.md` §5:
 * Unified Task Detail Sheet shared by Today, Plan, Widgets, Notifications, and AI Assistant.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun TaskDetailSheet(
    occurrenceId: String,
    onDismiss: () -> Unit,
    onEditTask: (String) -> Unit,
    viewModel: TaskDetailViewModel = hiltViewModel(),
) {
    val detailFlow = remember(occurrenceId) { viewModel.observeDetail(occurrenceId) }
    val detail by detailFlow.collectAsStateWithLifecycle(initialValue = null)
    val colors = TodoTheme.colors
    val haptics = rememberTodoHaptics()
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var showRescheduleSheet by remember { mutableStateOf(false) }
    var showReopenSkippedConfirm by remember { mutableStateOf(false) }
    var notesExpanded by remember { mutableStateOf(false) }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = colors.canvas,
    ) {
        val data = detail
        if (data == null) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .navigationBarsPadding()
                    .padding(32.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = "任务不存在或已被删除",
                    style = MaterialTheme.typography.bodyMedium,
                    color = colors.textSecondary,
                )
            }
            return@ModalBottomSheet
        }

        val item = data.item
        val occ = item.occurrence
        val task = item.task
        val isTimer = task.triggerType == TriggerType.TIMER
        val isTerminal = occ.state.isTerminal
        val isSkipped = occ.state == OccurrenceState.SKIPPED
        val zone = remember { ZoneId.systemDefault() }
        val lifecycleOwner = LocalLifecycleOwner.current
        // U2-05: 1s live tick for active TIMER items paused automatically when Activity is stopped.
        val nowMs by produceState(
            initialValue = System.currentTimeMillis(),
            key1 = occ.id,
            key2 = isTimer,
            key3 = isTerminal,
        ) {
            value = System.currentTimeMillis()
            if (isTimer && !isTerminal) {
                lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                    while (true) {
                        value = System.currentTimeMillis()
                        delay(1_000L)
                    }
                }
            }
        }
        val presentation = remember(occ, task, nowMs) {
            ReminderPresentation.of(occ, task, nowMs, zone)
        }
        val effectiveMs = occ.snoozeUntilMs ?: occ.scheduledAtMs
        val isDueOrOverdue = effectiveMs != null && (effectiveMs <= nowMs || occ.state == OccurrenceState.FIRED || occ.state == OccurrenceState.MISSED)
        val tonightLabel = remember(nowMs / 60_000L, task.timezone) {
            ReminderStateMachine.tonightSnoozeLabel(nowMs, task.timezone)
        }

        // 01 §0: Status banner uses `presentation.accent` (not `indicatorAccent`) so upcoming ALARM shows red circle outline only.
        val statusBg = when (presentation.accent) {
            PresentationAccent.DANGER -> colors.dangerContainer
            PresentationAccent.WARNING -> colors.warningContainer
            PresentationAccent.ACCENT -> colors.accentContainer
            PresentationAccent.AI -> colors.aiAccentContainer
            PresentationAccent.SUCCESS -> colors.successContainer
            PresentationAccent.NEUTRAL -> colors.inputFill
        }
        val statusFg = when (presentation.accent) {
            PresentationAccent.DANGER -> colors.onDangerContainer
            PresentationAccent.WARNING -> colors.onWarningContainer
            PresentationAccent.ACCENT -> colors.onAccentContainer
            PresentationAccent.AI -> colors.onAiAccentContainer
            PresentationAccent.SUCCESS -> colors.onSuccessContainer
            PresentationAccent.NEUTRAL -> colors.textSecondary
        }

        val checkAccent = when {
            isTerminal -> colors.success
            presentation.indicatorAccent == PresentationAccent.DANGER -> colors.danger
            presentation.indicatorAccent == PresentationAccent.WARNING -> colors.warning
            presentation.indicatorAccent == PresentationAccent.ACCENT -> colors.accent
            else -> colors.textSecondary
        }

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding(),
        ) {
            // 1. Sticky Header: Status icon/checkbox + clickable title + "编辑" (T-D2 / Q2-06)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp)
                    .padding(bottom = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                if (isSkipped) {
                    // U2-16: Skipped occurrence shows SkipNext icon + confirm dialog before reopening
                    Surface(
                        onClick = {
                            haptics.contextClick()
                            showReopenSkippedConfirm = true
                        },
                        shape = CircleShape,
                        color = colors.inputFill,
                        modifier = Modifier.size(44.dp),
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(
                                imageVector = Icons.Rounded.SkipNext,
                                contentDescription = "已跳过，点按恢复",
                                tint = colors.textSecondary,
                                modifier = Modifier.size(20.dp),
                            )
                        }
                    }
                } else {
                    IosCircularCheckbox(
                        checked = occ.state == OccurrenceState.DONE,
                        accentColor = checkAccent,
                        contentDescriptionText = if (occ.state == OccurrenceState.DONE) "重新打开 ${task.title}" else "完成 ${task.title}",
                        onCheckedChange = {
                            if (isTerminal) {
                                haptics.contextClick()
                                viewModel.reopen(item)
                            } else {
                                haptics.confirm()
                                viewModel.markDone(item, onDismiss)
                            }
                        },
                    )
                }
                Text(
                    text = task.title,
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.SemiBold,
                    color = if (isTerminal) colors.textSecondary else colors.textPrimary,
                    textDecoration = if (occ.state == OccurrenceState.DONE) TextDecoration.LineThrough else TextDecoration.None,
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier
                        .weight(1f)
                        .clip(RoundedCornerShape(8.dp))
                        .clickable {
                            onDismiss()
                            onEditTask(task.id)
                        }
                        .padding(vertical = 4.dp),
                )
                TextButton(
                    onClick = {
                        onDismiss()
                        onEditTask(task.id)
                    },
                ) {
                    Icon(Icons.Rounded.Edit, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(modifier = Modifier.width(4.dp))
                    Text("编辑", fontWeight = FontWeight.SemiBold)
                }
            }

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 20.dp)
                    .padding(bottom = 24.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {

            // 2. Status Banner (Live Timer countdown/overtime or ReminderPresentation)
            Surface(
                shape = RoundedCornerShape(14.dp),
                color = statusBg,
                modifier = Modifier.fillMaxWidth(),
            ) {
                if (isTimer && !isTerminal && effectiveMs != null) {
                    val isOvertime = effectiveMs <= nowMs
                    val diffMs = abs(effectiveMs - nowMs)
                    val endTimeStr = TodoFormatting.formatEpochTime(effectiveMs, zone)
                    Row(
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Timer,
                            contentDescription = null,
                            tint = statusFg,
                            modifier = Modifier.size(22.dp),
                        )
                        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(
                                text = if (isOvertime) "已超时 ${TodoFormatting.formatCountdown(diffMs)}" else "剩余 ${TodoFormatting.formatCountdown(diffMs)}",
                                style = MaterialTheme.typography.titleLarge.tnumTextStyle(),
                                fontWeight = FontWeight.Bold,
                                color = statusFg,
                            )
                            Text(
                                text = if (isOvertime) "原定 $endTimeStr 结束 · 请确认完成或延时" else "将于 $endTimeStr 结束",
                                style = MaterialTheme.typography.labelMedium,
                                color = statusFg.copy(alpha = 0.85f),
                            )
                        }
                    }
                } else {
                    Row(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(
                            text = if (isSkipped) "本次已跳过" else presentation.subtitle.ifBlank { "待办事项" },
                            style = MaterialTheme.typography.labelLarge.tnumTextStyle(),
                            color = statusFg,
                            modifier = Modifier.weight(1f),
                        )
                        if (task.archived) {
                            IosBadgePill(
                                text = "已归档",
                                containerColor = colors.groupedSurface.copy(alpha = 0.7f),
                                contentColor = colors.textSecondary,
                            )
                        }
                    }
                }
            }

            // 3. Tags Row
            if (data.tags.isNotEmpty()) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    data.tags.forEach { tag -> TagPill(tag) }
                }
            }

            // 4. Schedule Info Card (U2-07: clean reminder summary + explicit calendar ownership copy)
            IosGroupedCard(
                containerColor = colors.groupedSurface,
                contentPadding = PaddingValues(vertical = 4.dp),
            ) {
                DetailInfoRow(
                    icon = Icons.Rounded.Schedule,
                    label = if (isTimer) "结束时间" else "时间",
                    value = effectiveMs?.let { TodoFormatting.formatEpochDateTime(it, zone) } ?: "未安排时间（收件箱）",
                )
                if (task.triggerType != TriggerType.ONCE && task.triggerType != TriggerType.INBOX) {
                    IosInsetDivider(startIndent = 44.dp)
                    DetailInfoRow(
                        icon = Icons.Rounded.EventRepeat,
                        label = "规则",
                        value = TodoFormatting.formatTaskScheduleSummary(task),
                    )
                }
                IosInsetDivider(startIndent = 44.dp)
                val maxCountLabel = if (task.nagPolicy.safeMaxCount <= 0) {
                    "不限次数"
                } else {
                    "最多 ${task.nagPolicy.safeMaxCount} 次"
                }
                val alertSummary = when (task.ackMode) {
                    AckMode.NOTIFY -> "仅通知（到点提醒一次）"
                    AckMode.CONFIRM -> "需确认\n每 ${task.nagPolicy.safeIntervalMinutes} 分钟催办 · $maxCountLabel"
                    AckMode.ALARM -> "强提醒（响铃 + 锁屏全屏）\n每 ${task.nagPolicy.safeIntervalMinutes} 分钟催办 · $maxCountLabel"
                }
                DetailInfoRow(
                    icon = Icons.Rounded.NotificationsActive,
                    label = "提醒",
                    value = alertSummary,
                )
                if (task.calendarMode != CalendarMode.OFF) {
                    IosInsetDivider(startIndent = 44.dp)
                    val calendarOwnershipCopy = when (task.calendarMode) {
                        CalendarMode.DISPLAY -> "仅展示 · 由待办助手负责提醒"
                        CalendarMode.REMIND -> "托管提醒 · 由系统日历负责提醒"
                        CalendarMode.OFF -> task.calendarMode.labelZh
                    }
                    DetailInfoRow(
                        icon = Icons.Rounded.CalendarMonth,
                        label = "系统日历",
                        value = calendarOwnershipCopy,
                    )
                }
            }

            // 5. Notes (expandable + clickable links)
            if (task.notes.isNotBlank()) {
                IosGroupedCard(
                    containerColor = colors.groupedSurface,
                    contentPadding = PaddingValues(14.dp),
                    modifier = Modifier.animateContentSize(),
                ) {
                    val uriHandler = LocalUriHandler.current
                    val annotatedNotes = remember(task.notes, colors.accent) {
                        buildAnnotatedString {
                            append(task.notes)
                            URL_REGEX.findAll(task.notes).forEach { match ->
                                addLink(
                                    url = LinkAnnotation.Url(
                                        url = match.value,
                                        linkInteractionListener = {
                                            runCatching { uriHandler.openUri(match.value) }
                                        },
                                    ),
                                    start = match.range.first,
                                    end = match.range.last + 1,
                                )
                                addStyle(
                                    style = SpanStyle(
                                        color = colors.accent,
                                        textDecoration = TextDecoration.Underline,
                                    ),
                                    start = match.range.first,
                                    end = match.range.last + 1,
                                )
                            }
                        }
                    }
                    Text(
                        text = "备注",
                        style = MaterialTheme.typography.labelMedium,
                        color = colors.textSecondary,
                    )
                    Spacer(modifier = Modifier.height(6.dp))
                    Text(
                        text = annotatedNotes,
                        style = MaterialTheme.typography.bodyMedium,
                        color = colors.textPrimary,
                        maxLines = if (notesExpanded) Int.MAX_VALUE else 4,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.clickable { notesExpanded = !notesExpanded },
                    )
                    if (task.notes.length > 120) {
                        Text(
                            text = if (notesExpanded) "收起" else "展开全文",
                            style = MaterialTheme.typography.labelMedium,
                            color = colors.accent,
                            modifier = Modifier
                                .padding(top = 6.dp)
                                .clickable { notesExpanded = !notesExpanded },
                        )
                    }
                }
            }

            // 6. Interactive Subtasks
            if (task.subtasks.isNotEmpty()) {
                val doneCount = task.subtasks.count { it.done }
                IosGroupedCard(
                    containerColor = colors.groupedSurface,
                    contentPadding = PaddingValues(vertical = 8.dp),
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 14.dp, vertical = 4.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = "子任务",
                            style = MaterialTheme.typography.labelLarge,
                            color = colors.textSecondary,
                        )
                        IosBadgePill(
                            text = "$doneCount/${task.subtasks.size}",
                            containerColor = if (doneCount == task.subtasks.size) colors.successContainer else colors.inputFill,
                            contentColor = if (doneCount == task.subtasks.size) colors.onSuccessContainer else colors.textSecondary,
                        )
                    }
                    task.subtasks.forEachIndexed { idx, sub ->
                        if (idx > 0) IosInsetDivider(startIndent = 52.dp)
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    haptics.confirm()
                                    viewModel.toggleSubtask(task.id, sub.id)
                                }
                                .padding(horizontal = 4.dp, vertical = 2.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            IosCircularCheckbox(
                                checked = sub.done,
                                onCheckedChange = {
                                    haptics.confirm()
                                    viewModel.toggleSubtask(task.id, sub.id)
                                },
                            )
                            Text(
                                text = sub.title,
                                style = MaterialTheme.typography.bodyMedium,
                                color = if (sub.done) colors.textTertiary else colors.textPrimary,
                                textDecoration = if (sub.done) TextDecoration.LineThrough else TextDecoration.None,
                                modifier = Modifier.weight(1f),
                            )
                        }
                    }
                }
            }

            // 7. Primary Actions (dedicated TIMER branch per U2-05 + skipped confirm per U2-16)
            if (isTerminal) {
                Button(
                    onClick = {
                        haptics.contextClick()
                        if (isSkipped) {
                            showReopenSkippedConfirm = true
                        } else {
                            viewModel.reopen(item)
                        }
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
                    Icon(Icons.Rounded.Replay, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(if (isSkipped) "恢复本次任务" else "重新打开", style = MaterialTheme.typography.titleSmall)
                }
            } else if (isTimer) {
                val isOvertime = presentation.kind == com.todoassistant.domain.presentation.PresentationKind.TIMER_OVERTIME ||
                    (effectiveMs != null && effectiveMs <= nowMs)
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (isOvertime) {
                        FilledTonalButton(
                            onClick = {
                                haptics.contextClick()
                                viewModel.extendTimerMinutes(item, 5, onDismiss)
                            },
                            shape = RoundedCornerShape(14.dp),
                            contentPadding = PaddingValues(horizontal = 8.dp),
                            colors = ButtonDefaults.filledTonalButtonColors(
                                containerColor = colors.inputFill,
                                contentColor = colors.textPrimary,
                            ),
                            modifier = Modifier
                                .weight(1f)
                                .height(48.dp),
                        ) {
                            Text("+5 分钟", style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold)
                        }
                        FilledTonalButton(
                            onClick = {
                                haptics.contextClick()
                                viewModel.extendTimerMinutes(item, 10, onDismiss)
                            },
                            shape = RoundedCornerShape(14.dp),
                            contentPadding = PaddingValues(horizontal = 8.dp),
                            colors = ButtonDefaults.filledTonalButtonColors(
                                containerColor = colors.inputFill,
                                contentColor = colors.textPrimary,
                            ),
                            modifier = Modifier
                                .weight(1f)
                                .height(48.dp),
                        ) {
                            Text("+10 分钟", style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold)
                        }
                    } else {
                        FilledTonalButton(
                            onClick = {
                                haptics.contextClick()
                                viewModel.extendTimerMinutes(item, 10, onDismiss)
                            },
                            shape = RoundedCornerShape(14.dp),
                            colors = ButtonDefaults.filledTonalButtonColors(
                                containerColor = colors.inputFill,
                                contentColor = colors.textPrimary,
                            ),
                            modifier = Modifier
                                .weight(1f)
                                .height(48.dp),
                        ) {
                            Text("+10 分钟", style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold)
                        }
                    }
                    Button(
                        onClick = {
                            haptics.confirm()
                            viewModel.markDone(item, onDismiss)
                        },
                        shape = RoundedCornerShape(14.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = if (isOvertime) colors.danger else colors.accent,
                            contentColor = colors.onAccent,
                        ),
                        modifier = Modifier
                            .weight(1.2f)
                            .height(48.dp),
                    ) {
                        Icon(Icons.Rounded.Check, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(modifier = Modifier.width(4.dp))
                        Text("完成", style = MaterialTheme.typography.titleSmall)
                    }
                }
                OutlinedButton(
                    onClick = {
                        haptics.contextClick()
                        viewModel.markSkipped(item, onDismiss)
                    },
                    shape = RoundedCornerShape(12.dp),
                    border = BorderStroke(0.5.dp, colors.hairline),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text("取消计时", color = colors.textSecondary)
                }
            } else {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Button(
                        onClick = {
                            haptics.confirm()
                            viewModel.markDone(item, onDismiss)
                        },
                        shape = RoundedCornerShape(14.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = colors.accent,
                            contentColor = colors.onAccent,
                        ),
                        modifier = Modifier
                            .weight(1.4f)
                            .height(48.dp),
                    ) {
                        Icon(Icons.Rounded.Check, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("完成", style = MaterialTheme.typography.titleSmall)
                    }
                    FilledTonalButton(
                        onClick = {
                            haptics.contextClick()
                            viewModel.markSkipped(item, onDismiss)
                        },
                        shape = RoundedCornerShape(14.dp),
                        colors = ButtonDefaults.filledTonalButtonColors(
                            containerColor = colors.inputFill,
                            contentColor = colors.textPrimary,
                        ),
                        modifier = Modifier
                            .weight(1f)
                            .height(48.dp),
                    ) {
                        Icon(Icons.Rounded.SkipNext, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(modifier = Modifier.width(4.dp))
                        Text("跳过本次", style = MaterialTheme.typography.labelLarge)
                    }
                }

                // 8. Time Actions (U-03 / U2-07: inline quick snooze + "改到…")
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (isDueOrOverdue) {
                        DetailActionChip("10 分钟后") {
                            haptics.contextClick()
                            viewModel.snoozeMinutes(item, 10, onDismiss)
                        }
                        DetailActionChip("1 小时后") {
                            haptics.contextClick()
                            viewModel.snoozeMinutes(item, 60, onDismiss)
                        }
                        DetailActionChip(tonightLabel) {
                            haptics.contextClick()
                            viewModel.snoozeTonight(item, onDismiss)
                        }
                    }
                    DetailActionChip(if (task.triggerType == TriggerType.INBOX) "安排时间…" else "改到…") {
                        haptics.segmentTick()
                        showRescheduleSheet = true
                    }
                }
            }

            // 9. Danger Zone: Archive & Delete (both Undo-backed!)
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                OutlinedButton(
                    onClick = {
                        haptics.contextClick()
                        viewModel.archiveTask(item, onDismiss)
                    },
                    shape = RoundedCornerShape(12.dp),
                    border = BorderStroke(0.5.dp, colors.hairline),
                    modifier = Modifier.weight(1f),
                ) {
                    Icon(
                        imageVector = if (task.archived) Icons.Rounded.Unarchive else Icons.Rounded.Archive,
                        contentDescription = null,
                        tint = colors.textSecondary,
                        modifier = Modifier.size(17.dp),
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = if (task.archived) "取消归档" else "归档",
                        color = colors.textSecondary,
                    )
                }
                OutlinedButton(
                    onClick = {
                        haptics.reject()
                        viewModel.deleteTask(item, onDismiss)
                    },
                    shape = RoundedCornerShape(12.dp),
                    border = BorderStroke(0.5.dp, colors.danger.copy(alpha = 0.35f)),
                    modifier = Modifier.weight(1f),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.DeleteOutline,
                        contentDescription = null,
                        tint = colors.danger,
                        modifier = Modifier.size(17.dp),
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("删除", color = colors.danger)
                }
            }
            }
        }
    }

    if (showReopenSkippedConfirm) {
        val currentItem = detail?.item
        if (currentItem != null) {
            AlertDialog(
                onDismissRequest = { showReopenSkippedConfirm = false },
                containerColor = colors.elevatedSurface,
                title = { Text("恢复本次任务？", color = colors.textPrimary) },
                text = { Text("将「${currentItem.task.title}」从已跳过恢复为待办状态。", color = colors.textSecondary) },
                confirmButton = {
                    TextButton(
                        onClick = {
                            showReopenSkippedConfirm = false
                            viewModel.reopen(currentItem)
                        },
                    ) {
                        Text("恢复", color = colors.accent, fontWeight = FontWeight.SemiBold)
                    }
                },
                dismissButton = {
                    TextButton(onClick = { showReopenSkippedConfirm = false }) {
                        Text("取消", color = colors.textSecondary)
                    }
                },
            )
        }
    }

    if (showRescheduleSheet) {
        val currentItem = detail?.item
        if (currentItem != null) {
            RescheduleDateSheet(
                title = if (currentItem.task.triggerType == TriggerType.INBOX) "安排时间" else "改到何时",
                initialDateTimeMs = currentItem.occurrence.snoozeUntilMs ?: currentItem.occurrence.scheduledAtMs,
                onSelectEpochMs = { targetMs, label ->
                    showRescheduleSheet = false
                    viewModel.rescheduleTo(currentItem, targetMs, label, onDismiss)
                },
                onDismiss = { showRescheduleSheet = false },
            )
        }
    }
}

@Composable
private fun DetailInfoRow(
    icon: ImageVector,
    label: String,
    value: String,
) {
    val colors = TodoTheme.colors
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 14.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = colors.accent,
            modifier = Modifier.size(18.dp),
        )
        Text(
            text = label,
            style = MaterialTheme.typography.bodySmall,
            color = colors.textSecondary,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.widthIn(min = 56.dp, max = 92.dp),
        )
        Text(
            text = value,
            style = MaterialTheme.typography.bodyMedium.tnumTextStyle(),
            color = colors.textPrimary,
            modifier = Modifier.weight(1f),
        )
    }
}

@Composable
private fun DetailActionChip(
    label: String,
    onClick: () -> Unit,
) {
    val colors = TodoTheme.colors
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(10.dp),
        color = colors.inputFill,
        border = BorderStroke(0.5.dp, colors.hairline),
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelLarge,
            color = colors.textPrimary,
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
        )
    }
}
