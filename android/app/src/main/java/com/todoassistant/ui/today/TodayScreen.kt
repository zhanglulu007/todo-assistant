package com.todoassistant.ui.today

import androidx.compose.animation.AnimatedVisibility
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Undo
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.CheckCircleOutline
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.NightsStay
import androidx.compose.material.icons.rounded.QrCodeScanner
import androidx.compose.material.icons.rounded.RadioButtonUnchecked
import androidx.compose.material.icons.rounded.Schedule
import androidx.compose.material.icons.rounded.SkipNext
import androidx.compose.material.icons.rounded.Snooze
import androidx.compose.material.icons.rounded.Sync
import androidx.compose.material.icons.rounded.SyncProblem
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.todoassistant.domain.DayCategory
import com.todoassistant.domain.OccurrenceState
import com.todoassistant.domain.OccurrenceWithTask
import com.todoassistant.domain.SyncUiState
import com.todoassistant.ui.components.AckModeBadge
import com.todoassistant.ui.components.ActiveTimerCard
import com.todoassistant.ui.components.StatusPill
import com.todoassistant.ui.components.TagPill
import com.todoassistant.ui.components.TodoFormatting
import kotlinx.coroutines.delay

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun TodayScreen(
    onCreateTask: () -> Unit,
    onEditTask: (String) -> Unit,
    onOpenPairing: () -> Unit,
    viewModel: TodayViewModel = hiltViewModel(),
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val syncState by viewModel.syncState.collectAsStateWithLifecycle()
    val snapshot = uiState.snapshot
    val scrollBehavior = TopAppBarDefaults.pinnedScrollBehavior()

    var nowMs by remember { mutableLongStateOf(System.currentTimeMillis()) }
    var showCompleted by rememberSaveable { mutableStateOf(false) }
    var selectedOccurrenceId by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(Unit) {
        viewModel.refreshDateAndExpand()
    }

    // Live 1-second ticker while any active timer is running on Today.
    LaunchedEffect(snapshot.activeTimers.isNotEmpty()) {
        if (snapshot.activeTimers.isNotEmpty()) {
            while (true) {
                nowMs = System.currentTimeMillis()
                delay(1_000L)
            }
        }
    }

    val allVisible = remember(snapshot) {
        snapshot.activeTimers + snapshot.overdueOrMissed + snapshot.todayPending + snapshot.todayCompleted
    }
    val selectedItem = selectedOccurrenceId?.let { id -> allVisible.firstOrNull { it.occurrence.id == id } }

    Scaffold(
        modifier = Modifier.nestedScroll(scrollBehavior.nestedScrollConnection),
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text(
                            text = "今天",
                            fontWeight = FontWeight.Bold,
                        )
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text(
                                text = "${uiState.solarText} · ${uiState.lunarText}",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                },
                actions = {
                    DayCategoryBadge(uiState.dayCategory)
                    TopBarSyncAction(
                        syncState = syncState,
                        onSyncNow = viewModel::syncNow,
                        onOpenPairing = onOpenPairing,
                    )
                    IconButton(onClick = onCreateTask) {
                        Icon(Icons.Rounded.Add, contentDescription = "新建待办")
                    }
                },
                scrollBehavior = scrollBehavior,
            )
        },
        floatingActionButton = {
            FloatingActionButton(onClick = onCreateTask) {
                Icon(Icons.Rounded.Add, contentDescription = "新建待办")
            }
        },
    ) { innerPadding ->
        val isEmptyToday = snapshot.activeTimers.isEmpty() &&
            snapshot.overdueOrMissed.isEmpty() &&
            snapshot.todayPending.isEmpty()

        PullToRefreshBox(
            isRefreshing = syncState.isSyncing,
            onRefresh = viewModel::pullToRefresh,
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
        ) {
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 88.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
            if (snapshot.activeTimers.isNotEmpty()) {
                item(key = "section_timers") {
                    SectionHeader(
                        title = "正在计时",
                        count = snapshot.activeTimers.size,
                    )
                }
                items(snapshot.activeTimers, key = { "timer_${it.occurrence.id}" }) { timerItem ->
                    ActiveTimerCard(
                        item = timerItem,
                        nowMs = nowMs,
                        onDone = { viewModel.markDone(timerItem.occurrence.id) },
                        onSnooze10m = { viewModel.snoozeMinutes(timerItem.occurrence.id, 10) },
                        onCancel = { viewModel.markSkipped(timerItem.occurrence.id) },
                    )
                }
            }

            if (snapshot.overdueOrMissed.isNotEmpty()) {
                item(key = "section_overdue") {
                    SectionHeader(
                        title = "逾期 / 已错过",
                        count = snapshot.overdueOrMissed.size,
                        isError = true,
                    )
                }
                items(snapshot.overdueOrMissed, key = { "overdue_${it.occurrence.id}" }) { item ->
                    OverdueOccurrenceCard(
                        item = item,
                        onClick = { selectedOccurrenceId = item.occurrence.id },
                        onDone = { viewModel.markDone(item.occurrence.id) },
                        onSnooze10m = { viewModel.snoozeMinutes(item.occurrence.id, 10) },
                        onSnoozeTonight = { viewModel.snoozeTonight(item.occurrence.id, item.task.timezone) },
                        onSkip = { viewModel.markSkipped(item.occurrence.id) },
                    )
                }
            }

            if (snapshot.todayPending.isNotEmpty()) {
                item(key = "section_today") {
                    SectionHeader(
                        title = "今日待办",
                        count = snapshot.todayPending.size,
                    )
                }
                items(snapshot.todayPending, key = { "today_${it.occurrence.id}" }) { item ->
                    TodayOccurrenceCard(
                        item = item,
                        onClick = { selectedOccurrenceId = item.occurrence.id },
                        onDone = { viewModel.markDone(item.occurrence.id) },
                    )
                }
            }

            if (isEmptyToday) {
                item(key = "empty_today") {
                    EmptyTodayCard(
                        completedCount = snapshot.todayCompleted.size,
                        onCreateTask = onCreateTask,
                    )
                }
            }

            if (snapshot.todayCompleted.isNotEmpty()) {
                item(key = "section_completed_header") {
                    Card(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { showCompleted = !showCompleted },
                        colors = CardDefaults.cardColors(
                            containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                        ),
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 16.dp, vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text(
                                text = "今日已完成 (${snapshot.todayCompleted.size})",
                                style = MaterialTheme.typography.titleSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                fontWeight = FontWeight.Medium,
                            )
                            Icon(
                                imageVector = if (showCompleted) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
                if (showCompleted) {
                    items(snapshot.todayCompleted, key = { "done_${it.occurrence.id}" }) { item ->
                        CompletedOccurrenceCard(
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

    if (selectedItem != null) {
        OccurrenceDetailSheet(
            item = selectedItem,
            onDismiss = { selectedOccurrenceId = null },
            onDone = {
                viewModel.markDone(selectedItem.occurrence.id)
                selectedOccurrenceId = null
            },
            onSnooze10m = {
                viewModel.snoozeMinutes(selectedItem.occurrence.id, 10)
                selectedOccurrenceId = null
            },
            onSnooze1h = {
                viewModel.snoozeMinutes(selectedItem.occurrence.id, 60)
                selectedOccurrenceId = null
            },
            onSnoozeTonight = {
                viewModel.snoozeTonight(selectedItem.occurrence.id, selectedItem.task.timezone)
                selectedOccurrenceId = null
            },
            onSkip = {
                viewModel.markSkipped(selectedItem.occurrence.id)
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
}

@Composable
private fun TopBarSyncAction(
    syncState: SyncUiState,
    onSyncNow: () -> Unit,
    onOpenPairing: () -> Unit,
) {
    when {
        syncState.isSyncing -> {
            IconButton(onClick = {}, enabled = false) {
                CircularProgressIndicator(
                    modifier = Modifier.size(18.dp),
                    strokeWidth = 2.dp,
                )
            }
        }

        syncState.isPaired -> {
            IconButton(onClick = onSyncNow) {
                Box(contentAlignment = Alignment.Center) {
                    val hasError = syncState.lastError != null && !syncState.wsConnected
                    Icon(
                        imageVector = if (hasError) Icons.Rounded.SyncProblem else Icons.Rounded.Sync,
                        contentDescription = if (syncState.wsConnected) "局域网实时在线 · 点击立即同步" else "点击立即同步",
                        tint = if (hasError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    if (syncState.wsConnected) {
                        Box(
                            modifier = Modifier
                                .align(Alignment.TopEnd)
                                .size(8.dp)
                                .clip(CircleShape)
                                .background(Color(0xFF16A34A)),
                        )
                    }
                }
            }
        }

        else -> {
            IconButton(onClick = onOpenPairing) {
                Icon(
                    imageVector = Icons.Rounded.QrCodeScanner,
                    contentDescription = "配对 Windows 电脑同步",
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun DayCategoryBadge(category: DayCategory) {
    val (container, content) = when (category) {
        DayCategory.STATUTORY_HOLIDAY -> MaterialTheme.colorScheme.tertiaryContainer to MaterialTheme.colorScheme.onTertiaryContainer
        DayCategory.MAKEUP_WORKDAY -> MaterialTheme.colorScheme.errorContainer to MaterialTheme.colorScheme.onErrorContainer
        DayCategory.WORKDAY -> MaterialTheme.colorScheme.primaryContainer to MaterialTheme.colorScheme.onPrimaryContainer
        DayCategory.WEEKEND -> MaterialTheme.colorScheme.secondaryContainer to MaterialTheme.colorScheme.onSecondaryContainer
    }
    StatusPill(
        text = category.labelZh,
        containerColor = container,
        contentColor = content,
    )
}

@Composable
private fun SectionHeader(
    title: String,
    count: Int,
    isError: Boolean = false,
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        modifier = Modifier.padding(horizontal = 4.dp, vertical = 2.dp),
    ) {
        if (isError) {
            Icon(
                imageVector = Icons.Rounded.WarningAmber,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.error,
                modifier = Modifier.size(18.dp),
            )
        }
        Text(
            text = "$title · $count",
            style = MaterialTheme.typography.labelLarge,
            fontWeight = FontWeight.SemiBold,
            color = if (isError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun OverdueOccurrenceCard(
    item: OccurrenceWithTask,
    onClick: () -> Unit,
    onDone: () -> Unit,
    onSnooze10m: () -> Unit,
    onSnoozeTonight: () -> Unit,
    onSkip: () -> Unit,
) {
    val occ = item.occurrence
    val task = item.task

    Card(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.72f),
            contentColor = MaterialTheme.colorScheme.onErrorContainer,
        ),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = task.title,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                    )
                    val timeText = occ.scheduledAtMs?.let { TodoFormatting.formatEpochDateTime(it) } ?: "已逾期"
                    Text(
                        text = if (occ.state == OccurrenceState.MISSED) "已错过 · 原定 $timeText" else "原定 $timeText",
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                if (occ.nagCount > 0) {
                    val max = task.nagPolicy.safeMaxCount
                    StatusPill(
                        text = if (max > 0) "已催 ${occ.nagCount}/$max" else "已催 ${occ.nagCount} 次",
                        containerColor = MaterialTheme.colorScheme.error,
                        contentColor = MaterialTheme.colorScheme.onError,
                    )
                }
            }

            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                FilledTonalButton(
                    onClick = onDone,
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                ) {
                    Text("完成", style = MaterialTheme.typography.labelMedium)
                }
                OutlinedButton(
                    onClick = onSnooze10m,
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                ) {
                    Text("10分钟后", style = MaterialTheme.typography.labelMedium)
                }
                OutlinedButton(
                    onClick = onSnoozeTonight,
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                ) {
                    Text("今晚", style = MaterialTheme.typography.labelMedium)
                }
                TextButton(
                    onClick = onSkip,
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                ) {
                    Text("跳过", style = MaterialTheme.typography.labelMedium)
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun TodayOccurrenceCard(
    item: OccurrenceWithTask,
    onClick: () -> Unit,
    onDone: () -> Unit,
) {
    val occ = item.occurrence
    val task = item.task
    val isFired = occ.state == OccurrenceState.FIRED

    ElevatedCard(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick),
        colors = CardDefaults.elevatedCardColors(
            containerColor = if (isFired) {
                MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f)
            } else {
                MaterialTheme.colorScheme.surfaceContainerLow
            },
        ),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 14.dp),
            verticalAlignment = Alignment.Top,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            IconButton(
                onClick = onDone,
                modifier = Modifier.size(32.dp),
            ) {
                Icon(
                    imageVector = Icons.Rounded.RadioButtonUnchecked,
                    contentDescription = "标记完成",
                    tint = if (isFired) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline,
                )
            }

            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = task.title,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    val displayMs = occ.snoozeUntilMs ?: occ.scheduledAtMs
                    if (displayMs != null) {
                        Text(
                            text = TodoFormatting.formatEpochTime(displayMs),
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.Medium,
                            color = if (isFired) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }

                if (task.notes.isNotBlank()) {
                    Text(
                        text = task.notes,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }

                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    StatusPill(text = task.triggerType.labelZh)
                    AckModeBadge(task.ackMode)

                    if (occ.state == OccurrenceState.SNOOZED && occ.snoozeUntilMs != null) {
                        StatusPill(
                            text = "已稍后至 ${TodoFormatting.formatEpochTime(occ.snoozeUntilMs)}",
                            containerColor = MaterialTheme.colorScheme.tertiaryContainer,
                            contentColor = MaterialTheme.colorScheme.onTertiaryContainer,
                        )
                    }

                    if (occ.nagCount > 0) {
                        val max = task.nagPolicy.safeMaxCount
                        StatusPill(
                            text = if (max > 0) "已催 ${occ.nagCount}/$max" else "已催 ${occ.nagCount} 次",
                            containerColor = MaterialTheme.colorScheme.errorContainer,
                            contentColor = MaterialTheme.colorScheme.onErrorContainer,
                        )
                    }

                    if (task.subtasks.isNotEmpty()) {
                        val doneCount = task.subtasks.count { it.done }
                        StatusPill(
                            text = "子任务 $doneCount/${task.subtasks.size}",
                            containerColor = MaterialTheme.colorScheme.surfaceContainerHighest,
                            contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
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
private fun CompletedOccurrenceCard(
    item: OccurrenceWithTask,
    onReopen: () -> Unit,
    onClick: () -> Unit,
) {
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerLowest,
        ),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Icon(
                imageVector = Icons.Rounded.CheckCircle,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary.copy(alpha = 0.7f),
                modifier = Modifier.size(22.dp),
            )
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = item.task.title,
                    style = MaterialTheme.typography.bodyLarge,
                    textDecoration = TextDecoration.LineThrough,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                item.occurrence.completedAtMs?.let { doneAt ->
                    Text(
                        text = "完成于 ${TodoFormatting.formatEpochTime(doneAt)}",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.outline,
                    )
                }
            }
            TextButton(onClick = onReopen) {
                Icon(Icons.AutoMirrored.Rounded.Undo, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(modifier = Modifier.size(4.dp))
                Text("撤销")
            }
        }
    }
}

@Composable
private fun EmptyTodayCard(
    completedCount: Int,
    onCreateTask: () -> Unit,
) {
    ElevatedCard(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Icon(
                imageVector = Icons.Rounded.CheckCircleOutline,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(44.dp),
            )
            Text(
                text = if (completedCount > 0) "今日安排已全部完成" else "今日暂无待办提醒",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
            )
            Text(
                text = "支持一次性、固定周期、完成后间隔、截止预警、农历纪念日、中国法定工作日与一键倒计时。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            FilledTonalButton(onClick = onCreateTask) {
                Icon(Icons.Rounded.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(modifier = Modifier.size(6.dp))
                Text("新建待办")
            }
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
    val task = item.task
    val occ = item.occurrence

    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp)
                .padding(bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = task.title,
                    style = MaterialTheme.typography.headlineSmall,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.weight(1f),
                )
                IconButton(onClick = onEditTask) {
                    Icon(Icons.Rounded.Edit, contentDescription = "编辑任务")
                }
            }

            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                StatusPill(text = TodoFormatting.formatTaskScheduleSummary(task))
                AckModeBadge(task.ackMode)
                item.tags.forEach { TagPill(it) }
            }

            occ.scheduledAtMs?.let { scheduled ->
                Text(
                    text = "本次计划：${TodoFormatting.formatEpochDateTime(scheduled)}",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            if (task.notes.isNotBlank()) {
                Text(
                    text = task.notes,
                    style = MaterialTheme.typography.bodyMedium,
                )
            }

            AnimatedVisibility(visible = task.subtasks.isNotEmpty()) {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))
                    Text(
                        text = "子任务 (${task.subtasks.count { it.done }}/${task.subtasks.size})",
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.primary,
                    )
                    task.subtasks.sortedBy { it.sortOrder }.forEach { sub ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { onToggleSubtask(sub.id) }
                                .padding(vertical = 2.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Checkbox(
                                checked = sub.done,
                                onCheckedChange = { onToggleSubtask(sub.id) },
                            )
                            Text(
                                text = sub.title,
                                style = MaterialTheme.typography.bodyMedium,
                                textDecoration = if (sub.done) TextDecoration.LineThrough else TextDecoration.None,
                                color = if (sub.done) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurface,
                            )
                        }
                    }
                }
            }

            HorizontalDivider()

            Button(
                onClick = onDone,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(48.dp),
            ) {
                Icon(Icons.Rounded.CheckCircle, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(modifier = Modifier.size(6.dp))
                Text("标记完成")
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                FilledTonalButton(onClick = onSnooze10m, modifier = Modifier.weight(1f)) {
                    Icon(Icons.Rounded.Snooze, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(modifier = Modifier.size(4.dp))
                    Text("10分后", style = MaterialTheme.typography.labelMedium)
                }
                FilledTonalButton(onClick = onSnooze1h, modifier = Modifier.weight(1f)) {
                    Icon(Icons.Rounded.Schedule, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(modifier = Modifier.size(4.dp))
                    Text("1小时后", style = MaterialTheme.typography.labelMedium)
                }
                FilledTonalButton(onClick = onSnoozeTonight, modifier = Modifier.weight(1f)) {
                    Icon(Icons.Rounded.NightsStay, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(modifier = Modifier.size(4.dp))
                    Text("今晚", style = MaterialTheme.typography.labelMedium)
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                TextButton(onClick = onSkip) {
                    Icon(Icons.Rounded.SkipNext, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.size(4.dp))
                    Text("跳过本次")
                }
                TextButton(onClick = onEditTask) {
                    Icon(Icons.Rounded.Edit, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.size(4.dp))
                    Text("编辑任务详情")
                }
            }
        }
    }
}
