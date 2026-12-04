package com.todoassistant.tile

import android.content.ComponentName
import android.os.Bundle
import android.service.quicksettings.TileService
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import com.todoassistant.data.TodoRepository
import com.todoassistant.data.preferences.DevicePreferencesRepository
import com.todoassistant.domain.Task
import com.todoassistant.ui.components.IosGroupedCard
import com.todoassistant.ui.components.IosInsetDivider
import com.todoassistant.ui.theme.TodoAssistantTheme
import com.todoassistant.ui.theme.TodoTheme
import com.todoassistant.ui.theme.resolveDarkTheme
import com.todoassistant.widget.WidgetUpdater
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * Handles `android.service.quicksettings.action.QS_TILE_PREFERENCES` when the user long-presses
 * Quick Settings tiles (`01-系统集成界面设计.md` §9).
 */
@AndroidEntryPoint
class TilePreferencesActivity : ComponentActivity() {

    @Inject
    lateinit var todoRepository: TodoRepository

    @Inject
    lateinit var preferencesRepository: DevicePreferencesRepository

    @Inject
    lateinit var widgetUpdater: WidgetUpdater

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)

        setContent {
            val themeMode by preferencesRepository.themeModeFlow.collectAsStateWithLifecycle(
                initialValue = preferencesRepository.cachedThemeMode,
            )
            val templates by todoRepository.observeTimerTemplates().collectAsStateWithLifecycle(
                initialValue = emptyList(),
            )
            val selectedTileTemplateId by preferencesRepository.tileDefaultTimerTemplateIdFlow.collectAsStateWithLifecycle(
                initialValue = null,
            )
            val showCompleted by preferencesRepository.todayWidgetShowCompletedFlow.collectAsStateWithLifecycle(
                initialValue = false,
            )
            val showInbox by preferencesRepository.todayWidgetShowInboxFlow.collectAsStateWithLifecycle(
                initialValue = false,
            )

            TodoAssistantTheme(darkTheme = resolveDarkTheme(themeMode)) {
                TilePreferencesContent(
                    templates = templates,
                    selectedTemplateId = selectedTileTemplateId,
                    todayWidgetShowCompleted = showCompleted,
                    todayWidgetShowInbox = showInbox,
                    onSelectTemplate = { templateId ->
                        lifecycleScope.launch {
                            preferencesRepository.setTileDefaultTimerTemplateId(templateId)
                            runCatching {
                                TileService.requestListeningState(
                                    this@TilePreferencesActivity,
                                    ComponentName(this@TilePreferencesActivity, QuickTimerTileService::class.java),
                                )
                            }
                        }
                    },
                    onToggleShowCompleted = { enabled ->
                        lifecycleScope.launch {
                            preferencesRepository.setTodayWidgetShowCompleted(enabled)
                            widgetUpdater.updateAllWidgets()
                        }
                    },
                    onToggleShowInbox = { enabled ->
                        lifecycleScope.launch {
                            preferencesRepository.setTodayWidgetShowInbox(enabled)
                            widgetUpdater.updateAllWidgets()
                        }
                    },
                    onClose = { finish() },
                )
            }
        }
    }
}

@Composable
private fun TilePreferencesContent(
    templates: List<Task>,
    selectedTemplateId: String?,
    todayWidgetShowCompleted: Boolean,
    todayWidgetShowInbox: Boolean,
    onSelectTemplate: (String?) -> Unit,
    onToggleShowCompleted: (Boolean) -> Unit,
    onToggleShowInbox: (Boolean) -> Unit,
    onClose: () -> Unit,
) {
    val colors = TodoTheme.colors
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
                        text = "磁贴与小部件设置",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                    )
                },
                navigationIcon = {
                    IconButton(onClick = onClose) {
                        Icon(Icons.Rounded.Close, contentDescription = "关闭")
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
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            item(key = "tile_section") {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = "「一键计时」磁贴默认模板",
                        style = MaterialTheme.typography.labelLarge,
                        color = colors.textSecondary,
                    )
                    IosGroupedCard(contentPadding = PaddingValues(vertical = 4.dp)) {
                        Column {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable { onSelectTemplate(null) }
                                    .padding(horizontal = 12.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                RadioButton(
                                    selected = selectedTemplateId == null,
                                    onClick = { onSelectTemplate(null) },
                                )
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = "自动（最近使用的模板）",
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = colors.textPrimary,
                                    )
                                    Text(
                                        text = "空闲时点击磁贴启动上次用过的计时",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = colors.textSecondary,
                                    )
                                }
                            }
                            templates.forEach { task ->
                                IosInsetDivider(startIndent = 48.dp)
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clickable { onSelectTemplate(task.id) }
                                        .padding(horizontal = 12.dp, vertical = 10.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    RadioButton(
                                        selected = selectedTemplateId == task.id,
                                        onClick = { onSelectTemplate(task.id) },
                                    )
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = task.title,
                                            style = MaterialTheme.typography.bodyMedium,
                                            color = colors.textPrimary,
                                        )
                                        Text(
                                            text = task.timerMinutes?.let { "$it 分钟" } ?: "未设置",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = colors.textSecondary,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }

            item(key = "widget_section") {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = "「今日待办」小部件显示项",
                        style = MaterialTheme.typography.labelLarge,
                        color = colors.textSecondary,
                    )
                    IosGroupedCard(contentPadding = PaddingValues(vertical = 4.dp)) {
                        Column {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 16.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = "显示收件箱事项",
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = colors.textPrimary,
                                    )
                                    Text(
                                        text = "在 4×3 / 4×4 小部件底部附加未安排时间的事项",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = colors.textSecondary,
                                    )
                                }
                                Switch(
                                    checked = todayWidgetShowInbox,
                                    onCheckedChange = onToggleShowInbox,
                                )
                            }
                            IosInsetDivider(startIndent = 16.dp)
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 16.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = "显示今日已完成",
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = colors.textPrimary,
                                    )
                                    Text(
                                        text = "在列表末尾保留今天已勾选的事项",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = colors.textSecondary,
                                    )
                                }
                                Switch(
                                    checked = todayWidgetShowCompleted,
                                    onCheckedChange = onToggleShowCompleted,
                                )
                            }
                        }
                    }
                }
            }

            item { Spacer(modifier = Modifier.height(24.dp)) }
        }
    }
}
