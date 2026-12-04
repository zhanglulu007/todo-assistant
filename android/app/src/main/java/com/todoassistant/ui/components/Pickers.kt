package com.todoassistant.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.snapping.rememberSnapFlingBehavior
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CalendarMonth
import androidx.compose.material.icons.rounded.NightsStay
import androidx.compose.material.icons.rounded.WbSunny
import androidx.compose.material.icons.rounded.Weekend
import androidx.compose.material.icons.rounded.WorkOutline
import androidx.compose.material3.DatePicker
import androidx.compose.material3.DatePickerDefaults
import androidx.compose.material3.DatePickerDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.SelectableDates
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberDatePickerState
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.todoassistant.domain.ReminderStateMachine
import com.todoassistant.ui.common.rememberTodoHaptics
import com.todoassistant.ui.theme.TodoTheme
import com.todoassistant.ui.theme.tnumTextStyle
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.time.temporal.TemporalAdjusters
import java.util.Locale

/**
 * T-D4 / Q2-05: iOS-style circular snapping wheel time picker.
 * - Circular wrap-around (`23 -> 00`, `59 -> 00`) via centered virtual index space.
 * - External static unit labels (`时` / `分`) so digits never jitter horizontally while scrolling.
 * - Pixel-accurate `itemHeightPx / 2` snap threshold via `LocalDensity`.
 * - Synchronizes scroll position when `initialTime` updates externally.
 */
@Composable
fun WheelTimePicker(
    initialTime: LocalTime,
    onTimeChange: (LocalTime) -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = TodoTheme.colors
    val haptics = rememberTodoHaptics()
    var selectedHour by remember(initialTime) { mutableIntStateOf(initialTime.hour) }
    var selectedMinute by remember(initialTime) { mutableIntStateOf(initialTime.minute) }

    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(200.dp),
        contentAlignment = Alignment.Center,
    ) {
        // Center selection band
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(42.dp)
                .clip(RoundedCornerShape(12.dp))
                .background(colors.inputFill),
        )

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.Center,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            CircularNumberWheelColumn(
                count = 24,
                selectedValue = selectedHour,
                onValueSelected = { h ->
                    selectedHour = h
                    haptics.segmentTick()
                    onTimeChange(LocalTime.of(h, selectedMinute))
                },
                modifier = Modifier.width(72.dp),
            )
            Text(
                text = "时",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Medium,
                color = colors.textSecondary,
                modifier = Modifier.padding(end = 10.dp),
            )
            Text(
                text = ":",
                style = MaterialTheme.typography.headlineSmall.tnumTextStyle(),
                fontWeight = FontWeight.Bold,
                color = colors.textPrimary,
                modifier = Modifier.padding(horizontal = 6.dp),
            )
            CircularNumberWheelColumn(
                count = 60,
                selectedValue = selectedMinute,
                onValueSelected = { m ->
                    selectedMinute = m
                    haptics.segmentTick()
                    onTimeChange(LocalTime.of(selectedHour, m))
                },
                modifier = Modifier.width(72.dp),
            )
            Text(
                text = "分",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Medium,
                color = colors.textSecondary,
                modifier = Modifier.padding(start = 2.dp),
            )
        }
    }
}

private const val WHEEL_VIRTUAL_COUNT = 240_000

@Composable
private fun CircularNumberWheelColumn(
    count: Int,
    selectedValue: Int,
    onValueSelected: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = TodoTheme.colors
    val itemHeight = 40.dp
    val halfItemHeightPx = with(LocalDensity.current) { (itemHeight / 2).toPx() }
    val baseCycle = remember(count) { (WHEEL_VIRTUAL_COUNT / 2 / count) * count }
    val initialVirtualIndex = remember(count) { baseCycle + selectedValue.coerceIn(0, count - 1) }
    val listState = rememberLazyListState(initialFirstVisibleItemIndex = initialVirtualIndex)
    val snapBehavior = rememberSnapFlingBehavior(lazyListState = listState)

    val centerVirtualIndex by remember(halfItemHeightPx) {
        derivedStateOf {
            listState.firstVisibleItemIndex +
                if (listState.firstVisibleItemScrollOffset > halfItemHeightPx) 1 else 0
        }
    }

    // Keep external `selectedValue` changes synced without disrupting active user drags.
    LaunchedEffect(selectedValue) {
        val currentValue = ((centerVirtualIndex % count) + count) % count
        if (currentValue != selectedValue && !listState.isScrollInProgress) {
            listState.scrollToItem(baseCycle + selectedValue.coerceIn(0, count - 1))
        }
    }

    val currentOnValueSelected by androidx.compose.runtime.rememberUpdatedState(onValueSelected)

    LaunchedEffect(listState, count) {
        snapshotFlow { ((centerVirtualIndex % count) + count) % count }
            .distinctUntilChanged()
            .drop(1)
            .collect { value ->
                currentOnValueSelected(value)
            }
    }

    LazyColumn(
        state = listState,
        flingBehavior = snapBehavior,
        contentPadding = PaddingValues(vertical = itemHeight * 2),
        modifier = modifier.height(itemHeight * 5),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        items(WHEEL_VIRTUAL_COUNT, key = { it }) { virtualIdx ->
            val value = ((virtualIdx % count) + count) % count
            val distance = kotlin.math.abs(virtualIdx - centerVirtualIndex)
            val isSelected = distance == 0
            val alpha = when (distance) {
                0 -> 1f
                1 -> 0.55f
                else -> 0.28f
            }
            Box(
                modifier = Modifier
                    .height(itemHeight)
                    .fillMaxWidth()
                    .alpha(alpha),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = String.format(Locale.US, "%02d", value),
                    style = MaterialTheme.typography.titleLarge.tnumTextStyle().copy(
                        fontSize = if (isSelected) 22.sp else 17.sp,
                        fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Normal,
                    ),
                    color = if (isSelected) colors.textPrimary else colors.textSecondary,
                    textAlign = TextAlign.Center,
                )
            }
        }
    }
}

@Composable
fun WheelTimePickerSheet(
    title: String = "选择时间",
    initialTime: LocalTime,
    minTimeInclusive: LocalTime? = null,
    onConfirm: (LocalTime) -> Unit,
    onDismiss: () -> Unit,
) {
    val colors = TodoTheme.colors
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var picked by remember(initialTime) { mutableStateOf(initialTime) }
    val isPastError = minTimeInclusive != null && picked.isBefore(minTimeInclusive)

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
                .padding(bottom = 20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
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
                    text = title,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = colors.textPrimary,
                )
                TextButton(
                    onClick = { onConfirm(picked) },
                    enabled = !isPastError,
                ) {
                    Text(
                        text = "完成",
                        color = if (isPastError) colors.textDisabled else colors.accent,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
            }

            WheelTimePicker(
                initialTime = initialTime,
                onTimeChange = { picked = it },
            )

            if (isPastError) {
                val minText = String.format(Locale.US, "%02d:%02d", minTimeInclusive.hour, minTimeInclusive.minute)
                Text(
                    text = "今天的时间需晚于当前时刻（请选择 $minText 及以后）",
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.danger,
                    modifier = Modifier.fillMaxWidth(),
                    textAlign = TextAlign.Center,
                )
            }
        }
    }
}

/**
 * Shared Reschedule / Schedule Date-Time Sheet (`T-D4`, Q2-06, Q2-10).
 * Used for left-swiping future tasks ("改时间…"), inbox tasks ("安排…"), and TaskDetailSheet ("改到…").
 */
@Composable
fun RescheduleDateSheet(
    title: String = "安排时间",
    initialDateTimeMs: Long? = null,
    onSelectEpochMs: (epochMs: Long, label: String) -> Unit,
    onDismiss: () -> Unit,
) {
    val colors = TodoTheme.colors
    val haptics = rememberTodoHaptics()
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val nowMs = remember { System.currentTimeMillis() }
    val zone = remember { ZoneId.systemDefault() }
    val nowZdt = remember(nowMs) { Instant.ofEpochMilli(nowMs).atZone(zone) }
    val today = remember(nowZdt) { nowZdt.toLocalDate() }

    val tonightTarget = remember(nowMs) {
        ReminderStateMachine.computeSnoozeTonightMs(nowMs, zone.id)
    }
    val tonightLabel = remember(nowMs) {
        ReminderStateMachine.tonightSnoozeLabel(nowMs, zone.id)
    }
    val tomorrow9Ms = remember(today) {
        ZonedDateTime.of(today.plusDays(1), LocalTime.of(9, 0), zone).toInstant().toEpochMilli()
    }
    val weekendDate = remember(today, nowZdt) {
        val nextSat = today.with(TemporalAdjusters.nextOrSame(DayOfWeek.SATURDAY))
        if (nextSat == today && nowZdt.hour >= 10) {
            today.with(TemporalAdjusters.next(DayOfWeek.SUNDAY))
        } else {
            nextSat
        }
    }
    val weekend10Ms = remember(weekendDate) {
        ZonedDateTime.of(weekendDate, LocalTime.of(10, 0), zone).toInstant().toEpochMilli()
    }
    val nextMondayDate = remember(today) {
        today.with(TemporalAdjusters.next(DayOfWeek.MONDAY))
    }
    val nextMonday9Ms = remember(nextMondayDate) {
        ZonedDateTime.of(nextMondayDate, LocalTime.of(9, 0), zone).toInstant().toEpochMilli()
    }

    var showCustomDatePicker by remember { mutableStateOf(false) }
    var customPickedDate by remember {
        mutableStateOf(
            initialDateTimeMs?.let {
                val d = Instant.ofEpochMilli(it).atZone(zone).toLocalDate()
                if (d.isBefore(today)) today else d
            } ?: today,
        )
    }
    var customPickedTime by remember {
        mutableStateOf(
            initialDateTimeMs?.let { Instant.ofEpochMilli(it).atZone(zone).toLocalTime().withSecond(0).withNano(0) }
                ?: LocalTime.of(9, 0),
        )
    }
    var showCustomTimeWheel by remember { mutableStateOf(false) }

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
                .padding(bottom = 22.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                color = colors.textPrimary,
            )

            IosGroupedCard(
                containerColor = colors.groupedSurface,
                contentPadding = PaddingValues(vertical = 2.dp),
            ) {
                RescheduleOptionRow(
                    icon = Icons.Rounded.NightsStay,
                    iconTint = colors.aiAccent,
                    title = tonightLabel,
                    subtitle = TodoFormatting.formatEpochDateTime(tonightTarget, zone),
                    onClick = {
                        haptics.contextClick()
                        onSelectEpochMs(tonightTarget, tonightLabel)
                    },
                )
                IosInsetDivider(startIndent = 48.dp)
                RescheduleOptionRow(
                    icon = Icons.Rounded.WbSunny,
                    iconTint = colors.warning,
                    title = "明天 09:00",
                    subtitle = TodoFormatting.formatSolarHeader(today.plusDays(1)),
                    onClick = {
                        haptics.contextClick()
                        onSelectEpochMs(tomorrow9Ms, "明天 09:00")
                    },
                )
                IosInsetDivider(startIndent = 48.dp)
                RescheduleOptionRow(
                    icon = Icons.Rounded.Weekend,
                    iconTint = colors.success,
                    title = "本周末 10:00",
                    subtitle = TodoFormatting.formatSolarHeader(weekendDate),
                    onClick = {
                        haptics.contextClick()
                        onSelectEpochMs(weekend10Ms, "${TodoFormatting.formatSolarHeader(weekendDate)} 10:00")
                    },
                )
                IosInsetDivider(startIndent = 48.dp)
                RescheduleOptionRow(
                    icon = Icons.Rounded.WorkOutline,
                    iconTint = colors.accent,
                    title = "下周一 09:00",
                    subtitle = TodoFormatting.formatSolarHeader(nextMondayDate),
                    onClick = {
                        haptics.contextClick()
                        onSelectEpochMs(nextMonday9Ms, "下周一 09:00")
                    },
                )
                IosInsetDivider(startIndent = 48.dp)
                RescheduleOptionRow(
                    icon = Icons.Rounded.CalendarMonth,
                    iconTint = colors.textSecondary,
                    title = "自定义日期与时间…",
                    subtitle = "选择任意日期与具体时刻",
                    onClick = {
                        haptics.segmentTick()
                        showCustomDatePicker = true
                    },
                )
            }
        }
    }

    if (showCustomDatePicker) {
        val todayUtcStart = remember(today) {
            today.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()
        }
        val datePickerState = rememberDatePickerState(
            initialSelectedDateMillis = customPickedDate.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli(),
            selectableDates = object : SelectableDates {
                override fun isSelectableDate(utcTimeMillis: Long): Boolean = utcTimeMillis >= todayUtcStart
            },
        )
        DatePickerDialog(
            onDismissRequest = { showCustomDatePicker = false },
            confirmButton = {
                TextButton(
                    onClick = {
                        val selectedMs = datePickerState.selectedDateMillis
                        if (selectedMs != null) {
                            customPickedDate = Instant.ofEpochMilli(selectedMs).atZone(ZoneOffset.UTC).toLocalDate()
                        }
                        // Q2-10: If user picks today and the initial clock time is already past, nudge to now + 10 min
                        // (or tomorrow 09:00 if already at 23:59 so LocalTime.plusMinutes(1) never wraps to 00:00).
                        val currentNow = Instant.ofEpochMilli(System.currentTimeMillis()).atZone(zone)
                        if (customPickedDate == currentNow.toLocalDate()) {
                            val nowTime = currentNow.toLocalTime()
                            if (nowTime.hour == 23 && nowTime.minute >= 59) {
                                customPickedDate = currentNow.toLocalDate().plusDays(1)
                                customPickedTime = LocalTime.of(9, 0)
                            } else {
                                val minAllowed = nowTime.plusMinutes(1).withSecond(0).withNano(0)
                                if (customPickedTime.isBefore(minAllowed)) {
                                    customPickedTime = nowTime.plusMinutes(10).withSecond(0).withNano(0)
                                        .let { t -> if (t.isBefore(minAllowed)) LocalTime.of(23, 59) else t }
                                }
                            }
                        }
                        showCustomDatePicker = false
                        showCustomTimeWheel = true
                    },
                ) {
                    Text("下一步", color = colors.accent, fontWeight = FontWeight.SemiBold)
                }
            },
            dismissButton = {
                TextButton(onClick = { showCustomDatePicker = false }) {
                    Text("取消", color = colors.textSecondary)
                }
            },
            colors = DatePickerDefaults.colors(containerColor = colors.elevatedSurface),
        ) {
            DatePicker(
                state = datePickerState,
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

    if (showCustomTimeWheel) {
        val currentNow = Instant.ofEpochMilli(System.currentTimeMillis()).atZone(zone)
        val minTimeForToday = if (customPickedDate == currentNow.toLocalDate()) {
            val nowTime = currentNow.toLocalTime()
            if (nowTime.hour == 23 && nowTime.minute >= 59) {
                LocalTime.MAX
            } else {
                nowTime.plusMinutes(1).withSecond(0).withNano(0)
            }
        } else {
            null
        }
        WheelTimePickerSheet(
            title = "${TodoFormatting.formatSolarHeader(customPickedDate)} · 选择时间",
            initialTime = customPickedTime,
            minTimeInclusive = minTimeForToday,
            onConfirm = { pickedTime ->
                customPickedTime = pickedTime
                showCustomTimeWheel = false
                val targetMs = ZonedDateTime.of(customPickedDate, pickedTime, zone).toInstant().toEpochMilli()
                val label = TodoFormatting.formatEpochDateTime(targetMs, zone)
                onSelectEpochMs(targetMs, label)
            },
            onDismiss = { showCustomTimeWheel = false },
        )
    }
}

@Composable
private fun RescheduleOptionRow(
    icon: ImageVector,
    iconTint: androidx.compose.ui.graphics.Color,
    title: String,
    subtitle: String,
    onClick: () -> Unit,
) {
    val colors = TodoTheme.colors
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = iconTint,
            modifier = Modifier.size(22.dp),
        )
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyLarge,
                fontWeight = FontWeight.Medium,
                color = colors.textPrimary,
            )
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall.tnumTextStyle(),
                color = colors.textSecondary,
            )
        }
    }
}
