package com.todoassistant.ui.timer

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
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
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Bolt
import androidx.compose.material.icons.rounded.MoreHoriz
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Timer
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.todoassistant.domain.Task
import com.todoassistant.domain.TimerEmojiGuesser
import com.todoassistant.ui.common.rememberTodoHaptics
import com.todoassistant.ui.components.AckModeBadge
import com.todoassistant.ui.components.ActiveTimerCard
import com.todoassistant.ui.components.IosBadgePill
import com.todoassistant.ui.components.IosEmptyState
import com.todoassistant.ui.components.IosNumericStepper
import com.todoassistant.ui.components.IosPageHeader
import com.todoassistant.ui.components.IosSectionHeader
import com.todoassistant.ui.components.pressScale
import com.todoassistant.ui.theme.TodoTheme
import com.todoassistant.ui.theme.tnumTextStyle
import kotlinx.coroutines.launch

/**
 * T-D3 / `02-交互与易用性改造.md` §7:
 * Redesigned Timer screen:
 * - Header `+` button opens dedicated [TimerTemplateSheet] (no FAB).
 * - Active timers use [ActiveTimerCard] with internal `produceState` tick (P-04) & `start_timer` progress (T-06).
 * - Quick Start chips (5 / 10 / 15 / 25 / 45 / 自定义) launch temporary ad-hoc timers (T-01, D6).
 * - 2-column `LazyVerticalGrid` with `key = template.id`: tap starts (or scrolls & highlights active card, T-02);
 *   long-press / `⋯` menu offers 再开一个, 编辑, 复制, 设为磁贴默认, 前移/后移, 删除 (Undo).
 * - Recommended starter templates shown only when user has < 3 templates.
 */
@OptIn(ExperimentalFoundationApi::class, ExperimentalLayoutApi::class)
@Composable
fun TimerScreen(
    onCreateTimerTemplate: () -> Unit = {},
    onEditTemplate: (String) -> Unit = {},
    scrollToTopTrigger: Int = 0,
    viewModel: TimerViewModel = hiltViewModel(),
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val highlightedOccId by viewModel.highlightedOccurrenceId.collectAsStateWithLifecycle()
    val colors = TodoTheme.colors
    val haptics = rememberTodoHaptics()
    val gridState = rememberLazyGridState()
    val scope = rememberCoroutineScope()

    var showTemplateSheet by remember { mutableStateOf(false) }
    var editingTemplate by remember { mutableStateOf<Task?>(null) }
    var templatePendingDelete by remember { mutableStateOf<Task?>(null) }
    var showCustomAdhocDialog by remember { mutableStateOf(false) }
    // P1-7: Remember the pre-click (topId, count) pair so we wait until Room actually inserts the
    // newly prepended ActiveTimerCard AND LazyVerticalGrid finishes its layout pass before scrolling.
    var scrollWaitBaseline by remember { mutableStateOf<Pair<String?, Int>?>(null) }

    val isScrolled by remember {
        derivedStateOf { gridState.firstVisibleItemIndex > 0 || gridState.firstVisibleItemScrollOffset > 8 }
    }

    LaunchedEffect(scrollToTopTrigger) {
        if (scrollToTopTrigger > 0) {
            gridState.animateScrollToItem(0)
        }
    }

    val activeTopOccId = uiState.activeTimers.firstOrNull()?.occurrence?.id
    val activeCount = uiState.activeTimers.size
    LaunchedEffect(activeTopOccId, activeCount) {
        val baseline = scrollWaitBaseline ?: return@LaunchedEffect
        if (activeCount > 0 && (activeTopOccId to activeCount) != baseline) {
            scrollWaitBaseline = null
            // Wait for LazyVerticalGrid's layout pass to shift the previous anchor item down.
            kotlinx.coroutines.delay(90L)
            gridState.animateScrollToItem(0)
        }
    }

    val activeTaskIds = remember(uiState.activeTimers) {
        uiState.activeTimers.map { it.task.id }.toSet()
    }
    val remainingStarters = remember(uiState.templates) {
        if (uiState.templates.size >= 3) {
            emptyList()
        } else {
            val existingTitles = uiState.templates.map { it.title }.toSet()
            TimerViewModel.STARTER_TEMPLATES.filter { it.title !in existingTitles }
        }
    }

    Scaffold(
        containerColor = colors.canvas,
        topBar = {
            IosPageHeader(
                title = "计时",
                showBottomDivider = isScrolled,
                subtitle = {
                    Text(
                        text = if (uiState.activeTimers.isNotEmpty()) {
                            "${uiState.activeTimers.size} 个进行中 · ${uiState.templates.size} 个模板"
                        } else {
                            "点按卡片一键开始倒计时"
                        },
                        style = MaterialTheme.typography.bodySmall.tnumTextStyle(),
                        color = colors.textSecondary,
                    )
                },
            )
        },
        floatingActionButton = {
            // U2-08: Unified bottom-right FAB matching Today & Plan
            Surface(
                onClick = {
                    haptics.contextClick()
                    editingTemplate = null
                    showTemplateSheet = true
                },
                shape = RoundedCornerShape(16.dp),
                color = colors.accent,
                contentColor = colors.onAccent,
                shadowElevation = 4.dp,
                modifier = Modifier.size(56.dp),
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        imageVector = Icons.Rounded.Add,
                        contentDescription = "新建计时模板",
                    )
                }
            }
        },
    ) { innerPadding ->
        LazyVerticalGrid(
            columns = GridCells.Fixed(2),
            state = gridState,
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 0.dp, bottom = 104.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            // P1-7: Permanent 0dp top anchor prevents Compose LazyVerticalGrid from keeping
            // `quick_start` anchored and pushing newly prepended ActiveTimerCard off-screen.
            item(key = "top_anchor", span = { GridItemSpan(maxLineSpan) }) {
                Spacer(modifier = Modifier.height(0.dp))
            }

            // 1. Active Running Timers (Full span)
            if (uiState.activeTimers.isNotEmpty()) {
                item(key = "hdr_active", span = { GridItemSpan(maxLineSpan) }) {
                    IosSectionHeader(
                        title = "进行中",
                        count = uiState.activeTimers.size,
                        leadingIcon = Icons.Rounded.Timer,
                        accentColor = colors.warning,
                        badgeContainerColor = colors.warningContainer,
                        badgeContentColor = colors.onWarningContainer,
                        modifier = Modifier.animateItem(),
                    )
                }
                items(
                    items = uiState.activeTimers,
                    key = { "active_${it.occurrence.id}" },
                    span = { GridItemSpan(maxLineSpan) },
                ) { item ->
                    Box(modifier = Modifier.animateItem()) {
                        ActiveTimerCard(
                            item = item,
                            startedAtMs = uiState.timerStartedAtMap[item.occurrence.id],
                            highlighted = highlightedOccId == item.occurrence.id,
                            onDone = { viewModel.markDone(item) },
                            onSnooze10m = { viewModel.extendMinutes(item, 10) },
                            onExtend5m = { viewModel.extendMinutes(item, 5) },
                            onCancel = { viewModel.cancelActiveTimer(item) },
                            onOpenDetail = { viewModel.openDetail(item.occurrence.id) },
                        )
                    }
                }
            }

            // 2. Quick Start Temporary Countdowns (5 / 10 / 15 / 25 / 45 / 自定义 — T-01, D6)
            item(key = "quick_start", span = { GridItemSpan(maxLineSpan) }) {
                Column(
                    modifier = Modifier.animateItem(),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    IosSectionHeader(
                        title = "快速开始（临时计时）",
                        leadingIcon = Icons.Rounded.Bolt,
                        accentColor = colors.textSecondary,
                    )
                    LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        items(TimerViewModel.QUICK_COUNTDOWN_MINUTES, key = { "q_$it" }) { mins ->
                            Surface(
                                onClick = {
                                    haptics.contextClick()
                                    scrollWaitBaseline = activeTopOccId to activeCount
                                    viewModel.startQuickAdhocCountdown(mins)
                                },
                                shape = RoundedCornerShape(12.dp),
                                color = colors.groupedSurface,
                                border = BorderStroke(0.5.dp, colors.hairline),
                                modifier = Modifier.pressScale(),
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 13.dp, vertical = 10.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.PlayArrow,
                                        contentDescription = null,
                                        tint = colors.accent,
                                        modifier = Modifier.size(16.dp),
                                    )
                                    Text(
                                        text = "${mins} 分",
                                        style = MaterialTheme.typography.labelLarge.tnumTextStyle(),
                                        color = colors.textPrimary,
                                    )
                                }
                            }
                        }
                        item(key = "q_custom") {
                            Surface(
                                onClick = {
                                    haptics.segmentTick()
                                    showCustomAdhocDialog = true
                                },
                                shape = RoundedCornerShape(12.dp),
                                color = colors.accentContainer,
                                border = BorderStroke(0.5.dp, colors.accent.copy(alpha = 0.25f)),
                                modifier = Modifier.pressScale(),
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 13.dp, vertical = 10.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.Add,
                                        contentDescription = null,
                                        tint = colors.onAccentContainer,
                                        modifier = Modifier.size(16.dp),
                                    )
                                    Text(
                                        text = "自定义",
                                        style = MaterialTheme.typography.labelLarge,
                                        color = colors.onAccentContainer,
                                    )
                                }
                            }
                        }
                    }
                }
            }

            // 3. My Templates Section Header
            item(key = "hdr_templates", span = { GridItemSpan(maxLineSpan) }) {
                IosSectionHeader(
                    title = "我的模板",
                    count = uiState.templates.size,
                    accentColor = colors.textSecondary,
                    modifier = Modifier.padding(top = 4.dp),
                )
            }

            if (uiState.templates.isEmpty() && uiState.isLoaded) {
                item(key = "templates_empty", span = { GridItemSpan(maxLineSpan) }) {
                    IosEmptyState(
                        icon = Icons.Rounded.Timer,
                        title = "还没有计时模板",
                        subtitle = "把洗衣服、煮饭、番茄钟等高频倒计时存成模板，一点即开",
                        actionLabel = "新建模板",
                        onAction = {
                            editingTemplate = null
                            showTemplateSheet = true
                        },
                    )
                }
            } else {
                itemsIndexed(
                    items = uiState.templates,
                    key = { _, t -> "tpl_${t.id}" },
                ) { idx, template ->
                    val meta = uiState.templateMeta[template.id]
                    val isRunning = template.id in activeTaskIds
                    val isTileDefault = uiState.tileDefaultTemplateId == template.id
                    TimerTemplateCard(
                        task = template,
                        emoji = TimerEmojiGuesser.guess(template.title, meta?.emoji),
                        isRunning = isRunning,
                        isTileDefault = isTileDefault,
                        canMoveLeft = idx > 0,
                        canMoveRight = idx < uiState.templates.lastIndex,
                        onTapStart = {
                            haptics.contextClick()
                            if (isRunning) {
                                viewModel.startTemplate(template, allowDuplicate = false) {
                                    scope.launch { gridState.animateScrollToItem(0) }
                                }
                            } else {
                                scrollWaitBaseline = activeTopOccId to activeCount
                                viewModel.startTemplate(template, allowDuplicate = false) {}
                            }
                        },
                        onStartDuplicate = {
                            haptics.contextClick()
                            scrollWaitBaseline = activeTopOccId to activeCount
                            viewModel.startTemplate(template, allowDuplicate = true)
                        },
                        onEdit = {
                            editingTemplate = template
                            showTemplateSheet = true
                        },
                        onDuplicate = { viewModel.duplicateTemplate(template) },
                        onSetTileDefault = { viewModel.setAsTileDefault(template) },
                        onMovePrev = { viewModel.moveTemplateOrder(template.id, -1) },
                        onMoveNext = { viewModel.moveTemplateOrder(template.id, 1) },
                        onDelete = {
                            haptics.reject()
                            templatePendingDelete = template
                        },
                        modifier = Modifier.animateItem(),
                    )
                }
            }

            // 4. Recommended Starters (only when templates.size < 3, per 02 §7.1)
            if (remainingStarters.isNotEmpty()) {
                item(key = "hdr_starters", span = { GridItemSpan(maxLineSpan) }) {
                    IosSectionHeader(
                        title = "常用推荐",
                        accentColor = colors.textSecondary,
                        modifier = Modifier.padding(top = 6.dp),
                        trailing = {
                            if (remainingStarters.size > 1) {
                                TextButton(
                                    onClick = {
                                        haptics.confirm()
                                        viewModel.addAllStarterTemplates()
                                    },
                                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                                ) {
                                    Text("全部添加", style = MaterialTheme.typography.labelMedium)
                                }
                            }
                        },
                    )
                }
                items(
                    items = remainingStarters,
                    key = { "starter_${it.title}" },
                    span = { GridItemSpan(maxLineSpan) },
                ) { starter ->
                    Surface(
                        onClick = {
                            haptics.confirm()
                            viewModel.addStarterTemplate(starter)
                        },
                        shape = RoundedCornerShape(14.dp),
                        color = colors.groupedSurface,
                        border = BorderStroke(0.5.dp, colors.hairline),
                        modifier = Modifier
                            .fillMaxWidth()
                            .animateItem(),
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 14.dp, vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            Text(text = starter.emoji, fontSize = 22.sp)
                            Column(modifier = Modifier.weight(1f)) {
                                FlowRow(
                                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                                    verticalArrangement = Arrangement.spacedBy(2.dp),
                                    itemVerticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Text(
                                        text = starter.title,
                                        style = MaterialTheme.typography.bodyLarge,
                                        fontWeight = FontWeight.Medium,
                                        color = colors.textPrimary,
                                    )
                                    Text(
                                        text = "· ${starter.minutes} 分钟",
                                        style = MaterialTheme.typography.bodyMedium.tnumTextStyle(),
                                        color = colors.accent,
                                        maxLines = 1,
                                    )
                                }
                                Text(
                                    text = starter.notes,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = colors.textSecondary,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            IosBadgePill(
                                text = "+ 添加",
                                containerColor = colors.accentContainer,
                                contentColor = colors.onAccentContainer,
                            )
                        }
                    }
                }
            }
        }
    }

    if (showTemplateSheet) {
        val target = editingTemplate
        TimerTemplateSheet(
            editingTask = target,
            initialEmoji = target?.let { uiState.templateMeta[it.id]?.emoji } ?: "⏱",
            defaultAckMode = uiState.defaultAckMode,
            onSave = { title, emoji, mins, ackMode, notes ->
                showTemplateSheet = false
                viewModel.saveTemplate(target?.id, title, emoji, mins, ackMode, notes)
            },
            onDismiss = { showTemplateSheet = false },
        )
    }

    if (showCustomAdhocDialog) {
        CustomAdhocTimerDialog(
            onConfirm = { label, mins ->
                showCustomAdhocDialog = false
                haptics.contextClick()
                scrollWaitBaseline = activeTopOccId to activeCount
                viewModel.startQuickAdhocCountdown(mins, label)
            },
            onDismiss = { showCustomAdhocDialog = false },
        )
    }

    // U2-14: Confirm before deleting a saved timer template (also Undo-backed!)
    val delTpl = templatePendingDelete
    if (delTpl != null) {
        AlertDialog(
            onDismissRequest = { templatePendingDelete = null },
            containerColor = colors.elevatedSurface,
            title = { Text("删除计时模板「${delTpl.title}」？", color = colors.textPrimary) },
            text = { Text("删除后将从快捷列表移除，可在底部提示栏点击撤销恢复。", color = colors.textSecondary) },
            confirmButton = {
                TextButton(
                    onClick = {
                        templatePendingDelete = null
                        viewModel.deleteTemplate(delTpl)
                    },
                ) {
                    Text("删除", color = colors.danger, fontWeight = FontWeight.SemiBold)
                }
            },
            dismissButton = {
                TextButton(onClick = { templatePendingDelete = null }) {
                    Text("取消", color = colors.textSecondary)
                }
            },
        )
    }
}

@OptIn(ExperimentalFoundationApi::class, ExperimentalLayoutApi::class)
@Composable
private fun TimerTemplateCard(
    task: Task,
    emoji: String,
    isRunning: Boolean,
    isTileDefault: Boolean,
    canMoveLeft: Boolean,
    canMoveRight: Boolean,
    onTapStart: () -> Unit,
    onStartDuplicate: () -> Unit,
    onEdit: () -> Unit,
    onDuplicate: () -> Unit,
    onSetTileDefault: () -> Unit,
    onMovePrev: () -> Unit,
    onMoveNext: () -> Unit,
    onDelete: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = TodoTheme.colors
    val haptics = rememberTodoHaptics()
    var menuExpanded by remember { mutableStateOf(false) }

    Surface(
        shape = RoundedCornerShape(16.dp),
        color = if (isRunning) colors.warningContainer.copy(alpha = 0.55f) else colors.groupedSurface,
        border = BorderStroke(
            width = if (isRunning) 1.dp else 0.5.dp,
            color = if (isRunning) colors.warning else colors.hairline,
        ),
        modifier = modifier
            .fillMaxWidth()
            .pressScale(0.97f)
            .clip(RoundedCornerShape(16.dp))
            .combinedClickable(
                onClick = onTapStart,
                onLongClick = {
                    haptics.longPress()
                    menuExpanded = true
                },
            ),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.Top,
            ) {
                Box(
                    modifier = Modifier
                        .size(38.dp)
                        .clip(CircleShape)
                        .background(if (isRunning) colors.warningContainer else colors.inputFill),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(text = emoji, fontSize = 20.sp)
                }

                Box {
                    IconButton(
                        onClick = { menuExpanded = true },
                        modifier = Modifier.size(32.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.MoreHoriz,
                            contentDescription = "模板操作",
                            tint = colors.textTertiary,
                            modifier = Modifier.size(18.dp),
                        )
                    }
                    DropdownMenu(
                        expanded = menuExpanded,
                        onDismissRequest = { menuExpanded = false },
                        containerColor = colors.elevatedSurface,
                    ) {
                        if (isRunning) {
                            DropdownMenuItem(
                                text = { Text("再开一个", color = colors.accent) },
                                onClick = {
                                    menuExpanded = false
                                    onStartDuplicate()
                                },
                            )
                        }
                        DropdownMenuItem(
                            text = { Text("编辑模板", color = colors.textPrimary) },
                            onClick = {
                                menuExpanded = false
                                onEdit()
                            },
                        )
                        DropdownMenuItem(
                            text = { Text("复制模板", color = colors.textPrimary) },
                            onClick = {
                                menuExpanded = false
                                onDuplicate()
                            },
                        )
                        DropdownMenuItem(
                            text = { Text(if (isTileDefault) "✓ 磁贴默认模板" else "设为磁贴默认", color = colors.textPrimary) },
                            onClick = {
                                menuExpanded = false
                                onSetTileDefault()
                            },
                        )
                        if (canMoveLeft) {
                            DropdownMenuItem(
                                text = { Text("往前移", color = colors.textPrimary) },
                                onClick = {
                                    menuExpanded = false
                                    onMovePrev()
                                },
                            )
                        }
                        if (canMoveRight) {
                            DropdownMenuItem(
                                text = { Text("往后移", color = colors.textPrimary) },
                                onClick = {
                                    menuExpanded = false
                                    onMoveNext()
                                },
                            )
                        }
                        DropdownMenuItem(
                            text = { Text("删除模板", color = colors.danger) },
                            onClick = {
                                menuExpanded = false
                                onDelete()
                            },
                        )
                    }
                }
            }

            Text(
                text = task.title,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                color = colors.textPrimary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )

            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
                itemVerticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = task.timerMinutes?.takeIf { it > 0 }?.let { "$it 分钟" } ?: "未设置",
                    style = MaterialTheme.typography.titleSmall.tnumTextStyle(),
                    color = if (isRunning) colors.onWarningContainer else colors.accent,
                    maxLines = 1,
                )
                if (isRunning) {
                    IosBadgePill(
                        text = "计时中",
                        dotColor = colors.warning,
                        containerColor = colors.warningContainer,
                        contentColor = colors.onWarningContainer,
                    )
                } else {
                    AckModeBadge(task.ackMode)
                }
            }
        }
    }
}

@Composable
private fun CustomAdhocTimerDialog(
    onConfirm: (title: String?, minutes: Int) -> Unit,
    onDismiss: () -> Unit,
) {
    val colors = TodoTheme.colors
    var label by remember { mutableStateOf("") }
    var minutes by remember { mutableIntStateOf(20) }
    var minutesText by remember { mutableStateOf("20") }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = colors.elevatedSurface,
        title = {
            Text(
                text = "临时倒计时",
                style = MaterialTheme.typography.titleLarge,
                color = colors.textPrimary,
            )
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(
                    text = "临时倒计时不会保存到模板列表，结束后自动清理。",
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.textSecondary,
                )
                OutlinedTextField(
                    value = label,
                    onValueChange = { label = it },
                    label = { Text("名称（可选）") },
                    placeholder = { Text("例如：敷面膜 / 煮鸡蛋") },
                    singleLine = true,
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("时长", style = MaterialTheme.typography.labelLarge, color = colors.textSecondary)
                    IosNumericStepper(
                        textValue = minutesText,
                        onTextChange = { raw ->
                            minutesText = raw
                            raw.toIntOrNull()?.let { if (it in 1..1440) minutes = it }
                        },
                        onDecrement = {
                            minutes = (minutes - 1).coerceAtLeast(1)
                            minutesText = minutes.toString()
                        },
                        onIncrement = {
                            minutes = (minutes + 1).coerceAtMost(1440)
                            minutesText = minutes.toString()
                        },
                        unitLabel = "分钟",
                    )
                }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    val safeMins = (minutesText.toIntOrNull() ?: minutes).coerceIn(1, 1440)
                    onConfirm(label.trim().ifBlank { null }, safeMins)
                },
                shape = RoundedCornerShape(10.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = colors.accent,
                    contentColor = colors.onAccent,
                ),
            ) {
                Text("开始")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("取消", color = colors.textSecondary)
            }
        },
    )
}
