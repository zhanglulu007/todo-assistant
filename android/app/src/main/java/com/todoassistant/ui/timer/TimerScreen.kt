package com.todoassistant.ui.timer

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Bolt
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.MoreHoriz
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Timer
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.FloatingActionButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.todoassistant.domain.Task
import com.todoassistant.ui.components.AckModeBadge
import com.todoassistant.ui.components.ActiveTimerCard
import com.todoassistant.ui.components.IosBadgePill
import com.todoassistant.ui.components.IosEmptyState
import com.todoassistant.ui.components.IosPageHeader
import com.todoassistant.ui.components.IosSectionHeader
import com.todoassistant.ui.components.pressScale
import com.todoassistant.ui.theme.TodoTheme
import com.todoassistant.ui.theme.tnumTextStyle
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

@Composable
fun TimerScreen(
    onCreateTimerTemplate: () -> Unit,
    onEditTemplate: (String) -> Unit,
    scrollToTopTrigger: Int = 0,
    viewModel: TimerViewModel = hiltViewModel(),
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val colors = TodoTheme.colors
    val listState = rememberLazyListState()
    val snackbarHostState = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()

    var nowMs by remember { mutableLongStateOf(System.currentTimeMillis()) }
    var templatePendingDelete by remember { mutableStateOf<Task?>(null) }

    val isScrolled by remember {
        derivedStateOf { listState.firstVisibleItemIndex > 0 || listState.firstVisibleItemScrollOffset > 8 }
    }

    LaunchedEffect(scrollToTopTrigger) {
        if (scrollToTopTrigger > 0) {
            listState.animateScrollToItem(0)
        }
    }

    LaunchedEffect(uiState.activeTimers.isNotEmpty()) {
        if (uiState.activeTimers.isNotEmpty()) {
            while (true) {
                nowMs = System.currentTimeMillis()
                delay(1_000L)
            }
        }
    }

    val activeTaskIds = remember(uiState.activeTimers) {
        uiState.activeTimers.map { it.task.id }.toSet()
    }
    val remainingStarters = remember(uiState.templates) {
        val existingTitles = uiState.templates.map { it.title }.toSet()
        TimerViewModel.STARTER_TEMPLATES.filter { it.title !in existingTitles }
    }
    val templateRows = remember(uiState.templates) {
        uiState.templates.chunked(2)
    }

    fun showUndoSnackbar(message: String, occurrenceId: String) {
        scope.launch {
            snackbarHostState.currentSnackbarData?.dismiss()
            val res = snackbarHostState.showSnackbar(
                message = message,
                actionLabel = "撤销",
                withDismissAction = true,
                duration = SnackbarDuration.Short,
            )
            if (res == SnackbarResult.ActionPerformed) {
                viewModel.reopen(occurrenceId)
            }
        }
    }

    fun startAndScrollTop(label: String, action: () -> Unit) {
        action()
        scope.launch {
            listState.animateScrollToItem(0)
            snackbarHostState.currentSnackbarData?.dismiss()
            snackbarHostState.showSnackbar("已开始「$label」倒计时", duration = SnackbarDuration.Short)
        }
    }

    Scaffold(
        containerColor = colors.canvas,
        snackbarHost = { SnackbarHost(snackbarHostState) },
        topBar = {
            IosPageHeader(
                title = "计时",
                showBottomDivider = isScrolled,
                subtitle = {
                    Text(
                        text = if (uiState.activeTimers.isNotEmpty()) {
                            "${uiState.activeTimers.size} 个倒计时进行中 · ${uiState.templates.size} 个模板"
                        } else {
                            "一键倒计时，到点按确认策略提醒"
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.textSecondary,
                    )
                },
            )
        },
        floatingActionButton = {
            FloatingActionButton(
                onClick = onCreateTimerTemplate,
                shape = RoundedCornerShape(16.dp),
                containerColor = colors.accent,
                contentColor = Color.White,
                elevation = FloatingActionButtonDefaults.elevation(
                    defaultElevation = 3.dp,
                    pressedElevation = 6.dp,
                ),
            ) {
                Icon(Icons.Rounded.Add, contentDescription = "新建计时模板")
            }
        },
    ) { innerPadding ->
        LazyColumn(
            state = listState,
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 96.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            // 1. Active Running Timers
            if (uiState.activeTimers.isNotEmpty()) {
                item(key = "active_header") {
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
                items(uiState.activeTimers, key = { "active_${it.occurrence.id}" }) { item ->
                    Box(modifier = Modifier.animateItem()) {
                        ActiveTimerCard(
                            item = item,
                            nowMs = nowMs,
                            onDone = {
                                viewModel.markDone(item.occurrence.id)
                                showUndoSnackbar("已完成「${item.task.title}」", item.occurrence.id)
                            },
                            onSnooze10m = {
                                viewModel.snooze10m(item.occurrence.id)
                                scope.launch {
                                    snackbarHostState.currentSnackbarData?.dismiss()
                                    snackbarHostState.showSnackbar("已为「${item.task.title}」延长 10 分钟")
                                }
                            },
                            onCancel = {
                                viewModel.cancelActiveTimer(item.occurrence.id)
                                showUndoSnackbar("已取消「${item.task.title}」", item.occurrence.id)
                            },
                        )
                    }
                }
            }

            // 2. Always-accessible Compact Quick Countdown Row
            item(key = "quick_countdowns") {
                Column(
                    modifier = Modifier.animateItem(),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    IosSectionHeader(
                        title = "快捷倒计时",
                        leadingIcon = Icons.Rounded.Bolt,
                        accentColor = colors.textSecondary,
                    )
                    LazyRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        items(TimerViewModel.QUICK_COUNTDOWN_MINUTES, key = { "quick_$it" }) { mins ->
                            Surface(
                                onClick = {
                                    startAndScrollTop("${mins} 分钟倒计时") {
                                        viewModel.startQuickCountdown(mins)
                                    }
                                },
                                shape = RoundedCornerShape(12.dp),
                                color = colors.groupedSurface,
                                border = BorderStroke(0.5.dp, colors.hairline),
                                modifier = Modifier.pressScale(),
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.PlayArrow,
                                        contentDescription = null,
                                        tint = colors.accent,
                                        modifier = Modifier.size(16.dp),
                                    )
                                    Text(
                                        text = "${mins} 分钟",
                                        style = MaterialTheme.typography.labelLarge.tnumTextStyle(),
                                        color = colors.textPrimary,
                                    )
                                }
                            }
                        }
                    }
                }
            }

            // 3. Remaining Starter Templates (stays accessible until all added)
            if (remainingStarters.isNotEmpty()) {
                item(key = "starter_suggestions") {
                    Column(
                        modifier = Modifier.animateItem(),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        IosSectionHeader(
                            title = "常用推荐模板",
                            accentColor = colors.textSecondary,
                            trailing = {
                                if (remainingStarters.size > 1) {
                                    TextButton(
                                        onClick = {
                                            viewModel.addAllStarterTemplates()
                                            scope.launch {
                                                snackbarHostState.showSnackbar("已添加常用计时模板")
                                            }
                                        },
                                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                                    ) {
                                        Text("全部添加", style = MaterialTheme.typography.labelMedium)
                                    }
                                }
                            },
                        )
                        LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            items(remainingStarters, key = { "starter_${it.title}" }) { tpl ->
                                Surface(
                                    onClick = {
                                        viewModel.addStarterTemplate(tpl)
                                        scope.launch {
                                            snackbarHostState.currentSnackbarData?.dismiss()
                                            snackbarHostState.showSnackbar("已添加模板「${tpl.title}」")
                                        }
                                    },
                                    shape = RoundedCornerShape(12.dp),
                                    color = colors.accentContainer.copy(alpha = 0.65f),
                                    contentColor = colors.onAccentContainer,
                                ) {
                                    Row(
                                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                                    ) {
                                        Icon(Icons.Rounded.Add, contentDescription = null, modifier = Modifier.size(15.dp))
                                        Text(
                                            text = "${tpl.title} · ${tpl.minutes}分",
                                            style = MaterialTheme.typography.labelMedium.tnumTextStyle(),
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // 4. Timer Templates 2-Column Grid
            item(key = "templates_header") {
                IosSectionHeader(
                    title = "我的计时模板",
                    count = uiState.templates.size,
                    accentColor = colors.textSecondary,
                    modifier = Modifier.animateItem(),
                )
            }

            if (uiState.templates.isEmpty()) {
                item(key = "templates_empty") {
                    IosEmptyState(
                        icon = Icons.Rounded.Timer,
                        title = "还没有计时模板",
                        subtitle = "轻点上方推荐模板快速添加，或点击右下角「+」创建专属倒计时。",
                        actionLabel = "新建计时模板",
                        onAction = onCreateTimerTemplate,
                        modifier = Modifier.animateItem(),
                    )
                }
            } else {
                items(
                    items = templateRows,
                    key = { row -> row.joinToString("_") { it.id } },
                ) { rowTemplates ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .animateItem(),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        rowTemplates.forEach { template ->
                            TimerTemplateTile(
                                template = template,
                                isRunning = template.id in activeTaskIds,
                                onStart = {
                                    startAndScrollTop(template.title) {
                                        viewModel.startTimer(template.id)
                                    }
                                },
                                onEdit = { onEditTemplate(template.id) },
                                onRequestDelete = { templatePendingDelete = template },
                                modifier = Modifier.weight(1f),
                            )
                        }
                        if (rowTemplates.size == 1) {
                            Spacer(modifier = Modifier.weight(1f))
                        }
                    }
                }
            }
        }
    }

    templatePendingDelete?.let { target ->
        AlertDialog(
            onDismissRequest = { templatePendingDelete = null },
            containerColor = colors.elevatedSurface,
            title = { Text("删除计时模板？") },
            text = {
                Text(
                    text = "确定要删除「${target.title}」吗？若该模板有进行中的倒计时，也将一并取消。",
                    color = colors.textSecondary,
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        viewModel.deleteTemplate(target.id)
                        templatePendingDelete = null
                        scope.launch {
                            snackbarHostState.showSnackbar("已删除模板「${target.title}」")
                        }
                    },
                    shape = RoundedCornerShape(10.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = colors.danger,
                        contentColor = Color.White,
                    ),
                ) {
                    Text("确认删除")
                }
            },
            dismissButton = {
                TextButton(onClick = { templatePendingDelete = null }) {
                    Text("取消")
                }
            },
        )
    }
}

@Composable
private fun TimerTemplateTile(
    template: Task,
    isRunning: Boolean,
    onStart: () -> Unit,
    onEdit: () -> Unit,
    onRequestDelete: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = TodoTheme.colors
    var menuExpanded by remember { mutableStateOf(false) }

    Surface(
        modifier = modifier
            .pressScale()
            .clickable(onClick = onEdit),
        shape = RoundedCornerShape(16.dp),
        color = colors.groupedSurface,
        border = BorderStroke(
            width = if (isRunning) 1.dp else 0.5.dp,
            color = if (isRunning) colors.warning.copy(alpha = 0.55f) else colors.hairline,
        ),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                if (isRunning) {
                    IosBadgePill(
                        text = "计时中",
                        dotColor = colors.warning,
                        containerColor = colors.warningContainer,
                        contentColor = colors.onWarningContainer,
                    )
                } else {
                    AckModeBadge(template.ackMode)
                    if (template.ackMode == com.todoassistant.domain.AckMode.NOTIFY) {
                        Spacer(modifier = Modifier.size(1.dp))
                    }
                }

                Box {
                    IconButton(
                        onClick = { menuExpanded = true },
                        modifier = Modifier.size(28.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.MoreHoriz,
                            contentDescription = "更多操作",
                            tint = colors.textTertiary,
                            modifier = Modifier.size(18.dp),
                        )
                    }
                    DropdownMenu(
                        expanded = menuExpanded,
                        onDismissRequest = { menuExpanded = false },
                    ) {
                        DropdownMenuItem(
                            text = { Text("编辑模板") },
                            leadingIcon = { Icon(Icons.Rounded.Edit, contentDescription = null) },
                            onClick = {
                                menuExpanded = false
                                onEdit()
                            },
                        )
                        DropdownMenuItem(
                            text = { Text("删除模板", color = colors.danger) },
                            leadingIcon = {
                                Icon(
                                    Icons.Rounded.DeleteOutline,
                                    contentDescription = null,
                                    tint = colors.danger,
                                )
                            },
                            onClick = {
                                menuExpanded = false
                                onRequestDelete()
                            },
                        )
                    }
                }
            }

            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = template.title,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = colors.textPrimary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (template.notes.isNotBlank()) {
                    Text(
                        text = template.notes,
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.textTertiary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = "${template.timerMinutes ?: 1} 分钟",
                    style = MaterialTheme.typography.titleLarge.tnumTextStyle(),
                    fontWeight = FontWeight.Bold,
                    color = colors.textPrimary,
                )

                Surface(
                    onClick = onStart,
                    shape = CircleShape,
                    color = colors.accent,
                    contentColor = Color.White,
                    modifier = Modifier.size(40.dp),
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            imageVector = Icons.Rounded.PlayArrow,
                            contentDescription = "开始 ${template.title} 倒计时",
                            modifier = Modifier.size(22.dp),
                        )
                    }
                }
            }
        }
    }
}
