package com.todoassistant.domain.presentation

import com.todoassistant.domain.AckMode
import com.todoassistant.domain.Occurrence
import com.todoassistant.domain.OccurrenceState
import com.todoassistant.domain.ReminderStateMachine
import com.todoassistant.domain.Task
import com.todoassistant.domain.TriggerType
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.abs

/**
 * Pure Kotlin single source of truth for displaying any occurrence across
 * Notifications, Live Updates, HyperOS Super Island, Glance Widgets, Today, Plan, and Detail Sheet.
 *
 * Implements `docs/android-v1.1/01-系统集成界面设计.md` §1 and Decisions D2/D3.
 */
object ReminderPresentation {

    private val shortTimeFmt = DateTimeFormatter.ofPattern("HH:mm")
    private val monthDayTimeFmt = DateTimeFormatter.ofPattern("M月d日 HH:mm")

    fun of(
        occurrence: Occurrence,
        task: Task,
        nowMs: Long,
        zone: ZoneId = ZoneId.systemDefault(),
        isLeadReminder: Boolean = false,
        firedLeadMinutes: Int? = null,
        timerStartedAtMs: Long? = null,
    ): PresentationModel {
        val today = Instant.ofEpochMilli(nowMs).atZone(zone).toLocalDate()
        val startOfTodayMs = today.atStartOfDay(zone).toInstant().toEpochMilli()
        val effectiveMs = occurrence.snoozeUntilMs ?: occurrence.scheduledAtMs
        val tonightLabel = ReminderStateMachine.tonightSnoozeLabel(nowMs, zone.id)

        // 1. TIMER_OVERTIME
        if (task.triggerType == TriggerType.TIMER && (
                occurrence.state == OccurrenceState.FIRED ||
                    occurrence.state == OccurrenceState.MISSED ||
                    ((occurrence.state == OccurrenceState.PENDING || occurrence.state == OccurrenceState.SNOOZED) &&
                        effectiveMs != null && effectiveMs <= nowMs)
                )
        ) {
            val due = effectiveMs ?: nowMs
            val overtimeMs = (nowMs - due).coerceAtLeast(0L)
            return PresentationModel(
                kind = PresentationKind.TIMER_OVERTIME,
                title = "${task.title} · 已到点",
                subtitle = "超时 ${formatClockDuration(overtimeMs)}",
                accent = PresentationAccent.DANGER,
                indicatorAccent = PresentationAccent.DANGER,
                icon = PresentationIcon.ALARM,
                chronometer = ChronoSpec(baseEpochMs = due, countDown = false),
                progress = 1f,
                actions = listOf(
                    PresentationAction(PresentationActionKind.DONE, "完成", isPrimary = true),
                    PresentationAction(PresentationActionKind.EXTEND_5M, "+5 分钟"),
                    PresentationAction(PresentationActionKind.EXTEND_10M, "+10 分钟"),
                ),
                needsAttention = true,
            )
        }

        // 2. TIMER_RUNNING
        if (task.triggerType == TriggerType.TIMER &&
            (occurrence.state == OccurrenceState.PENDING || occurrence.state == OccurrenceState.SNOOZED) &&
            effectiveMs != null &&
            effectiveMs > nowMs
        ) {
            val remainingMs = (effectiveMs - nowMs).coerceAtLeast(0L)
            val totalMs = computeTimerTotalMs(
                dueMs = effectiveMs,
                timerMinutes = task.timerMinutes,
                timerStartedAtMs = timerStartedAtMs,
                remainingMs = remainingMs,
            )
            val progress = (1f - remainingMs.toFloat() / totalMs.toFloat()).coerceIn(0f, 1f)
            return PresentationModel(
                kind = PresentationKind.TIMER_RUNNING,
                title = task.title,
                subtitle = "剩 ${formatClockDuration(remainingMs)} · 至 ${formatTime(effectiveMs, zone)}",
                accent = PresentationAccent.WARNING,
                indicatorAccent = PresentationAccent.WARNING,
                icon = PresentationIcon.TIMER,
                chronometer = ChronoSpec(baseEpochMs = effectiveMs, countDown = true),
                progress = progress,
                actions = listOf(
                    PresentationAction(PresentationActionKind.EXTEND_10M, "+10 分钟"),
                    PresentationAction(PresentationActionKind.DONE, "完成", isPrimary = true),
                ),
                needsAttention = false,
            )
        }

        // 3. ALARM_RINGING
        if (task.ackMode == AckMode.ALARM &&
            occurrence.state == OccurrenceState.FIRED &&
            !isLeadReminder
        ) {
            val scheduledPart = occurrence.scheduledAtMs?.let { "计划 ${formatTime(it, zone)}" }
            val nagPart = formatNagCountSummary(occurrence, task)
            val subtitle = listOfNotNull(scheduledPart, nagPart).joinToString(" · ")
            return PresentationModel(
                kind = PresentationKind.ALARM_RINGING,
                title = "强提醒：${task.title}",
                subtitle = subtitle,
                accent = PresentationAccent.DANGER,
                indicatorAccent = PresentationAccent.DANGER,
                icon = PresentationIcon.ALARM,
                actions = listOf(
                    PresentationAction(PresentationActionKind.DONE, "完成", isPrimary = true),
                    PresentationAction(PresentationActionKind.SNOOZE_10M, "10 分钟后"),
                    PresentationAction(PresentationActionKind.SNOOZE_TONIGHT, tonightLabel),
                ),
                needsAttention = true,
            )
        }

        // 4. NAGGING
        if (task.ackMode == AckMode.CONFIRM && occurrence.state == OccurrenceState.FIRED) {
            val max = task.nagPolicy.safeMaxCount
            val isFinal = max > 0 && occurrence.nagCount >= max
            val countPart = formatNagCountSummary(occurrence, task)
            val nextPart = when {
                isFinal -> "最后一次提醒"
                occurrence.nextFireAtMs != null -> "下次 ${formatTime(occurrence.nextFireAtMs, zone)}"
                else -> null
            }
            val subtitle = listOfNotNull(countPart, nextPart).joinToString(" · ")
            return PresentationModel(
                kind = PresentationKind.NAGGING,
                title = task.title,
                subtitle = subtitle,
                accent = PresentationAccent.ACCENT,
                indicatorAccent = PresentationAccent.WARNING,
                icon = PresentationIcon.CONFIRM,
                actions = listOf(
                    PresentationAction(PresentationActionKind.DONE, "完成", isPrimary = true),
                    PresentationAction(PresentationActionKind.SNOOZE_10M, "10 分钟后"),
                    PresentationAction(PresentationActionKind.SNOOZE_TONIGHT, tonightLabel),
                ),
                needsAttention = true,
            )
        }

        // 5. DELIVERED (NOTIFY + FIRED; Decision D2: prior-day NOTIFY+FIRED does NOT count as overdue/attention)
        if (task.ackMode == AckMode.NOTIFY && occurrence.state == OccurrenceState.FIRED) {
            val refMs = occurrence.scheduledAtMs ?: occurrence.lastFiredAtMs ?: nowMs
            val isPriorDay = occurrence.scheduledAtMs != null && occurrence.scheduledAtMs < startOfTodayMs
            val timeText = if (isPriorDay) {
                formatRelativeDateTime(refMs, nowMs, zone)
            } else {
                formatTime(refMs, zone)
            }
            return PresentationModel(
                kind = PresentationKind.DELIVERED,
                title = task.title,
                subtitle = "已提醒 · $timeText",
                accent = PresentationAccent.ACCENT,
                indicatorAccent = PresentationAccent.NEUTRAL,
                icon = PresentationIcon.REMINDER,
                actions = listOf(
                    PresentationAction(PresentationActionKind.DONE, "完成", isPrimary = true),
                    PresentationAction(PresentationActionKind.SNOOZE_1H, "1 小时后"),
                ),
                isPriorDayDelivered = isPriorDay,
                needsAttention = false,
            )
        }

        // 6. LEAD_WARNING
        if (task.triggerType == TriggerType.DEADLINE && isLeadReminder) {
            val due = occurrence.scheduledAtMs
            val leadMins = firedLeadMinutes ?: due?.let { ((it - nowMs) / 60_000L).toInt().coerceAtLeast(1) }
            val leadText = leadMins?.let { "还有 ${formatLeadDuration(it)}截止" } ?: "截止预警"
            val dueText = due?.let { formatMonthDayTime(it, zone) }
            val subtitle = listOfNotNull(leadText, dueText).joinToString(" · ")
            return PresentationModel(
                kind = PresentationKind.LEAD_WARNING,
                title = task.title,
                subtitle = subtitle,
                accent = PresentationAccent.AI,
                indicatorAccent = if (task.ackMode == AckMode.ALARM) PresentationAccent.DANGER else PresentationAccent.AI,
                icon = PresentationIcon.DEADLINE,
                actions = listOf(
                    PresentationAction(PresentationActionKind.ACKNOWLEDGE, "知道了"),
                    PresentationAction(PresentationActionKind.DONE, "已完成", isPrimary = true),
                    PresentationAction(PresentationActionKind.OPEN, "打开"),
                ),
                needsAttention = false,
            )
        }

        // 7. SNOOZED (non-TIMER; today or future snooze target)
        if (occurrence.state == OccurrenceState.SNOOZED &&
            task.triggerType != TriggerType.TIMER &&
            (effectiveMs == null || effectiveMs >= startOfTodayMs)
        ) {
            val targetText = effectiveMs?.let { formatRelativeDateTime(it, nowMs, zone) } ?: "稍后"
            val isAlreadyDue = effectiveMs != null && effectiveMs <= nowMs
            val actions = if (isAlreadyDue) {
                listOf(
                    PresentationAction(PresentationActionKind.DONE, "完成", isPrimary = true),
                    PresentationAction(PresentationActionKind.SNOOZE_10M, "10 分钟后"),
                    PresentationAction(PresentationActionKind.SNOOZE_TONIGHT, tonightLabel),
                )
            } else {
                listOf(
                    PresentationAction(PresentationActionKind.DONE, "完成", isPrimary = true),
                    PresentationAction(PresentationActionKind.RESCHEDULE, "改时间"),
                )
            }
            return PresentationModel(
                kind = PresentationKind.SNOOZED,
                title = task.title,
                subtitle = "推迟至 $targetText",
                accent = PresentationAccent.WARNING,
                indicatorAccent = if (task.ackMode == AckMode.ALARM && isAlreadyDue) {
                    PresentationAccent.DANGER
                } else {
                    PresentationAccent.WARNING
                },
                icon = PresentationIcon.SNOOZE,
                actions = actions,
                needsAttention = isAlreadyDue && task.ackMode != AckMode.NOTIFY,
            )
        }

        // 8. OVERDUE (non-terminal, effective < startOfToday, excluding NOTIFY+FIRED per D2)
        if (!occurrence.state.isTerminal &&
            effectiveMs != null &&
            effectiveMs < startOfTodayMs
        ) {
            val origMs = occurrence.scheduledAtMs ?: effectiveMs
            return PresentationModel(
                kind = PresentationKind.OVERDUE,
                title = task.title,
                subtitle = "逾期 · 原定${formatRelativeDateTime(origMs, nowMs, zone)}",
                accent = PresentationAccent.DANGER,
                indicatorAccent = if (task.ackMode == AckMode.NOTIFY) {
                    PresentationAccent.NEUTRAL
                } else {
                    PresentationAccent.DANGER
                },
                icon = PresentationIcon.ALERT,
                actions = listOf(
                    PresentationAction(PresentationActionKind.DONE, "完成", isPrimary = true),
                    PresentationAction(PresentationActionKind.SNOOZE_10M, "10 分钟后"),
                    PresentationAction(PresentationActionKind.SNOOZE_TONIGHT, tonightLabel),
                ),
                needsAttention = task.ackMode != AckMode.NOTIFY,
            )
        }

        // 9. PAST_DUE_TODAY (PENDING, today, effective < now)
        if (occurrence.state == OccurrenceState.PENDING &&
            effectiveMs != null &&
            effectiveMs >= startOfTodayMs &&
            effectiveMs < nowMs
        ) {
            return PresentationModel(
                kind = PresentationKind.PAST_DUE_TODAY,
                title = task.title,
                subtitle = "已过 ${formatElapsedPast(nowMs - effectiveMs)}",
                accent = PresentationAccent.DANGER,
                indicatorAccent = if (task.ackMode == AckMode.NOTIFY) {
                    PresentationAccent.ACCENT
                } else {
                    PresentationAccent.DANGER
                },
                icon = PresentationIcon.NONE,
                actions = listOf(
                    PresentationAction(PresentationActionKind.DONE, "完成", isPrimary = true),
                    PresentationAction(PresentationActionKind.SNOOZE_10M, "10 分钟后"),
                    PresentationAction(PresentationActionKind.SNOOZE_TONIGHT, tonightLabel),
                ),
                needsAttention = false,
            )
        }

        // 10. MISSED (non-TIMER)
        if (occurrence.state == OccurrenceState.MISSED) {
            val origText = occurrence.scheduledAtMs?.let { formatRelativeOrShortTime(it, nowMs, zone) }
            val subtitle = if (origText != null) "已错过 · 原定 $origText" else "已错过"
            return PresentationModel(
                kind = PresentationKind.MISSED,
                title = task.title,
                subtitle = subtitle,
                accent = PresentationAccent.DANGER,
                indicatorAccent = PresentationAccent.DANGER,
                icon = PresentationIcon.ALERT,
                actions = listOf(
                    PresentationAction(PresentationActionKind.DONE, "完成", isPrimary = true),
                    PresentationAction(PresentationActionKind.SNOOZE_TONIGHT, tonightLabel),
                ),
                needsAttention = true,
            )
        }

        // 11. DONE / SKIPPED
        if (occurrence.state == OccurrenceState.DONE || occurrence.state == OccurrenceState.SKIPPED) {
            val timePart = occurrence.completedAtMs?.let { formatTime(it, zone) }
            val prefix = if (occurrence.state == OccurrenceState.DONE) "已完成" else "已跳过"
            val subtitle = if (timePart != null) "$prefix $timePart" else prefix
            return PresentationModel(
                kind = PresentationKind.DONE,
                title = task.title,
                subtitle = subtitle,
                accent = if (occurrence.state == OccurrenceState.DONE) {
                    PresentationAccent.SUCCESS
                } else {
                    PresentationAccent.NEUTRAL
                },
                indicatorAccent = if (occurrence.state == OccurrenceState.DONE) {
                    PresentationAccent.SUCCESS
                } else {
                    PresentationAccent.NEUTRAL
                },
                icon = PresentationIcon.DONE,
                actions = listOf(
                    PresentationAction(PresentationActionKind.REOPEN, "重新打开"),
                ),
                needsAttention = false,
            )
        }

        // 12. UPCOMING (PENDING & effective >= now, or INBOX)
        val subtitle = if (effectiveMs == null) {
            "收件箱"
        } else {
            val timePart = formatRelativeOrShortTime(effectiveMs, nowMs, zone)
            val ackPart = when (task.ackMode) {
                AckMode.CONFIRM -> "需确认"
                AckMode.ALARM -> "强提醒"
                AckMode.NOTIFY -> null
            }
            listOfNotNull(timePart, ackPart).joinToString(" · ")
        }
        return PresentationModel(
            kind = PresentationKind.UPCOMING,
            title = task.title,
            subtitle = subtitle,
            accent = if (task.ackMode == AckMode.CONFIRM || task.ackMode == AckMode.ALARM) {
                PresentationAccent.ACCENT
            } else {
                PresentationAccent.NEUTRAL
            },
            indicatorAccent = when (task.ackMode) {
                AckMode.ALARM -> PresentationAccent.DANGER
                AckMode.CONFIRM, AckMode.NOTIFY -> PresentationAccent.ACCENT
            },
            icon = PresentationIcon.NONE,
            actions = listOf(
                PresentationAction(PresentationActionKind.DONE, "完成", isPrimary = true),
                PresentationAction(PresentationActionKind.RESCHEDULE, "改时间"),
            ),
            needsAttention = false,
        )
    }

    /**
     * Decision D2 helper: true when an occurrence is NOTIFY+FIRED from a previous local day,
     * meaning it must be excluded from Overdue, Badge, and Daily Missed Summary.
     */
    fun isPriorDayNotifyDelivered(
        occurrence: Occurrence,
        task: Task,
        startOfTodayMs: Long,
    ): Boolean = task.ackMode == AckMode.NOTIFY &&
        occurrence.state == OccurrenceState.FIRED &&
        occurrence.scheduledAtMs != null &&
        occurrence.scheduledAtMs < startOfTodayMs

    fun computeTimerTotalMs(
        dueMs: Long,
        timerMinutes: Int?,
        timerStartedAtMs: Long?,
        remainingMs: Long,
    ): Long {
        if (timerStartedAtMs != null && dueMs > timerStartedAtMs) {
            return (dueMs - timerStartedAtMs).coerceAtLeast(1_000L)
        }
        val baseMs = ((timerMinutes ?: 1) * 60_000L).coerceAtLeast(1_000L)
        return maxOf(baseMs, remainingMs).coerceAtLeast(1_000L)
    }

    fun formatClockDuration(durationMs: Long): String {
        val totalSeconds = abs(durationMs) / 1_000L
        val hours = totalSeconds / 3600L
        val minutes = (totalSeconds % 3600L) / 60L
        val seconds = totalSeconds % 60L
        return if (hours > 0L) {
            String.format(Locale.US, "%d:%02d:%02d", hours, minutes, seconds)
        } else {
            String.format(Locale.US, "%02d:%02d", minutes, seconds)
        }
    }

    fun formatElapsedPast(elapsedMs: Long): String {
        val totalMinutes = (elapsedMs / 60_000L).coerceAtLeast(1L)
        val hours = totalMinutes / 60L
        val mins = totalMinutes % 60L
        return when {
            hours > 0L && mins > 0L -> "${hours} 小时 ${mins} 分钟"
            hours > 0L -> "${hours} 小时"
            else -> "${totalMinutes} 分钟"
        }
    }

    fun formatLeadDuration(minutes: Int): String = when {
        minutes >= 1440 && minutes % 1440 == 0 -> "${minutes / 1440} 天"
        minutes >= 60 && minutes % 60 == 0 -> "${minutes / 60} 小时"
        else -> "$minutes 分钟"
    }

    fun formatNagCountSummary(occurrence: Occurrence, task: Task): String {
        val max = task.nagPolicy.safeMaxCount
        val count = occurrence.nagCount.coerceAtLeast(1)
        return if (max > 0) "第 $count/$max 次" else "第 $count 次"
    }

    fun formatTime(epochMs: Long, zone: ZoneId): String =
        Instant.ofEpochMilli(epochMs).atZone(zone).format(shortTimeFmt)

    fun formatMonthDayTime(epochMs: Long, zone: ZoneId): String =
        Instant.ofEpochMilli(epochMs).atZone(zone).format(monthDayTimeFmt)

    fun formatRelativeDateTime(epochMs: Long, nowMs: Long, zone: ZoneId): String {
        val zdt = Instant.ofEpochMilli(epochMs).atZone(zone)
        val today = Instant.ofEpochMilli(nowMs).atZone(zone).toLocalDate()
        return when (zdt.toLocalDate()) {
            today -> "今天 ${zdt.format(shortTimeFmt)}"
            today.plusDays(1) -> "明天 ${zdt.format(shortTimeFmt)}"
            today.minusDays(1) -> "昨天 ${zdt.format(shortTimeFmt)}"
            else -> zdt.format(monthDayTimeFmt)
        }
    }

    fun formatRelativeOrShortTime(epochMs: Long, nowMs: Long, zone: ZoneId): String {
        val zdt = Instant.ofEpochMilli(epochMs).atZone(zone)
        val today = Instant.ofEpochMilli(nowMs).atZone(zone).toLocalDate()
        return when (zdt.toLocalDate()) {
            today -> zdt.format(shortTimeFmt)
            today.plusDays(1) -> "明天 ${zdt.format(shortTimeFmt)}"
            today.minusDays(1) -> "昨天 ${zdt.format(shortTimeFmt)}"
            else -> zdt.format(monthDayTimeFmt)
        }
    }
}
