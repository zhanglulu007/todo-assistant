package com.todoassistant.widget

import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.compose.runtime.Composable
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.glance.GlanceId
import androidx.glance.GlanceModifier
import androidx.glance.GlanceTheme
import androidx.glance.action.ActionParameters
import androidx.glance.action.actionParametersOf
import androidx.glance.action.clickable
import androidx.glance.appwidget.GlanceAppWidget
import androidx.glance.appwidget.action.ActionCallback
import androidx.glance.appwidget.action.actionRunCallback
import androidx.glance.appwidget.action.actionStartActivity
import androidx.glance.appwidget.cornerRadius
import androidx.glance.appwidget.provideContent
import androidx.glance.background
import androidx.glance.layout.Alignment
import androidx.glance.layout.Box
import androidx.glance.layout.Column
import androidx.glance.layout.Row
import androidx.glance.layout.Spacer
import androidx.glance.layout.fillMaxSize
import androidx.glance.layout.fillMaxWidth
import androidx.glance.layout.height
import androidx.glance.layout.padding
import androidx.glance.layout.width
import androidx.glance.text.FontWeight
import androidx.glance.text.Text
import androidx.glance.text.TextStyle
import com.todoassistant.MainActivity
import com.todoassistant.domain.OccurrenceWithTask
import com.todoassistant.domain.Task
import com.todoassistant.ui.components.TodoFormatting
import dagger.hilt.android.EntryPointAccessors
import kotlinx.coroutines.withTimeoutOrNull

class TimerShortcutsWidget : GlanceAppWidget() {

    override suspend fun provideGlance(context: Context, id: GlanceId) {
        val entryPoint = EntryPointAccessors.fromApplication(
            context.applicationContext,
            WidgetEntryPoint::class.java,
        )
        val repo = entryPoint.todoRepository()
        val activeTimers = runCatching { repo.getActiveTimersSnapshot() }.getOrDefault(emptyList())
        val templates = runCatching { repo.getTimerTemplatesSnapshot().take(4) }.getOrDefault(emptyList())
        val openTimerTabIntent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(MainActivity.EXTRA_OPEN_TAB, MainActivity.TAB_TIMER)
        }

        provideContent {
            GlanceTheme {
                TimerShortcutsWidgetContent(
                    activeTimers = activeTimers,
                    templates = templates,
                    openTimerTabIntent = openTimerTabIntent,
                )
            }
        }
    }
}

@Composable
private fun TimerShortcutsWidgetContent(
    activeTimers: List<OccurrenceWithTask>,
    templates: List<Task>,
    openTimerTabIntent: Intent,
) {
    val activeTaskIds = activeTimers.map { it.task.id }.toSet()

    Column(
        modifier = GlanceModifier
            .fillMaxSize()
            .background(GlanceTheme.colors.surface)
            .cornerRadius(22.dp)
            .padding(14.dp),
    ) {
        Row(
            modifier = GlanceModifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "一键计时",
                style = TextStyle(
                    color = GlanceTheme.colors.onSurface,
                    fontSize = 16.sp,
                    fontWeight = FontWeight.Bold,
                ),
                modifier = GlanceModifier
                    .defaultWeight()
                    .clickable(actionStartActivity(openTimerTabIntent)),
                maxLines = 1,
            )

            Box(
                modifier = GlanceModifier
                    .background(GlanceTheme.colors.primary)
                    .cornerRadius(12.dp)
                    .clickable(actionStartActivity(openTimerTabIntent))
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = "+",
                    style = TextStyle(
                        color = GlanceTheme.colors.onPrimary,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Bold,
                    ),
                )
            }
        }

        if (activeTimers.isNotEmpty()) {
            Spacer(modifier = GlanceModifier.height(8.dp))
            val primary = activeTimers.first()
            val extraCount = activeTimers.size - 1
            val dueAtMs = primary.occurrence.snoozeUntilMs ?: primary.occurrence.scheduledAtMs
            val bannerTitle = if (extraCount > 0) {
                "${primary.task.title} (+$extraCount)"
            } else {
                primary.task.title
            }
            val bannerSub = if (dueAtMs != null) {
                "进行中 · 预计 ${TodoFormatting.formatEpochTime(dueAtMs)} 结束"
            } else {
                "计时进行中"
            }

            Row(
                modifier = GlanceModifier
                    .fillMaxWidth()
                    .background(GlanceTheme.colors.tertiaryContainer)
                    .cornerRadius(14.dp)
                    .padding(horizontal = 12.dp, vertical = 9.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(
                    modifier = GlanceModifier
                        .defaultWeight()
                        .clickable(actionStartActivity(openTimerTabIntent)),
                ) {
                    Text(
                        text = bannerTitle,
                        style = TextStyle(
                            color = GlanceTheme.colors.onTertiaryContainer,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Bold,
                        ),
                        maxLines = 1,
                    )
                    Text(
                        text = bannerSub,
                        style = TextStyle(
                            color = GlanceTheme.colors.onTertiaryContainer,
                            fontSize = 11.sp,
                        ),
                        maxLines = 1,
                    )
                }

                Spacer(modifier = GlanceModifier.width(8.dp))

                Box(
                    modifier = GlanceModifier
                        .background(GlanceTheme.colors.primary)
                        .cornerRadius(10.dp)
                        .clickable(
                            actionRunCallback<CompleteOccurrenceWidgetAction>(
                                actionParametersOf(
                                    CompleteOccurrenceWidgetAction.KEY_OCCURRENCE_ID to primary.occurrence.id,
                                ),
                            ),
                        )
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = "完成",
                        style = TextStyle(
                            color = GlanceTheme.colors.onPrimary,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold,
                        ),
                    )
                }
            }
        }

        Spacer(modifier = GlanceModifier.height(8.dp))

        if (templates.isEmpty()) {
            Box(
                modifier = GlanceModifier
                    .fillMaxSize()
                    .background(GlanceTheme.colors.surfaceVariant)
                    .cornerRadius(16.dp)
                    .clickable(actionStartActivity(openTimerTabIntent))
                    .padding(14.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = "暂无计时模板 · 点击 + 新建",
                    style = TextStyle(
                        color = GlanceTheme.colors.onSurfaceVariant,
                        fontSize = 12.sp,
                    ),
                )
            }
        } else {
            val rows = templates.chunked(2)
            Column(modifier = GlanceModifier.fillMaxWidth()) {
                rows.forEachIndexed { rowIdx, rowTemplates ->
                    if (rowIdx > 0) {
                        Spacer(modifier = GlanceModifier.height(6.dp))
                    }
                    Row(modifier = GlanceModifier.fillMaxWidth()) {
                        rowTemplates.forEachIndexed { colIdx, tpl ->
                            if (colIdx > 0) {
                                Spacer(modifier = GlanceModifier.width(6.dp))
                            }
                            val isRunning = tpl.id in activeTaskIds
                            Column(
                                modifier = GlanceModifier
                                    .defaultWeight()
                                    .background(
                                        if (isRunning) {
                                            GlanceTheme.colors.primaryContainer
                                        } else {
                                            GlanceTheme.colors.secondaryContainer
                                        },
                                    )
                                    .cornerRadius(14.dp)
                                    .clickable(
                                        actionRunCallback<StartTimerWidgetAction>(
                                            actionParametersOf(StartTimerWidgetAction.KEY_TASK_ID to tpl.id),
                                        ),
                                    )
                                    .padding(horizontal = 12.dp, vertical = 10.dp),
                            ) {
                                Text(
                                    text = tpl.title,
                                    style = TextStyle(
                                        color = if (isRunning) {
                                            GlanceTheme.colors.onPrimaryContainer
                                        } else {
                                            GlanceTheme.colors.onSecondaryContainer
                                        },
                                        fontSize = 13.sp,
                                        fontWeight = FontWeight.Bold,
                                    ),
                                    maxLines = 1,
                                )
                                Text(
                                    text = if (isRunning) {
                                        "● 进行中 · ${tpl.timerMinutes ?: 1} 分钟"
                                    } else {
                                        "${tpl.timerMinutes ?: 1} 分钟 · 点击启动"
                                    },
                                    style = TextStyle(
                                        color = if (isRunning) {
                                            GlanceTheme.colors.onPrimaryContainer
                                        } else {
                                            GlanceTheme.colors.onSecondaryContainer
                                        },
                                        fontSize = 11.sp,
                                    ),
                                    maxLines = 1,
                                )
                            }
                        }
                        if (rowTemplates.size == 1) {
                            Spacer(modifier = GlanceModifier.width(6.dp))
                            Spacer(modifier = GlanceModifier.defaultWeight())
                        }
                    }
                }
            }
        }
    }
}

class StartTimerWidgetAction : ActionCallback {
    override suspend fun onAction(
        context: Context,
        glanceId: GlanceId,
        parameters: ActionParameters,
    ) {
        val taskId = parameters[KEY_TASK_ID].orEmpty()
        if (taskId.isBlank()) return

        val entryPoint = EntryPointAccessors.fromApplication(
            context.applicationContext,
            WidgetEntryPoint::class.java,
        )
        runCatching {
            val started = entryPoint.todoRepository().startTimer(taskId)
            if (started != null) {
                entryPoint.timerLiveUpdateController().syncLiveTimerState()
                entryPoint.widgetUpdater().updateAllWidgets()
                val syncEngine = entryPoint.syncEngine()
                if (syncEngine.isPaired()) {
                    withTimeoutOrNull(4_000L) {
                        syncEngine.syncNow("widget_start_timer")
                    }
                }
            }
        }.onFailure { err ->
            Log.e(TAG, "WIDGET_START_TIMER_ERROR taskId=$taskId err=${err.message}", err)
        }
    }

    companion object {
        private const val TAG = "TodoWidgets"
        val KEY_TASK_ID = ActionParameters.Key<String>("task_id")
    }
}
