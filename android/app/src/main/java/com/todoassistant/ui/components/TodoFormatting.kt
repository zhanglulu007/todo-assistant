package com.todoassistant.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.MoreHoriz
import androidx.compose.material.icons.rounded.Timer
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.nlf.calendar.Solar
import com.todoassistant.domain.AckMode
import com.todoassistant.domain.OccurrenceWithTask
import com.todoassistant.domain.Tag
import com.todoassistant.domain.Task
import com.todoassistant.domain.TriggerType
import com.todoassistant.ui.common.rememberTodoHaptics
import com.todoassistant.ui.theme.TodoTheme
import com.todoassistant.ui.theme.tnumTextStyle
import kotlinx.coroutines.delay
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

object TodoFormatting {

    val LUNAR_MONTH_NAMES = listOf(
        "正月", "二月", "三月", "四月", "五月", "六月",
        "七月", "八月", "九月", "十月", "冬月", "腊月",
    )

    val LUNAR_DAY_NAMES = listOf(
        "初一", "初二", "初三", "初四", "初五", "初六", "初七", "初八", "初九", "初十",
        "十一", "十二", "十三", "十四", "十五", "十六", "十七", "十八", "十九", "二十",
        "廿一", "廿二", "廿三", "廿四", "廿五", "廿六", "廿七", "廿八", "廿九", "三十",
    )

    // 8 soft iOS-inspired semantic colors (Blue, Indigo, Green, Orange, Red, Teal, Pink, Gray)
    val TAG_COLOR_PALETTE = listOf(
        "#007AFF",
        "#5856D6",
        "#34C759",
        "#FF9500",
        "#FF3B30",
        "#30B0C7",
        "#FF2D55",
        "#8E8E93",
    )

    val TAG_COLOR_LABELS = listOf(
        "蓝色",
        "靛蓝",
        "绿色",
        "橙色",
        "红色",
        "青色",
        "粉色",
        "灰色",
    )

    private val shortTimeFmt = DateTimeFormatter.ofPattern("HH:mm")
    private val monthDayTimeFmt = DateTimeFormatter.ofPattern("M月d日 HH:mm")
    private val fullDateFmt = DateTimeFormatter.ofPattern("yyyy年M月d日")

    fun formatSolarHeader(date: LocalDate): String {
        val weekday = when (date.dayOfWeek) {
            DayOfWeek.MONDAY -> "周一"
            DayOfWeek.TUESDAY -> "周二"
            DayOfWeek.WEDNESDAY -> "周三"
            DayOfWeek.THURSDAY -> "周四"
            DayOfWeek.FRIDAY -> "周五"
            DayOfWeek.SATURDAY -> "周六"
            DayOfWeek.SUNDAY -> "周日"
        }
        return "${date.monthValue}月${date.dayOfMonth}日 $weekday"
    }

    fun formatLunarHeader(date: LocalDate): String = runCatching {
        val lunar = Solar.fromYmd(date.year, date.monthValue, date.dayOfMonth).lunar
        "农历${lunar.yearInGanZhi}年 ${lunar.monthInChinese}月${lunar.dayInChinese}"
    }.getOrDefault("")

    /** W2-02: Compact lunar month+day only (`"冬月十二"`) for widgets and tight headers. */
    fun formatLunarMonthDay(date: LocalDate): String = runCatching {
        val lunar = Solar.fromYmd(date.year, date.monthValue, date.dayOfMonth).lunar
        "${lunar.monthInChinese}月${lunar.dayInChinese}"
    }.getOrDefault("")

    fun formatTimeOfDay(minutes: Int?): String {
        val clamped = (minutes ?: 540).coerceIn(0, 1439)
        return String.format(Locale.US, "%02d:%02d", clamped / 60, clamped % 60)
    }

    fun formatEpochTime(epochMs: Long, zoneId: ZoneId = ZoneId.systemDefault()): String =
        Instant.ofEpochMilli(epochMs).atZone(zoneId).format(shortTimeFmt)

    fun formatEpochDateTime(epochMs: Long, zoneId: ZoneId = ZoneId.systemDefault()): String {
        val zdt = Instant.ofEpochMilli(epochMs).atZone(zoneId)
        val today = LocalDate.now(zoneId)
        return when (zdt.toLocalDate()) {
            today -> "今天 ${zdt.format(shortTimeFmt)}"
            today.plusDays(1) -> "明天 ${zdt.format(shortTimeFmt)}"
            today.minusDays(1) -> "昨天 ${zdt.format(shortTimeFmt)}"
            else -> zdt.format(monthDayTimeFmt)
        }
    }

    fun formatLocalDate(date: LocalDate): String = date.format(fullDateFmt)

    fun formatCountdown(remainingMs: Long): String {
        val absSeconds = kotlin.math.abs(remainingMs) / 1_000L
        val hours = absSeconds / 3600L
        val minutes = (absSeconds % 3600L) / 60L
        val seconds = absSeconds % 60L
        return if (hours > 0L) {
            String.format(Locale.US, "%d:%02d:%02d", hours, minutes, seconds)
        } else {
            String.format(Locale.US, "%02d:%02d", minutes, seconds)
        }
    }

    fun formatTaskScheduleSummary(task: Task): String {
        val zone = runCatching { ZoneId.of(task.timezone) }.getOrElse { ZoneId.systemDefault() }
        return when (task.triggerType) {
            TriggerType.ONCE -> task.dueAtMs?.let { formatEpochDateTime(it, zone) } ?: "未设定时间"
            TriggerType.RRULE -> formatRruleSummary(task.rrule, task.dueAtMs, zone)
            TriggerType.INTERVAL -> {
                val days = task.intervalDays ?: 1
                val time = formatTimeOfDay(task.timeOfDayMinutes)
                "完成后每隔 $days 天 · $time"
            }
            TriggerType.TIMER -> "倒计时 ${task.timerMinutes ?: 0} 分钟"
            TriggerType.DEADLINE -> {
                val due = task.dueAtMs?.let { formatEpochDateTime(it, zone) } ?: "未设定"
                val leadCount = task.leadReminders.size
                if (leadCount > 0) "截止 $due · $leadCount 次预警" else "截止 $due"
            }
            TriggerType.LUNAR -> {
                val m = LUNAR_MONTH_NAMES.getOrElse((task.lunarMonth ?: 1) - 1) { "正月" }
                val d = LUNAR_DAY_NAMES.getOrElse((task.lunarDay ?: 1) - 1) { "初一" }
                val leapPrefix = if (task.lunarIsLeap) "闰" else ""
                "每年农历 $leapPrefix$m$d · ${formatTimeOfDay(task.timeOfDayMinutes)}"
            }
            TriggerType.WORKDAY -> "法定工作日 · ${formatTimeOfDay(task.timeOfDayMinutes)}"
            TriggerType.INBOX -> "收件箱 · 无固定时间"
        }
    }

    fun formatRruleSummary(
        rrule: String?,
        dueAtMs: Long? = null,
        zone: ZoneId = ZoneId.systemDefault(),
    ): String {
        val time = dueAtMs?.let { formatEpochTime(it, zone) } ?: ""
        if (rrule.isNullOrBlank()) return "固定周期 $time".trim()
        val parts = rrule.removePrefix("RRULE:").split(";").mapNotNull { kv ->
            val idx = kv.indexOf('=')
            if (idx > 0) kv.substring(0, idx).uppercase() to kv.substring(idx + 1).uppercase() else null
        }.toMap()

        val freq = parts["FREQ"]
        val interval = parts["INTERVAL"]?.toIntOrNull()?.coerceAtLeast(1) ?: 1
        val byDay = parts["BYDAY"]
        val byMonthDay = parts["BYMONTHDAY"]
        val count = parts["COUNT"]?.toIntOrNull()

        val base = when (freq) {
            "DAILY" -> if (interval == 1) "每天" else "每 $interval 天"
            "WEEKLY" -> {
                val prefix = if (interval == 1) "每周" else "每 $interval 周"
                if (byDay != null) {
                    val days = byDay.split(",").map { mapRruleDayZh(it) }.joinToString("、")
                    "$prefix$days"
                } else {
                    prefix
                }
            }
            "MONTHLY" -> {
                val prefix = if (interval == 1) "每月" else "每 $interval 个月"
                when (byMonthDay) {
                    null -> prefix
                    "-1" -> "${prefix}月末"
                    else -> "$prefix ${byMonthDay}日"
                }
            }
            "YEARLY" -> if (interval == 1) "每年" else "每 $interval 年"
            else -> "固定周期"
        }
        val countText = if (count != null) " · 共 $count 次" else ""
        return "$base $time$countText".trim()
    }

    private fun mapRruleDayZh(code: String): String = when (code.takeLast(2)) {
        "MO" -> "一"
        "TU" -> "二"
        "WE" -> "三"
        "TH" -> "四"
        "FR" -> "五"
        "SA" -> "六"
        "SU" -> "日"
        else -> code
    }

    fun parseColorHex(
        hex: String,
        fallback: Color = com.todoassistant.ui.theme.LightTodoExtendedColors.accent,
    ): Color {
        val clean = hex.trim().removePrefix("#")
        return runCatching {
            val value = clean.toLong(16)
            when (clean.length) {
                6 -> Color((0xFF000000L or value).toInt())
                8 -> Color(value.toInt())
                else -> fallback
            }
        }.getOrDefault(fallback)
    }

    fun adaptTagColorForTheme(raw: Color, isDark: Boolean): Color {
        val lum = raw.luminance()
        return when {
            isDark && lum < 0.25f -> Color(
                red = (raw.red + (1f - raw.red) * 0.35f).coerceIn(0f, 1f),
                green = (raw.green + (1f - raw.green) * 0.35f).coerceIn(0f, 1f),
                blue = (raw.blue + (1f - raw.blue) * 0.35f).coerceIn(0f, 1f),
                alpha = 1f,
            )
            !isDark && lum > 0.72f -> Color(
                red = (raw.red * 0.65f).coerceIn(0f, 1f),
                green = (raw.green * 0.65f).coerceIn(0f, 1f),
                blue = (raw.blue * 0.65f).coerceIn(0f, 1f),
                alpha = 1f,
            )
            else -> raw
        }
    }
}

@Composable
fun StatusPill(
    text: String,
    containerColor: Color = TodoTheme.colors.inputFill,
    contentColor: Color = TodoTheme.colors.textSecondary,
    modifier: Modifier = Modifier,
) {
    IosBadgePill(
        text = text,
        containerColor = containerColor,
        contentColor = contentColor,
        modifier = modifier,
    )
}

@Composable
fun TagPill(
    tag: Tag,
    modifier: Modifier = Modifier,
) {
    val colors = TodoTheme.colors
    val rawColor = TodoFormatting.parseColorHex(tag.colorHex, colors.accent)
    val adapted = TodoFormatting.adaptTagColorForTheme(rawColor, colors.isDark)
    val bgAlpha = if (colors.isDark) 0.22f else 0.14f

    IosBadgePill(
        text = tag.name,
        containerColor = adapted.copy(alpha = bgAlpha),
        contentColor = if (colors.isDark) colors.textPrimary else adapted,
        dotColor = adapted,
        modifier = modifier,
    )
}

/**
 * v1.1 ActiveTimerCard (`02 §7.1 / §7.2`, fixes P-04 & T-06):
 * - Runs its own 1-second `produceState` clock internally so parent screens never recompose every second.
 * - Derives total duration from `start_timer` action log timestamp (`startedAtMs`) so progress never jumps.
 * - Provides `+10m`, `完成`, and `⋯` overflow menu (`+5m`, `取消计时`, `查看详情`).
 */
@Composable
fun ActiveTimerCard(
    item: OccurrenceWithTask,
    nowMs: Long = System.currentTimeMillis(),
    onDone: () -> Unit,
    onSnooze10m: () -> Unit,
    onCancel: (() -> Unit)? = null,
    startedAtMs: Long? = null,
    onExtend5m: (() -> Unit)? = null,
    onOpenDetail: (() -> Unit)? = null,
    highlighted: Boolean = false,
) {
    val colors = TodoTheme.colors
    val haptics = rememberTodoHaptics()
    val lifecycleOwner = LocalLifecycleOwner.current
    val liveNowMs by produceState(initialValue = nowMs, key1 = item.occurrence.id, key2 = lifecycleOwner) {
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                value = System.currentTimeMillis()
                delay(1_000L)
            }
        }
    }
    val targetMs = item.occurrence.snoozeUntilMs ?: item.occurrence.scheduledAtMs ?: liveNowMs
    val baseTotalMs = ((item.task.timerMinutes ?: 1) * 60_000L).coerceAtLeast(1_000L)
    val remainingMs = targetMs - liveNowMs
    val isOverdue = remainingMs <= 0L

    // T-06: Use persisted start_timer timestamp when available so progress survives navigation.
    val totalDurationMs = if (startedAtMs != null && targetMs > startedAtMs) {
        (targetMs - startedAtMs).coerceAtLeast(baseTotalMs)
    } else {
        maxOf(baseTotalMs, remainingMs.coerceAtLeast(0L))
    }

    val progress = if (isOverdue) {
        1f
    } else {
        (1f - remainingMs.toFloat() / totalDurationMs.coerceAtLeast(1_000L).toFloat()).coerceIn(0f, 1f)
    }

    val cardBg = when {
        isOverdue -> colors.dangerContainer
        highlighted -> colors.accentContainer
        else -> colors.groupedSurface
    }
    val cardBorder = when {
        isOverdue -> colors.danger.copy(alpha = 0.35f)
        highlighted -> colors.accent
        else -> colors.hairline
    }
    val accentTint = if (isOverdue) colors.danger else colors.warning
    var menuExpanded by remember { mutableStateOf(false) }

    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .then(
                if (onOpenDetail != null) {
                    Modifier.clickable(onClick = onOpenDetail)
                } else {
                    Modifier
                },
            ),
        shape = RoundedCornerShape(18.dp),
        color = cardBg,
        border = BorderStroke(if (highlighted) 1.5.dp else 0.5.dp, cardBorder),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                CircularTimerRing(
                    progress = progress,
                    isOverdue = isOverdue,
                    size = 74.dp,
                    strokeWidth = 6.dp,
                    activeColor = colors.warning,
                    overdueColor = colors.danger,
                    trackColor = if (isOverdue) colors.danger.copy(alpha = 0.16f) else colors.inputFill,
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Timer,
                        contentDescription = null,
                        tint = accentTint,
                        modifier = Modifier.size(26.dp),
                    )
                }

                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(
                            text = item.task.title,
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = colors.textPrimary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        if (onCancel != null || onExtend5m != null || onOpenDetail != null) {
                            Box {
                                IconButton(onClick = { menuExpanded = true }) {
                                    Icon(
                                        imageVector = Icons.Rounded.MoreHoriz,
                                        contentDescription = "更多操作",
                                        tint = colors.textSecondary,
                                        modifier = Modifier.size(20.dp),
                                    )
                                }
                                DropdownMenu(
                                    expanded = menuExpanded,
                                    onDismissRequest = { menuExpanded = false },
                                    containerColor = colors.elevatedSurface,
                                ) {
                                    if (onExtend5m != null) {
                                        DropdownMenuItem(
                                            text = { Text("+5 分钟", color = colors.textPrimary) },
                                            onClick = {
                                                menuExpanded = false
                                                haptics.contextClick()
                                                onExtend5m()
                                            },
                                        )
                                    }
                                    if (onOpenDetail != null) {
                                        DropdownMenuItem(
                                            text = { Text("查看详情", color = colors.textPrimary) },
                                            onClick = {
                                                menuExpanded = false
                                                onOpenDetail()
                                            },
                                        )
                                    }
                                    if (onCancel != null) {
                                        DropdownMenuItem(
                                            text = { Text("取消计时", color = colors.danger) },
                                            onClick = {
                                                menuExpanded = false
                                                haptics.reject()
                                                onCancel()
                                            },
                                        )
                                    }
                                }
                            }
                        }
                    }

                    Text(
                        text = if (isOverdue) {
                            "超时 ${TodoFormatting.formatCountdown(remainingMs)}"
                        } else {
                            TodoFormatting.formatCountdown(remainingMs)
                        },
                        style = MaterialTheme.typography.displaySmall.tnumTextStyle(),
                        color = if (isOverdue) colors.danger else colors.textPrimary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )

                    Text(
                        text = if (isOverdue) {
                            "已到点 · ${item.task.ackMode.labelZh}"
                        } else {
                            "至 ${TodoFormatting.formatEpochTime(targetMs)} · ${item.task.ackMode.labelZh}"
                        },
                        style = MaterialTheme.typography.bodySmall.tnumTextStyle(),
                        color = if (isOverdue) colors.onDangerContainer else colors.textSecondary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                val extendLabel = if (isOverdue) "5 分钟" else "10 分钟"
                FilledTonalButton(
                    onClick = {
                        haptics.contextClick()
                        if (isOverdue && onExtend5m != null) {
                            onExtend5m()
                        } else {
                            onSnooze10m()
                        }
                    },
                    shape = RoundedCornerShape(12.dp),
                    colors = ButtonDefaults.filledTonalButtonColors(
                        containerColor = if (isOverdue) {
                            colors.groupedSurface.copy(alpha = 0.85f)
                        } else {
                            colors.warningContainer
                        },
                        contentColor = if (isOverdue) colors.danger else colors.onWarningContainer,
                    ),
                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp),
                    modifier = Modifier.weight(1f),
                ) {
                    Icon(Icons.Rounded.Add, contentDescription = null, modifier = Modifier.size(17.dp))
                    Spacer(modifier = Modifier.width(4.dp))
                    Text(extendLabel, style = MaterialTheme.typography.labelLarge)
                }

                Button(
                    onClick = {
                        haptics.confirm()
                        onDone()
                    },
                    shape = RoundedCornerShape(12.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = if (isOverdue) colors.danger else colors.accent,
                        contentColor = if (isOverdue) colors.onDanger else colors.onAccent,
                    ),
                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp),
                    modifier = Modifier.weight(1.2f),
                ) {
                    Icon(Icons.Rounded.Check, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("完成", style = MaterialTheme.typography.labelLarge)
                }
            }
        }
    }
}

@Composable
fun AckModeBadge(ackMode: AckMode) {
    val colors = TodoTheme.colors
    when (ackMode) {
        AckMode.NOTIFY -> Unit
        AckMode.CONFIRM -> IosBadgePill(
            text = ackMode.labelZh,
            containerColor = colors.warningContainer,
            contentColor = colors.onWarningContainer,
        )
        AckMode.ALARM -> IosBadgePill(
            text = ackMode.labelZh,
            containerColor = colors.dangerContainer,
            contentColor = colors.onDangerContainer,
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun CreateTagDialog(
    onDismiss: () -> Unit,
    onConfirm: (name: String, colorHex: String) -> Unit,
) {
    val colors = TodoTheme.colors
    var name by remember { mutableStateOf("") }
    var selectedColor by remember { mutableStateOf(TodoFormatting.TAG_COLOR_PALETTE.first()) }

    fun submit() {
        val trimmed = name.trim()
        if (trimmed.isNotEmpty()) {
            onConfirm(trimmed, selectedColor)
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = colors.elevatedSurface,
        title = {
            Text(
                text = "新建标签",
                style = MaterialTheme.typography.titleLarge,
                color = colors.textPrimary,
            )
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text("标签名称") },
                    placeholder = { Text("例如：工作 / 家务 / 健康") },
                    singleLine = true,
                    shape = RoundedCornerShape(12.dp),
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(onDone = { submit() }),
                    modifier = Modifier.fillMaxWidth(),
                )
                Text(
                    text = "选择颜色",
                    style = MaterialTheme.typography.labelLarge,
                    color = colors.textSecondary,
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    TodoFormatting.TAG_COLOR_PALETTE.forEachIndexed { idx, hex ->
                        val swatchColor = TodoFormatting.parseColorHex(hex)
                        val selected = hex == selectedColor
                        val colorLabel = TodoFormatting.TAG_COLOR_LABELS.getOrElse(idx) { "颜色" }
                        val checkTint = if (swatchColor.luminance() > 0.65f) {
                            com.todoassistant.ui.theme.LightTodoExtendedColors.textPrimary
                        } else {
                            colors.onAccent
                        }

                        Box(
                            modifier = Modifier
                                .size(48.dp)
                                .clip(CircleShape)
                                .semantics {
                                    contentDescription = if (selected) "$colorLabel，已选中" else colorLabel
                                }
                                .clickable { selectedColor = hex },
                            contentAlignment = Alignment.Center,
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(34.dp)
                                    .clip(CircleShape)
                                    .background(swatchColor)
                                    .then(
                                        if (selected) {
                                            Modifier.border(2.5.dp, colors.textPrimary, CircleShape)
                                        } else {
                                            Modifier.border(0.5.dp, colors.hairline, CircleShape)
                                        },
                                    ),
                                contentAlignment = Alignment.Center,
                            ) {
                                if (selected) {
                                    Icon(
                                        imageVector = Icons.Rounded.Check,
                                        contentDescription = null,
                                        tint = checkTint,
                                        modifier = Modifier.size(18.dp),
                                    )
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            Button(
                onClick = ::submit,
                enabled = name.isNotBlank(),
                shape = RoundedCornerShape(10.dp),
            ) {
                Text("创建")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("取消")
            }
        },
    )
}
