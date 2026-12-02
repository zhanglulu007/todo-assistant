package com.todoassistant.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.snapping.rememberSnapFlingBehavior
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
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
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DatePicker
import androidx.compose.material3.DatePickerDefaults
import androidx.compose.material3.DatePickerDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.SelectableDates
import androidx.compose.material3.Surface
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
 * iOS-style snapping wheel time picker (`02-交互与易用性改造.md` §2.5).
 * Replaces M3 clock dial across TaskEditor, Settings, and Reschedule sheets.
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
            .height(196.dp),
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
            NumberWheelColumn(
                range = 0..23,
                selectedValue = selectedHour,
                onValueSelected = { h ->
                    selectedHour = h
                    haptics.segmentTick()
                    onTimeChange(LocalTime.of(h, selectedMinute))
                },
                labelSuffix = "时",
                modifier = Modifier.width(104.dp),
            )
            Text(
                text = ":",
                style = MaterialTheme.typography.headlineSmall.tnumTextStyle(),
                fontWeight = FontWeight.Bold,
                color = colors.textPrimary,
                modifier = Modifier.padding(horizontal = 8.dp),
            )
            NumberWheelColumn(
                range = 0..59,
                selectedValue = selectedMinute,
                onValueSelected = { m ->
                    selectedMinute = m
                    haptics.segmentTick()
                    onTimeChange(LocalTime.of(selectedHour, m))
                },
                labelSuffix = "分",
                modifier = Modifier.width(104.dp),
            )
        }
    }
}

@Composable
private fun NumberWheelColumn(
    range: IntRange,
    selectedValue: Int,
    onValueSelected: (Int) -> Unit,
    labelSuffix: String,
    modifier: Modifier = Modifier,
) {
    val colors = TodoTheme.colors
    val items = remember(range) { range.toList() }
    val itemHeight = 40.dp
    // 2 empty padding rows above and below so item index `i` centers when `firstVisibleItemIndex == i`.
    val initialIndex = (selectedValue - range.first).coerceIn(0, items.lastIndex)
    val listState = rememberLazyListState(initialFirstVisibleItemIndex = initialIndex)
    val snapBehavior = rememberSnapFlingBehavior(lazyListState = listState)

    val centerIndex by remember {
        derivedStateOf {
            val idx = listState.firstVisibleItemIndex +
                if (listState.firstVisibleItemScrollOffset > 40) 1 else 0
            idx.coerceIn(0, items.lastIndex)
        }
    }

    LaunchedEffect(listState) {
        snapshotFlow { centerIndex }
            .distinctUntilChanged()
            .drop(1)
            .collect { idx ->
                onValueSelected(items[idx])
            }
    }

    LazyColumn(
        state = listState,
        flingBehavior = snapBehavior,
        contentPadding = PaddingValues(vertical = itemHeight * 2),
        modifier = modifier.height(itemHeight * 5),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        items(items.size, key = { items[it] }) { idx ->
            val value = items[idx]
            val distance = kotlin.math.abs(idx - centerIndex)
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
                    text = String.format(Locale.US, "%02d%s", value, if (isSelected) " $labelSuffix" else ""),
                    style = MaterialTheme.typography.titleLarge.tnumTextStyle().copy(
                        fontSize = if (isSelected) 21.sp else 17.sp,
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
    onConfirm: (LocalTime) -> Unit,
    onDismiss: () -> Unit,
) {
    val colors = TodoTheme.colors
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var picked by remember(initialTime) { mutableStateOf(initialTime) }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = colors.elevatedSurface,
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
                TextButton(onClick = { onConfirm(picked) }) {
                    Text("完成", color = colors.accent, fontWeight = FontWeight.SemiBold)
                }
            }

            WheelTimePicker(
                initialTime = initialTime,
                onTimeChange = { picked = it },
            )
        }
    }
}

/**
 * Shared Reschedule / Schedule Date-Time Sheet (`02-交互与易用性改造.md` §4.3, §5).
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
    val today = remember(nowMs) { Instant.ofEpochMilli(nowMs).atZone(zone).toLocalDate() }

    val tonightTarget = remember(nowMs) {
        ReminderStateMachine.computeSnoozeTonightMs(nowMs, zone.id)
    }
    val tonightLabel = remember(nowMs) {
        ReminderStateMachine.tonightSnoozeLabel(nowMs, zone.id)
    }
    val tomorrow9Ms = remember(today) {
        ZonedDateTime.of(today.plusDays(1), LocalTime.of(9, 0), zone).toInstant().toEpochMilli()
    }
    val weekendDate = remember(today) {
        val nextSat = today.with(TemporalAdjusters.nextOrSame(DayOfWeek.SATURDAY))
        if (nextSat == today && Instant.ofEpochMilli(nowMs).atZone(zone).hour >= 10) {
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
            initialDateTimeMs?.let { Instant.ofEpochMilli(it).atZone(zone).toLocalDate() } ?: today,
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
        containerColor = colors.elevatedSurface,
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
        WheelTimePickerSheet(
            title = "${TodoFormatting.formatSolarHeader(customPickedDate)} · 选择时间",
            initialTime = customPickedTime,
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
