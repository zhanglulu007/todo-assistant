package com.todoassistant.widget

import android.content.Context
import android.util.Log
import androidx.compose.runtime.Composable
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.glance.GlanceId
import androidx.glance.GlanceModifier
import androidx.glance.GlanceTheme
import androidx.glance.action.ActionParameters
import androidx.glance.action.actionParametersOf
import androidx.glance.action.actionStartActivity
import androidx.glance.action.clickable
import androidx.glance.appwidget.GlanceAppWidget
import androidx.glance.appwidget.action.ActionCallback
import androidx.glance.appwidget.action.actionRunCallback
import androidx.glance.appwidget.cornerRadius
import androidx.glance.appwidget.lazy.LazyColumn
import androidx.glance.appwidget.lazy.itemsIndexed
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
import com.todoassistant.data.TodayWidgetSnapshot
import com.todoassistant.domain.OccurrenceState
import com.todoassistant.domain.OccurrenceWithTask
import com.todoassistant.domain.TriggerType
import com.todoassistant.ui.components.TodoFormatting
import com.todoassistant.ui.quickadd.QuickAddActivity
import dagger.hilt.android.EntryPointAccessors
import kotlinx.coroutines.withTimeoutOrNull
import java.time.Instant
import java.time.ZoneId

class TodayTasksWidget : GlanceAppWidget() {

    override suspend fun provideGlance(context: Context, id: GlanceId) {
        val entryPoint = EntryPointAccessors.fromApplication(
            context.applicationContext,
            WidgetEntryPoint::class.java,
        )
        val nowMs = System.currentTimeMillis()
        val zoneId = ZoneId.systemDefault()
        val today = Instant.ofEpochMilli(nowMs).atZone(zoneId).toLocalDate()
        val snapshot = runCatching {
            entryPoint.todoRepository().getTodayWidgetSnapshot(nowMs, zoneId)
        }.getOrDefault(TodayWidgetSnapshot())

        val solarHeader = TodoFormatting.formatSolarHeader(today)
        val lunarHeader = TodoFormatting.formatLunarHeader(today)

        provideContent {
            GlanceTheme {
                TodayTasksWidgetContent(
                    solarHeader = solarHeader,
                    lunarHeader = lunarHeader,
                    snapshot = snapshot,
                    zoneId = zoneId,
                )
            }
        }
    }
}

@Composable
private fun TodayTasksWidgetContent(
    solarHeader: String,
    lunarHeader: String,
    snapshot: TodayWidgetSnapshot,
    zoneId: ZoneId,
) {
    Column(
        modifier = GlanceModifier
            .fillMaxSize()
            .background(GlanceTheme.colors.surface)
            .cornerRadius(22.dp)
            .padding(14.dp),
    ) {
        // Header Row
        Row(
            modifier = GlanceModifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(
                modifier = GlanceModifier
                    .defaultWeight()
                    .clickable(actionStartActivity<MainActivity>()),
            ) {
                Text(
                    text = solarHeader,
                    style = TextStyle(
                        color = GlanceTheme.colors.onSurface,
                        fontSize = 16.sp,
                        fontWeight = FontWeight.Bold,
                    ),
                    maxLines = 1,
                )
                val subLine = buildString {
                    if (lunarHeader.isNotBlank()) {
                        append(lunarHeader)
                        append(" · ")
                    }
                    when {
                        snapshot.overdueCount > 0 -> append("逾期 ${snapshot.overdueCount} · 今日 ${snapshot.todayPendingCount}")
                        snapshot.totalAttentionCount > 0 -> append("待处理 ${snapshot.totalAttentionCount} 项")
                        else -> append("今日全部清空")
                    }
                }
                Text(
                    text = subLine,
                    style = TextStyle(
                        color = GlanceTheme.colors.onSurfaceVariant,
                        fontSize = 11.sp,
                    ),
                    maxLines = 1,
                )
            }

            // Refresh button
            Box(
                modifier = GlanceModifier
                    .background(GlanceTheme.colors.secondaryContainer)
                    .cornerRadius(12.dp)
                    .clickable(actionRunCallback<RefreshTodayWidgetAction>())
                    .padding(horizontal = 10.dp, vertical = 8.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = "刷新",
                    style = TextStyle(
                        color = GlanceTheme.colors.onSecondaryContainer,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Medium,
                    ),
                )
            }

            Spacer(modifier = GlanceModifier.width(6.dp))

            // Quick Add button
            Box(
                modifier = GlanceModifier
                    .background(GlanceTheme.colors.primary)
                    .cornerRadius(12.dp)
                    .clickable(actionStartActivity<QuickAddActivity>())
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

        Spacer(modifier = GlanceModifier.height(10.dp))

        if (snapshot.items.isEmpty()) {
            Box(
                modifier = GlanceModifier
                    .fillMaxSize()
                    .background(GlanceTheme.colors.surfaceVariant)
                    .cornerRadius(16.dp)
                    .clickable(actionStartActivity<MainActivity>())
                    .padding(14.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = "今日暂无待办 · 点击 + 快速添加",
                    style = TextStyle(
                        color = GlanceTheme.colors.onSurfaceVariant,
                        fontSize = 12.sp,
                    ),
                )
            }
        } else {
            LazyColumn(modifier = GlanceModifier.fillMaxSize()) {
                itemsIndexed(snapshot.items) { index, item ->
                    Column(modifier = GlanceModifier.fillMaxWidth()) {
                        if (index > 0) {
                            Spacer(modifier = GlanceModifier.height(6.dp))
                        }
                        TodayWidgetItemRow(item = item, zoneId = zoneId)
                    }
                }
            }
        }
    }
}

@Composable
private fun TodayWidgetItemRow(
    item: OccurrenceWithTask,
    zoneId: ZoneId,
) {
    val occ = item.occurrence
    val task = item.task
    val isTimer = task.triggerType == TriggerType.TIMER
    val isUrgent = occ.state == OccurrenceState.MISSED || occ.state == OccurrenceState.FIRED

    val rowBg = when {
        isTimer -> GlanceTheme.colors.tertiaryContainer
        isUrgent -> GlanceTheme.colors.errorContainer
        else -> GlanceTheme.colors.surfaceVariant
    }
    val titleColor = when {
        isTimer -> GlanceTheme.colors.onTertiaryContainer
        isUrgent -> GlanceTheme.colors.onErrorContainer
        else -> GlanceTheme.colors.onSurface
    }
    val subtitleColor = when {
        isTimer -> GlanceTheme.colors.onTertiaryContainer
        isUrgent -> GlanceTheme.colors.onErrorContainer
        else -> GlanceTheme.colors.onSurfaceVariant
    }

    val effectiveTimeMs = occ.snoozeUntilMs ?: occ.scheduledAtMs
    val subtitle = buildString {
        when {
            isTimer -> append("计时中")
            occ.state == OccurrenceState.MISSED -> append("已错过")
            occ.state == OccurrenceState.FIRED -> append("待确认")
            occ.state == OccurrenceState.SNOOZED -> append("稍后")
        }
        if (effectiveTimeMs != null) {
            if (isNotEmpty()) append(" · ")
            append(TodoFormatting.formatEpochDateTime(effectiveTimeMs, zoneId))
        }
    }

    Row(
        modifier = GlanceModifier
            .fillMaxWidth()
            .background(rowBg)
            .cornerRadius(14.dp)
            .padding(horizontal = 12.dp, vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(
            modifier = GlanceModifier
                .defaultWeight()
                .clickable(actionStartActivity<MainActivity>()),
        ) {
            Text(
                text = task.title,
                style = TextStyle(
                    color = titleColor,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Medium,
                ),
                maxLines = 1,
            )
            if (subtitle.isNotBlank()) {
                Text(
                    text = subtitle,
                    style = TextStyle(
                        color = subtitleColor,
                        fontSize = 11.sp,
                    ),
                    maxLines = 1,
                )
            }
        }

        Spacer(modifier = GlanceModifier.width(8.dp))

        Box(
            modifier = GlanceModifier
                .background(GlanceTheme.colors.primaryContainer)
                .cornerRadius(10.dp)
                .clickable(
                    actionRunCallback<CompleteOccurrenceWidgetAction>(
                        actionParametersOf(CompleteOccurrenceWidgetAction.KEY_OCCURRENCE_ID to occ.id),
                    ),
                )
                .padding(horizontal = 12.dp, vertical = 8.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = "完成",
                style = TextStyle(
                    color = GlanceTheme.colors.onPrimaryContainer,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold,
                ),
            )
        }
    }
}

class CompleteOccurrenceWidgetAction : ActionCallback {
    override suspend fun onAction(
        context: Context,
        glanceId: GlanceId,
        parameters: ActionParameters,
    ) {
        val occId = parameters[KEY_OCCURRENCE_ID].orEmpty()
        if (occId.isBlank()) return

        val entryPoint = EntryPointAccessors.fromApplication(
            context.applicationContext,
            WidgetEntryPoint::class.java,
        )
        runCatching {
            entryPoint.todoRepository().markDone(occId)
            entryPoint.timerLiveUpdateController().syncLiveTimerState()
            entryPoint.widgetUpdater().updateAllWidgets()
            val syncEngine = entryPoint.syncEngine()
            if (syncEngine.isPaired()) {
                withTimeoutOrNull(4_000L) {
                    syncEngine.syncNow("widget_done")
                }
            }
        }.onFailure { err ->
            Log.e(TAG, "WIDGET_COMPLETE_ERROR occId=$occId err=${err.message}", err)
        }
    }

    companion object {
        private const val TAG = "TodoWidgets"
        val KEY_OCCURRENCE_ID = ActionParameters.Key<String>("occurrence_id")
    }
}

class RefreshTodayWidgetAction : ActionCallback {
    override suspend fun onAction(
        context: Context,
        glanceId: GlanceId,
        parameters: ActionParameters,
    ) {
        val entryPoint = EntryPointAccessors.fromApplication(
            context.applicationContext,
            WidgetEntryPoint::class.java,
        )
        entryPoint.widgetUpdater().updateAllWidgets()
    }
}
