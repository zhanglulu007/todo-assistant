package com.todoassistant.widget

import android.app.Activity
import android.appwidget.AppWidgetManager
import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ArrowDownward
import androidx.compose.material.icons.rounded.ArrowUpward
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Timer
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import com.todoassistant.data.TodoRepository
import com.todoassistant.data.preferences.DevicePreferencesRepository
import com.todoassistant.domain.Task
import com.todoassistant.domain.TimerEmojiGuesser
import com.todoassistant.ui.components.IosGroupedCard
import com.todoassistant.ui.components.IosInsetDivider
import com.todoassistant.ui.theme.TodoAssistantTheme
import com.todoassistant.ui.theme.TodoTheme
import com.todoassistant.ui.theme.resolveDarkTheme
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * Configuration activity for [TimerWidget] (`01-系统集成界面设计.md` §8.6).
 * Lets the user select which timer templates appear on the widget and reorder them.
 */
@AndroidEntryPoint
class TimerWidgetConfigActivity : ComponentActivity() {

    @Inject
    lateinit var todoRepository: TodoRepository

    @Inject
    lateinit var preferencesRepository: DevicePreferencesRepository

    @Inject
    lateinit var widgetUpdater: WidgetUpdater

    private var appWidgetId: Int = AppWidgetManager.INVALID_APPWIDGET_ID

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)

        appWidgetId = intent?.extras?.getInt(
            AppWidgetManager.EXTRA_APPWIDGET_ID,
            AppWidgetManager.INVALID_APPWIDGET_ID,
        ) ?: AppWidgetManager.INVALID_APPWIDGET_ID

        setResult(Activity.RESULT_CANCELED)

        // W2-21: Strictly verify appWidgetId exists and belongs to this app before editing config.
        if (appWidgetId == AppWidgetManager.INVALID_APPWIDGET_ID) {
            finish()
            return
        }
        val info = runCatching { AppWidgetManager.getInstance(this).getAppWidgetInfo(appWidgetId) }.getOrNull()
        if (info?.provider?.packageName != packageName) {
            finish()
            return
        }

        setContent {
            val themeMode by preferencesRepository.themeModeFlow.collectAsStateWithLifecycle(
                initialValue = preferencesRepository.cachedThemeMode,
            )
            val timerSnapshot by todoRepository.observeTimerWidgetSnapshot().collectAsStateWithLifecycle(
                initialValue = com.todoassistant.data.TimerWidgetSnapshot(),
            )
            val savedIds by preferencesRepository.timerWidgetSelectedTemplateIdsFlow(appWidgetId)
                .collectAsStateWithLifecycle(initialValue = null)

            TodoAssistantTheme(darkTheme = resolveDarkTheme(themeMode)) {
                TimerWidgetConfigContent(
                    templates = timerSnapshot.templates,
                    templateEmojiMap = timerSnapshot.templateMeta.mapValues { it.value.emoji },
                    initialSelectedIds = savedIds,
                    onCancel = { finish() },
                    onSave = { selectedIds ->
                        lifecycleScope.launch {
                            preferencesRepository.setTimerWidgetSelectedTemplateIds(appWidgetId, selectedIds)
                            widgetUpdater.updateTimerWidgets(intArrayOf(appWidgetId))
                            val resultIntent = Intent().apply {
                                putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, appWidgetId)
                            }
                            setResult(Activity.RESULT_OK, resultIntent)
                            finish()
                        }
                    },
                )
            }
        }
    }
}

@Composable
private fun TimerWidgetConfigContent(
    templates: List<Task>,
    templateEmojiMap: Map<String, String>,
    initialSelectedIds: List<String>?,
    onCancel: () -> Unit,
    onSave: (List<String>) -> Unit,
) {
    val colors = TodoTheme.colors
    val selectedOrder = remember { mutableStateListOf<String>() }
    // W2-09: One-shot hydration so clearing all checkboxes NEVER triggers a refill on recomposition.
    var hydrated by remember { mutableStateOf(false) }

    LaunchedEffect(initialSelectedIds, templates) {
        if (!hydrated && initialSelectedIds != null && templates.isNotEmpty()) {
            val valid = templates.map { it.id }.toSet()
            selectedOrder.clear()
            selectedOrder.addAll(initialSelectedIds.filter { it in valid })
            hydrated = true
        }
    }

    val selectedTasks = selectedOrder.mapNotNull { id -> templates.firstOrNull { it.id == id } }
    val unselectedTasks = templates.filter { it.id !in selectedOrder }

    Scaffold(
        containerColor = colors.canvas,
        topBar = {
            TopAppBar(
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = colors.canvas,
                    titleContentColor = colors.textPrimary,
                ),
                title = {
                    Text(
                        text = "配置计时小部件",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                    )
                },
                navigationIcon = {
                    IconButton(onClick = onCancel) {
                        Icon(Icons.Rounded.Close, contentDescription = "关闭")
                    }
                },
                actions = {
                    Button(
                        onClick = { onSave(selectedOrder.toList()) },
                        shape = RoundedCornerShape(10.dp),
                        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = colors.accent,
                            contentColor = MaterialTheme.colorScheme.onPrimary,
                        ),
                        modifier = Modifier.padding(end = 12.dp),
                    ) {
                        Text("保存")
                    }
                },
            )
        },
    ) { innerPadding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item(key = "hint") {
                Text(
                    text = "选择希望优先显示在桌面小部件上的计时模板，最多推荐 4 个。留空时默认按最近使用顺序展示。",
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.textSecondary,
                )
            }

            if (templates.isEmpty()) {
                item(key = "empty") {
                    IosGroupedCard(contentPadding = PaddingValues(16.dp)) {
                        Text(
                            text = "还没有计时模板，请先在「计时」页创建常用模板。",
                            style = MaterialTheme.typography.bodyMedium,
                            color = colors.textSecondary,
                        )
                    }
                }
            } else {
                if (selectedTasks.isNotEmpty()) {
                    item(key = "selected_header") {
                        Text(
                            text = "已固定显示（按顺序）",
                            style = MaterialTheme.typography.labelLarge,
                            color = colors.textSecondary,
                        )
                    }
                    item(key = "selected_card") {
                        IosGroupedCard(contentPadding = PaddingValues(vertical = 4.dp)) {
                            Column {
                                selectedTasks.forEachIndexed { idx, task ->
                                    if (idx > 0) IosInsetDivider(startIndent = 48.dp)
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .clickable { selectedOrder.remove(task.id) }
                                            .padding(horizontal = 12.dp, vertical = 8.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        Checkbox(
                                            checked = true,
                                            onCheckedChange = { selectedOrder.remove(task.id) },
                                        )
                                        Column(modifier = Modifier.weight(1f)) {
                                            Text(
                                                text = "${TimerEmojiGuesser.guess(task.title, templateEmojiMap[task.id])} ${task.title}",
                                                style = MaterialTheme.typography.bodyMedium,
                                                fontWeight = FontWeight.Medium,
                                                color = colors.textPrimary,
                                            )
                                            Text(
                                                text = TimerWidget.formatDurationLabel(task.timerMinutes),
                                                style = MaterialTheme.typography.bodySmall,
                                                color = colors.textSecondary,
                                            )
                                        }
                                        IconButton(
                                            onClick = {
                                                if (idx > 0) {
                                                    val item = selectedOrder.removeAt(idx)
                                                    selectedOrder.add(idx - 1, item)
                                                }
                                            },
                                            enabled = idx > 0,
                                        ) {
                                            Icon(Icons.Rounded.ArrowUpward, contentDescription = "上移", modifier = Modifier.size(18.dp))
                                        }
                                        IconButton(
                                            onClick = {
                                                if (idx < selectedOrder.lastIndex) {
                                                    val item = selectedOrder.removeAt(idx)
                                                    selectedOrder.add(idx + 1, item)
                                                }
                                            },
                                            enabled = idx < selectedOrder.lastIndex,
                                        ) {
                                            Icon(Icons.Rounded.ArrowDownward, contentDescription = "下移", modifier = Modifier.size(18.dp))
                                        }
                                    }
                                }
                            }
                        }
                    }
                }

                if (unselectedTasks.isNotEmpty()) {
                    item(key = "other_header") {
                        Text(
                            text = "其他模板",
                            style = MaterialTheme.typography.labelLarge,
                            color = colors.textSecondary,
                        )
                    }
                    itemsIndexed(unselectedTasks, key = { _, t -> "unsel_${t.id}" }) { _, task ->
                        IosGroupedCard(contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp)) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable { selectedOrder.add(task.id) },
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Checkbox(
                                    checked = false,
                                    onCheckedChange = { selectedOrder.add(task.id) },
                                )
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = "${TimerEmojiGuesser.guess(task.title, templateEmojiMap[task.id])} ${task.title}",
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = colors.textPrimary,
                                    )
                                    Text(
                                        text = TimerWidget.formatDurationLabel(task.timerMinutes),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = colors.textSecondary,
                                    )
                                }
                            }
                        }
                    }
                }
            }
            item { Spacer(modifier = Modifier.height(24.dp)) }
        }
    }
}
