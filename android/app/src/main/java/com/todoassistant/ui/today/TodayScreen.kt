package com.todoassistant.ui.today

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.NightsStay
import androidx.compose.material.icons.rounded.QrCodeScanner
import androidx.compose.material.icons.rounded.Repeat
import androidx.compose.material.icons.rounded.Schedule
import androidx.compose.material.icons.rounded.SkipNext
import androidx.compose.material.icons.rounded.Snooze
import androidx.compose.material.icons.rounded.Sync
import androidx.compose.material.icons.rounded.SyncProblem
import androidx.compose.material.icons.rounded.Timer
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material.icons.rounded.WbSunny
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.FloatingActionButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Surface
import androidx.compose.material3.SwipeToDismissBox
import androidx.compose.material3.SwipeToDismissBoxValue
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.material3.rememberSwipeToDismissBoxState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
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
import com.todoassistant.domain.SyncUiState
import com.todoassistant.domain.TriggerType
import com.todoassistant.ui.components.AckModeBadge
import com.todoassistant.ui.components.ActiveTimerCard
import com.todoassistant.ui.components.IosBadgePill
import com.todoassistant.ui.components.IosCircularCheckbox
import com.todoassistant.ui.components.IosEmptyState
import com.todoassistant.ui.components.IosGroupedCard
import com.todoassistant.ui.components.IosInsetDivider
import com.todoassistant.ui.components.IosPageHeader
import com.todoassistant.ui.components.IosSectionHeader
import com.todoassistant.ui.components.TagPill
import com.todoassistant.ui.components.TodoFormatting
import com.todoassistant.ui.components.TodoMotion
import com.todoassistant.ui.theme.TodoTheme
import com.todoassistant.ui.theme.tnumTextStyle
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun TodayScreen(
    onCreateTask: () -> Unit,
    onEditTask: (String) -> Unit,
    onOpenPairing: () -> Unit,
    scrollToTopTrigger: Int = 0,
    viewModel: TodayViewModel = hiltViewModel(),
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val syncState by viewModel.syncState.collectAsStateWithLifecycle()
    val isPullRefreshing by viewModel.isPullRefreshing.collectAsStateWithLifecycle()
    val snapshot = uiState.snapshot
    val colors = TodoTheme.colors
    val listState = rememberLazyListState()
    val snackbarHostState = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()

    var nowMs by remember { mutableLongStateOf(System.currentTimeMillis()) }
    var showCompleted by rememberSaveable { mutableStateOf(false) }
    var selectedOccurrenceId by remember { mutableStateOf<String?>(null) }
    var showSyncErrorDialog by remember { mutableStateOf(false) }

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

    LaunchedEffect(snapshot.activeTimers.isNotEmpty()) {
        if (snapshot.activeTimers.isNotEmpty()) {
            while (true) {
                nowMs = System.currentTimeMillis()
                delay(1_000L)
            }
        }
    }

    fun showUndoSnackbar(message: String, occurrenceId: String) {
        scope.launch {
            snackbarHostState.currentSnackbarData?.dismiss()
            val result = snackbarHostState.showSnackbar(
                message = message,
                actionLabel = "撤销",
                withDismissAction = true,
                duration = SnackbarDuration.Short,
            )
            if (result == SnackbarResult.ActionPerformed) {
                viewModel.reopen(occurrenceId)
            }
        }
    }

    fun handleMarkDone(item: OccurrenceWithTask) {
        viewModel.markDone(item.occurrence.id)
        showUndoSnackbar("已完成「${item.task.title}」", item.occurrence.id)
    }

    fun handleMarkSkipped(item: OccurrenceWithTask) {
        viewModel.markSkipped(item.occurrence.id)
        showUndoSnackbar("已跳过「${item.task.title}」", item.occurrence.id)
    }

    fun handleSnoozeMinutes(item: OccurrenceWithTask, minutes: Int) {
        viewModel.snoozeMinutes(item.occurrence.id, minutes)
        val label = if (minutes >= 60) "${minutes / 60} 小时后" else "$minutes 分钟后"
        showUndoSnackbar("已推迟「${item.task.title}」至 $label", item.occurrence.id)
    }

    fun handleSnoozeTonight(item: OccurrenceWithTask) {
        viewModel.snoozeTonight(item.occurrence.id, item.task.timezone)
        showUndoSnackbar("已将「${item.task.title}」推迟至今晚", item.occurrence.id)
    }

    val allVisible = remember(snapshot) {
        snapshot.activeTimers + snapshot.overdueOrMissed + snapshot.todayPending + snapshot.todayCompleted
    }
    val selectedItem = selectedOccurrenceId?.let { id -> allVisible.firstOrNull { it.occurrence.id == id } }

    val totalTodayCount = snapshot.todayPending.size + snapshot.todayCompleted.size
    val completedTodayCount = snapshot.todayCompleted.size

    Scaffold(
        containerColor = colors.canvas,
        snackbarHost = { SnackbarHost(snackbarHostState) },
        topBar = {
            IosPageHeader(
                title = uiState.solarText,
                showBottomDivider = isScrolled,
                subtitle = {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        if (uiState.lunarText.isNotBlank()) {
                            Text(
                                text = uiState.lunarText,
                                style = MaterialTheme.typography.bodySmall,
                                color = colors.textSecondary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        DayCategoryBadge(uiState.dayCategory)
                        if (totalTodayCount > 0) {
                            IosBadgePill(
                                text = "已完成 $completedTodayCount/$totalTodayCount",
                                containerColor = if (completedTodayCount == totalTodayCount && snapshot.overdueOrMissed.isEmpty()) {
                                    colors.successContainer
                                } else {
                                    colors.inputFill
                                },
                                contentColor = if (completedTodayCount == totalTodayCount && snapshot.overdueOrMissed.isEmpty()) {
                                    colors.onSuccessContainer
                                } else {
                                    colors.textSecondary
                                },
                            )
                        }
                    }
                },
                actions = {
                    SyncStatusCapsule(
                        syncState = syncState,
                        onSyncNow = {
                            viewModel.syncNow()
                            scope.launch {
                                snackbarHostState.currentSnackbarData?.dismiss()
                                snackbarHostState.showSnackbar("正在与电脑同步…", duration = SnackbarDuration.Short)
                            }
                        },
                        onShowError = { showSyncErrorDialog = true },
                        onOpenPairing = onOpenPairing,
                    )
                },
            )
        },
        floatingActionButton = {
            FloatingActionButton(
                onClick = onCreateTask,
                shape = RoundedCornerShape(16.dp),
                containerColor = colors.accent,
                contentColor = Color.White,
                elevation = FloatingActionButtonDefaults.elevation(
                    defaultElevation = 3.dp,
                    pressedElevation = 6.dp,
                ),
            ) {
                Icon(Icons.Rounded.Add, contentDescription = "新建待办")
            }
        },
    ) { innerPadding ->
        val isEmptyToday = snapshot.activeTimers.isEmpty() &&
            snapshot.overdueOrMissed.isEmpty() &&
            snapshot.todayPending.isEmpty()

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
                contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 96.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                // 1. Active Timers Hero Section
                if (snapshot.activeTimers.isNotEmpty()) {
                    item(key = "section_timers") {
                        IosSectionHeader(
                            title = "进行中的倒计时",
                            count = snapshot.activeTimers.size,
                            leadingIcon = Icons.Rounded.Timer,
                            accentColor = colors.warning,
                            badgeContainerColor = colors.warningContainer,
                            badgeContentColor = colors.onWarningContainer,
                            modifier = Modifier.animateItem(),
                        )
                    }
                    items(snapshot.activeTimers, key = { "timer_${it.occurrence.id}" }) { timerItem ->
                        Box(modifier = Modifier.animateItem()) {
                            ActiveTimerCard(
                                item = timerItem,
                                nowMs = nowMs,
                                onDone = { handleMarkDone(timerItem) },
                                onSnooze10m = {
                                    viewModel.extendTimerMinutes(timerItem.occurrence.id, 10)
                                    scope.launch {
                                        snackbarHostState.currentSnackbarData?.dismiss()
                                        snackbarHostState.showSnackbar("已为「${timerItem.task.title}」延长 10 分钟")
                                    }
                                },
                                onCancel = { handleMarkSkipped(timerItem) },
                            )
                        }
                    }
                }

                // 2. Overdue / Missed Grouped Section
                if (snapshot.overdueOrMissed.isNotEmpty()) {
                    item(key = "section_overdue") {
                        Column(
                            modifier = Modifier.animateItem(),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            IosSectionHeader(
                                title = "逾期处理",
                                count = snapshot.overdueOrMissed.size,
                                leadingIcon = Icons.Rounded.WarningAmber,
                                accentColor = colors.danger,
                                badgeContainerColor = colors.dangerContainer,
                                badgeContentColor = colors.onDangerContainer,
                            )
                            IosGroupedCard(
                                borderColor = colors.danger.copy(alpha = 0.24f),
                            ) {
                                snapshot.overdueOrMissed.forEachIndexed { idx, item ->
                                    if (idx > 0) {
                                        IosInsetDivider(startIndent = 52.dp)
                                    }
                                    SwipeableTaskRow(
                                        key = item.occurrence.id,
                                        onSwipeComplete = { handleMarkDone(item) },
                                        onSwipeSnooze10m = { handleSnoozeMinutes(item, 10) },
                                    ) {
                                        OverdueOccurrenceRow(
                                            item = item,
                                            onClick = { selectedOccurrenceId = item.occurrence.id },
                                            onDone = { handleMarkDone(item) },
                                            onSnooze10m = { handleSnoozeMinutes(item, 10) },
                                            onSnoozeTonight = { handleSnoozeTonight(item) },
                                            onSkip = { handleMarkSkipped(item) },
                                        )
                                    }
                                }
                            }
                        }
                    }
                }

                // 3. Today Pending Grouped Section
                if (snapshot.todayPending.isNotEmpty()) {
                    item(key = "section_today") {
                        Column(
                            modifier = Modifier.animateItem(),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            IosSectionHeader(
                                title = "今日待办",
                                count = snapshot.todayPending.size,
                                accentColor = colors.textSecondary,
                                badgeContainerColor = colors.accentContainer,
                                badgeContentColor = colors.onAccentContainer,
                            )
                            IosGroupedCard {
                                snapshot.todayPending.forEachIndexed { idx, item ->
                                    if (idx > 0) {
                                        IosInsetDivider(startIndent = 52.dp)
                                    }
                                    SwipeableTaskRow(
                                        key = item.occurrence.id,
                                        onSwipeComplete = { handleMarkDone(item) },
                                        onSwipeSnooze10m = { handleSnoozeMinutes(item, 10) },
                                    ) {
                                        TodayOccurrenceRow(
                                            item = item,
                                            onClick = { selectedOccurrenceId = item.occurrence.id },
                                            onDone = { handleMarkDone(item) },
                                        )
                                    }
                                }
                            }
                        }
                    }
                }

                // 4. Calm Empty State
                if (isEmptyToday) {
                    item(key = "empty_today") {
                        IosEmptyState(
                            icon = if (completedTodayCount > 0) Icons.Rounded.CheckCircle else Icons.Rounded.WbSunny,
                            title = if (completedTodayCount > 0) "今日安排已全部完成" else "今日暂无待办提醒",
                            subtitle = if (completedTodayCount > 0) {
                                "今天共完成 $completedTodayCount 项待办，好好休息一下吧。"
                            } else {
                                "轻点右下角「+」记录新待办，或前往「助手」一句话创建日程。"
                            },
                            iconTint = if (completedTodayCount > 0) colors.success else colors.accent,
                            iconContainerColor = if (completedTodayCount > 0) colors.successContainer else colors.accentContainer,
                            actionLabel = "新建待办",
                            onAction = onCreateTask,
                            modifier = Modifier.animateItem(),
                        )
                    }
                }

                // 5. Collapsible Completed Section
                if (snapshot.todayCompleted.isNotEmpty()) {
                    item(key = "section_completed") {
                        val chevronRotation by animateFloatAsState(
                            targetValue = if (showCompleted) 180f else 0f,
                            animationSpec = TodoMotion.SnappySpring,
                            label = "completed_chevron",
                        )
                        IosGroupedCard(modifier = Modifier.animateItem()) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable { showCompleted = !showCompleted }
                                    .padding(horizontal = 16.dp, vertical = 14.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    Text(
                                        text = "今日已完成",
                                        style = MaterialTheme.typography.titleSmall,
                                        color = colors.textSecondary,
                                    )
                                    IosBadgePill(
                                        text = snapshot.todayCompleted.size.toString(),
                                        containerColor = colors.successContainer,
                                        contentColor = colors.onSuccessContainer,
                                    )
                                }
                                Icon(
                                    imageVector = Icons.Rounded.ExpandMore,
                                    contentDescription = if (showCompleted) "收起已完成" else "展开已完成",
                                    tint = colors.textTertiary,
                                    modifier = Modifier
                                        .size(20.dp)
                                        .rotate(chevronRotation),
                                )
                            }

                            AnimatedVisibility(
                                visible = showCompleted,
                                enter = expandVertically(TodoMotion.smoothTween(260)) + fadeIn(TodoMotion.smoothTween(200)),
                                exit = shrinkVertically(TodoMotion.smoothTween(220)) + fadeOut(TodoMotion.smoothTween(160)),
                            ) {
                                Column {
                                    snapshot.todayCompleted.forEach { item ->
                                        IosInsetDivider(startIndent = 16.dp)
                                        CompletedOccurrenceRow(
                                            item = item,
                                            onReopen = { viewModel.reopen(item.occurrence.id) },
                                            onClick = { onEditTask(item.task.id) },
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

    if (selectedItem != null) {
        OccurrenceDetailSheet(
            item = selectedItem,
            onDismiss = { selectedOccurrenceId = null },
            onDone = {
                handleMarkDone(selectedItem)
                selectedOccurrenceId = null
            },
            onSnooze10m = {
                handleSnoozeMinutes(selectedItem, 10)
                selectedOccurrenceId = null
            },
            onSnooze1h = {
                handleSnoozeMinutes(selectedItem, 60)
                selectedOccurrenceId = null
            },
            onSnoozeTonight = {
                handleSnoozeTonight(selectedItem)
                selectedOccurrenceId = null
            },
            onSkip = {
                handleMarkSkipped(selectedItem)
                selectedOccurrenceId = null
            },
            onToggleSubtask = { subtaskId ->
                viewModel.toggleSubtask(selectedItem.task.id, subtaskId)
            },
            onEditTask = {
                val taskId = selectedItem.task.id
                selectedOccurrenceId = null
                onEditTask(taskId)
            },
        )
    }

    if (showSyncErrorDialog) {
        AlertDialog(
            onDismissRequest = { showSyncErrorDialog = false },
            containerColor = colors.elevatedSurface,
            title = { Text("局域网同步异常") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = syncState.lastError ?: "暂时无法连接到已配对电脑，请确认两台设备在同一局域网或 Tailscale 网络下。",
                        style = MaterialTheme.typography.bodyMedium,
                        color = colors.textSecondary,
                    )
                    syncState.lastKnownEndpoint?.let { ep ->
                        Text(
                            text = "目标地址：$ep",
                            style = MaterialTheme.typography.bodySmall,
                            color = colors.textTertiary,
                        )
                    }
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        showSyncErrorDialog = false
                        viewModel.syncNow()
                    },
                    shape = RoundedCornerShape(10.dp),
                ) {
                    Text("重试同步")
                }
            },
            dismissButton = {
                TextButton(
                    onClick = {
                        showSyncErrorDialog = false
                        onOpenPairing()
                    },
                ) {
                    Text("重新配对")
                }
            },
        )
    }
}

@Composable
private fun SyncStatusCapsule(
    syncState: SyncUiState,
    onSyncNow: () -> Unit,
    onShowError: () -> Unit,
    onOpenPairing: () -> Unit,
) {
    val colors = TodoTheme.colors
    val hasError = syncState.isPaired && syncState.lastError != null && !syncState.wsConnected

    val (bg, fg, label) = when {
        syncState.isSyncing -> Triple(colors.accentContainer, colors.onAccentContainer, "同步中")
        !syncState.isPaired -> Triple(colors.inputFill, colors.textSecondary, "配对")
        hasError -> Triple(colors.dangerContainer, colors.onDangerContainer, "异常")
        syncState.wsConnected -> Triple(colors.successContainer, colors.onSuccessContainer, "在线")
        else -> Triple(colors.inputFill, colors.textSecondary, "同步")
    }

    Surface(
        onClick = when {
            syncState.isSyncing -> ({})
            !syncState.isPaired -> onOpenPairing
            hasError -> onShowError
            else -> onSyncNow
        },
        enabled = !syncState.isSyncing,
        shape = RoundedCornerShape(999.dp),
        color = bg,
        contentColor = fg,
        border = BorderStroke(0.5.dp, colors.hairline),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            when {
                syncState.isSyncing -> {
                    CircularProgressIndicator(
                        modifier = Modifier.size(13.dp),
                        strokeWidth = 1.8.dp,
                        color = fg,
                    )
                }
                !syncState.isPaired -> {
                    Icon(
                        imageVector = Icons.Rounded.QrCodeScanner,
                        contentDescription = null,
                        modifier = Modifier.size(14.dp),
                    )
                }
                hasError -> {
                    Icon(
                        imageVector = Icons.Rounded.SyncProblem,
                        contentDescription = null,
                        modifier = Modifier.size(14.dp),
                    )
                }
                syncState.wsConnected -> {
                    Box(
                        modifier = Modifier
                            .size(7.dp)
                            .clip(CircleShape)
                            .background(colors.success),
                    )
                }
                else -> {
                    Icon(
                        imageVector = Icons.Rounded.Sync,
                        contentDescription = null,
                        modifier = Modifier.size(14.dp),
                    )
                }
            }
            Text(
                text = label,
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.SemiBold,
            )
        }
    }
}

@Composable
private fun DayCategoryBadge(category: DayCategory) {
    val colors = TodoTheme.colors
    val (container, content) = when (category) {
        DayCategory.STATUTORY_HOLIDAY -> colors.successContainer to colors.onSuccessContainer
        DayCategory.MAKEUP_WORKDAY -> colors.warningContainer to colors.onWarningContainer
        DayCategory.WORKDAY -> colors.inputFill to colors.textSecondary
        DayCategory.WEEKEND -> colors.accentContainer to colors.onAccentContainer
    }
    IosBadgePill(
        text = category.labelZh,
        containerColor = container,
        contentColor = content,
    )
}

@Composable
private fun SwipeableTaskRow(
    key: String,
    onSwipeComplete: () -> Unit,
    onSwipeSnooze10m: () -> Unit,
    content: @Composable () -> Unit,
) {
    val colors = TodoTheme.colors
    val scope = rememberCoroutineScope()
    val dismissState = rememberSwipeToDismissBoxState()

    SwipeToDismissBox(
        state = dismissState,
        onDismiss = { direction ->
            when (direction) {
                SwipeToDismissBoxValue.StartToEnd -> {
                    onSwipeComplete()
                    scope.launch { dismissState.reset() }
                }
                SwipeToDismissBoxValue.EndToStart -> {
                    onSwipeSnooze10m()
                    scope.launch { dismissState.reset() }
                }
                SwipeToDismissBoxValue.Settled -> Unit
            }
        },
        backgroundContent = {
            val direction = dismissState.dismissDirection
            val bgColor by animateColorAsState(
                targetValue = when (direction) {
                    SwipeToDismissBoxValue.StartToEnd -> colors.success
                    SwipeToDismissBoxValue.EndToStart -> colors.warning
                    SwipeToDismissBoxValue.Settled -> Color.Transparent
                },
                animationSpec = TodoMotion.smoothTween(160),
                label = "swipe_bg_$key",
            )
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(bgColor)
                    .padding(horizontal = 20.dp),
                contentAlignment = when (direction) {
                    SwipeToDismissBoxValue.EndToStart -> Alignment.CenterEnd
                    else -> Alignment.CenterStart
                },
            ) {
                when (direction) {
                    SwipeToDismissBoxValue.StartToEnd -> {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Icon(Icons.Rounded.Check, contentDescription = null, tint = Color.White, modifier = Modifier.size(20.dp))
                            Text("完成", color = Color.White, style = MaterialTheme.typography.labelLarge)
                        }
                    }
                    SwipeToDismissBoxValue.EndToStart -> {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Text("推迟 10 分钟", color = Color.White, style = MaterialTheme.typography.labelLarge)
                            Icon(Icons.Rounded.Snooze, contentDescription = null, tint = Color.White, modifier = Modifier.size(20.dp))
                        }
                    }
                    SwipeToDismissBoxValue.Settled -> Unit
                }
            }
        },
        content = {
            Surface(color = colors.groupedSurface) {
                content()
            }
        },
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun OverdueOccurrenceRow(
    item: OccurrenceWithTask,
    onClick: () -> Unit,
    onDone: () -> Unit,
    onSnooze10m: () -> Unit,
    onSnoozeTonight: () -> Unit,
    onSkip: () -> Unit,
) {
    val colors = TodoTheme.colors
    val occ = item.occurrence
    val task = item.task

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(start = 6.dp, end = 16.dp, top = 10.dp, bottom = 12.dp),
        verticalAlignment = Alignment.Top,
    ) {
        IosCircularCheckbox(
            checked = false,
            onCheckedChange = onDone,
            accentColor = colors.danger,
            contentDescriptionText = "完成逾期任务 ${task.title}",
        )

        Column(
            modifier = Modifier
                .weight(1f)
                .padding(top = 6.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = task.title,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = colors.textPrimary,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Spacer(modifier = Modifier.width(8.dp))
                if (occ.nagCount > 0) {
                    val max = task.nagPolicy.safeMaxCount
                    IosBadgePill(
                        text = if (max > 0) "已催 ${occ.nagCount}/$max" else "已催 ${occ.nagCount} 次",
                        containerColor = colors.dangerContainer,
                        contentColor = colors.onDangerContainer,
                    )
                }
            }

            val timeText = occ.scheduledAtMs?.let { TodoFormatting.formatEpochDateTime(it) } ?: "已逾期"
            Text(
                text = if (occ.state == OccurrenceState.MISSED) "已错过 · 原定 $timeText" else "逾期 · 原定 $timeText",
                style = MaterialTheme.typography.bodySmall.tnumTextStyle(),
                color = colors.danger,
            )

            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                QuickTriagePill(text = "10分后", onClick = onSnooze10m)
                QuickTriagePill(text = "今晚", onClick = onSnoozeTonight)
                QuickTriagePill(text = "跳过", onClick = onSkip, subtle = true)
            }
        }
    }
}

@Composable
private fun QuickTriagePill(
    text: String,
    onClick: () -> Unit,
    subtle: Boolean = false,
) {
    val colors = TodoTheme.colors
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(999.dp),
        color = if (subtle) Color.Transparent else colors.inputFill,
        contentColor = if (subtle) colors.textTertiary else colors.textPrimary,
        border = if (subtle) BorderStroke(0.5.dp, colors.hairline) else null,
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelMedium,
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun TodayOccurrenceRow(
    item: OccurrenceWithTask,
    onClick: () -> Unit,
    onDone: () -> Unit,
) {
    val colors = TodoTheme.colors
    val occ = item.occurrence
    val task = item.task
    val isFired = occ.state == OccurrenceState.FIRED
    val ringColor = when {
        task.ackMode == AckMode.ALARM -> colors.danger
        isFired || task.ackMode == AckMode.CONFIRM -> colors.warning
        else -> colors.accent
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(start = 6.dp, end = 16.dp, top = 10.dp, bottom = 12.dp),
        verticalAlignment = Alignment.Top,
    ) {
        IosCircularCheckbox(
            checked = false,
            onCheckedChange = onDone,
            accentColor = ringColor,
            contentDescriptionText = "完成任务 ${task.title}",
        )

        Column(
            modifier = Modifier
                .weight(1f)
                .padding(top = 6.dp),
            verticalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = task.title,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Medium,
                    color = colors.textPrimary,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                val displayMs = occ.snoozeUntilMs ?: occ.scheduledAtMs
                if (displayMs != null) {
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = TodoFormatting.formatEpochTime(displayMs),
                        style = MaterialTheme.typography.titleSmall.tnumTextStyle(),
                        color = if (isFired) colors.warning else colors.textSecondary,
                    )
                }
            }

            if (task.notes.isNotBlank()) {
                Text(
                    text = task.notes,
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.textSecondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            // Information noise reduction: hide redundant "一次性" badge; only show meaningful pills.
            val showRecurrencePill = task.triggerType != TriggerType.ONCE && task.triggerType != TriggerType.INBOX
            val hasPills = showRecurrencePill ||
                task.ackMode != AckMode.NOTIFY ||
                (occ.state == OccurrenceState.SNOOZED && occ.snoozeUntilMs != null) ||
                occ.nagCount > 0 ||
                task.subtasks.isNotEmpty() ||
                item.tags.isNotEmpty()

            if (hasPills) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(5.dp),
                ) {
                    if (showRecurrencePill) {
                        IosBadgePill(
                            text = task.triggerType.labelZh,
                            leadingIcon = if (task.triggerType == TriggerType.RRULE ||
                                task.triggerType == TriggerType.INTERVAL ||
                                task.triggerType == TriggerType.LUNAR ||
                                task.triggerType == TriggerType.WORKDAY
                            ) {
                                Icons.Rounded.Repeat
                            } else {
                                null
                            },
                            containerColor = colors.inputFill,
                            contentColor = colors.textSecondary,
                        )
                    }

                    AckModeBadge(task.ackMode)

                    if (occ.state == OccurrenceState.SNOOZED && occ.snoozeUntilMs != null) {
                        IosBadgePill(
                            text = "推迟至 ${TodoFormatting.formatEpochTime(occ.snoozeUntilMs)}",
                            containerColor = colors.warningContainer,
                            contentColor = colors.onWarningContainer,
                        )
                    }

                    if (occ.nagCount > 0) {
                        val max = task.nagPolicy.safeMaxCount
                        IosBadgePill(
                            text = if (max > 0) "已催 ${occ.nagCount}/$max" else "已催 ${occ.nagCount} 次",
                            containerColor = colors.dangerContainer,
                            contentColor = colors.onDangerContainer,
                        )
                    }

                    if (task.subtasks.isNotEmpty()) {
                        val doneCount = task.subtasks.count { it.done }
                        IosBadgePill(
                            text = "子任务 $doneCount/${task.subtasks.size}",
                            containerColor = colors.inputFill,
                            contentColor = colors.textSecondary,
                        )
                    }

                    item.tags.forEach { tag ->
                        TagPill(tag = tag)
                    }
                }
            }
        }
    }
}

@Composable
private fun CompletedOccurrenceRow(
    item: OccurrenceWithTask,
    onReopen: () -> Unit,
    onClick: () -> Unit,
) {
    val colors = TodoTheme.colors
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(start = 6.dp, end = 12.dp, top = 6.dp, bottom = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        IosCircularCheckbox(
            checked = true,
            onCheckedChange = onReopen,
            checkedColor = colors.success,
            contentDescriptionText = "重新打开 ${item.task.title}",
        )
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = item.task.title,
                style = MaterialTheme.typography.bodyLarge,
                textDecoration = TextDecoration.LineThrough,
                color = colors.textTertiary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            item.occurrence.completedAtMs?.let { doneAt ->
                Text(
                    text = "完成于 ${TodoFormatting.formatEpochTime(doneAt)}",
                    style = MaterialTheme.typography.labelSmall.tnumTextStyle(),
                    color = colors.textTertiary,
                )
            }
        }
        TextButton(onClick = onReopen) {
            Text("撤销", style = MaterialTheme.typography.labelMedium)
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun OccurrenceDetailSheet(
    item: OccurrenceWithTask,
    onDismiss: () -> Unit,
    onDone: () -> Unit,
    onSnooze10m: () -> Unit,
    onSnooze1h: () -> Unit,
    onSnoozeTonight: () -> Unit,
    onSkip: () -> Unit,
    onToggleSubtask: (String) -> Unit,
    onEditTask: () -> Unit,
) {
    val colors = TodoTheme.colors
    val task = item.task
    val occ = item.occurrence
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp),
        containerColor = colors.elevatedSurface,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp)
                .padding(bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.Top,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = task.title,
                    style = MaterialTheme.typography.headlineSmall,
                    fontWeight = FontWeight.Bold,
                    color = colors.textPrimary,
                    modifier = Modifier.weight(1f),
                )
                IconButton(onClick = onEditTask) {
                    Icon(
                        imageVector = Icons.Rounded.Edit,
                        contentDescription = "编辑任务",
                        tint = colors.accent,
                    )
                }
            }

            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                IosBadgePill(
                    text = TodoFormatting.formatTaskScheduleSummary(task),
                    containerColor = colors.accentContainer,
                    contentColor = colors.onAccentContainer,
                )
                AckModeBadge(task.ackMode)
                item.tags.forEach { TagPill(it) }
            }

            occ.scheduledAtMs?.let { scheduled ->
                Text(
                    text = "本次计划：${TodoFormatting.formatEpochDateTime(scheduled)}",
                    style = MaterialTheme.typography.bodyMedium.tnumTextStyle(),
                    color = colors.textSecondary,
                )
            }

            if (task.notes.isNotBlank()) {
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = colors.inputFill,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text = task.notes,
                        style = MaterialTheme.typography.bodyMedium,
                        color = colors.textPrimary,
                        modifier = Modifier.padding(12.dp),
                    )
                }
            }

            if (task.subtasks.isNotEmpty()) {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        text = "子任务 (${task.subtasks.count { it.done }}/${task.subtasks.size})",
                        style = MaterialTheme.typography.labelLarge,
                        color = colors.textSecondary,
                    )
                    Surface(
                        shape = RoundedCornerShape(14.dp),
                        color = colors.inputFill,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column {
                            task.subtasks.sortedBy { it.sortOrder }.forEachIndexed { idx, sub ->
                                if (idx > 0) {
                                    IosInsetDivider(startIndent = 48.dp)
                                }
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clickable { onToggleSubtask(sub.id) }
                                        .padding(horizontal = 4.dp, vertical = 4.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    IosCircularCheckbox(
                                        checked = sub.done,
                                        onCheckedChange = { onToggleSubtask(sub.id) },
                                        accentColor = colors.accent,
                                        checkedColor = colors.success,
                                        contentDescriptionText = sub.title,
                                    )
                                    Text(
                                        text = sub.title,
                                        style = MaterialTheme.typography.bodyMedium,
                                        textDecoration = if (sub.done) TextDecoration.LineThrough else TextDecoration.None,
                                        color = if (sub.done) colors.textTertiary else colors.textPrimary,
                                        modifier = Modifier.padding(end = 12.dp),
                                    )
                                }
                            }
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(2.dp))

            Button(
                onClick = onDone,
                shape = RoundedCornerShape(14.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = colors.accent,
                    contentColor = Color.White,
                ),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(50.dp),
            ) {
                Icon(Icons.Rounded.CheckCircle, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(modifier = Modifier.width(6.dp))
                Text("标记完成", style = MaterialTheme.typography.titleMedium)
            }

            // Responsive 2x2 Snooze & Skip Grid
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    FilledTonalButton(
                        onClick = onSnooze10m,
                        shape = RoundedCornerShape(12.dp),
                        colors = ButtonDefaults.filledTonalButtonColors(
                            containerColor = colors.inputFill,
                            contentColor = colors.textPrimary,
                        ),
                        modifier = Modifier
                            .weight(1f)
                            .height(44.dp),
                    ) {
                        Icon(Icons.Rounded.Snooze, contentDescription = null, modifier = Modifier.size(16.dp), tint = colors.warning)
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("10 分钟后", style = MaterialTheme.typography.labelLarge)
                    }
                    FilledTonalButton(
                        onClick = onSnooze1h,
                        shape = RoundedCornerShape(12.dp),
                        colors = ButtonDefaults.filledTonalButtonColors(
                            containerColor = colors.inputFill,
                            contentColor = colors.textPrimary,
                        ),
                        modifier = Modifier
                            .weight(1f)
                            .height(44.dp),
                    ) {
                        Icon(Icons.Rounded.Schedule, contentDescription = null, modifier = Modifier.size(16.dp), tint = colors.accent)
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("1 小时后", style = MaterialTheme.typography.labelLarge)
                    }
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    FilledTonalButton(
                        onClick = onSnoozeTonight,
                        shape = RoundedCornerShape(12.dp),
                        colors = ButtonDefaults.filledTonalButtonColors(
                            containerColor = colors.inputFill,
                            contentColor = colors.textPrimary,
                        ),
                        modifier = Modifier
                            .weight(1f)
                            .height(44.dp),
                    ) {
                        Icon(Icons.Rounded.NightsStay, contentDescription = null, modifier = Modifier.size(16.dp), tint = colors.aiAccent)
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("推迟至今晚", style = MaterialTheme.typography.labelLarge)
                    }
                    OutlinedButton(
                        onClick = onSkip,
                        shape = RoundedCornerShape(12.dp),
                        border = BorderStroke(0.5.dp, colors.divider),
                        modifier = Modifier
                            .weight(1f)
                            .height(44.dp),
                    ) {
                        Icon(Icons.Rounded.SkipNext, contentDescription = null, modifier = Modifier.size(16.dp), tint = colors.textSecondary)
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("跳过本次", style = MaterialTheme.typography.labelLarge, color = colors.textSecondary)
                    }
                }
            }
        }
    }
}
