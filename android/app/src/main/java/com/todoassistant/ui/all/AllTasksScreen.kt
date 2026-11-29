package com.todoassistant.ui.all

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
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Label
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Archive
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.FilterList
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.MoreHoriz
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.TaskAlt
import androidx.compose.material.icons.rounded.Unarchive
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
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.todoassistant.domain.Tag
import com.todoassistant.domain.TaskWithDetails
import com.todoassistant.domain.TriggerType
import com.todoassistant.ui.components.AckModeBadge
import com.todoassistant.ui.components.CreateTagDialog
import com.todoassistant.ui.components.IosBadgePill
import com.todoassistant.ui.components.IosEmptyState
import com.todoassistant.ui.components.IosGroupedCard
import com.todoassistant.ui.components.IosInsetDivider
import com.todoassistant.ui.components.IosPageHeader
import com.todoassistant.ui.components.IosSectionHeader
import com.todoassistant.ui.components.TagPill
import com.todoassistant.ui.components.TodoFormatting
import com.todoassistant.ui.theme.TodoTheme
import com.todoassistant.ui.theme.tnumTextStyle
import kotlinx.coroutines.launch

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun AllTasksScreen(
    onCreateTask: (TriggerType?) -> Unit,
    onEditTask: (String) -> Unit,
    scrollToTopTrigger: Int = 0,
    viewModel: AllTasksViewModel = hiltViewModel(),
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val colors = TodoTheme.colors
    val listState = rememberLazyListState()
    val snackbarHostState = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    val keyboardController = LocalSoftwareKeyboardController.current
    val focusManager = LocalFocusManager.current

    var showCreateTagDialog by remember { mutableStateOf(false) }
    var showManageTagsDialog by remember { mutableStateOf(false) }
    var typeMenuExpanded by remember { mutableStateOf(false) }
    var taskPendingDelete by remember { mutableStateOf<TaskWithDetails?>(null) }
    var tagPendingDelete by remember { mutableStateOf<Tag?>(null) }

    val isScrolled by remember {
        derivedStateOf { listState.firstVisibleItemIndex > 0 || listState.firstVisibleItemScrollOffset > 8 }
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

    val activeTasks = remember(uiState.tasks) { uiState.tasks.filter { !it.task.archived } }
    val archivedTasks = remember(uiState.tasks) { uiState.tasks.filter { it.task.archived } }

    Scaffold(
        containerColor = colors.canvas,
        snackbarHost = { SnackbarHost(snackbarHostState) },
        topBar = {
            IosPageHeader(
                title = "全部",
                showBottomDivider = isScrolled,
                subtitle = {
                    Text(
                        text = if (uiState.hasActiveFilters) {
                            "匹配 ${uiState.tasks.size} 项（共 ${uiState.totalTaskCount} 项）"
                        } else {
                            "共 ${uiState.tasks.size} 项待办"
                        },
                        style = MaterialTheme.typography.bodySmall.tnumTextStyle(),
                        color = colors.textSecondary,
                    )
                },
            )
        },
        floatingActionButton = {
            FloatingActionButton(
                onClick = { onCreateTask(uiState.selectedTriggerType) },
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
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .imePadding(),
        ) {
            // Compact iOS Search Bar
            IosSearchBar(
                query = uiState.searchQuery,
                onQueryChange = viewModel::setSearchQuery,
                onSearchSubmit = {
                    keyboardController?.hide()
                    focusManager.clearFocus()
                },
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
            )

            // Compact Single-Row Filter Strip (Type dropdown + Archive toggle + Tags)
            LazyRow(
                contentPadding = PaddingValues(horizontal = 16.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.padding(top = 2.dp, bottom = 8.dp),
            ) {
                // Type Dropdown Chip
                item(key = "filter_type") {
                    Box {
                        val selectedType = uiState.selectedTriggerType
                        FilterPillButton(
                            label = selectedType?.labelZh ?: "类型",
                            selected = selectedType != null,
                            leadingIcon = Icons.Rounded.FilterList,
                            trailingIcon = Icons.Rounded.KeyboardArrowDown,
                            onClick = { typeMenuExpanded = true },
                        )
                        DropdownMenu(
                            expanded = typeMenuExpanded,
                            onDismissRequest = { typeMenuExpanded = false },
                        ) {
                            DropdownMenuItem(
                                text = {
                                    Text(
                                        text = "全部类型",
                                        fontWeight = if (selectedType == null) FontWeight.SemiBold else FontWeight.Normal,
                                        color = if (selectedType == null) colors.accent else colors.textPrimary,
                                    )
                                },
                                onClick = {
                                    viewModel.selectTriggerType(null)
                                    typeMenuExpanded = false
                                },
                            )
                            TriggerType.entries.forEach { type ->
                                val isSel = selectedType == type
                                DropdownMenuItem(
                                    text = {
                                        Text(
                                            text = type.labelZh,
                                            fontWeight = if (isSel) FontWeight.SemiBold else FontWeight.Normal,
                                            color = if (isSel) colors.accent else colors.textPrimary,
                                        )
                                    },
                                    onClick = {
                                        viewModel.selectTriggerType(if (isSel) null else type)
                                        typeMenuExpanded = false
                                    },
                                )
                            }
                        }
                    }
                }

                // Archived Toggle
                item(key = "filter_archived") {
                    FilterPillButton(
                        label = "已归档",
                        selected = uiState.showArchived,
                        leadingIcon = Icons.Rounded.Archive,
                        onClick = viewModel::toggleShowArchived,
                    )
                }

                // Tag filter pills (tap to filter, long press to delete)
                items(uiState.tags, key = { "tag_${it.id}" }) { tag ->
                    val rawColor = TodoFormatting.parseColorHex(tag.colorHex, colors.accent)
                    val adapted = TodoFormatting.adaptTagColorForTheme(rawColor, colors.isDark)
                    val selected = uiState.selectedTagId == tag.id
                    Surface(
                        shape = RoundedCornerShape(999.dp),
                        color = if (selected) adapted.copy(alpha = if (colors.isDark) 0.30f else 0.18f) else colors.groupedSurface,
                        border = BorderStroke(
                            width = if (selected) 1.dp else 0.5.dp,
                            color = if (selected) adapted else colors.hairline,
                        ),
                        modifier = Modifier
                            .clip(RoundedCornerShape(999.dp))
                            .combinedClickable(
                                onClick = { viewModel.selectTag(tag.id) },
                                onLongClick = { tagPendingDelete = tag },
                            ),
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 11.dp, vertical = 7.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(5.dp),
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(8.dp)
                                    .clip(CircleShape)
                                    .background(adapted),
                            )
                            Text(
                                text = tag.name,
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                                color = if (selected) {
                                    if (colors.isDark) colors.textPrimary else adapted
                                } else {
                                    colors.textPrimary
                                },
                            )
                        }
                    }
                }

                // Add / Manage Tag Pill
                item(key = "manage_tags") {
                    FilterPillButton(
                        label = if (uiState.tags.isEmpty()) "+ 标签" else "管理标签",
                        selected = false,
                        leadingIcon = Icons.AutoMirrored.Rounded.Label,
                        onClick = {
                            if (uiState.tags.isEmpty()) {
                                showCreateTagDialog = true
                            } else {
                                showManageTagsDialog = true
                            }
                        },
                    )
                }
            }

            if (uiState.tasks.isEmpty()) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(horizontal = 16.dp, vertical = 24.dp),
                    contentAlignment = Alignment.TopCenter,
                ) {
                    if (uiState.hasActiveFilters) {
                        IosEmptyState(
                            icon = Icons.Rounded.Search,
                            title = "没有匹配的待办",
                            subtitle = "试试调整关键词，或清除当前的筛选条件。",
                            actionLabel = "清除筛选",
                            onAction = viewModel::clearAllFilters,
                        )
                    } else {
                        IosEmptyState(
                            icon = Icons.Rounded.TaskAlt,
                            title = "暂无待办事项",
                            subtitle = "点击右下角「+」创建你的第一条提醒或计划。",
                            actionLabel = "新建待办",
                            onAction = { onCreateTask(uiState.selectedTriggerType) },
                        )
                    }
                }
            } else {
                LazyColumn(
                    state = listState,
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 96.dp),
                    verticalArrangement = Arrangement.spacedBy(14.dp),
                ) {
                    if (activeTasks.isNotEmpty()) {
                        item(key = "active_header") {
                            IosSectionHeader(
                                title = if (uiState.hasActiveFilters) "筛选结果" else "进行中",
                                count = activeTasks.size,
                                trailing = if (uiState.hasActiveFilters) {
                                    {
                                        TextButton(
                                            onClick = viewModel::clearAllFilters,
                                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                                        ) {
                                            Text("清除筛选", style = MaterialTheme.typography.labelMedium)
                                        }
                                    }
                                } else {
                                    null
                                },
                                modifier = Modifier.animateItem(),
                            )
                        }
                        item(key = "active_group") {
                            IosGroupedCard(modifier = Modifier.animateItem()) {
                                activeTasks.forEachIndexed { idx, detail ->
                                    if (idx > 0) {
                                        IosInsetDivider(startIndent = 16.dp)
                                    }
                                    TaskSummaryRow(
                                        detail = detail,
                                        onClick = { onEditTask(detail.task.id) },
                                        onToggleArchive = {
                                            viewModel.setTaskArchived(detail.task.id, true)
                                            scope.launch {
                                                snackbarHostState.showSnackbar("已归档「${detail.task.title}」")
                                            }
                                        },
                                        onRequestDelete = { taskPendingDelete = detail },
                                    )
                                }
                            }
                        }
                    }

                    if (archivedTasks.isNotEmpty()) {
                        item(key = "archived_header") {
                            IosSectionHeader(
                                title = "已归档",
                                count = archivedTasks.size,
                                modifier = Modifier.animateItem(),
                            )
                        }
                        item(key = "archived_group") {
                            IosGroupedCard(modifier = Modifier.animateItem()) {
                                archivedTasks.forEachIndexed { idx, detail ->
                                    if (idx > 0) {
                                        IosInsetDivider(startIndent = 16.dp)
                                    }
                                    TaskSummaryRow(
                                        detail = detail,
                                        onClick = { onEditTask(detail.task.id) },
                                        onToggleArchive = {
                                            viewModel.setTaskArchived(detail.task.id, false)
                                            scope.launch {
                                                snackbarHostState.showSnackbar("已恢复「${detail.task.title}」")
                                            }
                                        },
                                        onRequestDelete = { taskPendingDelete = detail },
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    if (showCreateTagDialog) {
        CreateTagDialog(
            onDismiss = { showCreateTagDialog = false },
            onConfirm = { name, colorHex ->
                viewModel.createTag(name, colorHex)
                showCreateTagDialog = false
            },
        )
    }

    if (showManageTagsDialog) {
        AlertDialog(
            onDismissRequest = { showManageTagsDialog = false },
            containerColor = colors.elevatedSurface,
            title = { Text("管理标签") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (uiState.tags.isEmpty()) {
                        Text(
                            text = "暂无自定义标签。",
                            style = MaterialTheme.typography.bodyMedium,
                            color = colors.textSecondary,
                        )
                    } else {
                        uiState.tags.forEach { tag ->
                            val rawColor = TodoFormatting.parseColorHex(tag.colorHex, colors.accent)
                            val adapted = TodoFormatting.adaptTagColorForTheme(rawColor, colors.isDark)
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(vertical = 2.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                                    modifier = Modifier.weight(1f),
                                ) {
                                    Box(
                                        modifier = Modifier
                                            .size(10.dp)
                                            .clip(CircleShape)
                                            .background(adapted),
                                    )
                                    Text(
                                        text = tag.name,
                                        style = MaterialTheme.typography.bodyLarge,
                                        color = colors.textPrimary,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                                IconButton(
                                    onClick = { tagPendingDelete = tag },
                                    modifier = Modifier.size(36.dp),
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.DeleteOutline,
                                        contentDescription = "删除标签 ${tag.name}",
                                        tint = colors.danger,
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
                        showManageTagsDialog = false
                        showCreateTagDialog = true
                    },
                    shape = RoundedCornerShape(10.dp),
                ) {
                    Text("新建标签")
                }
            },
            dismissButton = {
                TextButton(onClick = { showManageTagsDialog = false }) {
                    Text("完成")
                }
            },
        )
    }

    tagPendingDelete?.let { tag ->
        AlertDialog(
            onDismissRequest = { tagPendingDelete = null },
            containerColor = colors.elevatedSurface,
            title = { Text("删除标签「${tag.name}」？") },
            text = {
                Text(
                    text = "删除后将从关联待办中移除该标签，不会删除待办本身。",
                    color = colors.textSecondary,
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        viewModel.deleteTag(tag.id)
                        tagPendingDelete = null
                        scope.launch {
                            snackbarHostState.showSnackbar("已删除标签「${tag.name}」")
                        }
                    },
                    shape = RoundedCornerShape(10.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = colors.danger,
                        contentColor = Color.White,
                    ),
                ) {
                    Text("删除")
                }
            },
            dismissButton = {
                TextButton(onClick = { tagPendingDelete = null }) {
                    Text("取消")
                }
            },
        )
    }

    taskPendingDelete?.let { detail ->
        AlertDialog(
            onDismissRequest = { taskPendingDelete = null },
            containerColor = colors.elevatedSurface,
            title = { Text("删除待办？") },
            text = {
                Text(
                    text = "确定要删除「${detail.task.title}」吗？尚未触发的提醒闹钟也将同步取消。",
                    color = colors.textSecondary,
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        viewModel.deleteTask(detail.task.id)
                        taskPendingDelete = null
                        scope.launch {
                            snackbarHostState.showSnackbar("已删除「${detail.task.title}」")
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
                TextButton(onClick = { taskPendingDelete = null }) {
                    Text("取消")
                }
            },
        )
    }
}

@Composable
private fun IosSearchBar(
    query: String,
    onQueryChange: (String) -> Unit,
    onSearchSubmit: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = TodoTheme.colors
    Surface(
        modifier = modifier
            .fillMaxWidth()
            .height(42.dp),
        shape = RoundedCornerShape(12.dp),
        color = colors.inputFill,
        border = BorderStroke(0.5.dp, colors.hairline),
    ) {
        Row(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Icon(
                imageVector = Icons.Rounded.Search,
                contentDescription = null,
                tint = colors.textTertiary,
                modifier = Modifier.size(18.dp),
            )
            Box(
                modifier = Modifier.weight(1f),
                contentAlignment = Alignment.CenterStart,
            ) {
                if (query.isEmpty()) {
                    Text(
                        text = "搜索标题、备注或标签",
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
                    keyboardActions = KeyboardActions(onSearch = { onSearchSubmit() }),
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            if (query.isNotEmpty()) {
                Box(
                    modifier = Modifier
                        .size(22.dp)
                        .clip(CircleShape)
                        .background(colors.textTertiary.copy(alpha = 0.28f))
                        .clickable { onQueryChange("") },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Close,
                        contentDescription = "清除搜索",
                        tint = colors.textPrimary,
                        modifier = Modifier.size(14.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun FilterPillButton(
    label: String,
    selected: Boolean,
    leadingIcon: androidx.compose.ui.graphics.vector.ImageVector? = null,
    trailingIcon: androidx.compose.ui.graphics.vector.ImageVector? = null,
    onClick: () -> Unit,
) {
    val colors = TodoTheme.colors
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(999.dp),
        color = if (selected) colors.accentContainer else colors.groupedSurface,
        contentColor = if (selected) colors.onAccentContainer else colors.textPrimary,
        border = BorderStroke(
            width = if (selected) 1.dp else 0.5.dp,
            color = if (selected) colors.accent.copy(alpha = 0.5f) else colors.hairline,
        ),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 11.dp, vertical = 7.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            if (leadingIcon != null) {
                Icon(
                    imageVector = leadingIcon,
                    contentDescription = null,
                    modifier = Modifier.size(15.dp),
                )
            }
            Text(
                text = label,
                style = MaterialTheme.typography.labelMedium,
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
            )
            if (trailingIcon != null) {
                Icon(
                    imageVector = trailingIcon,
                    contentDescription = null,
                    modifier = Modifier.size(15.dp),
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun TaskSummaryRow(
    detail: TaskWithDetails,
    onClick: () -> Unit,
    onToggleArchive: () -> Unit,
    onRequestDelete: () -> Unit,
) {
    val colors = TodoTheme.colors
    val task = detail.task
    var menuExpanded by remember { mutableStateOf(false) }

    val nextMs = detail.nextOccurrence?.let { it.snoozeUntilMs ?: it.scheduledAtMs }
    val shouldShowSeparateNextTime = nextMs != null && (
        (task.triggerType != TriggerType.ONCE && task.triggerType != TriggerType.DEADLINE) ||
            nextMs != task.dueAtMs
        )

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(start = 16.dp, end = 6.dp, top = 12.dp, bottom = 12.dp)
            .alpha(if (task.archived) 0.62f else 1f),
        verticalAlignment = Alignment.Top,
    ) {
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    text = task.title,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = colors.textPrimary,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                if (task.archived) {
                    IosBadgePill(
                        text = "已归档",
                        containerColor = colors.inputFill,
                        contentColor = colors.textTertiary,
                    )
                }
            }

            Text(
                text = TodoFormatting.formatTaskScheduleSummary(task),
                style = MaterialTheme.typography.bodySmall.tnumTextStyle(),
                color = colors.accent,
            )

            if (shouldShowSeparateNextTime) {
                Text(
                    text = "下次提醒：${TodoFormatting.formatEpochDateTime(nextMs)}",
                    style = MaterialTheme.typography.bodySmall.tnumTextStyle(),
                    color = colors.textSecondary,
                )
            }

            if (task.notes.isNotBlank()) {
                Text(
                    text = task.notes,
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.textSecondary,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            val showTypePill = task.triggerType != TriggerType.ONCE
            val hasPills = showTypePill ||
                task.ackMode != com.todoassistant.domain.AckMode.NOTIFY ||
                task.subtasks.isNotEmpty() ||
                detail.tags.isNotEmpty()

            if (hasPills) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(5.dp),
                ) {
                    if (showTypePill) {
                        IosBadgePill(
                            text = task.triggerType.labelZh,
                            containerColor = colors.inputFill,
                            contentColor = colors.textSecondary,
                        )
                    }
                    AckModeBadge(task.ackMode)
                    if (task.subtasks.isNotEmpty()) {
                        val done = task.subtasks.count { it.done }
                        IosBadgePill(
                            text = "子任务 $done/${task.subtasks.size}",
                            containerColor = colors.inputFill,
                            contentColor = colors.textSecondary,
                        )
                    }
                    detail.tags.forEach { TagPill(it) }
                }
            }
        }

        Box {
            IconButton(
                onClick = { menuExpanded = true },
                modifier = Modifier.size(36.dp),
            ) {
                Icon(
                    imageVector = Icons.Rounded.MoreHoriz,
                    contentDescription = "更多操作",
                    tint = colors.textTertiary,
                    modifier = Modifier.size(20.dp),
                )
            }
            DropdownMenu(
                expanded = menuExpanded,
                onDismissRequest = { menuExpanded = false },
            ) {
                DropdownMenuItem(
                    text = { Text("编辑") },
                    leadingIcon = { Icon(Icons.Rounded.Edit, contentDescription = null) },
                    onClick = {
                        menuExpanded = false
                        onClick()
                    },
                )
                DropdownMenuItem(
                    text = { Text(if (task.archived) "取消归档" else "归档") },
                    leadingIcon = {
                        Icon(
                            imageVector = if (task.archived) Icons.Rounded.Unarchive else Icons.Rounded.Archive,
                            contentDescription = null,
                        )
                    },
                    onClick = {
                        menuExpanded = false
                        onToggleArchive()
                    },
                )
                DropdownMenuItem(
                    text = { Text("删除", color = colors.danger) },
                    leadingIcon = {
                        Icon(
                            imageVector = Icons.Rounded.DeleteOutline,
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
}
