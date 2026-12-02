package com.todoassistant.widget

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.UserManager
import android.util.Log
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.glance.GlanceId
import androidx.glance.GlanceModifier
import androidx.glance.GlanceTheme
import androidx.glance.LocalContext
import androidx.glance.LocalSize
import androidx.glance.action.ActionParameters
import androidx.glance.action.actionParametersOf
import androidx.glance.action.clickable
import androidx.glance.appwidget.GlanceAppWidget
import androidx.glance.appwidget.SizeMode
import androidx.glance.appwidget.action.ActionCallback
import androidx.glance.appwidget.action.actionRunCallback
import androidx.glance.appwidget.action.actionStartActivity
import androidx.glance.appwidget.appWidgetBackground
import androidx.glance.appwidget.cornerRadius
import androidx.glance.appwidget.provideContent
import androidx.glance.background
import androidx.glance.layout.Alignment
import androidx.glance.layout.Box
import androidx.glance.layout.Column
import androidx.glance.layout.Row
import androidx.glance.layout.Spacer
import androidx.glance.layout.fillMaxHeight
import androidx.glance.layout.fillMaxSize
import androidx.glance.layout.fillMaxWidth
import androidx.glance.layout.height
import androidx.glance.layout.padding
import androidx.glance.layout.width
import androidx.glance.text.FontWeight
import androidx.glance.text.Text
import androidx.glance.text.TextStyle
import com.todoassistant.MainActivity
import com.todoassistant.data.TimerWidgetSnapshot
import com.todoassistant.domain.OccurrenceWithTask
import com.todoassistant.domain.Task
import com.todoassistant.ui.components.TodoFormatting
import com.todoassistant.ui.quickadd.QuickAddActivity
import dagger.hilt.android.EntryPointAccessors
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import java.time.ZoneId

/**
 * v1.1 Glance 1.2 Timer Widget (`01-系统集成界面设计.md` §8).
 * - Responsive across 2×1 / 2×2 / 4×1 / 4×2.
 * - Live ticking Chronometer (countdown in running state, red count-up in overtime state).
 * - Idle state shows user-configured or recently-used templates + "＋ 自定义".
 * - Keeps existing `TimerShortcutsWidgetReceiver` entry point so placed widgets upgrade seamlessly.
 */
class TimerWidget : GlanceAppWidget() {

    override val sizeMode: SizeMode = SizeMode.Responsive(
        setOf(SIZE_2X1, SIZE_2X2, SIZE_4X1, SIZE_4X2),
    )

    override suspend fun provideGlance(context: Context, id: GlanceId) {
        val userUnlocked = context.getSystemService(UserManager::class.java)?.isUserUnlocked == true
        if (!userUnlocked) {
            provideContent {
                GlanceTheme(colors = TodoGlanceColors.glanceThemeColors) {
                    Box(
                        modifier = GlanceModifier
                            .fillMaxSize()
                            .appWidgetBackground()
                            .background(TodoGlanceColors.surface)
                            .cornerRadius(android.R.dimen.system_app_widget_background_radius)
                            .padding(12.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = "解锁后显示计时",
                            style = TextStyle(color = TodoGlanceColors.textSecondary, fontSize = 12.sp),
                        )
                    }
                }
            }
            return
        }

        val entryPoint = EntryPointAccessors.fromApplication(
            context.applicationContext,
            WidgetEntryPoint::class.java,
        )
        val repo = entryPoint.todoRepository()
        val prefsRepo = entryPoint.preferencesRepository()
        val widgetUpdater = entryPoint.widgetUpdater()

        // P1-2: Preload initial snapshot before provideContent so timer actions never flash blank/idle.
        val initialSnapshot = runCatching { repo.observeTimerWidgetSnapshot().first() }.getOrNull()
        val initialConfiguredIds = runCatching { prefsRepo.timerWidgetSelectedTemplateIdsFlow.first() }.getOrDefault(emptyList())

        provideContent {
            val refreshTickMs by widgetUpdater.refreshTickFlow.collectAsState()
            val snapshotFlow = remember { repo.observeTimerWidgetSnapshot() }
            val configuredIdsFlow = remember { prefsRepo.timerWidgetSelectedTemplateIdsFlow }
            val snapshot by snapshotFlow.collectAsState(initial = initialSnapshot)
            val configuredIds by configuredIdsFlow.collectAsState(initial = initialConfiguredIds)

            GlanceTheme(colors = TodoGlanceColors.glanceThemeColors) {
                val snap = snapshot ?: TimerWidgetSnapshot()
                TimerWidgetContent(
                    snapshot = snap,
                    configuredIds = configuredIds,
                    refreshTickMs = refreshTickMs,
                )
            }
        }
    }

    override suspend fun providePreview(context: Context, widgetCategory: Int) {
        provideContent {
            GlanceTheme(colors = TodoGlanceColors.glanceThemeColors) {
                TimerWidgetStaticPreview()
            }
        }
    }

    companion object {
        val SIZE_2X1 = DpSize(110.dp, 48.dp)
        val SIZE_2X2 = DpSize(110.dp, 110.dp)
        val SIZE_4X1 = DpSize(250.dp, 48.dp)
        val SIZE_4X2 = DpSize(250.dp, 110.dp)
    }
}

@Composable
private fun TimerWidgetContent(
    snapshot: TimerWidgetSnapshot,
    configuredIds: List<String>,
    refreshTickMs: Long = 0L,
) {
    val size = LocalSize.current
    val context = LocalContext.current
    val isSingleRow = size.height < 90.dp
    val isWide = size.width >= 200.dp
    val nowMs = maxOf(
        snapshot.generatedAtMs.takeIf { it > 0L } ?: 0L,
        refreshTickMs.takeIf { it > 0L } ?: System.currentTimeMillis(),
    )
    val zoneId = ZoneId.systemDefault()

    val openTimerTabIntent = Intent(
        Intent.ACTION_VIEW,
        Uri.parse("todoassistant://tab/timer"),
        context,
        MainActivity::class.java,
    ).apply {
        flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
    }
    val openCustomTimerIntent = Intent(context, QuickAddActivity::class.java).apply {
        flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        putExtra(QuickAddActivity.EXTRA_INITIAL_MODE, QuickAddActivity.MODE_TIMER)
    }

    val orderedTemplates = orderTemplatesForWidget(snapshot, configuredIds)
    val primaryActive = snapshot.activeTimers.firstOrNull()

    if (primaryActive != null) {
        ActiveTimerWidgetCard(
            primary = primaryActive,
            extraCount = (snapshot.activeTimers.size - 1).coerceAtLeast(0),
            nowMs = nowMs,
            zoneId = zoneId,
            isSingleRow = isSingleRow,
            isWide = isWide,
            openTimerTabIntent = openTimerTabIntent,
        )
    } else {
        IdleTimerTemplatesCard(
            templates = orderedTemplates,
            isSingleRow = isSingleRow,
            isWide = isWide,
            openTimerTabIntent = openTimerTabIntent,
            openCustomTimerIntent = openCustomTimerIntent,
        )
    }
}

private fun orderTemplatesForWidget(
    snapshot: TimerWidgetSnapshot,
    configuredIds: List<String>,
): List<Task> {
    if (snapshot.templates.isEmpty()) return emptyList()
    val byId = snapshot.templates.associateBy { it.id }
    val configured = configuredIds.mapNotNull { byId[it] }
    val remaining = snapshot.templates
        .filter { it.id !in configuredIds.toSet() }
        .sortedWith(
            compareByDescending<Task> { snapshot.templateMeta[it.id]?.lastUsedAtMs ?: 0L }
                .thenBy { snapshot.templateMeta[it.id]?.sortOrder ?: Int.MAX_VALUE }
                .thenBy { it.title },
        )
    return configured + remaining
}

@Composable
private fun ActiveTimerWidgetCard(
    primary: OccurrenceWithTask,
    extraCount: Int,
    nowMs: Long,
    zoneId: ZoneId,
    isSingleRow: Boolean,
    isWide: Boolean,
    openTimerTabIntent: Intent,
) {
    val context = LocalContext.current
    val dueMs = primary.occurrence.snoozeUntilMs ?: primary.occurrence.scheduledAtMs ?: nowMs
    val isOvertime = dueMs <= nowMs
    val endTimeLabel = TodoFormatting.formatEpochTime(dueMs, zoneId)
    val accentBg = if (isOvertime) TodoGlanceColors.dangerContainer else TodoGlanceColors.surface
    val statusTint = if (isOvertime) TodoGlanceColors.danger else TodoGlanceColors.warning

    if (isSingleRow) {
        Row(
            modifier = GlanceModifier
                .fillMaxSize()
                .appWidgetBackground()
                .background(accentBg)
                .cornerRadius(android.R.dimen.system_app_widget_background_radius)
                .padding(horizontal = 12.dp, vertical = 8.dp)
                .clickable(actionStartActivity(openTimerTabIntent)),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = GlanceModifier.defaultWeight()) {
                Text(
                    text = primary.task.title,
                    style = TextStyle(
                        color = TodoGlanceColors.textPrimary,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Bold,
                    ),
                    maxLines = 1,
                )
                WidgetChronometerView(
                    context = context,
                    dueMs = dueMs,
                    nowMs = nowMs,
                    isCountDown = !isOvertime,
                    large = false,
                )
            }
            if (isWide && !isOvertime) {
                Box(
                    modifier = GlanceModifier
                        .background(TodoGlanceColors.surfaceMuted)
                        .cornerRadius(10.dp)
                        .clickable(
                            actionRunCallback<SnoozeTimerWidgetAction>(
                                actionParametersOf(SnoozeTimerWidgetAction.KEY_OCCURRENCE_ID to primary.occurrence.id),
                            ),
                        )
                        .padding(horizontal = 10.dp, vertical = 6.dp),
                ) {
                    Text(
                        text = "+10分",
                        style = TextStyle(color = TodoGlanceColors.textPrimary, fontSize = 11.sp, fontWeight = FontWeight.Medium),
                    )
                }
                Spacer(modifier = GlanceModifier.width(6.dp))
            }
            Box(
                modifier = GlanceModifier
                    .background(if (isOvertime) TodoGlanceColors.danger else TodoGlanceColors.accent)
                    .cornerRadius(10.dp)
                    .clickable(
                        actionRunCallback<CompleteTimerWidgetAction>(
                            actionParametersOf(CompleteTimerWidgetAction.KEY_OCCURRENCE_ID to primary.occurrence.id),
                        ),
                    )
                    .padding(horizontal = 10.dp, vertical = 6.dp),
            ) {
                Text(
                    text = "完成",
                    style = TextStyle(color = TodoGlanceColors.onAccent, fontSize = 11.sp, fontWeight = FontWeight.Bold),
                )
            }
        }
        return
    }

    // 2×2 or 4×2 Running Card
    Column(
        modifier = GlanceModifier
            .fillMaxSize()
            .appWidgetBackground()
            .background(accentBg)
            .cornerRadius(android.R.dimen.system_app_widget_background_radius)
            .padding(14.dp),
    ) {
        Row(
            modifier = GlanceModifier
                .fillMaxWidth()
                .clickable(actionStartActivity(openTimerTabIntent)),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = GlanceModifier.defaultWeight()) {
                Text(
                    text = primary.task.title,
                    style = TextStyle(
                        color = TodoGlanceColors.textPrimary,
                        fontSize = 15.sp,
                        fontWeight = FontWeight.Bold,
                    ),
                    maxLines = 1,
                )
                Text(
                    text = if (isOvertime) "已到点 · 请确认完成" else "至 $endTimeLabel 结束",
                    style = TextStyle(
                        color = statusTint,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Medium,
                    ),
                    maxLines = 1,
                )
            }
            if (extraCount > 0) {
                Box(
                    modifier = GlanceModifier
                        .background(TodoGlanceColors.warningContainer)
                        .cornerRadius(8.dp)
                        .padding(horizontal = 7.dp, vertical = 3.dp),
                ) {
                    Text(
                        text = "+$extraCount 个 ›",
                        style = TextStyle(
                            color = TodoGlanceColors.warning,
                            fontSize = 10.sp,
                            fontWeight = FontWeight.Bold,
                        ),
                    )
                }
            }
        }

        Spacer(modifier = GlanceModifier.height(6.dp))

        Box(
            modifier = GlanceModifier
                .defaultWeight()
                .fillMaxWidth()
                .clickable(actionStartActivity(openTimerTabIntent)),
            contentAlignment = Alignment.CenterStart,
        ) {
            WidgetChronometerView(
                context = context,
                dueMs = dueMs,
                nowMs = nowMs,
                isCountDown = !isOvertime,
                large = true,
            )
        }

        Row(
            modifier = GlanceModifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (!isOvertime) {
                Box(
                    modifier = GlanceModifier
                        .defaultWeight()
                        .background(TodoGlanceColors.surfaceMuted)
                        .cornerRadius(10.dp)
                        .clickable(
                            actionRunCallback<SnoozeTimerWidgetAction>(
                                actionParametersOf(SnoozeTimerWidgetAction.KEY_OCCURRENCE_ID to primary.occurrence.id),
                            ),
                        )
                        .padding(vertical = 7.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = "+10 分",
                        style = TextStyle(
                            color = TodoGlanceColors.textPrimary,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Medium,
                        ),
                    )
                }
                Spacer(modifier = GlanceModifier.width(8.dp))
            }
            Box(
                modifier = GlanceModifier
                    .defaultWeight()
                    .background(if (isOvertime) TodoGlanceColors.danger else TodoGlanceColors.accent)
                    .cornerRadius(10.dp)
                    .clickable(
                        actionRunCallback<CompleteTimerWidgetAction>(
                            actionParametersOf(CompleteTimerWidgetAction.KEY_OCCURRENCE_ID to primary.occurrence.id),
                        ),
                    )
                    .padding(vertical = 7.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = "完成",
                    style = TextStyle(
                        color = TodoGlanceColors.onAccent,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Bold,
                    ),
                )
            }
        }
    }
}

@Composable
private fun IdleTimerTemplatesCard(
    templates: List<Task>,
    isSingleRow: Boolean,
    isWide: Boolean,
    openTimerTabIntent: Intent,
    openCustomTimerIntent: Intent,
) {
    if (isSingleRow) {
        val visible = templates.take(if (isWide) 3 else 1)
        Row(
            modifier = GlanceModifier
                .fillMaxSize()
                .appWidgetBackground()
                .background(TodoGlanceColors.surface)
                .cornerRadius(android.R.dimen.system_app_widget_background_radius)
                .padding(horizontal = 10.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (visible.isEmpty()) {
                Box(
                    modifier = GlanceModifier
                        .fillMaxSize()
                        .background(TodoGlanceColors.accentContainer)
                        .cornerRadius(12.dp)
                        .clickable(actionStartActivity(openCustomTimerIntent)),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = "+ 开始倒计时",
                        style = TextStyle(color = TodoGlanceColors.accent, fontSize = 12.sp, fontWeight = FontWeight.Bold),
                    )
                }
            } else {
                visible.forEachIndexed { idx, task ->
                    if (idx > 0) Spacer(modifier = GlanceModifier.width(6.dp))
                    Box(
                        modifier = GlanceModifier
                            .defaultWeight()
                            .background(TodoGlanceColors.surfaceMuted)
                            .cornerRadius(10.dp)
                            .clickable(
                                actionRunCallback<StartTimerWidgetAction>(
                                    actionParametersOf(StartTimerWidgetAction.KEY_TASK_ID to task.id),
                                ),
                            )
                            .padding(horizontal = 8.dp, vertical = 6.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = "${task.title} ${task.timerMinutes ?: 1}分",
                            style = TextStyle(
                                color = TodoGlanceColors.textPrimary,
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Medium,
                            ),
                            maxLines = 1,
                        )
                    }
                }
                if (isWide) {
                    Spacer(modifier = GlanceModifier.width(6.dp))
                    Box(
                        modifier = GlanceModifier
                            .background(TodoGlanceColors.accentContainer)
                            .cornerRadius(10.dp)
                            .clickable(actionStartActivity(openCustomTimerIntent))
                            .padding(horizontal = 10.dp, vertical = 6.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = "+ 自定义",
                            style = TextStyle(color = TodoGlanceColors.accent, fontSize = 12.sp, fontWeight = FontWeight.Bold),
                            maxLines = 1,
                        )
                    }
                }
            }
        }
        return
    }

    // 2×2 or 4×2 Template Grid (P1-6: balanced rows with defaultWeight().fillMaxHeight() & no duplicate "自定义")
    val includeCustomSlotInGrid = templates.size == 3
    Column(
        modifier = GlanceModifier
            .fillMaxSize()
            .appWidgetBackground()
            .background(TodoGlanceColors.surface)
            .cornerRadius(android.R.dimen.system_app_widget_background_radius)
            .padding(12.dp),
    ) {
        Row(
            modifier = GlanceModifier
                .fillMaxWidth()
                .clickable(actionStartActivity(openTimerTabIntent)),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "一键计时",
                style = TextStyle(
                    color = TodoGlanceColors.textPrimary,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Bold,
                ),
                modifier = GlanceModifier.defaultWeight(),
                maxLines = 1,
            )
            if (!includeCustomSlotInGrid) {
                Text(
                    text = "自定义 ›",
                    style = TextStyle(
                        color = TodoGlanceColors.accent,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Medium,
                    ),
                    modifier = GlanceModifier.clickable(actionStartActivity(openCustomTimerIntent)),
                )
            }
        }

        Spacer(modifier = GlanceModifier.height(8.dp))

        if (templates.isEmpty()) {
            Box(
                modifier = GlanceModifier
                    .defaultWeight()
                    .fillMaxWidth()
                    .background(TodoGlanceColors.surfaceMuted)
                    .cornerRadius(12.dp)
                    .clickable(actionStartActivity(openCustomTimerIntent)),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = "＋ 自定义临时倒计时",
                    style = TextStyle(
                        color = TodoGlanceColors.accent,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Bold,
                    ),
                )
            }
        } else {
            val slots: List<Task?> = when {
                templates.size <= 2 -> templates
                templates.size == 3 -> templates + listOf(null)
                else -> templates.take(4)
            }
            val row1 = slots.take(2)
            val row2 = slots.drop(2)

            Row(modifier = GlanceModifier.defaultWeight().fillMaxWidth()) {
                row1.forEachIndexed { idx, task ->
                    if (idx > 0) Spacer(modifier = GlanceModifier.width(6.dp))
                    TemplateGridTile(
                        task = task,
                        openCustomTimerIntent = openCustomTimerIntent,
                        modifier = GlanceModifier.defaultWeight().fillMaxHeight(),
                    )
                }
            }
            if (row2.isNotEmpty()) {
                Spacer(modifier = GlanceModifier.height(6.dp))
                Row(modifier = GlanceModifier.defaultWeight().fillMaxWidth()) {
                    row2.forEachIndexed { idx, task ->
                        if (idx > 0) Spacer(modifier = GlanceModifier.width(6.dp))
                        TemplateGridTile(
                            task = task,
                            openCustomTimerIntent = openCustomTimerIntent,
                            modifier = GlanceModifier.defaultWeight().fillMaxHeight(),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun TemplateGridTile(
    task: Task?,
    openCustomTimerIntent: Intent,
    modifier: GlanceModifier,
) {
    if (task == null) {
        Box(
            modifier = modifier
                .background(TodoGlanceColors.accentContainer)
                .cornerRadius(12.dp)
                .clickable(actionStartActivity(openCustomTimerIntent))
                .padding(8.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = "＋ 自定义",
                style = TextStyle(
                    color = TodoGlanceColors.accent,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Bold,
                ),
                maxLines = 1,
            )
        }
        return
    }

    Column(
        modifier = modifier
            .background(TodoGlanceColors.surfaceMuted)
            .cornerRadius(12.dp)
            .clickable(
                actionRunCallback<StartTimerWidgetAction>(
                    actionParametersOf(StartTimerWidgetAction.KEY_TASK_ID to task.id),
                ),
            )
            .padding(horizontal = 10.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = task.title,
            style = TextStyle(
                color = TodoGlanceColors.textPrimary,
                fontSize = 12.sp,
                fontWeight = FontWeight.Medium,
            ),
            maxLines = 1,
        )
        Text(
            text = "${task.timerMinutes ?: 1} 分钟",
            style = TextStyle(
                color = TodoGlanceColors.accent,
                fontSize = 11.sp,
                fontWeight = FontWeight.Bold,
            ),
            maxLines = 1,
        )
    }
}

@Composable
private fun TimerWidgetStaticPreview() {
    Column(
        modifier = GlanceModifier
            .fillMaxSize()
            .appWidgetBackground()
            .background(TodoGlanceColors.surface)
            .cornerRadius(android.R.dimen.system_app_widget_background_radius)
            .padding(14.dp),
    ) {
        Text(
            text = "洗衣服",
            style = TextStyle(color = TodoGlanceColors.textPrimary, fontSize = 15.sp, fontWeight = FontWeight.Bold),
        )
        Text(
            text = "至 19:22 结束",
            style = TextStyle(color = TodoGlanceColors.warning, fontSize = 11.sp),
        )
        Spacer(modifier = GlanceModifier.height(6.dp))
        Text(
            text = "12:34",
            style = TextStyle(color = TodoGlanceColors.warning, fontSize = 26.sp, fontWeight = FontWeight.Bold),
        )
        Spacer(modifier = GlanceModifier.height(8.dp))
        Row(modifier = GlanceModifier.fillMaxWidth()) {
            Box(
                modifier = GlanceModifier
                    .defaultWeight()
                    .background(TodoGlanceColors.surfaceMuted)
                    .cornerRadius(10.dp)
                    .padding(vertical = 6.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(text = "+10 分", style = TextStyle(color = TodoGlanceColors.textPrimary, fontSize = 12.sp))
            }
            Spacer(modifier = GlanceModifier.width(8.dp))
            Box(
                modifier = GlanceModifier
                    .defaultWeight()
                    .background(TodoGlanceColors.accent)
                    .cornerRadius(10.dp)
                    .padding(vertical = 6.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(text = "完成", style = TextStyle(color = TodoGlanceColors.onAccent, fontSize = 12.sp, fontWeight = FontWeight.Bold))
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
        val taskId = parameters[KEY_TASK_ID] ?: return
        val entryPoint = EntryPointAccessors.fromApplication(
            context.applicationContext,
            WidgetEntryPoint::class.java,
        )
        runCatching {
            val activeTimers = entryPoint.todoRepository().getActiveTimersSnapshot()
            if (activeTimers.any { it.task.id == taskId }) {
                // Already running: jump to Timer tab and highlight it (01 §8.4)
                val openIntent = Intent(
                    Intent.ACTION_VIEW,
                    Uri.parse("todoassistant://tab/timer"),
                    context,
                    MainActivity::class.java,
                ).apply {
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                }
                context.startActivity(openIntent)
                return
            }

            val started = entryPoint.todoRepository().startTimer(taskId, allowDuplicate = false)
            if (started != null) {
                entryPoint.timerNotifier().sync()
                entryPoint.dailyMaintenanceScheduler().scheduleNextWidgetBoundary()
                entryPoint.widgetUpdater().updateAllWidgets()
                if (entryPoint.syncEngine().isPaired()) {
                    withTimeoutOrNull(4_000L) {
                        entryPoint.syncEngine().syncNow("widget_start_timer")
                    }
                }
            }
        }.onFailure { err ->
            Log.e(TAG, "WIDGET_START_TIMER_ERROR taskId=$taskId err=${err.message}", err)
        }
    }

    companion object {
        val KEY_TASK_ID = ActionParameters.Key<String>("task_id")
        private const val TAG = "TodoWidgets"
    }
}

class SnoozeTimerWidgetAction : ActionCallback {
    override suspend fun onAction(
        context: Context,
        glanceId: GlanceId,
        parameters: ActionParameters,
    ) {
        val occId = parameters[KEY_OCCURRENCE_ID] ?: return
        val entryPoint = EntryPointAccessors.fromApplication(
            context.applicationContext,
            WidgetEntryPoint::class.java,
        )
        runCatching {
            // P0-4: Extend from current due time (+10m) rather than snoozing from now (+10m).
            entryPoint.todoRepository().extendMinutes(occId, 10)
            entryPoint.timerNotifier().sync()
            entryPoint.dailyMaintenanceScheduler().scheduleNextWidgetBoundary()
            entryPoint.widgetUpdater().updateAllWidgets()
            if (entryPoint.syncEngine().isPaired()) {
                withTimeoutOrNull(4_000L) {
                    entryPoint.syncEngine().syncNow("widget_extend_timer")
                }
            }
        }.onFailure { err ->
            Log.e(TAG, "WIDGET_EXTEND_TIMER_ERROR occId=$occId err=${err.message}", err)
        }
    }

    companion object {
        val KEY_OCCURRENCE_ID = ActionParameters.Key<String>("occurrence_id")
        private const val TAG = "TodoWidgets"
    }
}

/**
 * P1-2: Dedicated completion callback for [TimerWidget] so completing a timer from TimerWidget
 * never passes TimerWidget's `glanceId` into `TodayTasksWidget().update(...)`.
 */
class CompleteTimerWidgetAction : ActionCallback {
    override suspend fun onAction(
        context: Context,
        glanceId: GlanceId,
        parameters: ActionParameters,
    ) {
        val occId = parameters[KEY_OCCURRENCE_ID] ?: return
        val entryPoint = EntryPointAccessors.fromApplication(
            context.applicationContext,
            WidgetEntryPoint::class.java,
        )
        runCatching {
            val result = entryPoint.todoRepository().markDone(occId) != null
            if (result) {
                entryPoint.timerNotifier().sync()
                entryPoint.dailyMaintenanceScheduler().scheduleNextWidgetBoundary()
                entryPoint.widgetUpdater().updateAllWidgets()
                if (entryPoint.syncEngine().isPaired()) {
                    withTimeoutOrNull(4_000L) {
                        entryPoint.syncEngine().syncNow("widget_timer_done")
                    }
                }
            }
        }.onFailure { err ->
            Log.e(TAG, "WIDGET_COMPLETE_TIMER_ERROR occId=$occId err=${err.message}", err)
        }
    }

    companion object {
        val KEY_OCCURRENCE_ID = ActionParameters.Key<String>("occurrence_id")
        private const val TAG = "TodoWidgets"
    }
}
