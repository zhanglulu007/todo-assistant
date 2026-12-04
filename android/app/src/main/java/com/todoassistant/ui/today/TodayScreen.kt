package com.todoassistant.ui.today

import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.CalendarMonth
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.SkipNext
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.Inbox
import androidx.compose.material.icons.rounded.MoreHoriz
import androidx.compose.material.icons.rounded.QrCodeScanner
import androidx.compose.material.icons.rounded.Schedule
import androidx.compose.material.icons.rounded.Snooze
import androidx.compose.material.icons.rounded.Sync
import androidx.compose.material.icons.rounded.Timer
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material.icons.rounded.WbSunny
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.SwipeToDismissBox
import androidx.compose.material3.SwipeToDismissBoxValue
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.material3.rememberSwipeToDismissBoxState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.todoassistant.domain.AckMode
import com.todoassistant.domain.DayCategory
import com.todoassistant.domain.OccurrenceState
import com.todoassistant.domain.OccurrenceWithTask
import com.todoassistant.domain.ReminderStateMachine
import com.todoassistant.domain.SyncUiState
import com.todoassistant.domain.Tag
import com.todoassistant.domain.TriggerType
import com.todoassistant.domain.presentation.PresentationAccent
import com.todoassistant.domain.presentation.PresentationKind
import com.todoassistant.domain.presentation.ReminderPresentation
import com.todoassistant.platform.dnd.DndSnapshot
import com.todoassistant.ui.common.rememberTodoHaptics
import com.todoassistant.ui.components.ActiveTimerCard
import com.todoassistant.ui.components.GroupedPosition
import com.todoassistant.ui.components.IosBadgePill
import com.todoassistant.ui.components.IosCircularCheckbox
import com.todoassistant.ui.components.IosEmptyState
import com.todoassistant.ui.components.IosPageHeader
import com.todoassistant.ui.components.IosSectionHeader
import com.todoassistant.ui.components.IosSkeletonRow
import com.todoassistant.ui.components.RescheduleDateSheet
import com.todoassistant.ui.components.TagPill
import com.todoassistant.ui.components.TaskRowModel
import com.todoassistant.ui.components.TodoFormatting
import com.todoassistant.ui.components.groupedItemShape
import com.todoassistant.ui.components.groupedPositionOf
import com.todoassistant.ui.theme.TodoTheme
import com.todoassistant.ui.theme.tnumTextStyle
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.ZoneId

/**
 * T-D1 / `02-交互与易用性改造.md` §4:
 * Redesigned Today screen with:
 * - 7-day week strip with task dots and "回到今天"
 * - Conditional holiday/weekend badge & circular progress ring
 * - Unified Sync status dot ("在线 / 连接中 / 离线 / 未配对")
 * - Conditional dismissible Reliability Banner
 * - Virtualized per-row Lazy items with `key = occ.id`, `animateItem()`, 40% swipe threshold,
 *   optimistic checkmark animation, smart left-swipe (due -> +10m; future/inbox -> RescheduleDateSheet),
 *   merged recurring missed items, batch actions, Inbox & Tomorrow previews, and long-press FAB.
 */
@OptIn(ExperimentalLayoutApi::class, ExperimentalFoundationApi::class)
@Composable
fun TodayScreen(
    onCreateTask: () -> Unit,
    onEditTask: (String) -> Unit,
    onOpenPairing: () -> Unit,
    onOpenReliability: () -> Unit = {},
    onOpenDndStrategy: () -> Unit = {},
    onOpenPlan: (String?) -> Unit = {},
    requestedDate: Pair<Long, LocalDate>? = null,
    scrollToTopTrigger: Int = 0,
    viewModel: TodayViewModel = hiltViewModel(),
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val syncState by viewModel.syncState.collectAsStateWithLifecycle()
    val isPullRefreshing by viewModel.isPullRefreshing.collectAsStateWithLifecycle()
    val snapshot = uiState.snapshot
    val colors = TodoTheme.colors
    val haptics = rememberTodoHaptics()
    val listState = rememberLazyListState()
    val scope = rememberCoroutineScope()
    val zone = remember { ZoneId.systemDefault() }

    var expandAllAttention by rememberSaveable { mutableStateOf(false) }
    var showInboxSection by rememberSaveable { mutableStateOf(true) }
    var showTomorrowSection by rememberSaveable { mutableStateOf(false) }
    var showCompletedSection by rememberSaveable { mutableStateOf(false) }
    var showSyncDialog by remember { mutableStateOf(false) }
    var attentionBatchMenuExpanded by remember { mutableStateOf(false) }
    var itemForReschedule by remember { mutableStateOf<OccurrenceWithTask?>(null) }

    // U-13: Optimistic completion visual set (250ms fill + strikethrough -> 300ms delay -> commit)
    var pendingCompleteIds by remember { mutableStateOf(emptySet<String>()) }

    val isScrolled by remember {
        derivedStateOf { listState.firstVisibleItemIndex > 0 || listState.firstVisibleItemScrollOffset > 8 }
    }

    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        viewModel.refreshDateAndExpand()
    }

    LaunchedEffect(scrollToTopTrigger) {
        if (scrollToTopTrigger > 0) {
            listState.animateScrollToItem(0)
        }
    }

    LaunchedEffect(requestedDate) {
        requestedDate?.second?.let { targetDate ->
            viewModel.selectDate(targetDate)
        }
    }

    fun triggerOptimisticDone(item: OccurrenceWithTask, extraIds: List<String> = emptyList()) {
        if (item.occurrence.id in pendingCompleteIds) return
        haptics.confirm()
        pendingCompleteIds = pendingCompleteIds + item.occurrence.id
        scope.launch {
            delay(320L)
            viewModel.markDone(item, extraIds)
            delay(250L)
            pendingCompleteIds = pendingCompleteIds - item.occurrence.id
        }
    }

    // U2-06: Include needsAttention in progress denominator so the ring never shows full green while overdue items remain!
    val needsAttentionForRing = if (uiState.isViewingToday) snapshot.attentionCounts.needsAttention else 0
    val totalDayCount = snapshot.todayPending.size + snapshot.todayCompleted.size + needsAttentionForRing
    val doneDayCount = snapshot.todayCompleted.size
    val visibleAttention = if (expandAllAttention) {
        uiState.attentionEntries
    } else {
        uiState.attentionEntries.take(3)
    }
    val hiddenAttentionCount = (uiState.attentionEntries.size - visibleAttention.size).coerceAtLeast(0)

    Scaffold(
        containerColor = colors.canvas,
        topBar = {
            IosPageHeader(
                title = if (uiState.isViewingToday) "今天" else uiState.solarText,
                showBottomDivider = isScrolled,
                subtitle = {
                    // X-07: FlowRow avoids truncation at 1.3x–1.5x font scale
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                        itemVerticalAlignment = Alignment.CenterVertically,
                    ) {
                        val dateLine = buildString {
                            if (uiState.isViewingToday) {
                                append(uiState.solarText)
                                if (uiState.lunarText.isNotBlank()) append(" · ")
                            }
                            append(uiState.lunarText)
                        }
                        if (dateLine.isNotBlank()) {
                            Text(
                                text = dateLine,
                                style = MaterialTheme.typography.bodySmall,
                                color = colors.textSecondary,
                            )
                        }
                        // 02 §4.1: Only show DayCategory badge on holidays, adjusted workdays, or weekends
                        ConditionalDayCategoryBadge(uiState.dayCategory, uiState.selectedDate)
                        if (totalDayCount > 0) {
                            MiniProgressBadge(
                                done = doneDayCount,
                                total = totalDayCount,
                                hasUnresolvedAttention = needsAttentionForRing > 0,
                            )
                        }
                    }
                },
                actions = {
                    if (!uiState.isViewingToday) {
                        Surface(
                            onClick = {
                                haptics.segmentTick()
                                viewModel.jumpToToday()
                            },
                            shape = RoundedCornerShape(999.dp),
                            color = colors.accentContainer,
                        ) {
                            Text(
                                text = "回到今天",
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.SemiBold,
                                color = colors.onAccentContainer,
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                            )
                        }
                    }
                    UnifiedSyncDotButton(
                        syncState = syncState,
                        onClick = { showSyncDialog = true },
                    )
                },
            )
        },
        floatingActionButton = {
            // 02 §4.5: Tap -> QuickAdd (with selected date); Long-press -> Full Editor
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = colors.accent,
                contentColor = colors.onAccent,
                shadowElevation = 4.dp,
                modifier = Modifier
                    .size(56.dp)
                    .clip(RoundedCornerShape(16.dp))
                    .combinedClickable(
                        onClick = {
                            haptics.contextClick()
                            viewModel.openQuickAdd(uiState.selectedDate)
                        },
                        onLongClick = {
                            haptics.longPress()
                            onCreateTask()
                        },
                    ),
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(Icons.Rounded.Add, contentDescription = "快速添加（长按打开完整编辑）")
                }
            }
        },
    ) { innerPadding ->
        PullToRefreshBox(
            isRefreshing = isPullRefreshing,
            onRefresh = viewModel::pullToRefresh,
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
        ) {
            LazyColumn(
                state = listState,
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 108.dp),
            ) {
                // 1. 7-day Week Strip
                item(key = "week_strip") {
                    WeekDateStrip(
                        dates = uiState.weekDates,
                        today = uiState.todayDate,
                        selectedDate = uiState.selectedDate,
                        dotCounts = uiState.dateDotCounts,
                        onSelectDate = { d ->
                            haptics.segmentTick()
                            viewModel.selectDate(d)
                        },
                        modifier = Modifier.padding(bottom = 12.dp),
                    )
                }

                // 2. Conditional Reliability Banner
                if (uiState.showReliabilityBanner) {
                    item(key = "reliability_banner") {
                        ReliabilityWarningBanner(
                            missingCount = uiState.reliabilityMissingCount,
                            onOpen = onOpenReliability,
                            onDismiss = {
                                haptics.segmentTick()
                                viewModel.dismissReliabilityBanner()
                            },
                            modifier = Modifier
                                .animateItem()
                                .padding(bottom = 12.dp),
                        )
                    }
                }

                // 2b. System DND / Alarm Volume Banner (DND-08: red non-dismissible when blocked; daily dismissible moon banner when active)
                val dnd = uiState.dndSnapshot
                val showRedDndBanner = !dnd.canStrongAlarmAudiblyRing
                val showSubtleDndBanner = dnd.canStrongAlarmAudiblyRing && dnd.active && !uiState.dndBannerDismissedToday
                if (showRedDndBanner || showSubtleDndBanner) {
                    item(key = "dnd_banner") {
                        TodayDndStatusBanner(
                            dnd = dnd,
                            isDanger = showRedDndBanner,
                            onOpenDndStrategy = onOpenDndStrategy,
                            onDismiss = if (showRedDndBanner) null else {
                                {
                                    haptics.segmentTick()
                                    viewModel.dismissDndBannerToday()
                                }
                            },
                            modifier = Modifier
                                .animateItem()
                                .padding(bottom = 12.dp),
                        )
                    }
                }

                // 3. Loading Skeleton (U-16: avoid empty-state flash on cold start)
                if (!uiState.isLoaded) {
                    items(3, key = { "skeleton_$it" }) { idx ->
                        IosSkeletonRow(position = groupedPositionOf(idx, 3))
                    }
                    return@LazyColumn
                }

                // 4. "需要处理" Section (Red)
                if (uiState.isViewingToday && uiState.attentionEntries.isNotEmpty()) {
                    item(key = "hdr_attention") {
                        IosSectionHeader(
                            title = "需要处理",
                            count = uiState.snapshot.attentionCounts.needsAttention,
                            leadingIcon = Icons.Rounded.WarningAmber,
                            accentColor = colors.danger,
                            badgeContainerColor = colors.dangerContainer,
                            badgeContentColor = colors.onDangerContainer,
                            modifier = Modifier
                                .animateItem()
                                .padding(top = 4.dp, bottom = 6.dp),
                            trailing = {
                                Box {
                                    IconButton(
                                        onClick = { attentionBatchMenuExpanded = true },
                                        modifier = Modifier.minimumInteractiveComponentSize(),
                                    ) {
                                        Icon(
                                            imageVector = Icons.Rounded.MoreHoriz,
                                            contentDescription = "批量处理",
                                            tint = colors.danger,
                                            modifier = Modifier.size(20.dp),
                                        )
                                    }
                                    DropdownMenu(
                                        expanded = attentionBatchMenuExpanded,
                                        onDismissRequest = { attentionBatchMenuExpanded = false },
                                        containerColor = colors.elevatedSurface,
                                    ) {
                                        DropdownMenuItem(
                                            text = { Text("全部标记完成", color = colors.textPrimary) },
                                            onClick = {
                                                attentionBatchMenuExpanded = false
                                                haptics.confirm()
                                                viewModel.batchDoneAttention()
                                            },
                                        )
                                        val tonightLbl = ReminderStateMachine.tonightSnoozeLabel(uiState.nowMs, zone.id)
                                        DropdownMenuItem(
                                            text = { Text("全部推迟至 $tonightLbl", color = colors.textPrimary) },
                                            onClick = {
                                                attentionBatchMenuExpanded = false
                                                haptics.contextClick()
                                                viewModel.batchSnoozeAttentionTonight()
                                            },
                                        )
                                    }
                                }
                            },
                        )
                    }
                    itemsIndexed(
                        items = visibleAttention,
                        key = { _, entry -> "attn_${entry.primary.occurrence.id}" },
                    ) { idx, entry ->
                        if (entry.primary.task.triggerType == TriggerType.TIMER) {
                            // W2-04 / T-A2: Overtime timers belong in "需要处理" and render with live overtime ActiveTimerCard (+5m / 完成 / 取消).
                            Box(
                                modifier = Modifier
                                    .animateItem()
                                    .padding(bottom = 8.dp),
                            ) {
                                ActiveTimerCard(
                                    item = entry.primary,
                                    startedAtMs = snapshot.timerStartedAtMap[entry.primary.occurrence.id],
                                    onDone = { viewModel.markDone(entry.primary) },
                                    onSnooze10m = { viewModel.extendTimerMinutes(entry.primary, 10) },
                                    onExtend5m = { viewModel.extendTimerMinutes(entry.primary, 5) },
                                    onCancel = { viewModel.cancelActiveTimer(entry.primary) },
                                    onOpenDetail = { viewModel.openDetail(entry.primary.occurrence.id) },
                                )
                            }
                        } else {
                            val pos = groupedPositionOf(idx, visibleAttention.size + if (hiddenAttentionCount > 0) 1 else 0)
                            TodaySwipeableTaskRow(
                                item = entry.primary,
                                tags = uiState.tagsByTaskId[entry.primary.task.id].orEmpty(),
                                nowMs = uiState.nowMs,
                                zone = zone,
                                position = pos,
                                showBottomDivider = idx < visibleAttention.lastIndex || hiddenAttentionCount > 0,
                                missedMergeCount = entry.missedCount,
                                isOptimisticDone = entry.primary.occurrence.id in pendingCompleteIds,
                                onToggleDone = { triggerOptimisticDone(entry.primary, entry.duplicateOccurrenceIds) },
                                onSwipeDone = { triggerOptimisticDone(entry.primary, entry.duplicateOccurrenceIds) },
                                onSwipeLeft = { viewModel.snoozeMinutes(entry.primary, 10) },
                                onOpenDetail = { viewModel.openDetail(entry.primary.occurrence.id) },
                                onEdit = { onEditTask(entry.primary.task.id) },
                                onSnooze10m = { viewModel.snoozeMinutes(entry.primary, 10) },
                                onSnoozeTonight = { viewModel.snoozeTonight(entry.primary) },
                                onReschedule = { itemForReschedule = entry.primary },
                                onSkip = { viewModel.markSkipped(entry.primary) },
                                onDelete = { viewModel.deleteTask(entry.primary) },
                                modifier = Modifier.animateItem(),
                            )
                        }
                    }
                    if (hiddenAttentionCount > 0) {
                        item(key = "attn_expand_more") {
                            Surface(
                                onClick = {
                                    haptics.segmentTick()
                                    expandAllAttention = true
                                },
                                shape = groupedItemShape(GroupedPosition.BOTTOM),
                                color = colors.groupedSurface,
                                border = BorderStroke(0.5.dp, colors.hairline),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .animateItem(),
                            ) {
                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(vertical = 11.dp),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Text(
                                        text = "还有 $hiddenAttentionCount 项待处理 ▾",
                                        style = MaterialTheme.typography.labelLarge,
                                        color = colors.danger,
                                    )
                                }
                            }
                        }
                    }
                    item(key = "sp_attention") { Spacer(modifier = Modifier.height(14.dp)) }
                }

                // 5. "计时中" Section
                if (uiState.isViewingToday && snapshot.activeTimers.isNotEmpty()) {
                    item(key = "hdr_timers") {
                        IosSectionHeader(
                            title = "计时中",
                            count = snapshot.activeTimers.size,
                            leadingIcon = Icons.Rounded.Timer,
                            accentColor = colors.warning,
                            badgeContainerColor = colors.warningContainer,
                            badgeContentColor = colors.onWarningContainer,
                            modifier = Modifier
                                .animateItem()
                                .padding(bottom = 8.dp),
                        )
                    }
                    itemsIndexed(
                        items = snapshot.activeTimers,
                        key = { _, item -> "timer_${item.occurrence.id}" },
                    ) { _, item ->
                        Box(
                            modifier = Modifier
                                .animateItem()
                                .padding(bottom = 10.dp),
                        ) {
                            ActiveTimerCard(
                                item = item,
                                startedAtMs = snapshot.timerStartedAtMap[item.occurrence.id],
                                onDone = { viewModel.markDone(item) },
                                onSnooze10m = { viewModel.extendTimerMinutes(item, 10) },
                                onExtend5m = { viewModel.extendTimerMinutes(item, 5) },
                                onCancel = { viewModel.cancelActiveTimer(item) },
                                onOpenDetail = { viewModel.openDetail(item.occurrence.id) },
                            )
                        }
                    }
                    item(key = "sp_timers") { Spacer(modifier = Modifier.height(6.dp)) }
                }

                // 6. "今日待办" (or Selected Day) Section
                if (snapshot.todayPending.isNotEmpty()) {
                    item(key = "hdr_pending") {
                        IosSectionHeader(
                            title = if (uiState.isViewingToday) "今日待办" else "当日待办",
                            count = snapshot.todayPending.size,
                            leadingIcon = Icons.Rounded.Schedule,
                            accentColor = colors.accent,
                            badgeContainerColor = colors.accentContainer,
                            badgeContentColor = colors.onAccentContainer,
                            modifier = Modifier
                                .animateItem()
                                .padding(bottom = 6.dp),
                        )
                    }
                    itemsIndexed(
                        items = snapshot.todayPending,
                        key = { _, item -> "pend_${item.occurrence.id}" },
                    ) { idx, item ->
                        val effectiveMs = item.occurrence.snoozeUntilMs ?: item.occurrence.scheduledAtMs
                        val isAlreadyDue = effectiveMs != null && effectiveMs <= uiState.nowMs
                        TodaySwipeableTaskRow(
                            item = item,
                            tags = uiState.tagsByTaskId[item.task.id].orEmpty(),
                            nowMs = uiState.nowMs,
                            zone = zone,
                            viewingDate = uiState.selectedDate,
                            position = groupedPositionOf(idx, snapshot.todayPending.size),
                            showBottomDivider = idx < snapshot.todayPending.lastIndex,
                            isOptimisticDone = item.occurrence.id in pendingCompleteIds,
                            onToggleDone = { triggerOptimisticDone(item) },
                            onSwipeDone = { triggerOptimisticDone(item) },
                            // U-03: Smart left swipe — past due => +10m; future => Reschedule sheet
                            onSwipeLeft = {
                                if (isAlreadyDue) {
                                    viewModel.snoozeMinutes(item, 10)
                                } else {
                                    itemForReschedule = item
                                }
                            },
                            leftSwipeLabel = if (isAlreadyDue) "10 分钟后" else "改时间…",
                            onOpenDetail = { viewModel.openDetail(item.occurrence.id) },
                            onEdit = { onEditTask(item.task.id) },
                            onSnooze10m = { viewModel.snoozeMinutes(item, 10) },
                            onSnoozeTonight = { viewModel.snoozeTonight(item) },
                            onReschedule = { itemForReschedule = item },
                            onSkip = { viewModel.markSkipped(item) },
                            onDelete = { viewModel.deleteTask(item) },
                            modifier = Modifier.animateItem(),
                        )
                    }
                    item(key = "sp_pending") { Spacer(modifier = Modifier.height(14.dp)) }
                } else if (uiState.attentionEntries.isEmpty() && snapshot.activeTimers.isEmpty()) {
                    // Empty day state
                    item(key = "empty_today") {
                        IosEmptyState(
                            icon = Icons.Rounded.CheckCircle,
                            title = if (uiState.isViewingToday) "今天安排已清空" else "该日暂无待办",
                            subtitle = if (snapshot.tomorrowPreview.isNotEmpty() && uiState.isViewingToday) {
                                val next = snapshot.tomorrowPreview.first()
                                val timeTxt = (next.occurrence.snoozeUntilMs ?: next.occurrence.scheduledAtMs)
                                    ?.let { TodoFormatting.formatEpochTime(it, zone) }
                                    .orEmpty()
                                "明天第一项：$timeTxt ${next.task.title}"
                            } else {
                                "点击右下角 + 快速记录新待办，长按进入完整编辑"
                            },
                            iconTint = colors.success,
                            iconContainerColor = colors.successContainer,
                            modifier = Modifier
                                .animateItem()
                                .padding(bottom = 14.dp),
                        )
                    }
                }

                // 7. "收件箱" Preview Section (U-08, today view only)
                if (uiState.isViewingToday && snapshot.inboxItems.isNotEmpty()) {
                    val inboxPreview = snapshot.inboxItems.take(3)
                    item(key = "hdr_inbox") {
                        CollapsibleSectionHeader(
                            title = "收件箱",
                            count = snapshot.inboxItems.size,
                            icon = Icons.Rounded.Inbox,
                            expanded = showInboxSection,
                            onToggle = {
                                haptics.segmentTick()
                                showInboxSection = !showInboxSection
                            },
                            trailingActionLabel = if (snapshot.inboxItems.size > 3) "查看全部 ›" else null,
                            onTrailingAction = { onOpenPlan("inbox") },
                            modifier = Modifier
                                .animateItem()
                                .padding(bottom = 6.dp),
                        )
                    }
                    if (showInboxSection) {
                        itemsIndexed(
                            items = inboxPreview,
                            key = { _, item -> "inbox_${item.occurrence.id}" },
                        ) { idx, item ->
                            TodaySwipeableTaskRow(
                                item = item,
                                tags = uiState.tagsByTaskId[item.task.id].orEmpty(),
                                nowMs = uiState.nowMs,
                                zone = zone,
                                position = groupedPositionOf(idx, inboxPreview.size),
                                showBottomDivider = idx < inboxPreview.lastIndex,
                                isOptimisticDone = item.occurrence.id in pendingCompleteIds,
                                onToggleDone = { triggerOptimisticDone(item) },
                                onSwipeDone = { triggerOptimisticDone(item) },
                                onSwipeLeft = { itemForReschedule = item },
                                leftSwipeLabel = "安排…",
                                onOpenDetail = { viewModel.openDetail(item.occurrence.id) },
                                onEdit = { onEditTask(item.task.id) },
                                onSnooze10m = { viewModel.snoozeMinutes(item, 10) },
                                onSnoozeTonight = { viewModel.snoozeTonight(item) },
                                onReschedule = { itemForReschedule = item },
                                onSkip = { viewModel.markSkipped(item) },
                                onDelete = { viewModel.deleteTask(item) },
                                modifier = Modifier.animateItem(),
                            )
                        }
                    }
                    item(key = "sp_inbox") { Spacer(modifier = Modifier.height(14.dp)) }
                }

                // 8. "明天" Collapsed Preview Section (02 §4.1, today view only)
                if (uiState.isViewingToday && snapshot.tomorrowPreview.isNotEmpty()) {
                    val previewList = snapshot.tomorrowPreview.take(3)
                    item(key = "hdr_tomorrow") {
                        CollapsibleSectionHeader(
                            title = "明天",
                            count = snapshot.tomorrowPreview.size,
                            icon = Icons.Rounded.WbSunny,
                            expanded = showTomorrowSection,
                            onToggle = {
                                haptics.segmentTick()
                                showTomorrowSection = !showTomorrowSection
                            },
                            trailingActionLabel = "查看计划 ›",
                            onTrailingAction = { onOpenPlan("upcoming") },
                            modifier = Modifier
                                .animateItem()
                                .padding(bottom = 6.dp),
                        )
                    }
                    if (showTomorrowSection) {
                        itemsIndexed(
                            items = previewList,
                            key = { _, item -> "tmrw_${item.occurrence.id}" },
                        ) { idx, item ->
                            CompactPreviewRow(
                                item = item,
                                zone = zone,
                                position = groupedPositionOf(idx, previewList.size),
                                showBottomDivider = idx < previewList.lastIndex,
                                onClick = { viewModel.openDetail(item.occurrence.id) },
                                modifier = Modifier.animateItem(),
                            )
                        }
                    }
                    item(key = "sp_tomorrow") { Spacer(modifier = Modifier.height(14.dp)) }
                }

                // 9. "已完成" Collapsed Section (U-20: tap opens DetailSheet, no duplicate row-end "撤销" button)
                if (snapshot.todayCompleted.isNotEmpty()) {
                    item(key = "hdr_done") {
                        CollapsibleSectionHeader(
                            title = "已完成",
                            count = snapshot.todayCompleted.size,
                            icon = Icons.Rounded.CheckCircle,
                            expanded = showCompletedSection,
                            onToggle = {
                                haptics.segmentTick()
                                showCompletedSection = !showCompletedSection
                            },
                            modifier = Modifier
                                .animateItem()
                                .padding(bottom = 6.dp),
                        )
                    }
                    if (showCompletedSection) {
                        itemsIndexed(
                            items = snapshot.todayCompleted,
                            key = { _, item -> "done_${item.occurrence.id}" },
                        ) { idx, item ->
                            CompletedTaskRow(
                                item = item,
                                zone = zone,
                                position = groupedPositionOf(idx, snapshot.todayCompleted.size),
                                showBottomDivider = idx < snapshot.todayCompleted.lastIndex,
                                onClick = { viewModel.openDetail(item.occurrence.id) },
                                modifier = Modifier.animateItem(),
                            )
                        }
                    }
                }
            }
        }
    }

    // Reschedule / Schedule Sheet
    val rescheduleTarget = itemForReschedule
    if (rescheduleTarget != null) {
        RescheduleDateSheet(
            title = if (rescheduleTarget.task.triggerType == TriggerType.INBOX) {
                "安排「${rescheduleTarget.task.title}」"
            } else {
                "修改「${rescheduleTarget.task.title}」时间"
            },
            initialDateTimeMs = rescheduleTarget.occurrence.snoozeUntilMs ?: rescheduleTarget.occurrence.scheduledAtMs,
            onSelectEpochMs = { targetMs, label ->
                itemForReschedule = null
                viewModel.rescheduleItem(rescheduleTarget, targetMs, label)
            },
            onDismiss = { itemForReschedule = null },
        )
    }

    // Unified Sync Status Detail Dialog (02 §4.1, §11)
    if (showSyncDialog) {
        SyncDetailDialog(
            syncState = syncState,
            onSyncNow = {
                showSyncDialog = false
                viewModel.syncNow()
            },
            onOpenPairing = {
                showSyncDialog = false
                onOpenPairing()
            },
            onDismiss = { showSyncDialog = false },
        )
    }
}

@Composable
private fun ConditionalDayCategoryBadge(dayCategory: DayCategory, date: LocalDate) {
    val colors = TodoTheme.colors
    // 02 §4.1: Only show badge on holidays, adjusted workdays, or weekends — omit on ordinary workdays.
    val isWeekend = date.dayOfWeek == DayOfWeek.SATURDAY || date.dayOfWeek == DayOfWeek.SUNDAY
    val labelAndColors: Triple<String, Color, Color>? = when (dayCategory) {
        DayCategory.STATUTORY_HOLIDAY -> Triple("法定节假日", colors.successContainer, colors.onSuccessContainer)
        DayCategory.MAKEUP_WORKDAY -> Triple("调休补班", colors.warningContainer, colors.onWarningContainer)
        DayCategory.WEEKEND -> Triple("周末", colors.accentContainer, colors.onAccentContainer)
        DayCategory.WORKDAY -> if (isWeekend) Triple("补班", colors.warningContainer, colors.onWarningContainer) else null
    }
    if (labelAndColors != null) {
        IosBadgePill(
            text = labelAndColors.first,
            containerColor = labelAndColors.second,
            contentColor = labelAndColors.third,
        )
    }
}

@Composable
private fun MiniProgressBadge(
    done: Int,
    total: Int,
    hasUnresolvedAttention: Boolean = false,
) {
    val colors = TodoTheme.colors
    val progress = (done.toFloat() / total.coerceAtLeast(1).toFloat()).coerceIn(0f, 1f)
    val allDone = done >= total && total > 0 && !hasUnresolvedAttention
    val ringColor = when {
        allDone -> colors.success
        hasUnresolvedAttention -> colors.danger
        else -> colors.accent
    }
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        Canvas(modifier = Modifier.size(16.dp)) {
            val stroke = 2.5.dp.toPx()
            drawArc(
                color = colors.textDisabled,
                startAngle = 0f,
                sweepAngle = 360f,
                useCenter = false,
                style = Stroke(width = stroke, cap = StrokeCap.Round),
            )
            if (progress > 0f) {
                drawArc(
                    color = ringColor,
                    startAngle = -90f,
                    sweepAngle = 360f * progress,
                    useCenter = false,
                    style = Stroke(width = stroke, cap = StrokeCap.Round),
                )
            }
        }
        Text(
            text = "$done/$total",
            style = MaterialTheme.typography.labelMedium.tnumTextStyle(),
            color = when {
                allDone -> colors.onSuccessContainer
                hasUnresolvedAttention -> colors.danger
                else -> colors.textSecondary
            },
        )
    }
}

@Composable
private fun TodayDndStatusBanner(
    dnd: DndSnapshot,
    isDanger: Boolean,
    onOpenDndStrategy: () -> Unit,
    onDismiss: (() -> Unit)?,
    modifier: Modifier = Modifier,
) {
    val colors = TodoTheme.colors
    val container = if (isDanger) colors.dangerContainer else colors.accentContainer.copy(alpha = 0.55f)
    val border = if (isDanger) colors.danger.copy(alpha = 0.4f) else colors.accent.copy(alpha = 0.25f)
    val contentColor = if (isDanger) colors.onDangerContainer else colors.onAccentContainer
    Surface(
        onClick = onOpenDndStrategy,
        shape = RoundedCornerShape(14.dp),
        color = container,
        border = BorderStroke(0.5.dp, border),
        modifier = modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            if (isDanger) {
                Icon(
                    imageVector = Icons.Rounded.WarningAmber,
                    contentDescription = null,
                    tint = colors.danger,
                    modifier = Modifier.size(20.dp),
                )
            } else {
                Text(text = "🌙", style = MaterialTheme.typography.titleMedium)
            }
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = when {
                        dnd.isAlarmStreamMuted -> "系统闹钟音量为 0 · 强提醒无法响铃"
                        isDanger -> "系统勿扰已静音闹钟 · 强提醒无声"
                        else -> "系统勿扰中（${dnd.filterLabelZh}）"
                    },
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold,
                    color = contentColor,
                )
                Text(
                    text = if (isDanger) {
                        "点按前往勿扰策略或调高系统闹钟音量"
                    } else {
                        "已按你的勿扰策略分流提醒，强提醒仍可响铃 · 点按调整"
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = contentColor.copy(alpha = 0.85f),
                )
            }
            if (onDismiss != null) {
                IconButton(
                    onClick = onDismiss,
                    modifier = Modifier.size(28.dp),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Close,
                        contentDescription = "今日不再提示",
                        tint = contentColor,
                        modifier = Modifier.size(16.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun UnifiedSyncDotButton(
    syncState: SyncUiState,
    onClick: () -> Unit,
) {
    val colors = TodoTheme.colors
    // 02 §11: Unified sync status words across the whole app: 在线 / 连接中 / 离线 / 未配对
    val (label, dotColor) = when {
        !syncState.isPaired -> "未配对" to colors.textTertiary
        syncState.isSyncing -> "连接中" to colors.accent
        syncState.wsConnected -> "在线" to colors.success
        else -> "离线" to if (syncState.lastError != null) colors.danger else colors.textTertiary
    }
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(999.dp),
        color = colors.groupedSurface,
        border = BorderStroke(0.5.dp, colors.hairline),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(8.dp)
                    .clip(CircleShape)
                    .background(dotColor),
            )
            Text(
                text = label,
                style = MaterialTheme.typography.labelMedium,
                color = colors.textSecondary,
            )
        }
    }
}

@Composable
private fun WeekDateStrip(
    dates: List<LocalDate>,
    today: LocalDate,
    selectedDate: LocalDate,
    dotCounts: Map<LocalDate, Int>,
    onSelectDate: (LocalDate) -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = TodoTheme.colors
    Row(
        modifier = modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        dates.forEach { date ->
            val isSelected = date == selectedDate
            val isToday = date == today
            val dotCount = dotCounts[date] ?: 0
            val weekdayLabel = when (date.dayOfWeek) {
                DayOfWeek.MONDAY -> "一"
                DayOfWeek.TUESDAY -> "二"
                DayOfWeek.WEDNESDAY -> "三"
                DayOfWeek.THURSDAY -> "四"
                DayOfWeek.FRIDAY -> "五"
                DayOfWeek.SATURDAY -> "六"
                DayOfWeek.SUNDAY -> "日"
            }
            Surface(
                onClick = { onSelectDate(date) },
                shape = RoundedCornerShape(12.dp),
                color = when {
                    isSelected -> colors.accent
                    isToday -> colors.accentContainer
                    else -> Color.Transparent
                },
                modifier = Modifier.weight(1f),
            ) {
                Column(
                    modifier = Modifier.padding(vertical = 7.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(3.dp),
                ) {
                    Text(
                        text = if (isToday) "今" else weekdayLabel,
                        style = MaterialTheme.typography.labelSmall,
                        color = when {
                            isSelected -> colors.onAccent.copy(alpha = 0.85f)
                            isToday -> colors.onAccentContainer
                            else -> colors.textTertiary
                        },
                    )
                    Text(
                        text = date.dayOfMonth.toString(),
                        style = MaterialTheme.typography.titleSmall.tnumTextStyle(),
                        fontWeight = if (isSelected || isToday) FontWeight.Bold else FontWeight.Medium,
                        color = when {
                            isSelected -> colors.onAccent
                            isToday -> colors.onAccentContainer
                            else -> colors.textPrimary
                        },
                    )
                    Box(
                        modifier = Modifier
                            .size(5.dp)
                            .clip(CircleShape)
                            .background(
                                when {
                                    dotCount <= 0 -> Color.Transparent
                                    isSelected -> colors.onAccent
                                    else -> colors.accent
                                },
                            ),
                    )
                }
            }
        }
    }
}

@Composable
private fun ReliabilityWarningBanner(
    missingCount: Int,
    onOpen: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = TodoTheme.colors
    Surface(
        onClick = onOpen,
        shape = RoundedCornerShape(14.dp),
        color = colors.warningContainer,
        border = BorderStroke(0.5.dp, colors.warning.copy(alpha = 0.35f)),
        modifier = modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 12.dp, end = 4.dp, top = 8.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Icon(
                imageVector = Icons.Rounded.WarningAmber,
                contentDescription = null,
                tint = colors.onWarningContainer,
                modifier = Modifier.size(18.dp),
            )
            Text(
                text = "提醒可能不准时 · $missingCount 项必需权限待开启 ›",
                style = MaterialTheme.typography.labelLarge,
                color = colors.onWarningContainer,
                modifier = Modifier.weight(1f),
            )
            IconButton(
                onClick = onDismiss,
                modifier = Modifier.minimumInteractiveComponentSize(),
            ) {
                Icon(
                    imageVector = Icons.Rounded.Close,
                    contentDescription = "24 小时内不再提示",
                    tint = colors.onWarningContainer,
                    modifier = Modifier.size(16.dp),
                )
            }
        }
    }
}

@Composable
private fun CollapsibleSectionHeader(
    title: String,
    count: Int,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    expanded: Boolean,
    onToggle: () -> Unit,
    modifier: Modifier = Modifier,
    trailingActionLabel: String? = null,
    onTrailingAction: (() -> Unit)? = null,
) {
    val colors = TodoTheme.colors
    Row(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .clickable(onClick = onToggle)
            .padding(horizontal = 4.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Icon(icon, contentDescription = null, tint = colors.textSecondary, modifier = Modifier.size(16.dp))
            Text(
                text = title,
                style = MaterialTheme.typography.titleSmall,
                color = colors.textSecondary,
            )
            IosBadgePill(text = count.toString())
            Icon(
                imageVector = if (expanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                contentDescription = if (expanded) "收起" else "展开",
                tint = colors.textTertiary,
                modifier = Modifier.size(18.dp),
            )
        }
        if (trailingActionLabel != null && onTrailingAction != null) {
            Text(
                text = trailingActionLabel,
                style = MaterialTheme.typography.labelMedium,
                color = colors.accent,
                fontWeight = FontWeight.Medium,
                modifier = Modifier
                    .clip(RoundedCornerShape(8.dp))
                    .clickable(onClick = onTrailingAction)
                    .padding(horizontal = 6.dp, vertical = 4.dp),
            )
        }
    }
}

@OptIn(ExperimentalFoundationApi::class, ExperimentalLayoutApi::class)
@Composable
private fun TodaySwipeableTaskRow(
    item: OccurrenceWithTask,
    tags: List<Tag>,
    nowMs: Long,
    zone: ZoneId,
    position: GroupedPosition,
    showBottomDivider: Boolean,
    isOptimisticDone: Boolean,
    onToggleDone: () -> Unit,
    onSwipeDone: () -> Unit,
    onSwipeLeft: () -> Unit,
    onOpenDetail: () -> Unit,
    onEdit: () -> Unit,
    onSnooze10m: () -> Unit,
    onSnoozeTonight: () -> Unit,
    onReschedule: () -> Unit,
    onSkip: () -> Unit,
    onDelete: () -> Unit,
    modifier: Modifier = Modifier,
    viewingDate: LocalDate? = null,
    missedMergeCount: Int = 1,
    leftSwipeLabel: String = "10 分钟后",
) {
    val colors = TodoTheme.colors
    val haptics = rememberTodoHaptics()
    val shape = groupedItemShape(position)
    var contextMenuExpanded by remember { mutableStateOf(false) }
    var crossedThreshold by remember { mutableStateOf(false) }

    val presentation = remember(item, nowMs) {
        ReminderPresentation.of(item.occurrence, item.task, nowMs, zone)
    }

    val dismissState = rememberSwipeToDismissBoxState(
        confirmValueChange = { value ->
            when (value) {
                SwipeToDismissBoxValue.StartToEnd -> {
                    onSwipeDone()
                    false
                }

                SwipeToDismissBoxValue.EndToStart -> {
                    haptics.contextClick()
                    onSwipeLeft()
                    false
                }

                SwipeToDismissBoxValue.Settled -> false
            }
        },
        // U-10: 40% row-width swipe threshold prevents accidental triggers during vertical scroll
        positionalThreshold = { totalDistance -> totalDistance * 0.40f },
    )

    // Haptic tick when crossing the 40% swipe threshold
    val targetValue = dismissState.targetValue
    LaunchedEffect(targetValue) {
        if (targetValue != SwipeToDismissBoxValue.Settled && !crossedThreshold) {
            crossedThreshold = true
            haptics.gestureThreshold()
        } else if (targetValue == SwipeToDismissBoxValue.Settled) {
            crossedThreshold = false
        }
    }

    // U2-02 / 01 §0: Consume unified TaskRowModel.indicatorAccent (removes local red-circle override on non-overdue ALARM).
    val rowModel = remember(item, nowMs, zone) {
        TaskRowModel.from(item = item, nowMs = nowMs, zone = zone)
    }
    val isUrgent = rowModel.indicatorAccent == PresentationAccent.DANGER
    val checkColor = when {
        isOptimisticDone -> colors.success
        rowModel.indicatorAccent == PresentationAccent.DANGER -> colors.danger
        rowModel.indicatorAccent == PresentationAccent.WARNING -> colors.warning
        rowModel.indicatorAccent == PresentationAccent.ACCENT -> colors.accent
        rowModel.indicatorAccent == PresentationAccent.SUCCESS -> colors.success
        else -> colors.textTertiary
    }

    val effectiveMs = item.occurrence.snoozeUntilMs ?: item.occurrence.scheduledAtMs
    val isSameViewingDate = viewingDate != null && effectiveMs != null &&
        java.time.Instant.ofEpochMilli(effectiveMs).atZone(zone).toLocalDate() == viewingDate
    val rightTimeText = when {
        item.task.triggerType == TriggerType.INBOX -> ""
        presentation.kind == PresentationKind.PAST_DUE_TODAY -> presentation.subtitle
        presentation.kind == PresentationKind.OVERDUE || presentation.kind == PresentationKind.MISSED ->
            effectiveMs?.let { TodoFormatting.formatEpochDateTime(it, zone) } ?: presentation.subtitle
        effectiveMs != null && isSameViewingDate -> TodoFormatting.formatEpochTime(effectiveMs, zone)
        effectiveMs != null -> TodoFormatting.formatEpochDateTime(effectiveMs, zone)
        else -> ""
    }
    val rightTimeColor = when {
        isUrgent || presentation.kind == PresentationKind.PAST_DUE_TODAY -> colors.danger
        presentation.kind == PresentationKind.SNOOZED -> colors.warning
        else -> colors.textSecondary
    }
    val tonightLabel = remember(nowMs, item.task.timezone) {
        ReminderStateMachine.tonightSnoozeLabel(nowMs, item.task.timezone)
    }

    Box(modifier = modifier.fillMaxWidth()) {
        SwipeToDismissBox(
            state = dismissState,
            modifier = Modifier
                .fillMaxWidth()
                .clip(shape),
            backgroundContent = {
                val bgColor by animateColorAsState(
                    targetValue = when (dismissState.targetValue) {
                        SwipeToDismissBoxValue.StartToEnd -> colors.swipeDone
                        SwipeToDismissBoxValue.EndToStart -> colors.swipeSnooze
                        SwipeToDismissBoxValue.Settled -> colors.inputFill
                    },
                    label = "swipe_bg",
                )
                val isDoneDir = dismissState.dismissDirection == SwipeToDismissBoxValue.StartToEnd
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(bgColor)
                        .padding(horizontal = 20.dp),
                    contentAlignment = if (isDoneDir) Alignment.CenterStart else Alignment.CenterEnd,
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Icon(
                            imageVector = if (isDoneDir) Icons.Rounded.Check else Icons.Rounded.Snooze,
                            contentDescription = null,
                            tint = colors.onAccent,
                            modifier = Modifier.size(18.dp),
                        )
                        Text(
                            text = if (isDoneDir) "完成" else leftSwipeLabel,
                            style = MaterialTheme.typography.labelLarge,
                            color = colors.onAccent,
                        )
                    }
                }
            },
        ) {
            Surface(
                shape = shape,
                color = colors.groupedSurface,
                border = BorderStroke(0.5.dp, colors.hairline),
                modifier = Modifier
                    .fillMaxWidth()
                    .semantics {
                        customActions = listOf(
                            CustomAccessibilityAction("标记完成") {
                                onToggleDone()
                                true
                            },
                            CustomAccessibilityAction("推迟 10 分钟") {
                                onSnooze10m()
                                true
                            },
                            CustomAccessibilityAction("改时间") {
                                onReschedule()
                                true
                            },
                            CustomAccessibilityAction("编辑任务") {
                                onEdit()
                                true
                            },
                        )
                    }
                    .combinedClickable(
                        onClick = onOpenDetail,
                        onLongClick = {
                            haptics.longPress()
                            contextMenuExpanded = true
                        },
                    ),
            ) {
                Column(modifier = Modifier.fillMaxWidth()) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(start = 6.dp, end = 14.dp, top = 8.dp, bottom = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        IosCircularCheckbox(
                            checked = isOptimisticDone,
                            accentColor = checkColor,
                            onCheckedChange = onToggleDone,
                            contentDescriptionText = "完成 ${item.task.title}",
                        )
                        Column(
                            modifier = Modifier
                                .weight(1f)
                                .padding(end = 8.dp),
                            verticalArrangement = Arrangement.spacedBy(3.dp),
                        ) {
                            Text(
                                text = item.task.title,
                                style = MaterialTheme.typography.bodyLarge,
                                fontWeight = FontWeight.Medium,
                                color = if (isOptimisticDone) colors.textTertiary else colors.textPrimary,
                                textDecoration = if (isOptimisticDone) TextDecoration.LineThrough else TextDecoration.None,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )

                            // Low-noise metadata row (02 §4.2, U2-02: use unified TaskRowModel.ackBadgeText & neutral DELIVERED)
                            val ackBadge = rowModel.ackBadgeText
                            val metaPieces = buildList {
                                if (missedMergeCount > 1) add("已错过 $missedMergeCount 次")
                                if (item.task.subtasks.isNotEmpty()) {
                                    val subDone = item.task.subtasks.count { it.done }
                                    add("子任务 $subDone/${item.task.subtasks.size}")
                                }
                                when (presentation.kind) {
                                    PresentationKind.NAGGING,
                                    PresentationKind.SNOOZED,
                                    PresentationKind.ALARM_RINGING -> add(presentation.subtitle)
                                    PresentationKind.DELIVERED -> add("已提醒")
                                    else -> Unit
                                }
                            }
                            if (ackBadge != null || metaPieces.isNotEmpty() || tags.isNotEmpty()) {
                                FlowRow(
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    verticalArrangement = Arrangement.spacedBy(4.dp),
                                    itemVerticalAlignment = Alignment.CenterVertically,
                                ) {
                                    if (ackBadge != null) {
                                        val isAlarmBadge = item.task.ackMode == AckMode.ALARM
                                        IosBadgePill(
                                            text = ackBadge,
                                            containerColor = if (isAlarmBadge) colors.dangerContainer else colors.warningContainer,
                                            contentColor = if (isAlarmBadge) colors.onDangerContainer else colors.onWarningContainer,
                                        )
                                    }
                                    if (metaPieces.isNotEmpty()) {
                                        Text(
                                            text = metaPieces.joinToString(" · "),
                                            style = MaterialTheme.typography.bodySmall.tnumTextStyle(),
                                            color = when {
                                                missedMergeCount > 1 || presentation.kind == PresentationKind.ALARM_RINGING -> colors.danger
                                                else -> colors.textSecondary
                                            },
                                            maxLines = 2,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                    tags.take(2).forEach { tag -> TagPill(tag) }
                                }
                            }
                        }

                        if (rightTimeText.isNotBlank()) {
                            Text(
                                text = rightTimeText,
                                style = MaterialTheme.typography.labelMedium.tnumTextStyle(),
                                fontWeight = if (isUrgent) FontWeight.SemiBold else FontWeight.Medium,
                                color = rightTimeColor,
                                maxLines = 1,
                            )
                        }
                    }
                    if (showBottomDivider) {
                        HorizontalDivider(
                            modifier = Modifier.padding(start = 54.dp),
                            thickness = 0.5.dp,
                            color = colors.divider,
                        )
                    }
                }
            }
        }

        // Long-press Context Menu (02 §4.3)
        DropdownMenu(
            expanded = contextMenuExpanded,
            onDismissRequest = { contextMenuExpanded = false },
            containerColor = colors.elevatedSurface,
        ) {
            DropdownMenuItem(
                text = { Text("标记完成", color = colors.textPrimary) },
                onClick = {
                    contextMenuExpanded = false
                    onToggleDone()
                },
            )
            if (item.task.triggerType != TriggerType.INBOX) {
                DropdownMenuItem(
                    text = { Text("10 分钟后", color = colors.textPrimary) },
                    onClick = {
                        contextMenuExpanded = false
                        haptics.contextClick()
                        onSnooze10m()
                    },
                )
                DropdownMenuItem(
                    text = { Text(tonightLabel, color = colors.textPrimary) },
                    onClick = {
                        contextMenuExpanded = false
                        haptics.contextClick()
                        onSnoozeTonight()
                    },
                )
            }
            DropdownMenuItem(
                text = { Text("改时间…", color = colors.textPrimary) },
                onClick = {
                    contextMenuExpanded = false
                    onReschedule()
                },
            )
            DropdownMenuItem(
                text = { Text("跳过本次", color = colors.textPrimary) },
                onClick = {
                    contextMenuExpanded = false
                    haptics.contextClick()
                    onSkip()
                },
            )
            DropdownMenuItem(
                text = { Text("编辑", color = colors.accent) },
                onClick = {
                    contextMenuExpanded = false
                    onEdit()
                },
            )
            DropdownMenuItem(
                text = { Text("删除", color = colors.danger) },
                onClick = {
                    contextMenuExpanded = false
                    haptics.reject()
                    onDelete()
                },
            )
        }
    }
}

@Composable
private fun CompactPreviewRow(
    item: OccurrenceWithTask,
    zone: ZoneId,
    position: GroupedPosition,
    showBottomDivider: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = TodoTheme.colors
    val effectiveMs = item.occurrence.snoozeUntilMs ?: item.occurrence.scheduledAtMs
    val timeText = effectiveMs?.let { TodoFormatting.formatEpochTime(it, zone) }.orEmpty()

    Surface(
        onClick = onClick,
        shape = groupedItemShape(position),
        color = colors.groupedSurface,
        border = BorderStroke(0.5.dp, colors.hairline),
        modifier = modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Icon(
                    imageVector = Icons.Rounded.CalendarMonth,
                    contentDescription = null,
                    tint = colors.accent,
                    modifier = Modifier.size(16.dp),
                )
                Text(
                    text = item.task.title,
                    style = MaterialTheme.typography.bodyMedium,
                    color = colors.textPrimary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                if (timeText.isNotBlank()) {
                    Text(
                        text = timeText,
                        style = MaterialTheme.typography.labelMedium.tnumTextStyle(),
                        color = colors.textSecondary,
                    )
                }
            }
            if (showBottomDivider) {
                HorizontalDivider(
                    modifier = Modifier.padding(start = 42.dp),
                    thickness = 0.5.dp,
                    color = colors.divider,
                )
            }
        }
    }
}

@Composable
private fun CompletedTaskRow(
    item: OccurrenceWithTask,
    zone: ZoneId,
    position: GroupedPosition,
    showBottomDivider: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = TodoTheme.colors
    val isSkipped = item.occurrence.state == OccurrenceState.SKIPPED
    val doneTime = item.occurrence.completedAtMs?.let { TodoFormatting.formatEpochTime(it, zone) }.orEmpty()

    Surface(
        onClick = onClick,
        shape = groupedItemShape(position),
        color = colors.groupedSurface,
        border = BorderStroke(0.5.dp, colors.hairline),
        modifier = modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 11.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Icon(
                    imageVector = if (isSkipped) Icons.Rounded.SkipNext else Icons.Rounded.CheckCircle,
                    contentDescription = if (isSkipped) "已跳过" else "已完成",
                    tint = if (isSkipped) colors.textTertiary else colors.success,
                    modifier = Modifier.size(18.dp),
                )
                Text(
                    text = item.task.title,
                    style = MaterialTheme.typography.bodyMedium,
                    color = colors.textSecondary,
                    textDecoration = TextDecoration.LineThrough,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Text(
                    text = if (isSkipped) "已跳过" else doneTime,
                    style = MaterialTheme.typography.labelSmall.tnumTextStyle(),
                    color = colors.textTertiary,
                )
            }
            if (showBottomDivider) {
                HorizontalDivider(
                    modifier = Modifier.padding(start = 44.dp),
                    thickness = 0.5.dp,
                    color = colors.divider,
                )
            }
        }
    }
}

@Composable
private fun SyncDetailDialog(
    syncState: SyncUiState,
    onSyncNow: () -> Unit,
    onOpenPairing: () -> Unit,
    onDismiss: () -> Unit,
) {
    val colors = TodoTheme.colors
    val statusText = when {
        !syncState.isPaired -> "未配对"
        syncState.isSyncing -> "连接中"
        syncState.wsConnected -> "在线"
        else -> "离线"
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = colors.elevatedSurface,
        title = {
            Text(
                text = "电脑同步 · $statusText",
                style = MaterialTheme.typography.titleLarge,
                color = colors.textPrimary,
            )
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (!syncState.isPaired) {
                    Text(
                        text = "尚未配对电脑端，扫码即可开启局域网实时双向同步。",
                        style = MaterialTheme.typography.bodyMedium,
                        color = colors.textSecondary,
                    )
                } else {
                    Text(
                        text = "已配对设备：${syncState.serverDeviceName ?: "Windows 电脑"}",
                        style = MaterialTheme.typography.bodyMedium,
                        color = colors.textPrimary,
                    )
                    val ep = syncState.manualEndpoint?.takeIf { it.isNotBlank() } ?: syncState.lastKnownEndpoint
                    if (!ep.isNullOrBlank()) {
                        Text(
                            text = "连接地址：$ep",
                            style = MaterialTheme.typography.bodySmall.tnumTextStyle(),
                            color = colors.textSecondary,
                        )
                    }
                    if (syncState.lastSyncAtMs != null && syncState.lastSyncAtMs > 0L) {
                        Text(
                            text = "上次同步：${TodoFormatting.formatEpochDateTime(syncState.lastSyncAtMs)}",
                            style = MaterialTheme.typography.bodySmall.tnumTextStyle(),
                            color = colors.textSecondary,
                        )
                    }
                    if (!syncState.lastError.isNullOrBlank()) {
                        Text(
                            text = "状态提示：请确认电脑端已启动且与手机在同一局域网",
                            style = MaterialTheme.typography.bodySmall,
                            color = colors.danger,
                        )
                    }
                }
            }
        },
        confirmButton = {
            if (syncState.isPaired) {
                Button(
                    onClick = onSyncNow,
                    shape = RoundedCornerShape(10.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = colors.accent,
                        contentColor = colors.onAccent,
                    ),
                ) {
                    Icon(Icons.Rounded.Sync, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(modifier = Modifier.width(4.dp))
                    Text("立即同步")
                }
            } else {
                Button(
                    onClick = onOpenPairing,
                    shape = RoundedCornerShape(10.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = colors.accent,
                        contentColor = colors.onAccent,
                    ),
                ) {
                    Icon(Icons.Rounded.QrCodeScanner, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(modifier = Modifier.width(4.dp))
                    Text("扫码配对")
                }
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("关闭", color = colors.textSecondary)
            }
        },
    )
}
