package com.todoassistant.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Snooze
import androidx.compose.material.icons.rounded.Timer
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.nlf.calendar.Solar
import com.todoassistant.domain.AckMode
import com.todoassistant.domain.OccurrenceWithTask
import com.todoassistant.domain.Tag
import com.todoassistant.domain.Task
import com.todoassistant.domain.TriggerType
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

    val TAG_COLOR_PALETTE = listOf(
        "#3458A8",
        "#006B5A",
        "#B3261E",
        "#9C4221",
        "#6750A4",
        "#0061A4",
        "#386A20",
        "#984061",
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

    private fun formatRruleSummary(rrule: String?, dueAtMs: Long?, zone: ZoneId): String {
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
                    "$prefix $days"
                } else {
                    prefix
                }
            }
            "MONTHLY" -> {
                val prefix = if (interval == 1) "每月" else "每 $interval 个月"
                when (byMonthDay) {
                    null -> prefix
                    "-1" -> "$prefix 月末"
                    else -> "$prefix ${byMonthDay}日"
                }
            }
            "YEARLY" -> if (interval == 1) "每年" else "每 $interval 年"
            else -> rrule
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

    fun parseColorHex(hex: String, fallback: Color = Color(0xFF3458A8)): Color {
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
}

@Composable
fun StatusPill(
    text: String,
    containerColor: Color = MaterialTheme.colorScheme.secondaryContainer,
    contentColor: Color = MaterialTheme.colorScheme.onSecondaryContainer,
    modifier: Modifier = Modifier,
) {
    Surface(
        color = containerColor,
        contentColor = contentColor,
        shape = RoundedCornerShape(6.dp),
        modifier = modifier,
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelSmall,
            modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp),
        )
    }
}

@Composable
fun TagPill(
    tag: Tag,
    modifier: Modifier = Modifier,
) {
    val dotColor = TodoFormatting.parseColorHex(tag.colorHex)
    Surface(
        color = dotColor.copy(alpha = 0.14f),
        contentColor = MaterialTheme.colorScheme.onSurface,
        shape = RoundedCornerShape(6.dp),
        modifier = modifier,
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(7.dp)
                    .clip(CircleShape)
                    .background(dotColor),
            )
            Text(
                text = tag.name,
                style = MaterialTheme.typography.labelSmall,
            )
        }
    }
}

@Composable
fun ActiveTimerCard(
    item: OccurrenceWithTask,
    nowMs: Long,
    onDone: () -> Unit,
    onSnooze10m: () -> Unit,
    onCancel: (() -> Unit)? = null,
) {
    val targetMs = item.occurrence.snoozeUntilMs ?: item.occurrence.scheduledAtMs ?: nowMs
    val totalMs = ((item.task.timerMinutes ?: 1) * 60_000L).coerceAtLeast(1_000L)
    val remainingMs = targetMs - nowMs
    val isOverdue = remainingMs <= 0L
    val progress = if (isOverdue) {
        1f
    } else {
        (1f - remainingMs.toFloat() / totalMs.toFloat()).coerceIn(0f, 1f)
    }

    ElevatedCard(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.elevatedCardColors(
            containerColor = if (isOverdue) {
                MaterialTheme.colorScheme.errorContainer
            } else {
                MaterialTheme.colorScheme.tertiaryContainer
            },
            contentColor = if (isOverdue) {
                MaterialTheme.colorScheme.onErrorContainer
            } else {
                MaterialTheme.colorScheme.onTertiaryContainer
            },
        ),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.weight(1f),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Timer,
                        contentDescription = null,
                        modifier = Modifier.size(22.dp),
                    )
                    Column {
                        Text(
                            text = item.task.title,
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold,
                        )
                        Text(
                            text = if (isOverdue) {
                                "已到点 · 超时 ${TodoFormatting.formatCountdown(remainingMs)}"
                            } else {
                                "目标 ${TodoFormatting.formatEpochTime(targetMs)} · ${item.task.ackMode.labelZh}"
                            },
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }
                Text(
                    text = if (isOverdue) "00:00" else TodoFormatting.formatCountdown(remainingMs),
                    style = MaterialTheme.typography.headlineMedium,
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.Bold,
                )
            }

            LinearProgressIndicator(
                progress = { progress },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(6.dp)
                    .clip(RoundedCornerShape(3.dp)),
                color = if (isOverdue) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.tertiary,
                trackColor = MaterialTheme.colorScheme.surface.copy(alpha = 0.4f),
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Button(
                    onClick = onDone,
                    modifier = Modifier.weight(1f),
                ) {
                    Icon(Icons.Rounded.CheckCircle, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.size(6.dp))
                    Text("完成")
                }
                FilledTonalButton(
                    onClick = onSnooze10m,
                ) {
                    Icon(Icons.Rounded.Snooze, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.size(4.dp))
                    Text("+10分钟")
                }
                if (onCancel != null) {
                    TextButton(onClick = onCancel) {
                        Icon(Icons.Rounded.Close, contentDescription = "取消计时", modifier = Modifier.size(18.dp))
                    }
                }
            }
        }
    }
}

@Composable
fun AckModeBadge(ackMode: AckMode) {
    when (ackMode) {
        AckMode.NOTIFY -> Unit
        AckMode.CONFIRM -> StatusPill(
            text = ackMode.labelZh,
            containerColor = MaterialTheme.colorScheme.primaryContainer,
            contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
        )
        AckMode.ALARM -> StatusPill(
            text = ackMode.labelZh,
            containerColor = MaterialTheme.colorScheme.errorContainer,
            contentColor = MaterialTheme.colorScheme.onErrorContainer,
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun CreateTagDialog(
    onDismiss: () -> Unit,
    onConfirm: (name: String, colorHex: String) -> Unit,
) {
    var name by remember { mutableStateOf("") }
    var selectedColor by remember { mutableStateOf(TodoFormatting.TAG_COLOR_PALETTE.first()) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("新建标签") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text("标签名称") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Text(
                    text = "选择颜色",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    TodoFormatting.TAG_COLOR_PALETTE.forEach { hex ->
                        val color = TodoFormatting.parseColorHex(hex)
                        val selected = hex == selectedColor
                        Box(
                            modifier = Modifier
                                .size(34.dp)
                                .clip(CircleShape)
                                .background(color)
                                .then(
                                    if (selected) {
                                        Modifier.border(2.5.dp, MaterialTheme.colorScheme.onSurface, CircleShape)
                                    } else {
                                        Modifier
                                    },
                                )
                                .clickable { selectedColor = hex },
                            contentAlignment = Alignment.Center,
                        ) {
                            if (selected) {
                                Icon(
                                    imageVector = Icons.Rounded.Check,
                                    contentDescription = null,
                                    tint = Color.White,
                                    modifier = Modifier.size(18.dp),
                                )
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    if (name.isNotBlank()) {
                        onConfirm(name.trim(), selectedColor)
                    }
                },
                enabled = name.isNotBlank(),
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
