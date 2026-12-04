package com.todoassistant.ui.plan

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.BorderStroke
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
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Label
import androidx.compose.material.icons.automirrored.rounded.Sort
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Archive
import androidx.compose.material.icons.rounded.CalendarMonth
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.NotificationsNone
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Inbox
import androidx.compose.material.icons.rounded.Replay
import androidx.compose.material.icons.rounded.Schedule
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.SkipNext
import androidx.compose.material.icons.rounded.TaskAlt
import androidx.compose.material.icons.rounded.Unarchive
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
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
import androidx.compose.material3.rememberSwipeToDismissBoxState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.todoassistant.domain.AckMode
import com.todoassistant.domain.OccurrenceState
import com.todoassistant.domain.OccurrenceWithTask
import com.todoassistant.domain.Tag
import com.todoassistant.domain.TaskWithDetails
import com.todoassistant.domain.TriggerType
import com.todoassistant.domain.presentation.PresentationAccent
import com.todoassistant.ui.common.rememberTodoHaptics
import com.todoassistant.ui.components.CreateTagDialog
import com.todoassistant.ui.components.GroupedPosition
import com.todoassistant.ui.components.IosBadgePill
import com.todoassistant.ui.components.IosCircularCheckbox
import com.todoassistant.ui.components.IosEmptyState
import com.todoassistant.ui.components.IosPageHeader
import com.todoassistant.ui.components.IosSectionHeader
import com.todoassistant.ui.components.IosSegmentedControl
import com.todoassistant.ui.components.IosSkeletonRow
import com.todoassistant.ui.components.RescheduleDateSheet
import com.todoassistant.ui.components.TagPill
import com.todoassistant.ui.components.TaskRowModel
import com.todoassistant.ui.components.TodoFormatting
import com.todoassistant.ui.components.groupedItemShape
import com.todoassistant.ui.components.groupedPositionOf
import com.todoassistant.ui.theme.TodoTheme
import com.todoassistant.ui.theme.tnumTextStyle
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import java.time.LocalDate
import java.time.ZoneId

/**
 * T-D4 / `02-交互与易用性改造.md` §8:
 * Redesigned Plan screen (replacing "全部") with 4 segments:
 * `即将到来` | `收件箱` | `全部任务` | `已完成`.
 * - UI-layer local search state with 150ms debounce fixes CJK IME drops (P-02), searches subtasks & highlights matches.
 * - Virtualized per-row LazyColumn items (P-06).
 * - Multi-select batch actions (complete, archive, tag, delete) + Undo-backed archive/delete (U-18).
 * - Future-only next occurrence + red overdue count chip (U-11).
 */
@OptIn(FlowPreview::class, ExperimentalFoundationApi::class)
@Composable
fun PlanScreen(
    onCreateTask: (TriggerType?) -> Unit,
    onEditTask: (String) -> Unit,
    initialSegment: String? = null,
    onConsumeInitialSegment: () -> Unit = {},
    onSelectionModeChange: (Boolean) -> Unit = {},
    scrollToTopTrigger: Int = 0,
    viewModel: PlanViewModel = hiltViewModel(),
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val colors = TodoTheme.colors
    val haptics = rememberTodoHaptics()
    val listState = rememberLazyListState()
    val tagRowState = rememberLazyListState()
    val keyboardController = LocalSoftwareKeyboardController.current
    val focusManager = LocalFocusManager.current
    val zone = remember { ZoneId.systemDefault() }
    val today = uiState.todayDate

    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        viewModel.refreshTodayDate()
    }

    // P-02: Keep search text in UI layer to avoid ViewModel round-trip dropping CJK IME composition
    var localSearchText by rememberSaveable { mutableStateOf("") }
    LaunchedEffect(Unit) {
        snapshotFlow { localSearchText }
            .debounce(150L)
            .distinctUntilChanged()
            .collect { q -> viewModel.setSearchQuery(q) }
    }

    // U2-10: Consume initialSegment after applying so returning to Plan doesn't hijack segment choice.
    LaunchedEffect(initialSegment) {
        if (!initialSegment.isNullOrBlank()) {
            viewModel.selectSegment(PlanSegment.fromWire(initialSegment))
            onConsumeInitialSegment()
        }
    }

    LaunchedEffect(scrollToTopTrigger) {
        if (scrollToTopTrigger > 0) {
            listState.animateScrollToItem(0)
        }
    }

    LaunchedEffect(listState.isScrollInProgress) {
        if (listState.isScrollInProgress) {
            keyboardController?.hide()
            focusManager.clearFocus()
        }
    }

    var sortMenuExpanded by remember { mutableStateOf(false) }
    var showCreateTagDialog by remember { mutableStateOf(false) }
    var tagPendingDelete by remember { mutableStateOf<Tag?>(null) }
    var itemForReschedule by remember { mutableStateOf<OccurrenceWithTask?>(null) }

    // U2-04: Persist multi-select IDs across configuration changes & intercept Back button.
    var selectedTaskIdList by rememberSaveable { mutableStateOf<List<String>>(emptyList()) }
    val selectedTaskIds = remember(selectedTaskIdList) { selectedTaskIdList.toSet() }
    val inSelectionMode = selectedTaskIds.isNotEmpty() && uiState.segment == PlanSegment.ALL
    var showBatchTagDialog by remember { mutableStateOf(false) }
    var showBatchDeleteConfirm by remember { mutableStateOf(false) }

    BackHandler(enabled = inSelectionMode) {
        selectedTaskIdList = emptyList()
    }

    LaunchedEffect(inSelectionMode) {
        onSelectionModeChange(inSelectionMode)
    }

    // U2-01: Reset tag filter horizontal scroll on segment switch & clear selection outside ALL
    LaunchedEffect(uiState.segment) {
        runCatching { tagRowState.scrollToItem(0) }
        if (uiState.segment != PlanSegment.ALL && selectedTaskIdList.isNotEmpty()) {
            selectedTaskIdList = emptyList()
        }
    }

    // U2-04: Auto-collapse FAB while scrolling down & hide in Completed / Multiselect modes.
    // Uses snapshotFlow (never mutating Compose state inside derivedStateOf).
    var fabVisible by remember { mutableStateOf(true) }
    LaunchedEffect(listState, inSelectionMode, uiState.segment) {
        if (inSelectionMode || uiState.segment == PlanSegment.DONE) {
            fabVisible = false
            return@LaunchedEffect
        }
        fabVisible = true
        var prevIndex = listState.firstVisibleItemIndex
        var prevOffset = listState.firstVisibleItemScrollOffset
        kotlinx.coroutines.flow.flow {
            androidx.compose.runtime.snapshotFlow {
                listState.firstVisibleItemIndex to listState.firstVisibleItemScrollOffset
            }.collect { emit(it) }
        }.collect { (curIndex, curOffset) ->
            val scrollingDown = curIndex > prevIndex || (curIndex == prevIndex && curOffset > prevOffset + 24)
            val scrollingUp = curIndex < prevIndex || (curIndex == prevIndex && curOffset < prevOffset - 24)
            when {
                curIndex == 0 && curOffset <= 12 -> {
                    fabVisible = true
                    prevIndex = curIndex
                    prevOffset = curOffset
                }
                scrollingDown -> {
                    fabVisible = false
                    prevIndex = curIndex
                    prevOffset = curOffset
                }
                scrollingUp -> {
                    fabVisible = true
                    prevIndex = curIndex
                    prevOffset = curOffset
                }
            }
        }
    }

    val isScrolled by remember {
        derivedStateOf { listState.firstVisibleItemIndex > 0 || listState.firstVisibleItemScrollOffset > 8 }
    }

    Scaffold(
        containerColor = colors.canvas,
        topBar = {
            IosPageHeader(
                title = if (inSelectionMode) "已选 ${selectedTaskIds.size} 项" else "计划",
                showBottomDivider = isScrolled,
                actions = {
                    if (inSelectionMode) {
                        TextButton(onClick = { selectedTaskIdList = emptyList() }) {
                            Text("取消", color = colors.accent, fontWeight = FontWeight.SemiBold)
                        }
                    } else if (uiState.segment == PlanSegment.ALL) {
                        Box {
                            Surface(
                                onClick = { sortMenuExpanded = true },
                                shape = RoundedCornerShape(999.dp),
                                color = colors.groupedSurface,
                                border = BorderStroke(0.5.dp, colors.hairline),
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                                ) {
                                    Icon(
                                        imageVector = Icons.AutoMirrored.Rounded.Sort,
                                        contentDescription = "排序",
                                        tint = colors.accent,
                                        modifier = Modifier.size(16.dp),
                                    )
                                    Text(
                                        text = uiState.sortOrder.labelZh,
                                        style = MaterialTheme.typography.labelMedium,
                                        color = colors.textPrimary,
                                    )
                                }
                            }
                            DropdownMenu(
                                expanded = sortMenuExpanded,
                                onDismissRequest = { sortMenuExpanded = false },
                                containerColor = colors.elevatedSurface,
                            ) {
                                PlanSortOrder.entries.forEach { order ->
                                    val selected = uiState.sortOrder == order
                                    DropdownMenuItem(
                                        text = {
                                            Text(
                                                text = order.labelZh,
                                                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                                                color = if (selected) colors.accent else colors.textPrimary,
                                            )
                                        },
                                        onClick = {
                                            sortMenuExpanded = false
                                            haptics.segmentTick()
                                            viewModel.setSortOrder(order)
                                        },
                                    )
                                }
                            }
                        }
                    }
                },
            )
        },
        floatingActionButton = {
            AnimatedVisibility(
                visible = fabVisible,
                enter = fadeIn() + scaleIn(),
                exit = fadeOut() + scaleOut(),
            ) {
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
                                viewModel.openQuickAdd()
                            },
                            onLongClick = {
                                haptics.longPress()
                                onCreateTask(if (uiState.segment == PlanSegment.INBOX) TriggerType.INBOX else null)
                            },
                        ),
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(Icons.Rounded.Add, contentDescription = "添加待办")
                    }
                }
            }
        },
        bottomBar = {
            AnimatedVisibility(visible = inSelectionMode) {
                Surface(
                    color = colors.elevatedSurface,
                    border = BorderStroke(0.5.dp, colors.hairline),
                    shadowElevation = 6.dp,
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                        horizontalArrangement = Arrangement.SpaceEvenly,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        BatchActionItem(Icons.Rounded.Check, "完成", colors.success) {
                            haptics.confirm()
                            viewModel.batchCompleteTasks(selectedTaskIds)
                            selectedTaskIdList = emptyList()
                        }
                        BatchActionItem(
                            icon = if (uiState.showArchivedInAll) Icons.Rounded.Unarchive else Icons.Rounded.Archive,
                            label = if (uiState.showArchivedInAll) "恢复" else "归档",
                            tint = colors.textPrimary,
                        ) {
                            haptics.contextClick()
                            viewModel.batchArchiveTasks(selectedTaskIds, archived = !uiState.showArchivedInAll)
                            selectedTaskIdList = emptyList()
                        }
                        BatchActionItem(Icons.AutoMirrored.Rounded.Label, "打标签", colors.accent) {
                            showBatchTagDialog = true
                        }
                        BatchActionItem(Icons.Rounded.DeleteOutline, "删除", colors.danger) {
                            haptics.reject()
                            // U2-13: Require confirm dialog when deleting >= 2 tasks
                            if (selectedTaskIds.size >= 2) {
                                showBatchDeleteConfirm = true
                            } else {
                                viewModel.batchDeleteTasks(selectedTaskIds)
                                selectedTaskIdList = emptyList()
                            }
                        }
                    }
                }
            }
        },
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .imePadding(),
        ) {
            // 1. 4-way Segment Switcher
            IosSegmentedControl(
                options = PlanSegment.entries,
                selectedOption = uiState.segment,
                onSelect = { viewModel.selectSegment(it) },
                labelProvider = { it.labelZh },
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
            )

            // 2. Search bar (UI-layer state -> debounced to ViewModel)
            PlanSearchBar(
                query = localSearchText,
                onQueryChange = { localSearchText = it },
                onSubmit = {
                    keyboardController?.hide()
                    focusManager.clearFocus()
                },
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
            )

            // U2-01: Dedicated non-scrolling "进行中 / 已归档" row inside ALL segment
            if (uiState.segment == PlanSegment.ALL) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 2.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    FilterChipPill(
                        label = "进行中",
                        selected = !uiState.showArchivedInAll,
                        onClick = {
                            haptics.segmentTick()
                            viewModel.setShowArchivedInAll(false)
                        },
                    )
                    FilterChipPill(
                        label = "已归档",
                        selected = uiState.showArchivedInAll,
                        onClick = {
                            haptics.segmentTick()
                            viewModel.setShowArchivedInAll(true)
                        },
                    )
                }
            }

            // 3. Tag filter strip with pinned "全部" chip & scroll-reset state (U2-01)
            LazyRow(
                state = tagRowState,
                contentPadding = PaddingValues(horizontal = 16.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.padding(top = 4.dp, bottom = 8.dp),
            ) {
                item(key = "tag_all_pinned") {
                    FilterChipPill(
                        label = "全部",
                        selected = uiState.selectedTagId == null,
                        onClick = {
                            haptics.segmentTick()
                            if (uiState.selectedTagId != null) {
                                viewModel.selectTag(null)
                            }
                        },
                    )
                }

                items(uiState.tags, key = { "tag_${it.id}" }) { tag ->
                    val rawColor = TodoFormatting.parseColorHex(tag.colorHex, colors.accent)
                    val adapted = TodoFormatting.adaptTagColorForTheme(rawColor, colors.isDark)
                    val selected = uiState.selectedTagId == tag.id
                    Surface(
                        shape = RoundedCornerShape(999.dp),
                        color = if (selected) adapted.copy(alpha = if (colors.isDark) 0.30f else 0.18f) else colors.groupedSurface,
                        border = BorderStroke(if (selected) 1.dp else 0.5.dp, if (selected) adapted else colors.hairline),
                        modifier = Modifier
                            .clip(RoundedCornerShape(999.dp))
                            .combinedClickable(
                                onClick = {
                                    haptics.segmentTick()
                                    viewModel.selectTag(tag.id)
                                },
                                onLongClick = {
                                    haptics.longPress()
                                    tagPendingDelete = tag
                                },
                            ),
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 11.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(5.dp),
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(7.dp)
                                    .clip(CircleShape)
                                    .background(adapted),
                            )
                            Text(
                                text = tag.name,
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                                color = if (selected && !colors.isDark) adapted else colors.textPrimary,
                            )
                        }
                    }
                }

                item(key = "add_tag") {
                    Surface(
                        onClick = { showCreateTagDialog = true },
                        shape = RoundedCornerShape(999.dp),
                        color = colors.inputFill,
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(3.dp),
                        ) {
                            Icon(Icons.Rounded.Add, contentDescription = null, tint = colors.textSecondary, modifier = Modifier.size(14.dp))
                            Text("标签", style = MaterialTheme.typography.labelMedium, color = colors.textSecondary)
                        }
                    }
                }
            }

            // 4. Virtualized Segment Content
            LazyColumn(
                state = listState,
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
                contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 108.dp),
            ) {
                if (!uiState.isLoaded) {
                    items(4, key = { "plan_skel_$it" }) { idx ->
                        IosSkeletonRow(position = groupedPositionOf(idx, 4))
                    }
                    return@LazyColumn
                }

                when (uiState.segment) {
                    PlanSegment.UPCOMING -> {
                        if (uiState.upcomingGroups.isEmpty()) {
                            item(key = "empty_upcoming") {
                                IosEmptyState(
                                    icon = Icons.Rounded.CalendarMonth,
                                    title = "未来 14 天暂无安排",
                                    subtitle = "安排了明天及之后提醒的待办会按日期汇聚在这里",
                                    actionLabel = "新建待办",
                                    onAction = { viewModel.openQuickAdd() },
                                )
                            }
                        } else {
                            uiState.upcomingGroups.forEach { group ->
                                val dayTitle = formatUpcomingDayHeader(group.date, today)
                                item(key = "up_hdr_${group.date}") {
                                    IosSectionHeader(
                                        title = dayTitle,
                                        count = group.items.size,
                                        modifier = Modifier.padding(top = 8.dp, bottom = 6.dp),
                                    )
                                }
                                itemsIndexed(
                                    items = group.items,
                                    key = { _, it -> "up_${it.occurrence.id}" },
                                ) { idx, item ->
                                    PlanOccurrenceSwipeRow(
                                        item = item,
                                        tags = uiState.tagsByTaskId[item.task.id].orEmpty(),
                                        highlightQuery = uiState.searchQuery,
                                        zone = zone,
                                        position = groupedPositionOf(idx, group.items.size),
                                        showBottomDivider = idx < group.items.lastIndex,
                                        leftSwipeLabel = "改时间…",
                                        onComplete = { viewModel.markDone(item) },
                                        onSwipeLeft = { itemForReschedule = item },
                                        onClick = { viewModel.openDetail(item.occurrence.id) },
                                        modifier = Modifier.animateItem(),
                                    )
                                }
                                item(key = "up_sp_${group.date}") { Spacer(modifier = Modifier.height(8.dp)) }
                            }
                        }
                    }

                    PlanSegment.INBOX -> {
                        if (uiState.inboxItems.isEmpty()) {
                            item(key = "empty_inbox") {
                                IosEmptyState(
                                    icon = Icons.Rounded.Inbox,
                                    title = "收件箱为空",
                                    subtitle = "随时记录灵感或从其他应用分享文字到这里，之后再安排提醒时间",
                                    actionLabel = "记录到收件箱",
                                    onAction = { onCreateTask(TriggerType.INBOX) },
                                )
                            }
                        } else {
                            itemsIndexed(
                                items = uiState.inboxItems,
                                key = { _, it -> "inb_${it.occurrence.id}" },
                            ) { idx, item ->
                                PlanOccurrenceSwipeRow(
                                    item = item,
                                    tags = uiState.tagsByTaskId[item.task.id].orEmpty(),
                                    highlightQuery = uiState.searchQuery,
                                    zone = zone,
                                    position = groupedPositionOf(idx, uiState.inboxItems.size),
                                    showBottomDivider = idx < uiState.inboxItems.lastIndex,
                                    leftSwipeLabel = "安排…",
                                    onComplete = { viewModel.markDone(item) },
                                    onSwipeLeft = { itemForReschedule = item },
                                    onClick = { viewModel.openDetail(item.occurrence.id) },
                                    modifier = Modifier.animateItem(),
                                )
                            }
                        }
                    }

                    PlanSegment.ALL -> {
                        if (uiState.allTasks.isEmpty()) {
                            item(key = "empty_all") {
                                IosEmptyState(
                                    icon = Icons.Rounded.TaskAlt,
                                    title = if (uiState.showArchivedInAll) "暂无已归档任务" else "暂无匹配的待办",
                                    subtitle = "长按任务卡片可进入多选批量操作，计时模板请在「计时」页管理",
                                )
                            }
                        } else {
                            itemsIndexed(
                                items = uiState.allTasks,
                                key = { _, detail -> "task_${detail.task.id}" },
                            ) { idx, detail ->
                                val isSelected = detail.task.id in selectedTaskIds
                                PlanAllTaskRow(
                                    detail = detail,
                                    highlightQuery = uiState.searchQuery,
                                    zone = zone,
                                    position = groupedPositionOf(idx, uiState.allTasks.size),
                                    showBottomDivider = idx < uiState.allTasks.lastIndex,
                                    selectionMode = inSelectionMode,
                                    selected = isSelected,
                                    onClick = {
                                        if (inSelectionMode) {
                                            haptics.segmentTick()
                                            selectedTaskIdList = if (isSelected) {
                                                selectedTaskIdList - detail.task.id
                                            } else {
                                                selectedTaskIdList + detail.task.id
                                            }
                                        } else {
                                            val nextOcc = detail.nextOccurrence
                                            if (nextOcc != null) {
                                                viewModel.openDetail(nextOcc.id)
                                            } else {
                                                onEditTask(detail.task.id)
                                            }
                                        }
                                    },
                                    onLongClick = {
                                        haptics.longPress()
                                        if (detail.task.id !in selectedTaskIds) {
                                            selectedTaskIdList = selectedTaskIdList + detail.task.id
                                        }
                                    },
                                    modifier = Modifier.animateItem(),
                                )
                            }
                        }
                    }

                    PlanSegment.DONE -> {
                        if (uiState.completedGroups.isEmpty()) {
                            item(key = "empty_done") {
                                IosEmptyState(
                                    icon = Icons.Rounded.CheckCircle,
                                    title = "最近 30 天暂无已完成记录",
                                    subtitle = "完成或跳过的待办会保留在这里，可随时点击查看详情或重新打开",
                                    iconTint = colors.success,
                                    iconContainerColor = colors.successContainer,
                                )
                            }
                        } else {
                            uiState.completedGroups.forEach { group ->
                                val label = when (group.date) {
                                    today -> "今天"
                                    today.minusDays(1) -> "昨天"
                                    else -> TodoFormatting.formatSolarHeader(group.date)
                                }
                                item(key = "dn_hdr_${group.date}") {
                                    IosSectionHeader(
                                        title = label,
                                        count = group.items.size,
                                        modifier = Modifier.padding(top = 8.dp, bottom = 6.dp),
                                    )
                                }
                                itemsIndexed(
                                    items = group.items,
                                    key = { _, it -> "dn_${it.occurrence.id}" },
                                ) { idx, item ->
                                    PlanCompletedRow(
                                        item = item,
                                        highlightQuery = uiState.searchQuery,
                                        zone = zone,
                                        position = groupedPositionOf(idx, group.items.size),
                                        showBottomDivider = idx < group.items.lastIndex,
                                        onClick = { viewModel.openDetail(item.occurrence.id) },
                                        onReopen = {
                                            haptics.contextClick()
                                            viewModel.reopen(item)
                                        },
                                        modifier = Modifier.animateItem(),
                                    )
                                }
                                item(key = "dn_sp_${group.date}") { Spacer(modifier = Modifier.height(8.dp)) }
                            }
                        }
                    }
                }
            }
        }
    }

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

    if (showCreateTagDialog) {
        CreateTagDialog(
            onDismiss = { showCreateTagDialog = false },
            onConfirm = { name, colorHex ->
                showCreateTagDialog = false
                viewModel.createTag(name, colorHex)
            },
        )
    }

    val delTag = tagPendingDelete
    if (delTag != null) {
        AlertDialog(
            onDismissRequest = { tagPendingDelete = null },
            containerColor = colors.elevatedSurface,
            title = { Text("删除标签「${delTag.name}」？", color = colors.textPrimary) },
            text = { Text("删除后不会删除关联的待办任务，仅移除该标签。", color = colors.textSecondary) },
            confirmButton = {
                TextButton(
                    onClick = {
                        tagPendingDelete = null
                        viewModel.deleteTag(delTag.id)
                    },
                ) {
                    Text("删除", color = colors.danger, fontWeight = FontWeight.SemiBold)
                }
            },
            dismissButton = {
                TextButton(onClick = { tagPendingDelete = null }) {
                    Text("取消", color = colors.textSecondary)
                }
            },
        )
    }

    if (showBatchTagDialog) {
        AlertDialog(
            onDismissRequest = { showBatchTagDialog = false },
            containerColor = colors.elevatedSurface,
            title = { Text("为 ${selectedTaskIds.size} 项任务添加标签", color = colors.textPrimary) },
            text = {
                if (uiState.tags.isEmpty()) {
                    Text("暂无可用标签，请先创建标签。", color = colors.textSecondary)
                } else {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        uiState.tags.forEach { tag ->
                            Surface(
                                onClick = {
                                    showBatchTagDialog = false
                                    viewModel.batchAddTag(selectedTaskIds, tag.id)
                                    selectedTaskIdList = emptyList()
                                },
                                shape = RoundedCornerShape(10.dp),
                                color = colors.inputFill,
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    TagPill(tag)
                                }
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showBatchTagDialog = false }) {
                    Text("关闭", color = colors.textSecondary)
                }
            },
        )
    }

    if (showBatchDeleteConfirm) {
        AlertDialog(
            onDismissRequest = { showBatchDeleteConfirm = false },
            containerColor = colors.elevatedSurface,
            title = { Text("删除 ${selectedTaskIds.size} 项任务？", color = colors.textPrimary) },
            text = { Text("确定删除已选中的 ${selectedTaskIds.size} 项任务吗？删除后可在底部提示栏点击撤销。", color = colors.textSecondary) },
            confirmButton = {
                TextButton(
                    onClick = {
                        showBatchDeleteConfirm = false
                        viewModel.batchDeleteTasks(selectedTaskIds)
                        selectedTaskIdList = emptyList()
                    },
                ) {
                    Text("删除", color = colors.danger, fontWeight = FontWeight.SemiBold)
                }
            },
            dismissButton = {
                TextButton(onClick = { showBatchDeleteConfirm = false }) {
                    Text("取消", color = colors.textSecondary)
                }
            },
        )
    }
}

@Composable
private fun PlanSearchBar(
    query: String,
    onQueryChange: (String) -> Unit,
    onSubmit: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = TodoTheme.colors
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(12.dp),
        color = colors.inputFill,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 9.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Icon(
                imageVector = Icons.Rounded.Search,
                contentDescription = null,
                tint = colors.textTertiary,
                modifier = Modifier.size(18.dp),
            )
            Box(modifier = Modifier.weight(1f)) {
                if (query.isEmpty()) {
                    Text(
                        text = "搜索标题、备注、子任务或标签…",
                        style = MaterialTheme.typography.bodyMedium,
                        color = colors.textTertiary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                BasicTextField(
                    value = query,
                    onValueChange = onQueryChange,
                    singleLine = true,
                    textStyle = MaterialTheme.typography.bodyMedium.copy(color = colors.textPrimary),
                    cursorBrush = SolidColor(colors.accent),
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                    keyboardActions = KeyboardActions(onSearch = { onSubmit() }),
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            if (query.isNotEmpty()) {
                IconButton(
                    onClick = { onQueryChange("") },
                    modifier = Modifier.size(24.dp),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Close,
                        contentDescription = "清除搜索",
                        tint = colors.textTertiary,
                        modifier = Modifier.size(16.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun FilterChipPill(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
) {
    val colors = TodoTheme.colors
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(999.dp),
        color = if (selected) colors.accentContainer else colors.groupedSurface,
        border = BorderStroke(if (selected) 1.dp else 0.5.dp, if (selected) colors.accent else colors.hairline),
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
            color = if (selected) colors.onAccentContainer else colors.textSecondary,
            modifier = Modifier.padding(horizontal = 11.dp, vertical = 6.dp),
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun PlanOccurrenceSwipeRow(
    item: OccurrenceWithTask,
    tags: List<Tag>,
    highlightQuery: String,
    zone: ZoneId,
    position: GroupedPosition,
    showBottomDivider: Boolean,
    leftSwipeLabel: String,
    onComplete: () -> Unit,
    onSwipeLeft: () -> Unit,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = TodoTheme.colors
    val haptics = rememberTodoHaptics()
    val shape = groupedItemShape(position)
    val dismissState = rememberSwipeToDismissBoxState(
        confirmValueChange = { value ->
            when (value) {
                SwipeToDismissBoxValue.StartToEnd -> {
                    haptics.confirm()
                    onComplete()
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
        positionalThreshold = { totalDistance -> totalDistance * 0.40f },
    )

    val effectiveMs = item.occurrence.snoozeUntilMs ?: item.occurrence.scheduledAtMs
    val timeText = effectiveMs?.let { TodoFormatting.formatEpochTime(it, zone) }.orEmpty()
    val rowModel = remember(item, tags, zone) {
        TaskRowModel.from(
            occurrence = item.occurrence,
            task = item.task,
            tags = tags,
            nowMs = System.currentTimeMillis(),
            zone = zone,
        )
    }
    val checkAccentColor = when (rowModel.indicatorAccent) {
        PresentationAccent.DANGER -> colors.danger
        PresentationAccent.WARNING -> colors.warning
        PresentationAccent.ACCENT -> colors.accent
        PresentationAccent.SUCCESS -> colors.success
        else -> colors.textTertiary
    }
    val trailingColor = when (rowModel.trailingAccent) {
        PresentationAccent.DANGER -> colors.danger
        PresentationAccent.WARNING -> colors.warning
        PresentationAccent.ACCENT -> colors.accent
        PresentationAccent.SUCCESS -> colors.success
        else -> colors.textSecondary
    }

    SwipeToDismissBox(
        state = dismissState,
        modifier = modifier
            .fillMaxWidth()
            .clip(shape)
            .semantics {
                customActions = listOf(
                    CustomAccessibilityAction("完成 ${item.task.title}") { onComplete(); true },
                    CustomAccessibilityAction(leftSwipeLabel) { onSwipeLeft(); true },
                )
            },
        backgroundContent = {
            val bg by animateColorAsState(
                targetValue = when (dismissState.targetValue) {
                    SwipeToDismissBoxValue.StartToEnd -> colors.swipeDone
                    SwipeToDismissBoxValue.EndToStart -> colors.swipeSnooze
                    SwipeToDismissBoxValue.Settled -> colors.inputFill
                },
                label = "plan_swipe_bg",
            )
            val isRight = dismissState.dismissDirection == SwipeToDismissBoxValue.StartToEnd
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(bg)
                    .padding(horizontal = 20.dp),
                contentAlignment = if (isRight) Alignment.CenterStart else Alignment.CenterEnd,
            ) {
                Text(
                    text = if (isRight) "完成" else leftSwipeLabel,
                    style = MaterialTheme.typography.labelLarge,
                    color = colors.onAccent,
                )
            }
        },
    ) {
        Surface(
            onClick = onClick,
            shape = shape,
            color = colors.groupedSurface,
            border = BorderStroke(0.5.dp, colors.hairline),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(modifier = Modifier.fillMaxWidth()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 6.dp, end = 14.dp, top = 7.dp, bottom = 7.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    IosCircularCheckbox(
                        checked = false,
                        accentColor = checkAccentColor,
                        contentDescriptionText = "完成 ${item.task.title}",
                        onCheckedChange = {
                            haptics.confirm()
                            onComplete()
                        },
                    )
                    Column(
                        modifier = Modifier
                            .weight(1f)
                            .padding(end = 8.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Text(
                            text = buildHighlightedText(item.task.title, highlightQuery, colors.accent),
                            style = MaterialTheme.typography.bodyLarge,
                            fontWeight = FontWeight.Medium,
                            color = colors.textPrimary,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                        // U2-02 / V2-16: Render shared TaskRowModel metadata pills (⏰ 强提醒 / 需确认 / 重复 / 子任务 / 标签)
                        val hasMetaPills = rowModel.ackBadgeText != null ||
                            rowModel.recurrenceBadgeText != null ||
                            rowModel.subtaskProgressText != null ||
                            rowModel.tags.isNotEmpty()
                        if (hasMetaPills) {
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                rowModel.ackBadgeText?.let { ackText ->
                                    val isDangerBadge = rowModel.ackBadgeAccent == PresentationAccent.DANGER
                                    IosBadgePill(
                                        text = ackText,
                                        containerColor = if (isDangerBadge) colors.dangerContainer else colors.accentContainer,
                                        contentColor = if (isDangerBadge) colors.onDangerContainer else colors.onAccentContainer,
                                    )
                                }
                                rowModel.recurrenceBadgeText?.let { recText ->
                                    IosBadgePill(
                                        text = recText,
                                        containerColor = colors.inputFill,
                                        contentColor = colors.textSecondary,
                                    )
                                }
                                rowModel.subtaskProgressText?.let { subText ->
                                    IosBadgePill(
                                        text = subText,
                                        containerColor = colors.inputFill,
                                        contentColor = colors.textSecondary,
                                    )
                                }
                                rowModel.tags.take(3).forEach { tag -> TagPill(tag) }
                            }
                        }
                    }
                    if (timeText.isNotBlank()) {
                        Text(
                            text = timeText,
                            style = MaterialTheme.typography.labelMedium.tnumTextStyle(),
                            color = trailingColor,
                            fontWeight = if (rowModel.trailingAccent == PresentationAccent.DANGER) FontWeight.SemiBold else FontWeight.Medium,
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
}

@OptIn(ExperimentalFoundationApi::class, ExperimentalLayoutApi::class)
@Composable
private fun PlanAllTaskRow(
    detail: TaskWithDetails,
    highlightQuery: String,
    zone: ZoneId,
    position: GroupedPosition,
    showBottomDivider: Boolean,
    selectionMode: Boolean,
    selected: Boolean,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = TodoTheme.colors
    val task = detail.task
    val nextMs = detail.nextOccurrence?.let { it.snoozeUntilMs ?: it.scheduledAtMs }

    Surface(
        shape = groupedItemShape(position),
        color = if (selected) colors.accentContainer.copy(alpha = 0.45f) else colors.groupedSurface,
        border = BorderStroke(0.5.dp, if (selected) colors.accent else colors.hairline),
        modifier = modifier
            .fillMaxWidth()
            .clip(groupedItemShape(position))
            .combinedClickable(onClick = onClick, onLongClick = onLongClick),
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 14.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                if (selectionMode) {
                    Checkbox(checked = selected, onCheckedChange = { onClick() })
                }
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Text(
                        text = buildHighlightedText(task.title, highlightQuery, colors.accent),
                        style = MaterialTheme.typography.bodyLarge,
                        fontWeight = FontWeight.Medium,
                        color = colors.textPrimary,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = TodoFormatting.formatTaskScheduleSummary(task),
                        style = MaterialTheme.typography.bodySmall.tnumTextStyle(),
                        color = colors.textSecondary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        // U-11: Red overdue chip separated from future next reminder + U2-02 ack badge
                        if (task.ackMode == com.todoassistant.domain.AckMode.ALARM) {
                            IosBadgePill(
                                text = "⏰ 强提醒",
                                containerColor = colors.dangerContainer,
                                contentColor = colors.onDangerContainer,
                            )
                        } else if (task.ackMode == com.todoassistant.domain.AckMode.CONFIRM) {
                            IosBadgePill(
                                text = "需确认",
                                containerColor = colors.accentContainer,
                                contentColor = colors.onAccentContainer,
                            )
                        }
                        if (detail.overdueCount > 0) {
                            IosBadgePill(
                                text = "${detail.overdueCount} 条逾期",
                                containerColor = colors.dangerContainer,
                                contentColor = colors.onDangerContainer,
                            )
                        }
                        if (nextMs != null) {
                            IosBadgePill(
                                text = "下次 ${TodoFormatting.formatEpochDateTime(nextMs, zone)}",
                                leadingIcon = Icons.Rounded.Schedule,
                                containerColor = colors.inputFill,
                                contentColor = colors.textSecondary,
                            )
                        }
                        detail.tags.take(3).forEach { tag -> TagPill(tag) }
                    }
                }
            }
            if (showBottomDivider) {
                HorizontalDivider(
                    modifier = Modifier.padding(start = 14.dp),
                    thickness = 0.5.dp,
                    color = colors.divider,
                )
            }
        }
    }
}

@Composable
private fun PlanCompletedRow(
    item: OccurrenceWithTask,
    highlightQuery: String,
    zone: ZoneId,
    position: GroupedPosition,
    showBottomDivider: Boolean,
    onClick: () -> Unit,
    onReopen: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = TodoTheme.colors
    val isSkipped = item.occurrence.state == OccurrenceState.SKIPPED
    val isDelivered = item.occurrence.state == OccurrenceState.FIRED && item.task.ackMode == AckMode.NOTIFY
    val timeEpochMs = when {
        isDelivered -> item.occurrence.lastFiredAtMs ?: item.occurrence.scheduledAtMs ?: item.occurrence.updatedAtMs
        else -> item.occurrence.completedAtMs ?: item.occurrence.updatedAtMs
    }
    val timeText = TodoFormatting.formatEpochTime(timeEpochMs, zone)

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
                    .padding(start = 14.dp, end = 6.dp, top = 8.dp, bottom = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Icon(
                    imageVector = when {
                        isSkipped -> Icons.Rounded.SkipNext
                        isDelivered -> Icons.Rounded.NotificationsNone
                        else -> Icons.Rounded.CheckCircle
                    },
                    contentDescription = when {
                        isSkipped -> "已跳过"
                        isDelivered -> "已提醒"
                        else -> "已完成"
                    },
                    tint = if (isSkipped || isDelivered) colors.textTertiary else colors.success,
                    modifier = Modifier.size(18.dp),
                )
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = buildHighlightedText(item.task.title, highlightQuery, colors.accent),
                        style = MaterialTheme.typography.bodyMedium,
                        color = colors.textSecondary,
                        textDecoration = if (isDelivered) TextDecoration.None else TextDecoration.LineThrough,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = when {
                            isSkipped -> "已跳过 · $timeText"
                            isDelivered -> "已提醒 · $timeText"
                            else -> "完成于 $timeText"
                        },
                        style = MaterialTheme.typography.labelSmall.tnumTextStyle(),
                        color = colors.textTertiary,
                    )
                }
                IconButton(onClick = onReopen) {
                    Icon(
                        imageVector = Icons.Rounded.Replay,
                        contentDescription = "重新打开",
                        tint = colors.accent,
                        modifier = Modifier.size(18.dp),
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
private fun BatchActionItem(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    label: String,
    tint: Color,
    onClick: () -> Unit,
) {
    Column(
        modifier = Modifier
            .clip(RoundedCornerShape(10.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 6.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(3.dp),
    ) {
        Icon(icon, contentDescription = label, tint = tint, modifier = Modifier.size(20.dp))
        Text(text = label, style = MaterialTheme.typography.labelSmall, color = tint)
    }
}

private fun formatUpcomingDayHeader(date: LocalDate, today: LocalDate): String = when (date) {
    today.plusDays(1) -> "明天 · ${TodoFormatting.formatSolarHeader(date)}"
    today.plusDays(2) -> "后天 · ${TodoFormatting.formatSolarHeader(date)}"
    else -> TodoFormatting.formatSolarHeader(date)
}

private fun buildHighlightedText(source: String, query: String, highlightColor: Color): AnnotatedString {
    val q = query.trim()
    if (q.isEmpty()) return AnnotatedString(source)
    return buildAnnotatedString {
        append(source)
        var startIdx = source.indexOf(q, ignoreCase = true)
        while (startIdx >= 0) {
            addStyle(
                style = SpanStyle(
                    color = highlightColor,
                    fontWeight = FontWeight.Bold,
                    background = highlightColor.copy(alpha = 0.14f),
                ),
                start = startIdx,
                end = startIdx + q.length,
            )
            startIdx = source.indexOf(q, startIndex = startIdx + q.length, ignoreCase = true)
        }
    }
}
